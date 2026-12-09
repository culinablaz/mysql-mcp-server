package io.github.culinablaz.mysqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.mysqlmcp.config.SecretResolver;

/** A saved password only goes to the address it was saved for, whoever edits the connection. */
class SavedPasswordTest {

    @TempDir
    Path dir;

    private Path config;
    private UiApi api;

    @BeforeEach
    void start() {
        config = dir.resolve("config.yaml");
        api = new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, ClientSetupTest.host(dir.resolve("home"))), null, Map::of, true);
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

    @Test
    void aNewAddressNeedsThePasswordTypedAgain() throws Exception {
        saveStaging();
        Map<String, Object> moved = form("staging", "db2.example.net", "reader");
        for (String mode : List.of("file", "keep")) {
            assertThatThrownBy(() -> api.saveConnection("staging", body(moved, mode, "", "staging")))
                    .hasMessageContaining("Enter the password");
        }
        // Testing must not send the saved password to the new address either.
        assertThatThrownBy(() -> api.test(body(moved, "file", "", "staging"))).hasMessageContaining("Enter the password");

        api.saveConnection("staging", body(moved, "file", "new-pw", "staging"));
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
    void editsMadeOutsideThePageAreKept() throws Exception {
        saveStaging();
        Files.writeString(config, Files.readString(config) + "  manual:\n    host: m.internal\n    user: m\n");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> shown = (List<Map<String, Object>>) api.state().get("connections");
        assertThat(shown).extracting(c -> c.get("name")).containsExactly("staging", "manual");

        // A connection added by hand gives the agent more, so the page saves only once the user applied it.
        assertThatThrownBy(() -> api.saveConnection("other", body(form("other", "o.internal", "o"), "none", "", null)))
                .isInstanceOf(UiApi.ApiException.class);
        UiApiTest.confirmEdits(api);
        api.saveConnection("other", body(form("other", "o.internal", "o"), "none", "", null));
        assertThat(Files.readString(config)).contains("manual:", "m.internal", "other:");
    }
}
