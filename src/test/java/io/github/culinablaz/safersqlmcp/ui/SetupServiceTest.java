package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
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

import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The setup page inside the MCP server, driven the way the agent and the user would. */
class SetupServiceTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final Pattern LINK = Pattern.compile(
            "^http://127\\.0\\.0\\.1:(\\d+)/#code=([A-Za-z0-9_-]+)(?:&proposal=([0-9a-f]+))?(?:&change=([0-9a-f]+))?$");

    @TempDir
    Path dir;

    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final AtomicInteger saves = new AtomicInteger();
    private final HttpClient http = HttpClient.newHttpClient();
    private SetupService setup;

    private SetupService setup(Browser browser, Duration wait) {
        return setup(browser, wait, SetupHost.CHANGE_WAIT);
    }

    private SetupService setup(Browser browser, Duration wait, Duration changeWait) {
        setup = new SetupService(dir.resolve("config.yaml"), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                browser, wait, changeWait);
        setup.onSaved(() -> {
            saves.incrementAndGet();
            return Map.of();
        });
        return setup;
    }

    private SetupService setup(Duration wait) {
        return setup(url -> opened.add(url), wait);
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
        String message = setup(Duration.ofSeconds(1)).open();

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
        SetupService s = setup(Duration.ofSeconds(1));
        s.open();
        assertThat(s.open()).contains("a moment ago");
        assertThat(opened).hasSize(1);
    }

    @Test
    void proposalsCannotOpenTabAfterTab() throws Exception {
        SetupService s = setup(Duration.ofMillis(100));
        s.proposalsEnabled(true);
        // A mistake does not count: the agent can correct it at once.
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("a", "why", Map.of("user", "u")), l -> { }))
                .isInstanceOf(InvalidArgumentException.class);
        s.propose(new SetupHost.Proposal("a", "why", Map.of("host", "h", "user", "u")), l -> { });
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("b", "why", Map.of("host", "h", "user", "u")),
                l -> { })).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("moment ago");
        assertThat(opened).hasSize(1);

        // Once the user answered, the next proposal may come right away.
        String link = opened.get(0);
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).isTrue();
        call("POST", m.group(1), "/api/proposals/" + m.group(3) + "/reject", signIn(link), Map.of());
        assertThat(s.propose(new SetupHost.Proposal("b", "why", Map.of("host", "h", "user", "u")), l -> { }).status())
                .isEqualTo(SetupHost.Answer.Status.PENDING);
        assertThat(opened).hasSize(2);
    }

    @Test
    void openingRightAfterAProposalDoesNotOpenASecondWindow() throws Exception {
        SetupService s = setup(Duration.ofMillis(100));
        s.proposalsEnabled(true);
        s.propose(new SetupHost.Proposal("a", "why", Map.of("host", "h", "user", "u")), l -> { });

        assertThat(s.open()).contains("a moment ago");
        assertThat(opened).hasSize(1);
    }

    @Test
    void withoutABrowserTheAgentIsToldWhatToAsk() {
        SetupService s = setup(url -> false, Duration.ofSeconds(1));
        s.proposalsEnabled(true);
        assertThatThrownBy(s::open).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("safer-sql-mcp setup");
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("a", "why", Map.of("host", "h", "user", "u")),
                line -> { })).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("safer-sql-mcp setup");
    }

    @Test
    void proposalsNeedTheSetting() {
        SetupService s = setup(Duration.ofSeconds(1));
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("a", "why", Map.of()), line -> { }))
                .isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("open_setup");
        assertThat(opened).isEmpty();
    }

    @Test
    void mistakesInAProposalGoBackToTheAgent() {
        SetupService s = setup(Duration.ofSeconds(1));
        s.proposalsEnabled(true);
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("a", "why", Map.of("host", "a b", "user", "u")),
                line -> { })).isInstanceOf(InvalidArgumentException.class).hasMessageContaining("host");
        assertThat(opened).isEmpty();
    }

    @Test
    void theUserApprovesAProposalInTheBrowser() throws Exception {
        SetupService s = setup(Duration.ofSeconds(30));
        s.proposalsEnabled(true);
        List<String> progress = new CopyOnWriteArrayList<>();
        CompletableFuture<SetupHost.Answer> answer = CompletableFuture.supplyAsync(() -> {
            try {
                return s.propose(new SetupHost.Proposal("reporting", "Reports read from the replica.",
                        Map.of("host", "replica.internal", "user", "reporter")), progress::add);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        String link = awaitLink(1);
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).isTrue();
        String token = signIn(link);
        @SuppressWarnings("unchecked")
        Map<String, Object> proposal = (Map<String, Object>) call("GET", m.group(1), "/api/state", token, null)
                .get("proposal");
        assertThat(proposal).containsEntry("id", m.group(3)).containsEntry("reason", "Reports read from the replica.");

        Map<String, Object> connection = new LinkedHashMap<>(Map.of("name", "reporting", "host", "replica.internal",
                "user", "reporter", "access", "read-only"));
        Map<String, Object> saved = call("PUT", m.group(1), "/api/connections/reporting", token, Map.of(
                "connection", connection, "secret", Map.of("mode", "file", "password", "typed-by-user"),
                "proposal", m.group(3)));
        assertThat(saved).containsEntry("status", 200);

        SetupHost.Answer a = answer.get(10, TimeUnit.SECONDS);
        assertThat(a.status()).isEqualTo(SetupHost.Answer.Status.APPROVED);
        assertThat(a.connection()).isEqualTo("reporting");
        assertThat(a.message()).contains("ready to use").doesNotContain("typed-by-user", "replica.internal",
                "reporter", "127.0.0.1");
        // A new connection: the agent offers to look for sensitive columns, from names and types only.
        assertThat(a.message()).contains("ask the user whether you should review it",
                "search_objects connection=reporting type=column detail=summary", "do not read any rows",
                "key-value tables", "propose_connection");
        assertThat(progress).isNotEmpty();
        assertThat(saves.get()).isEqualTo(1);
        assertThat(Files.readString(dir.resolve("secrets").resolve("reporting"))).isEqualTo("typed-by-user");
    }

    @Test
    void anApprovedEditIsNotFollowedByAnotherReviewOffer() {
        Proposals proposals = new Proposals();
        Proposals.Pending edit = proposals.add("shop", true, Map.of(), "Mask the API keys.", List.of(), false, false);
        SetupHost.Answer a = SetupService.answer(edit, new Proposals.Decision(Proposals.Decision.Status.APPROVED, "shop", "read-only", null));
        assertThat(a.message()).isEqualTo("The user approved and saved connection 'shop' (access: read-only). It is "
                + "ready to use.");
        Proposals.Pending added = proposals.add("shop2", false, Map.of(), "why", List.of(), false, false);
        assertThat(SetupService.answer(added, new Proposals.Decision(Proposals.Decision.Status.APPROVED, "shop2", "read-only",
                "unknown database 'x'")).message()).doesNotContain("review");
    }

    @Test
    void theUserRejectsAProposal() throws Exception {
        SetupService s = setup(Duration.ofSeconds(30));
        s.proposalsEnabled(true);
        CompletableFuture<SetupHost.Answer> answer = CompletableFuture.supplyAsync(() -> {
            try {
                return s.propose(new SetupHost.Proposal("x", "why", Map.of("host", "h", "user", "u")), line -> { });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        String link = awaitLink(1);
        Matcher m = LINK.matcher(link);
        assertThat(m.matches()).isTrue();
        String token = signIn(link);
        assertThat(call("POST", m.group(1), "/api/proposals/" + m.group(3) + "/reject", token, Map.of()))
                .containsEntry("status", 200);

        SetupHost.Answer a = answer.get(10, TimeUnit.SECONDS);
        assertThat(a.status()).isEqualTo(SetupHost.Answer.Status.REJECTED);
        assertThat(a.message()).contains("rejected");
        assertThat(Files.exists(dir.resolve("config.yaml"))).isFalse();
    }

    @Test
    void anUnansweredProposalStaysOpenAfterTheToolReturns() throws Exception {
        SetupService s = setup(Duration.ofMillis(300));
        s.proposalsEnabled(true);

        SetupHost.Answer a = s.propose(new SetupHost.Proposal("x", "why", Map.of("host", "h", "user", "u")), l -> { });

        assertThat(a.status()).isEqualTo(SetupHost.Answer.Status.PENDING);
        assertThat(a.message()).contains("list_connections");
        String link = opened.get(0);
        assertThat(call("GET", port(link), "/api/state", signIn(link), null).get("proposal")).isNotNull();
    }

    // ---------------------------------------------------------------- changes waiting for approval

    private static final SetupHost.Change CHANGE = new SetupHost.Change("shop", "UPDATE",
            "UPDATE products SET price = 15 WHERE id = 17", 1,
            Map.of("kind", "update", "columns", List.of("id", "price"), "keyColumns", List.of("id"),
                    "rows", List.of(Map.of("before", List.of(17, "10.00"), "after", List.of(17, "15.00"))), "notShown", 0),
            "Rows it would change:\nid = 17, price = 10.00 → 15.00.", null, "7");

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
        assertThat(m.group(4)).as("the window opens on the change").isNotNull();
        return m.group(4);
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
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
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
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo(new SetupHost.Approval(ChangeStatus.APPROVED, "Go ahead."));
        assertThat(api("GET", link, "/api/changes/" + id, token, null).body()).containsEntry("status", "approved");
        assertThat(api("POST", link, "/api/changes/" + id + "/reject", token, Map.of()).code()).isEqualTo(409);
        assertThat(api("GET", link, "/api/state", token, null).body()).doesNotContainKey("change");
    }

    @Test
    void thePageIsToldHowTheApprovedChangeEnded() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
        SetupHost.Change change = CHANGE.with(ChangeDetails.write("update", List.of("shop.products"),
                List.of(Map.of("table", "shop.prices\u202E", "effect", "deleted", "rows", 4))));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, change);
        String link = awaitLink(1);
        String path = "/api/changes/" + changeId(link);
        String token = signIn(link);

        Map<String, Object> shown = api("GET", link, path, token, null).body();
        assertThat(shown).containsEntry("verb", "update").containsEntry("tables", List.of("shop.products"));
        assertThat(shown.get("cascades").toString()).contains("shop.prices[U+202E]");

        s.changeRan(change, true, "too early");
        api("POST", link, path + "/approve", token, Map.of());
        answer.get(5, TimeUnit.SECONDS);
        assertThat(api("GET", link, path, token, null).body()).containsEntry("status", "approved")
                .doesNotContainKey("outcome");
        s.changeRan(CHANGE, true, "another change");
        assertThat(api("GET", link, path, token, null).body()).doesNotContainKey("outcome");
        s.changeRan(change, false, "Rolled back.");
        assertThat(api("GET", link, path, token, null).body())
                .containsEntry("outcome", Map.of("ok", false, "message", "Rolled back."));
    }

    @Test
    void theUserRejectsAChange() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String token = signIn(link);
        assertThat(api("POST", link, "/api/changes/" + changeId(link) + "/reject", token, Map.of()).code()).isEqualTo(200);
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo(new SetupHost.Approval(ChangeStatus.REJECTED, null));
    }

    @Test
    void anUnansweredChangeExpiresAndCannotBeApprovedLate() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofMillis(400));
        SetupHost.Approval answer = s.confirmChange(CHANGE, line -> { });
        assertThat(answer.status()).isEqualTo(ChangeStatus.EXPIRED);
        String link = opened.get(0);
        String token = signIn(link);
        Reply late = api("POST", link, "/api/changes/" + changeId(link) + "/approve", token, Map.of());
        assertThat(late.code()).isEqualTo(409);
        assertThat(late.body().get("error").toString()).contains("waited too long", "Nothing was run");
    }

    @Test
    void aChangeTheAgentStoppedWaitingForCannotBeApproved() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> answer = confirmLater(s, CHANGE);
        String link = awaitLink(1);
        String token = signIn(link);
        s.withdrawChange("other call");
        assertThat(answer).isNotDone();
        s.withdrawChange("7");
        assertThat(answer.get(5, TimeUnit.SECONDS).status()).isEqualTo(ChangeStatus.EXPIRED);
        assertThat(s.withdrawn("7")).isTrue();
        assertThat(api("GET", link, "/api/changes/" + changeId(link), token, null).body()).containsEntry("status", "withdrawn");
        Reply late = api("POST", link, "/api/changes/" + changeId(link) + "/approve", token, Map.of());
        assertThat(late.code()).isEqualTo(409);
        assertThat(late.body().get("error").toString()).contains("stopped waiting");
    }

    @Test
    void onlyOneChangeWaitsAtATime() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
        CompletableFuture<SetupHost.Approval> first = confirmLater(s, CHANGE);
        awaitLink(1);
        assertThat(s.confirmChange(CHANGE, line -> { }).status()).isEqualTo(ChangeStatus.BUSY);
        assertThat(opened).hasSize(1);
        s.withdrawChange("7");
        first.get(5, TimeUnit.SECONDS);
    }

    @Test
    void withoutABrowserAChangeIsNotLeftWaiting() throws Exception {
        SetupService s = setup(url -> false, Duration.ofSeconds(1), Duration.ofSeconds(20));
        assertThatThrownBy(() -> s.confirmChange(CHANGE, line -> { })).isInstanceOf(SetupHost.UnavailableException.class);
        // Nothing waits, so the next change is not "busy".
        assertThatThrownBy(() -> s.confirmChange(CHANGE, line -> { })).isInstanceOf(SetupHost.UnavailableException.class);
    }

    @Test
    void changesNeedTheSignedInPage() throws Exception {
        SetupService s = setup(url -> opened.add(url), Duration.ofSeconds(1), Duration.ofSeconds(20));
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
