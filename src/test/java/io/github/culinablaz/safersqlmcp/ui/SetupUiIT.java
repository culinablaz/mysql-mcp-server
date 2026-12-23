package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.it.MySqlServers.Server;
import io.github.culinablaz.safersqlmcp.it.MySqlServers;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetupTest;

/** "Test connection" and saving in the setup UI, against real servers. */
@Testcontainers(disabledWithoutDocker = true)
class SetupUiIT {

    @TempDir
    Path dir;

    static Stream<Server> servers() {
        return MySqlServers.all();
    }

    private UiApi api() {
        Path config = dir.resolve("config.yaml");
        return new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, ClientSetupTest.host(dir.resolve("home"))));
    }

    private static Map<String, Object> body(Server server, String user, String mode, String password) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", "it");
        c.put("host", server.host());
        c.put("port", server.port());
        c.put("user", user);
        c.put("access", "read-only");
        c.put("allowPublicKeyRetrieval", true);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("connection", c);
        b.put("secret", new LinkedHashMap<>(Map.of("mode", mode, "password", password)));
        return b;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void readOnlyAccountConnectsAndListsItsDatabases(Server server) throws Exception {
        Map<String, Object> r = api().test(body(server, "mcp_ro", "file", "ro_pw"));

        assertThat(r.get("ok")).isEqualTo(true);
        assertThat((String) r.get("version")).contains(server.tag() + ".");
        assertThat(r.get("product")).isEqualTo(server.mariadb() ? "MariaDB" : "MySQL");
        assertThat(r.get("writePrivileges")).isEqualTo(List.of());
        assertThat(r.get("schemas")).isEqualTo(List.of("app"));
        assertThat((String) r.get("advice")).startsWith("Good");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writeCapableAccountIsPointedOut(Server server) throws Exception {
        Map<String, Object> r = api().test(body(server, "bad_ro", "file", "bad_pw"));

        assertThat(r.get("ok")).isEqualTo(true);
        assertThat(String.valueOf(r.get("writePrivileges"))).contains("INSERT");
        assertThat((String) r.get("advice")).contains("can also write");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void wrongPasswordSaysSoWithoutConnectionDetails(Server server) throws Exception {
        Map<String, Object> r = api().test(body(server, "mcp_ro", "file", "wrong"));

        assertThat(r.get("ok")).isEqualTo(false);
        assertThat((String) r.get("error")).contains("Access denied")
                .doesNotContain("mcp_ro", "@", String.valueOf(server.port()), "wrong");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void savedPasswordIsUsedWhenTestingLater(Server server) throws Exception {
        UiApi api = api();
        api.saveConnection("it", body(server, "mcp_ro", "file", "ro_pw"));

        Map<String, Object> retest = body(server, "mcp_ro", "file", "");
        retest.put("original", "it");
        assertThat(api.test(retest).get("ok")).isEqualTo(true);
    }
}
