package io.github.culinablaz.mysqlmcp.ui;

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

import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.tools.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.tools.SetupHost;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The setup page inside the MCP server, driven the way the agent and the user would. */
class SetupServiceTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final Pattern LINK = Pattern.compile("^http://127\\.0\\.0\\.1:(\\d+)/#code=([A-Za-z0-9_-]+)(?:&proposal=([0-9a-f]+))?$");

    @TempDir
    Path dir;

    private final List<String> opened = new CopyOnWriteArrayList<>();
    private final AtomicInteger saves = new AtomicInteger();
    private final HttpClient http = HttpClient.newHttpClient();
    private SetupService setup;

    private SetupService setup(Browser browser, Duration wait) {
        setup = new SetupService(dir.resolve("config.yaml"), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                browser, wait);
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
                .isEqualTo("pending");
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
        assertThatThrownBy(s::open).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("--ui");
        assertThatThrownBy(() -> s.propose(new SetupHost.Proposal("a", "why", Map.of("host", "h", "user", "u")),
                line -> { })).isInstanceOf(SetupHost.UnavailableException.class).hasMessageContaining("--ui");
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
        assertThat(a.status()).isEqualTo("approved");
        assertThat(a.connection()).isEqualTo("reporting");
        assertThat(a.message()).contains("ready to use").doesNotContain("typed-by-user", "replica.internal",
                "reporter", "127.0.0.1");
        assertThat(progress).isNotEmpty();
        assertThat(saves.get()).isEqualTo(1);
        assertThat(Files.readString(dir.resolve("secrets").resolve("reporting"))).isEqualTo("typed-by-user");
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
        assertThat(a.status()).isEqualTo("rejected");
        assertThat(a.message()).contains("rejected");
        assertThat(Files.exists(dir.resolve("config.yaml"))).isFalse();
    }

    @Test
    void anUnansweredProposalStaysOpenAfterTheToolReturns() throws Exception {
        SetupService s = setup(Duration.ofMillis(300));
        s.proposalsEnabled(true);

        SetupHost.Answer a = s.propose(new SetupHost.Proposal("x", "why", Map.of("host", "h", "user", "u")), l -> { });

        assertThat(a.status()).isEqualTo("pending");
        assertThat(a.message()).contains("list_connections");
        String link = opened.get(0);
        assertThat(call("GET", port(link), "/api/state", signIn(link), null).get("proposal")).isNotNull();
    }
}
