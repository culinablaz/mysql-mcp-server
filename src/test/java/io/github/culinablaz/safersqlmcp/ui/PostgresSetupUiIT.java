package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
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
import io.github.culinablaz.safersqlmcp.it.PostgresServers;
import io.github.culinablaz.safersqlmcp.it.PostgresServers.Server;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetupTest;

/** "Test connection" and saving a PostgreSQL connection in the setup UI, against real servers. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresSetupUiIT {

    @TempDir
    Path dir;

    static Stream<Server> servers() {
        return PostgresServers.all();
    }

    private UiApi api() {
        Path config = dir.resolve("config.yaml");
        return new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, ClientSetupTest.host(dir.resolve("home"))));
    }

    private static Map<String, Object> body(Server server, String user, String password, Integer port) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", "pg");
        c.put("type", "postgres");
        c.put("host", server.host());
        c.put("port", port);
        c.put("database", "app");
        c.put("user", user);
        c.put("access", "read-only");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("connection", c);
        b.put("secret", new LinkedHashMap<>(Map.of("mode", "file", "password", password)));
        return b;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aPostgresConnectionIsTestedAndSaved(Server server) throws Exception {
        UiApi api = api();
        Map<String, Object> reader = api.test(body(server, "reader", "reader_pw", server.port()));
        assertThat(reader.get("ok")).as(String.valueOf(reader)).isEqualTo(true);
        assertThat(reader.get("product")).isEqualTo("PostgreSQL");
        assertThat((String) reader.get("version")).startsWith(server.major() + ".");
        assertThat(reader.get("writePrivileges")).isEqualTo(List.of());
        assertThat(String.valueOf(reader.get("schemas"))).contains("public", "sales");

        Map<String, Object> writer = api.test(body(server, "writer", "writer_pw", server.port()));
        assertThat(String.valueOf(writer.get("writePrivileges"))).contains("INSERT");

        Map<String, Object> wrong = api.test(body(server, "reader", "wrong", server.port()));
        assertThat(wrong.get("ok")).isEqualTo(false);
        assertThat((String) wrong.get("error")).doesNotContain("reader", String.valueOf(server.port()), "wrong");

        api.saveConnection("pg", body(server, "reader", "reader_pw", server.port()));
        String yaml = Files.readString(dir.resolve("config.yaml"));
        assertThat(yaml).contains("type: postgres", "database: app");
        Map<String, Object> retest = body(server, "reader", "", server.port());
        retest.put("original", "pg");
        assertThat(api.test(retest).get("ok")).isEqualTo(true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void thePostgresPortIsTheDefaultOne(Server server) throws Exception {
        UiApi api = api();
        api.saveConnection("pg", body(server, "reader", "reader_pw", 5432));
        assertThat(Files.readString(dir.resolve("config.yaml"))).doesNotContain("port:");
    }
}
