package io.github.culinablaz.mysqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.tools.SetupHost;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The setup page inside the MCP server, driven the way the agent and the user would. */
class SetupServiceTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final Pattern LINK = Pattern.compile(
            "^http://127\\.0\\.0\\.1:(\\d+)/#code=([A-Za-z0-9_-]+)(?:&change=([0-9a-f]+))?$");

    @TempDir
    Path dir;

    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final AtomicInteger saves = new AtomicInteger();
    private final HttpClient http = HttpClient.newHttpClient();
    private SetupService setup;

    private SetupService setup(Browser browser) {
        return setup(browser, SetupHost.CHANGE_WAIT);
    }

    private SetupService setup(Browser browser, Duration changeWait) {
        setup = new SetupService(dir.resolve("config.yaml"), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                browser, changeWait);
        setup.onSaved(() -> {
            saves.incrementAndGet();
            return Map.of();
        });
        return setup;
    }

    private SetupService setup() {
        return setup(url -> opened.add(url));
    }

    @AfterEach
    void stop() {
        if (setup != null) {
            setup.close();
        }
    }

    /** What the user's browser does with an opened link: sign in with its one-time code. */
    private String signIn(String link) throws Exception {
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).as(link).isTrue();
        Map<String, Object> r = call("POST", m.group(1), "/api/session", null, Map.of("code", m.group(2)));
        return (String) r.get("token");
    }

    private Map<String, Object> call(String method, String port, String path, String token, Object body)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            b.GET();
        } else {
            b.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> out = new LinkedHashMap<>(JSON.readValue(response.body(), new TypeReference<Map<String, Object>>() {
        }));
        out.put("status", response.statusCode());
        return out;
    }

    private static String port(String link) {
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).isTrue();
        return m.group(1);
    }

    private String awaitLink(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (opened.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(opened).hasSizeGreaterThanOrEqualTo(count);
        return opened.get(count - 1);
    }

    @Test
    void openShowsThePageWithAFreshOneTimeLinkTheAgentNeverSees() throws Exception {
        String message = setup().open();

        assertThat(message).contains("Opened the setup page").doesNotContain("127.0.0.1").doesNotContain("code");
        String link = opened.get(0);
        String token = signIn(link);
        assertThat(call("GET", port(link), "/api/state", token, null)).containsEntry("hosted", true)
                .containsEntry("status", 200);
        // The link worked once.
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).isTrue();
        assertThat(call("POST", m.group(1), "/api/session", null, Map.of("code", m.group(2))))
                .containsEntry("status", 401);
    }

    @Test
    void openingAgainRightAwayDoesNotOpenAnotherTab() throws Exception {
        SetupService s = setup();
        s.open();
        assertThat(s.open()).contains("a moment ago");
        assertThat(opened).hasSize(1);
    }

    @Test
    void withoutABrowserTheAgentIsToldWhatToAsk() {
        SetupService s = setup(url -> false);
        assertThatThrownBy(s::open).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("--ui");
    }

    // ---------------------------------------------------------------- changes waiting for approval

    private static final SetupHost.Change CHANGE = new SetupHost.Change("shop", "UPDATE",
            "UPDATE products SET price = 15 WHERE id = 17", 1,
            Map.of("kind", "update", "columns", List.of("id", "price"), "keyColumns", List.of("id"),
                    "rows", List.of(Map.of("before", List.of(17, "10.00"), "after", List.of(17, "15.00"))), "notShown", 0),
            "Rows it would change:\nid | price\n17 | 10.00 → 15.00", null, "7");

    private static CompletableFuture<SetupHost.Approval> confirmLater(SetupService s, SetupHost.Change change) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return s.confirmChange(change, line -> { });
            } catch (SetupHost.UnavailableException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static String changeId(String link) {
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).as(link).isTrue();
        assertThat(m.group(3)).as("the window opens on the change").isNotNull();
        return m.group(3);
    }

    /** The page's API answer and its HTTP status, kept apart (the body has a "status" of its own). */
    private record Reply(int code, Map<String, Object> body) {
    }

    private Reply api(String method, String link, String path, String token, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(link) + path))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            b.GET();
        } else {
            b.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(r.statusCode(), JSON.readValue(r.body(), new TypeReference<Map<String, Object>>() {
        }));
    }

    @Test
    void theUserApprovesAChangeAndWritesToTheAgent() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String id = changeId(link);
        String token = signIn(link);

        Reply shown = api("GET", link, "/api/changes/" + id, token, null);
        assertThat(shown.code()).isEqualTo(200);
        assertThat(shown.body()).containsEntry("status", "waiting").containsEntry("connection", "shop")
                .containsEntry("sql", "UPDATE products SET price = 15 WHERE id = 17").containsEntry("affectedRows", 1);
        assertThat(shown.body().get("preview").toString()).contains("10.00", "15.00");
        assertThat(((Number) shown.body().get("secondsLeft")).intValue()).isBetween(1, 20);
        assertThat(api("GET", link, "/api/state", token, null).body().get("change").toString()).contains(id, "shop");

        Reply approved = api("POST", link, "/api/changes/" + id + "/approve", token, Map.of("note", " Go ahead. "));
        assertThat(approved.code()).isEqualTo(200);
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo(new SetupHost.Approval("approved", "Go ahead."));
        assertThat(api("GET", link, "/api/changes/" + id, token, null).body()).containsEntry("status", "approved");
        assertThat(api("POST", link, "/api/changes/" + id + "/reject", token, Map.of()).code()).isEqualTo(409);
        assertThat(api("GET", link, "/api/state", token, null).body()).doesNotContainKey("change");
    }

    @Test
    void theUserRejectsAChange() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String token = signIn(link);
        assertThat(api("POST", link, "/api/changes/" + changeId(link) + "/reject", token, Map.of()).code()).isEqualTo(200);
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo(new SetupHost.Approval("rejected", null));
    }

    @Test
    void anUnansweredChangeExpiresAndCannotBeApprovedLate() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofMillis(400));
        SetupHost.Approval answer = s.confirmChange(CHANGE, line -> { });
        assertThat(answer.status()).isEqualTo("expired");
        String link = opened.get(0);
        String token = signIn(link);
        Reply late = api("POST", link, "/api/changes/" + changeId(link) + "/approve", token, Map.of());
        assertThat(late.code()).isEqualTo(409);
        assertThat(late.body().get("error").toString()).contains("waited too long", "Nothing was run");
    }

    @Test
    void aChangeTheAgentStoppedWaitingForCannotBeApproved() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String token = signIn(link);
        s.withdrawChange("other call");
        assertThat(answer).isNotDone();
        s.withdrawChange("7");
        assertThat(answer.get(5, TimeUnit.SECONDS).status()).isEqualTo("expired");
        assertThat(s.withdrawn("7")).isTrue();
        assertThat(api("GET", link, "/api/changes/" + changeId(link), token, null).body()).containsEntry("status", "withdrawn");
        Reply late = api("POST", link, "/api/changes/" + changeId(link) + "/approve", token, Map.of());
        assertThat(late.code()).isEqualTo(409);
        assertThat(late.body().get("error").toString()).contains("stopped waiting");
    }

    @Test
    void onlyOneChangeWaitsAtATime() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> first = confirmLater(s, CHANGE);
        awaitLink(1);
        assertThat(s.confirmChange(CHANGE, line -> { }).status()).isEqualTo("busy");
        assertThat(opened).hasSize(1);
        s.withdrawChange("7");
        first.get(5, TimeUnit.SECONDS);
    }

    @Test
    void withoutABrowserAChangeIsNotLeftWaiting() throws Exception {
        SetupService s = setup(url -> false, Duration.ofSeconds(20));
        assertThatThrownBy(() -> s.confirmChange(CHANGE, line -> { })).isInstanceOf(SetupHost.UnavailableException.class);
        // Nothing waits, so the next change is not "busy".
        assertThatThrownBy(() -> s.confirmChange(CHANGE, line -> { })).isInstanceOf(SetupHost.UnavailableException.class);
    }

    @Test
    void changesNeedTheSignedInPage() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String id = changeId(link);
        assertThat(api("GET", link, "/api/changes/" + id, null, null).code()).isEqualTo(401);
        assertThat(api("POST", link, "/api/changes/" + id + "/approve", null, Map.of()).code()).isEqualTo(401);
        assertThat(answer).isNotDone();
        s.withdrawChange("7");
        answer.get(5, TimeUnit.SECONDS);
    }
}
