package io.github.culinablaz.mysqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.ui.editors.ClientSetup;
import io.github.culinablaz.mysqlmcp.ui.editors.ClientSetupTest;

/** Connections the agent proposes, as the setup page reviews and saves them. */
class ProposalTest {

    @TempDir
    Path dir;

    private Path config;
    private Proposals proposals;
    private final AtomicInteger saves = new AtomicInteger();
    private UiApi api;

    @BeforeEach
    void start() {
        config = dir.resolve("config.yaml");
        proposals = new Proposals();
        api = new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, ClientSetupTest.host(dir.resolve("home"))), proposals, () -> {
                    saves.incrementAndGet();
                    return Map.of();
                }, true);
    }

    private static Map<String, Object> form(String name, String host, String user) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        c.put("host", host);
        c.put("port", 3306);
        c.put("user", user);
        c.put("access", "read-only");
        return c;
    }

    private static Map<String, Object> body(Map<String, Object> connection, String mode, String password,
            String original) {
        Map<String, Object> secret = new LinkedHashMap<>();
        secret.put("mode", mode);
        secret.put("password", password);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("connection", connection);
        b.put("secret", secret);
        b.put("original", original);
        return b;
    }

    private void saveStaging() throws Exception {
        api.saveConnection("staging", body(form("staging", "db.internal", "reader"), "file", "old-pw", null));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shownProposal() {
        return (Map<String, Object>) api.state().get("proposal");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> change(String field) {
        return ((List<Map<String, Object>>) shownProposal().get("changes")).stream()
                .filter(c -> c.get("field").equals(field)).findFirst().orElseThrow();
    }

    @Test
    void aNewConnectionIsShownForReviewAndNotSaved() throws Exception {
        Proposals.Pending p = api.propose("reporting", "The report job reads from the replica.",
                Map.of("host", "replica.internal", "user", "reporter", "database", "app"));

        assertThat(Files.exists(config)).isFalse();
        Map<String, Object> shown = shownProposal();
        assertThat(shown).containsEntry("id", p.id()).containsEntry("name", "reporting").containsEntry("edit", false)
                .containsEntry("reason", "The report job reads from the replica.")
                .containsEntry("needsConfirmation", false).containsEntry("addressChanged", false);
        assertThat(change("host")).containsEntry("to", "replica.internal").containsEntry("flag", null);
        assertThat(p.decision()).isNotDone();
    }

    @Test
    void savingTheProposalApprovesItAndTellsTheAgent() throws Exception {
        Proposals.Pending p = api.propose("reporting", "why", Map.of("host", "replica.internal", "user", "reporter"));
        Map<String, Object> save = body(form("reporting", "replica.internal", "reporter"), "file", "pw", null);
        save.put("proposal", p.id());

        api.saveConnection("reporting", save);

        assertThat(p.decision().getNow(null))
                .isEqualTo(new Proposals.Decision(Proposals.Decision.Status.APPROVED, "reporting", "read-only", null));
        assertThat(shownProposal()).isNull();
        assertThat(saves.get()).isEqualTo(1);
        assertThat(Files.readString(config)).contains("reporting:").contains("replica.internal");
    }

    @Test
    void moreAccessMustBeConfirmed() throws Exception {
        saveStaging();
        Proposals.Pending p = api.propose("staging", "I need to fix the bad rows.", Map.of("access", "read-write"));
        assertThat(change("access")).containsEntry("from", "read-only").containsEntry("to", "read-write")
                .containsEntry("flag", "escalation");
        assertThat(shownProposal()).containsEntry("needsConfirmation", true).containsEntry("edit", true);

        Map<String, Object> f = form("staging", "db.internal", "reader");
        f.put("access", "read-write");
        Map<String, Object> save = body(f, "file", "", "staging");
        save.put("proposal", p.id());
        assertThatThrownBy(() -> api.saveConnection("staging", save)).hasMessageContaining("Tick the box");

        save.put("confirmEscalation", true);
        api.saveConnection("staging", save);
        assertThat(p.decision().getNow(null).status()).isEqualTo(Proposals.Decision.Status.APPROVED);
        assertThat(p.decision().getNow(null).access()).isEqualTo("read-write");
    }

    @Test
    void wideningTheSchemasOrWeakeningTlsIsFlagged() throws Exception {
        Map<String, Object> f = form("staging", "db.internal", "reader");
        f.put("schemas", List.of("app"));
        f.put("sslMode", "REQUIRED");
        api.saveConnection("staging", body(f, "file", "pw", null));

        api.propose("staging", "why", Map.of("schemas", List.of("app", "billing"), "sslMode", "DISABLED"));
        assertThat(change("schemas")).containsEntry("flag", "escalation");
        assertThat(change("sslMode")).containsEntry("flag", "escalation");

        api.propose("staging", "why", Map.of("schemas", List.of("APP")));
        assertThat(change("schemas")).containsEntry("flag", null);
        assertThat(shownProposal()).containsEntry("needsConfirmation", false);

        api.propose("staging", "why", Map.of("allowPublicKeyRetrieval", true));
        assertThat(change("allowPublicKeyRetrieval")).containsEntry("flag", "escalation");
    }

    /** Blocking more rows or masking more columns narrows access; taking either away is flagged. */
    @Test
    void blockedTablesAndMasksCanBeProposed() throws Exception {
        Map<String, Object> f = form("staging", "db.internal", "reader");
        f.put("denyTableData", List.of("*.db_settings"));
        f.put("maskColumns", List.of("email"));
        api.saveConnection("staging", body(f, "file", "pw", null));

        api.propose("staging", "These hold credentials.", Map.of(
                "denyTableData", List.of("*.db_settings", "*.broker_config"), "maskColumns", List.of("email", "*_iban")));
        // The review shows the connection's own masks, not the secret-looking defaults.
        assertThat(change("denyTableData")).containsEntry("from", List.of("*.db_settings"))
                .containsEntry("to", List.of("*.db_settings", "*.broker_config")).containsEntry("flag", null);
        assertThat(change("maskColumns")).containsEntry("from", List.of("email"))
                .containsEntry("to", List.of("email", "*_iban")).containsEntry("flag", null);
        assertThat(shownProposal()).containsEntry("needsConfirmation", false);

        api.propose("staging", "why", Map.of("denyTableData", List.of(), "maskColumns", List.of("EMAIL")));
        assertThat(change("denyTableData")).containsEntry("flag", "escalation");
        assertThat(shownProposal()).containsEntry("needsConfirmation", true);
        assertThat(change("maskColumns")).containsEntry("flag", null);

        api.propose("staging", "why", Map.of("maskColumns", List.of()));
        assertThat(change("maskColumns")).containsEntry("flag", "escalation");
    }

    /** The agent records the user's answer to the privacy review offer; it gives the agent nothing more. */
    @Test
    void theAnswerToThePrivacyReviewOfferCanBeProposed() throws Exception {
        saveStaging();
        Proposals.Pending p = api.propose("staging", "You said no masks are needed.", Map.of("privacyReviewed", true));
        assertThat(change("privacyReviewed")).containsEntry("from", false).containsEntry("to", true)
                .containsEntry("flag", null);
        assertThat(shownProposal()).containsEntry("needsConfirmation", false).containsEntry("addressChanged", false);

        Map<String, Object> f = form("staging", "db.internal", "reader");
        f.put("privacyReviewed", true);
        Map<String, Object> save = body(f, "keep", "", "staging");
        save.put("proposal", p.id());
        api.saveConnection("staging", save);
        assertThat(Files.readString(config)).contains("privacyReviewed: true");
    }

    @Test
    @SuppressWarnings("unchecked")
    void proposalsCannotTurnOffChangeApproval() throws Exception {
        Map<String, Object> f = form("staging", "db.internal", "reader");
        api.saveConnection("staging", body(f, "file", "pw", null));
        api.propose("staging", "why", Map.of("confirmChanges", false, "maskColumns", List.of("email")));
        Map<String, Object> proposed = (Map<String, Object>) shownProposal().get("connection");
        assertThat(proposed).doesNotContainEntry("confirmChanges", false);
        assertThat(((List<Map<String, Object>>) shownProposal().get("changes")).stream().map(c -> c.get("field")))
                .containsExactly("maskColumns");
    }

    @Test
    void anotherDatabaseTypeIsAnotherAddress() throws Exception {
        saveStaging();
        api.propose("staging", "It is PostgreSQL.", Map.of("type", "postgres", "database", "app"));
        assertThat(change("type")).containsEntry("from", "mysql").containsEntry("to", "postgres")
                .containsEntry("flag", "address");
        assertThat(shownProposal()).containsEntry("addressChanged", true);
    }

    @Test
    void aNewAddressNeedsThePasswordTypedAgain() throws Exception {
        saveStaging();
        Proposals.Pending p = api.propose("staging", "The database moved.", Map.of("host", "db2.example.net"));
        assertThat(change("host")).containsEntry("from", "db.internal").containsEntry("flag", "address");
        assertThat(shownProposal()).containsEntry("addressChanged", true);

        Map<String, Object> moved = form("staging", "db2.example.net", "reader");
        for (String mode : List.of("file", "keep")) {
            Map<String, Object> save = body(moved, mode, "", "staging");
            save.put("proposal", p.id());
            assertThatThrownBy(() -> api.saveConnection("staging", save)).hasMessageContaining("Enter the password");
        }
        // Testing must not send the saved password to the new address either.
        assertThatThrownBy(() -> api.test(body(moved, "file", "", "staging"))).hasMessageContaining("Enter the password");

        Map<String, Object> save = body(moved, "file", "new-pw", "staging");
        save.put("proposal", p.id());
        api.saveConnection("staging", save);
        assertThat(Files.readString(dir.resolve("secrets").resolve("staging"))).isEqualTo("new-pw");
    }

    @Test
    void theSameRuleHoldsForEditsMadeByHand() throws Exception {
        saveStaging();
        for (Map<String, Object> f : List.of(form("staging", "other.internal", "reader"),
                form("staging", "db.internal", "root"))) {
            assertThatThrownBy(() -> api.saveConnection("staging", body(f, "file", "", "staging")))
                    .hasMessageContaining("Enter the password");
        }
        Map<String, Object> port = form("staging", "DB.internal", "reader");
        port.put("port", 3307);
        assertThatThrownBy(() -> api.saveConnection("staging", body(port, "keep", "", "staging")))
                .hasMessageContaining("Enter the password");
        // Same address, other settings: the saved password stays.
        Map<String, Object> described = form("staging", "DB.internal", "reader");
        described.put("description", "renamed host case only");
        api.saveConnection("staging", body(described, "file", "", "staging"));
        assertThat(Files.readString(dir.resolve("secrets").resolve("staging"))).isEqualTo("old-pw");
    }

    private static final String K8S = "kubectl port-forward -n db svc/mysql {port}:3306";

    private static Map<String, Object> tunnelForm(String name, String tunnel, String user) {
        Map<String, Object> c = form(name, "", user);
        c.remove("port");
        c.put("tunnel", tunnel);
        return c;
    }

    @Test
    void aProposedTunnelIsShownWordForWordAndRunsOnlyAfterTheTick() throws Exception {
        saveStaging();
        Proposals.Pending p = api.propose("staging", "The database is only reachable in the cluster.",
                Map.of("tunnel", "  " + K8S));
        assertThat(change("tunnel")).containsEntry("from", null).containsEntry("to", K8S).containsEntry("flag", "command");
        assertThat(change("host")).containsEntry("from", "db.internal").containsEntry("to", null)
                .containsEntry("flag", "address");
        assertThat(shownProposal()).containsEntry("needsConfirmation", true).containsEntry("addressChanged", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> shown = (Map<String, Object>) shownProposal().get("connection");
        assertThat(shown).containsEntry("tunnel", K8S).doesNotContainKeys("host", "port");

        Map<String, Object> f = tunnelForm("staging", K8S, "reader");
        // Test runs the command, so it waits for the tick like a save.
        Map<String, Object> test = body(f, "file", "pw", "staging");
        assertThatThrownBy(() -> api.test(test)).hasMessageContaining("Tick the box");
        test.put("confirmEscalation", true);
        assertThat(api.test(test)).containsEntry("ok", false).extractingByKey("error").asString()
                .startsWith("The tunnel did not start");

        Map<String, Object> keep = body(f, "keep", "", "staging");
        keep.put("proposal", p.id());
        keep.put("confirmEscalation", true);
        assertThatThrownBy(() -> api.saveConnection("staging", keep)).hasMessageContaining("Enter the password");
        Map<String, Object> save = body(f, "file", "new-pw", "staging");
        save.put("proposal", p.id());
        assertThatThrownBy(() -> api.saveConnection("staging", save)).hasMessageContaining("Tick the box");
        save.put("confirmEscalation", true);
        api.saveConnection("staging", save);
        assertThat(p.decision().getNow(null).status()).isEqualTo(Proposals.Decision.Status.APPROVED);
        String yaml = Files.readString(config);
        assertThat(yaml).contains("tunnel: \"" + K8S + "\"").doesNotContain("db.internal");
    }

    @Test
    void aMaskThatNamesATableGoesBackToTheAgent() throws Exception {
        saveStaging();
        assertThatThrownBy(() -> api.propose("staging", "API keys.", Map.of("maskColumns", List.of("api.sak_value"))))
                .hasMessageContaining("Write sak_value");
        assertThat(shownProposal()).isNull();
    }

    @Test
    void theAgentCanOnlySuggestTheUsualTunnels() throws Exception {
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("user", "u", "tunnel", "sh -c 'nc -l {port}'")))
                .hasMessageContaining("A suggested tunnel can only be");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("user", "u",
                "tunnel", "kubectl port-forward --address 0.0.0.0 svc/mysql {port}:3306")))
                .hasMessageContaining("--address is not allowed");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("user", "u",
                "tunnel", "ssh -N -L {port}:db:3306 -o ProxyCommand=nc bastion")))
                .hasMessageContaining("ProxyCommand");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("user", "u", "tunnel", "kubectl port-forward svc/m")))
                .hasMessageContaining("put {port}");
        assertThat(shownProposal()).isNull();
    }

    @Test
    void aTunnelTheUserTypedStaysWhenTheAgentProposesOtherChanges() throws Exception {
        String own = "socat TCP-LISTEN:{port},bind=127.0.0.1 TCP:db.internal:3306";
        api.saveConnection("staging", body(tunnelForm("staging", own, "reader"), "file", "pw", null));

        api.propose("staging", "These hold API keys.", Map.of("maskColumns", List.of("cfg_val")));
        @SuppressWarnings("unchecked")
        Map<String, Object> shown = (Map<String, Object>) shownProposal().get("connection");
        assertThat(shown).containsEntry("tunnel", own);
        assertThat(shownProposal()).containsEntry("needsConfirmation", false).containsEntry("addressChanged", false);
        assertThat(api.state().toString()).doesNotContain("\"flag\":\"command\"");

        // Going back to a direct connection is an address change, not a command.
        api.propose("staging", "The database is public now.", Map.of("host", "db.example.net"));
        assertThat(change("tunnel")).containsEntry("from", own).containsEntry("to", null)
                .containsEntry("flag", "address");
        @SuppressWarnings("unchecked")
        Map<String, Object> direct = (Map<String, Object>) shownProposal().get("connection");
        assertThat(direct).doesNotContainKey("tunnel").containsEntry("host", "db.example.net");
    }

    @Test
    void changingTheTunnelByHandNeedsThePasswordAgain() throws Exception {
        api.saveConnection("staging", body(tunnelForm("staging", K8S, "reader"), "file", "old-pw", null));
        Map<String, Object> other = tunnelForm("staging", "kubectl port-forward -n other svc/mysql {port}:3306",
                "reader");
        assertThatThrownBy(() -> api.saveConnection("staging", body(other, "keep", "", "staging")))
                .hasMessageContaining("Enter the password");
        assertThatThrownBy(() -> api.test(body(other, "file", "", "staging"))).hasMessageContaining("Enter the password");
        assertThatThrownBy(() -> api.saveConnection("staging",
                body(form("staging", "127.0.0.1", "reader"), "keep", "", "staging")))
                .hasMessageContaining("Enter the password");

        Map<String, Object> same = tunnelForm("staging", K8S, "reader");
        same.put("description", "via the cluster");
        api.saveConnection("staging", body(same, "keep", "", "staging"));
        assertThat(Files.readString(dir.resolve("secrets").resolve("staging"))).isEqualTo("old-pw");
    }

    @Test
    void rejectingTellsTheAgentOnce() throws Exception {
        Proposals.Pending p = api.propose("reporting", "why", Map.of("host", "h", "user", "u"));

        api.rejectProposal(p.id());

        assertThat(p.decision().getNow(null).status()).isEqualTo(Proposals.Decision.Status.REJECTED);
        assertThat(shownProposal()).isNull();
        assertThatThrownBy(() -> api.rejectProposal(p.id())).hasMessageContaining("no longer open");
    }

    @Test
    void aNewProposalReplacesTheOldOne() throws Exception {
        Proposals.Pending first = api.propose("a", "why", Map.of("host", "h", "user", "u"));
        Proposals.Pending second = api.propose("b", "why", Map.of("host", "h", "user", "u"));

        assertThat(first.decision().getNow(null).status()).isEqualTo(Proposals.Decision.Status.REPLACED);
        assertThat(shownProposal()).containsEntry("id", second.id());
        Map<String, Object> save = body(form("a", "h", "u"), "none", "", null);
        save.put("proposal", first.id());
        assertThatThrownBy(() -> api.saveConnection("a", save)).hasMessageContaining("no longer open");
    }

    @Test
    void proposalsAreCheckedLikeASave() throws Exception {
        assertThatThrownBy(() -> api.propose("bad name", "why", Map.of("host", "h", "user", "u")))
                .hasMessageContaining("Connection names");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("host", "db/x?allowMultiQueries=true", "user", "u")))
                .hasMessageContaining("host must be a host name");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("host", "h", "user", "u", "sslMode", "sometimes")))
                .hasMessageContaining("DISABLED");
        assertThatThrownBy(() -> api.propose("x", "why", Map.of("user", "u"))).hasMessageContaining("host");
        saveStaging();
        assertThatThrownBy(() -> api.propose("staging", "why", Map.of("host", "db.internal")))
                .hasMessageContaining("already");
        assertThat(shownProposal()).isNull();
    }

    @Test
    void aProposalCannotTurnOffApprovals() throws Exception {
        saveStaging();
        Map<String, Object> fields = new java.util.LinkedHashMap<>(Map.of("access", "read-write"));
        fields.put("confirmChanges", false);
        api.propose("staging", "Approvals slow me down.", fields);
        @SuppressWarnings("unchecked")
        Map<String, Object> connection = (Map<String, Object>) shownProposal().get("connection");
        assertThat(connection).doesNotContainKey("confirmChanges");
    }

    @Test
    void lowerAccessDropsTheFlagsItNoLongerAllows() throws Exception {
        Map<String, Object> f = form("admin", "db.internal", "root");
        f.put("access", "ddl");
        f.put("allowDrop", true);
        f.put("allowCall", true);
        api.saveConnection("admin", body(f, "none", "", null));

        api.propose("admin", "Read-only is enough.", Map.of("access", "read-only"));

        @SuppressWarnings("unchecked")
        Map<String, Object> connection = (Map<String, Object>) shownProposal().get("connection");
        assertThat(connection).doesNotContainKeys("allowDrop", "allowCall").containsEntry("access", "read-only");
        assertThat(change("access")).containsEntry("flag", null);
    }

    @Test
    void theSettingTurnsProposalsOffAndOnAgain() throws Exception {
        assertThat(api.state()).as("on by default").containsEntry("agentProposals", true);
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("agentProposals", false));
        api.saveSettings(settings);
        assertThat(Files.readString(config)).contains("agentProposals: false");
        assertThat(api.state()).containsEntry("agentProposals", false);

        settings.put("agentProposals", true);
        api.saveSettings(settings);
        assertThat(Files.readString(config)).as("the default is not written down").doesNotContainPattern("(?m)^setup:");
        assertThat(api.state()).containsEntry("agentProposals", true);
    }

    @Test
    void theSettingMovesApprovalsToTheWindowAndBack() throws Exception {
        assertThat(api.state()).as("the editor by default").containsEntry("approveIn", "editor");
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("approveIn", "window"));
        api.saveSettings(settings);
        assertThat(Files.readString(config)).contains("approveIn: window");
        assertThat(api.state()).containsEntry("approveIn", "window").containsEntry("agentProposals", true);

        settings.put("approveIn", "editor");
        api.saveSettings(settings);
        assertThat(Files.readString(config)).as("the default is not written down").doesNotContainPattern("(?m)^setup:");
        assertThat(api.state()).containsEntry("approveIn", "editor");

        settings.put("approveIn", "somewhere");
        assertThatThrownBy(() -> api.saveSettings(settings)).hasMessageContaining("window or editor");
    }

    @Test
    void editsMadeOutsideThePageAreKept() throws Exception {
        saveStaging();
        Files.writeString(config, Files.readString(config) + "  manual:\n    host: m.internal\n    user: m\n");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> shown = (List<Map<String, Object>>) api.state().get("connections");
        assertThat(shown).extracting(c -> c.get("name")).containsExactly("staging", "manual");

        // A connection added by hand gives the agent more, so the page saves only once the user applied it.
        assertThatThrownBy(() -> api.saveConnection("other", body(form("other", "o.internal", "o"), "none", "", null)))
                .isInstanceOf(ApiException.class);
        UiApiTest.confirmEdits(api);
        api.saveConnection("other", body(form("other", "o.internal", "o"), "none", "", null));
        assertThat(Files.readString(config)).contains("manual:", "m.internal", "other:");
    }
}
