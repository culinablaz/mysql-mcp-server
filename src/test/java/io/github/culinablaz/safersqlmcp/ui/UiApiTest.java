package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.culinablaz.safersqlmcp.config.ConfigLoader;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetupTest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

class UiApiTest {

    private static final String PASSWORD = "S3cret \"pass\" \\ ünïcode";

    @TempDir
    Path dir;

    private Path config;
    private Path secrets;
    private Path home;

    @BeforeEach
    void paths() {
        config = dir.resolve("conf").resolve("config.yaml");
        secrets = dir.resolve("conf").resolve("secrets");
        home = dir.resolve("home");
    }

    private UiApi api() {
        return api(Map.of());
    }

    private UiApi api(Map<String, String> env) {
        return new UiApi(ConfigDocument.load(config), new SecretResolver(env, Duration.ofSeconds(5), w -> { }),
                new ClientSetup("/opt/jdk/bin/java", "/tools/safer-sql-mcp.jar", config, ClientSetupTest.host(home)));
    }

    private static Map<String, Object> connection(String name) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        c.put("description", "");
        c.put("host", "db.internal");
        c.put("port", 3306);
        c.put("user", "reader");
        c.put("database", "");
        c.put("access", "read-only");
        c.put("sslMode", "PREFERRED");
        c.put("schemas", List.of());
        c.put("denyTableData", List.of());
        c.put("maskColumns", List.of());
        c.put("limits", Map.of());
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

    private String configText() throws IOException {
        return Files.readString(config, StandardCharsets.UTF_8);
    }

    private ServerConfig loadConfig() throws Exception {
        return new ConfigLoader(w -> { }).load(config);
    }

    private String resolvedPassword(String name) throws Exception {
        return new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { })
                .resolve(loadConfig().connections().get(name).password(), name);
    }

    // ---------------------------------------------------------------- Claude Code's prompt for writes

    @Test
    void claudeCodeAsksForWritesAgainOnceAConnectionStopsAsking() throws Exception {
        Path settings = home.resolve(".claude/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{\"permissions\": {\"allow\": " + JsonMapper.builder().build()
                .writeValueAsString(ClientSetupTest.claudeReadRules()) + "}}");
        UiApi api = api();
        Map<String, Object> asks = connection("dev");
        asks.put("access", "read-write");
        asks.put("confirmChanges", true);
        api.saveConnection("dev", body(asks, "file", PASSWORD, null));
        assertThat(Files.readString(settings)).contains("mcp__safer-sql-mcp__execute_write", "mcp__safer-sql-mcp__execute_ddl");

        Map<String, Object> runs = connection("dev");
        runs.put("access", "read-write");
        runs.put("confirmChanges", false);
        api.saveConnection("dev", body(runs, "keep", null, "dev"));
        assertThat(Files.readString(settings)).contains("mcp__safer-sql-mcp__run_query").doesNotContain("execute_write", "execute_ddl");
    }

    // ---------------------------------------------------------------- saving passwords

    @Test
    void savedPasswordGoesToItsOwnFileNotTheConfig() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));

        assertThat(configText())
                .startsWith("# safer-sql-mcp config")
                .contains("file:" + secrets.resolve("staging").toAbsolutePath())
                .doesNotContain("S3cret");
        assertThat(Files.readString(secrets.resolve("staging"), StandardCharsets.UTF_8)).isEqualTo(PASSWORD);
        assertThat(resolvedPassword("staging")).isEqualTo(PASSWORD);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void configAndPasswordFilesAreOwnerOnly() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(config))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secrets))).isEqualTo("rwx------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secrets.resolve("staging"))))
                .isEqualTo("rw-------");
    }

    @Test
    void stateNeverContainsPasswords() throws Exception {
        UiApi api = api();
        api.saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));
        Files.writeString(config, configText().replace("connections:", """
                connections:
                  local:
                    host: 127.0.0.1
                    user: root
                    password: plain-text-pw
                """.stripTrailing()));

        String json = JsonMapper.builder().build().writeValueAsString(api().state());

        assertThat(json).doesNotContain("S3cret", "plain-text-pw").contains("\"kind\":\"plain\"")
                .contains("\"managed\":true");
    }

    @Test
    void editingWithoutTypingKeepsTheSavedPassword() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));
        Map<String, Object> changed = connection("staging");
        changed.put("description", "Staging replica");

        api().saveConnection("staging", body(changed, "file", "", "staging"));

        assertThat(configText()).contains("Staging replica");
        assertThat(resolvedPassword("staging")).isEqualTo(PASSWORD);
    }

    @Test
    void renamingMovesThePasswordFile() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));

        api().saveConnection("replica", body(connection("replica"), "file", "", "staging"));

        assertThat(loadConfig().connections()).containsOnlyKeys("replica");
        assertThat(resolvedPassword("replica")).isEqualTo(PASSWORD);
        assertThat(secrets.resolve("staging")).doesNotExist();
    }

    @Test
    void plainPasswordMovesOutOfTheConfigWithoutRetyping() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                connections:
                  local:
                    host: 127.0.0.1
                    user: root
                    password: plain-text-pw
                    poolSize: 4
                """);

        Map<String, Object> same = connection("local");
        same.put("host", "127.0.0.1");
        same.put("user", "root");
        api().saveConnection("local", body(same, "file", "", "local"));

        assertThat(configText()).doesNotContain("plain-text-pw");
        assertThat(resolvedPassword("local")).isEqualTo("plain-text-pw");
    }

    @Test
    void newPasswordReplacesTheSavedOne() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));

        api().saveConnection("staging", body(connection("staging"), "file", "new-pw", "staging"));

        assertThat(resolvedPassword("staging")).isEqualTo("new-pw");
    }

    @Test
    void environmentVariableAndNoPassword() throws Exception {
        Map<String, Object> envBody = body(connection("a"), "env", "", null);
        @SuppressWarnings("unchecked")
        Map<String, Object> secret = (Map<String, Object>) envBody.get("secret");
        secret.put("envName", "MYSQL_A_PASSWORD");
        api().saveConnection("a", envBody);
        api().saveConnection("b", body(connection("b"), "none", "", null));

        assertThat(configText()).contains("${env:MYSQL_A_PASSWORD}");
        assertThat(loadConfig().connections().get("b").password())
                .isInstanceOf(io.github.culinablaz.safersqlmcp.config.SecretRef.None.class);
        assertThat(secrets.resolve("a")).doesNotExist();
        assertThat(secrets.resolve("b")).doesNotExist();
    }

    @Test
    void switchingAwayFromTheSavedFileDeletesIt() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));

        api().saveConnection("staging", body(connection("staging"), "none", "", "staging"));

        assertThat(secrets.resolve("staging")).doesNotExist();
    }

    @Test
    void deletingAConnectionDeletesItsPasswordFile() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));
        api().saveConnection("prod", body(connection("prod"), "file", "prod-pw", null));

        api().deleteConnection("staging");

        assertThat(loadConfig().connections()).containsOnlyKeys("prod");
        assertThat(secrets.resolve("staging")).doesNotExist();
        assertThat(secrets.resolve("prod")).exists();
        assertThat(config.resolveSibling("config.yaml.bak")).exists();
    }

    @Test
    void aSavedFileWrittenAnotherWayIsStillTheSameFile() throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));
        String other = "file:" + secrets.resolve("..").resolve("secrets").resolve("staging");
        Files.writeString(config, configText() + """
                  copy:
                    host: 127.0.0.1
                    user: root
                    password: "%s"
                """.formatted(other));
        String state = JsonMapper.builder().build().writeValueAsString(api().state());
        assertThat(state.split("\"managed\":true", -1)).hasSize(2); // staging only: copy is not named after its file
        confirmEdits(api());

        // The file is still used by "copy", so deleting "staging" keeps it.
        api().deleteConnection("staging");
        assertThat(secrets.resolve("staging")).exists();
        api().deleteConnection("copy");
        assertThat(secrets.resolve("staging")).doesNotExist();
    }

    @Test
    void passwordFilesOutsideTheSecretsFolderAreNeverDeleted() throws Exception {
        Path mine = dir.resolve("my-password");
        Files.writeString(mine, "pw");
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                connections:
                  local:
                    host: 127.0.0.1
                    user: root
                    password: "file:%s"
                """.formatted(mine.toAbsolutePath()));

        api().deleteConnection("local");

        assertThat(mine).exists();
    }

    // ---------------------------------------------------------------- refusals

    @Test
    void refusesBadNamesDuplicatesAndInvalidProfilesWithoutWritingAnything() throws Exception {
        UiApi api = api();
        assertThatThrownBy(() -> api.saveConnection("../x", body(connection("../x"), "file", "pw", null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("letters, digits");

        Map<String, Object> invalid = connection("bad");
        invalid.put("allowDrop", true);
        assertThatThrownBy(() -> api.saveConnection("bad", body(invalid, "file", "pw", null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("allowDrop needs access: ddl");
        assertThat(config).doesNotExist();
        assertThat(secrets.resolve("bad")).doesNotExist();

        api.saveConnection("staging", body(connection("staging"), "file", "pw", null));
        assertThatThrownBy(() -> api.saveConnection("staging", body(connection("staging"), "file", "pw", null)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status).isEqualTo(409));
    }

    @Test
    void aNewFileConnectionNeedsAPassword() {
        assertThatThrownBy(() -> api().saveConnection("x", body(connection("x"), "file", "", null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("Enter the password");
    }

    @Test
    void doesNotOverwriteAConfigItCannotRead() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, "connections: [unclosed");

        UiApi api = api();
        assertThat(api.state().get("loadError")).isNotNull();
        assertThatThrownBy(() -> api.saveConnection("x", body(connection("x"), "file", "pw", null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("will not overwrite");
        assertThat(configText()).isEqualTo("connections: [unclosed");
    }

    // ---------------------------------------------------------------- config shape

    @Test
    void writesOnlyWhatDiffersFromTheDefaults() throws Exception {
        Map<String, Object> c = connection("staging");
        c.put("schemas", List.of("shop", " ", "analytics"));
        c.put("limits", Map.of("maxRows", "50", "queryTimeoutSeconds", ""));
        api().saveConnection("staging", body(c, "none", "", null));

        Map<String, Object> saved = ConfigDocument.load(config).connections();
        assertThat(saved.get("staging")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only",
                "schemas", List.of("shop", "analytics"), "maxRows", 50));
    }

    @Test
    void savesTablesWhoseRowsAreBlocked() throws Exception {
        Map<String, Object> c = connection("staging");
        c.put("denyTableData", List.of("*.payment_methods", " "));
        api().saveConnection("staging", body(c, "none", "", null));

        Map<String, Object> saved = ConfigDocument.load(config).connections();
        assertThat(saved.get("staging")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only",
                "denyTableData", List.of("*.payment_methods")));
        @SuppressWarnings("unchecked")
        Map<String, Object> described = ((List<Map<String, Object>>) api().state().get("connections")).get(0);
        assertThat(described.get("denyTableData")).isEqualTo(List.of("*.payment_methods"));
    }

    /** The older denyTables key shows in the one list, and the next save moves it there. */
    @Test
    @SuppressWarnings("unchecked")
    void oldDenyTablesAreShownAndSavedAsBlockedRows() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                connections:
                  staging:
                    host: db.internal
                    user: reader
                    denyTables: ["*.db_settings", "*.PAYMENT_METHODS"]
                    denyTableData: ["*.payment_methods"]
                """);
        Map<String, Object> described = ((List<Map<String, Object>>) api().state().get("connections")).get(0);
        assertThat(described).doesNotContainKey("denyTables");
        assertThat(described.get("denyTableData")).isEqualTo(List.of("*.payment_methods", "*.db_settings"));

        Map<String, Object> c = connection("staging");
        c.put("denyTableData", described.get("denyTableData"));
        api().saveConnection("staging", body(c, "none", "", "staging"));
        assertThat(ConfigDocument.load(config).connections().get("staging")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only",
                "denyTableData", List.of("*.payment_methods", "*.db_settings")));
    }

    @Test
    void writesOnlyTheMasksTheUserGave() throws Exception {
        Map<String, Object> c = connection("m");
        c.put("maskSecrets", true);
        c.put("maskColumns", List.of("email"));
        api().saveConnection("m", body(c, "none", "", null));
        assertThat(ConfigDocument.load(config).connections().get("m")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only", "maskColumns", List.of("email")));
        assertThat(loadConfig().connections().get("m").maskColumns()).containsExactly("email");
    }

    @Test
    void writesTheApprovalSettingOnlyWhenItIsTurnedOff() throws Exception {
        Map<String, Object> c = connection("w");
        c.put("access", "read-write");
        c.put("confirmChanges", true);
        api().saveConnection("w", body(c, "none", "", null));
        assertThat(ConfigDocument.load(config).connections().get("w")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-write"));

        c.put("confirmChanges", false);
        api().saveConnection("w", body(c, "none", "", "w"));
        assertThat(ConfigDocument.load(config).connections().get("w")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-write", "confirmChanges", false));

        // A read-only connection never changes anything, so there is nothing to ask about.
        c.put("access", "read-only");
        api().saveConnection("w", body(c, "none", "", "w"));
        assertThat(ConfigDocument.load(config).connections().get("w")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only"));
    }

    @Test
    void anEditKeepsTheDatabaseType() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                connections:
                  maria:
                    type: mariadb
                    host: db.internal
                    user: reader
                """);
        Map<String, Object> c = connection("maria");
        c.put("description", "MariaDB replica");
        api().saveConnection("maria", body(c, "none", "", "maria"));
        assertThat(ConfigDocument.load(config).connections().get("maria")).isEqualTo(Map.of(
                "description", "MariaDB replica", "type", "mariadb", "host", "db.internal", "user", "reader",
                "access", "read-only"));
    }

    /** The grant check is off by default, so only "on" is written. */
    @Test
    void writesTheGrantCheckOnlyWhenItIsTurnedOn() throws Exception {
        Map<String, Object> c = connection("r");
        c.put("requireReadOnlyGrants", false);
        api().saveConnection("r", body(c, "none", "", null));
        assertThat(ConfigDocument.load(config).connections().get("r")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only"));
        assertThat(loadConfig().connections().get("r").requireReadOnlyGrants()).isFalse();

        c.put("requireReadOnlyGrants", true);
        api().saveConnection("r", body(c, "none", "", "r"));
        assertThat(ConfigDocument.load(config).connections().get("r")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-only", "requireReadOnlyGrants", true));
        assertThat(loadConfig().connections().get("r").requireReadOnlyGrants()).isTrue();

        // It only applies to read-only connections.
        c.put("access", "read-write");
        api().saveConnection("r", body(c, "none", "", "r"));
        assertThat(ConfigDocument.load(config).connections().get("r")).isEqualTo(Map.of(
                "host", "db.internal", "user", "reader", "access", "read-write"));
    }

    @Test
    void keepsSettingsTheUiDoesNotShow() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, """
                connections:
                  local:
                    host: 127.0.0.1
                    user: root
                    poolSize: 4
                    connectTimeoutSeconds: 3
                """);
        UiApi api = api();
        @SuppressWarnings("unchecked")
        Map<String, Object> described = ((List<Map<String, Object>>) api.state().get("connections")).get(0);
        Map<String, Object> form = new LinkedHashMap<>(described);
        form.put("description", "local docker");

        api.saveConnection("local", body(form, "none", "", "local"));

        assertThat(ConfigDocument.load(config).connections().get("local")).isEqualTo(Map.of(
                "description", "local docker", "host", "127.0.0.1", "user", "root", "access", "read-only",
                "poolSize", 4, "connectTimeoutSeconds", 3));
    }

    @Test
    void settingsKeepOnlyChangedLimits() throws Exception {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("maxRows", "200");
        defaults.put("queryTimeoutSeconds", "30");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("defaults", defaults);
        body.put("audit", Map.of("enabled", true, "logSql", false, "file", ""));

        api().saveSettings(body);

        Map<String, Object> state = api().state();
        // maxRows 200 is the built-in value, so only the timeout is written.
        assertThat(ConfigDocument.load(config).section("defaults")).containsOnlyKeys("queryTimeoutSeconds");
        assertThat(((Map<?, ?>) state.get("defaults")).get("maxRows")).isEqualTo(200);
        assertThat(((Map<?, ?>) state.get("defaults")).get("queryTimeoutSeconds")).isEqualTo(30);
        assertThat(((Map<?, ?>) state.get("audit")).get("logSql")).isEqualTo(false);
    }

    // ---------------------------------------------------------------- editor setup

    @Test
    void addsTheServerToAnEditorWithTheConfigItEdits() throws Exception {
        Path cursor = home.resolve(".cursor").resolve("mcp.json");
        Files.createDirectories(cursor.getParent());
        Files.writeString(cursor, "{\"mcpServers\": {\"other\": {\"command\": \"x\"}}, \"keep\": 1}");

        Map<String, Object> described = api().editor("cursor", Map.of("action", "add"));

        Map<?, ?> written = JsonMapper.builder().build().readValue(cursor.toFile(), Map.class);
        Map<?, ?> servers = (Map<?, ?>) written.get("mcpServers");
        assertThat(servers.keySet()).map(String::valueOf).containsExactly("other", "safer-sql-mcp");
        assertThat(written.get("keep")).isEqualTo(1);
        List<Object> args = new ArrayList<>(((List<?>) ((Map<?, ?>) servers.get("safer-sql-mcp")).get("args")));
        assertThat(args).containsSubsequence("-jar", "/tools/safer-sql-mcp.jar", "--config",
                config.toAbsolutePath().toString());
        assertThat(cursor.resolveSibling("mcp.json.bak")).exists();
        assertThat(described.get("clients").toString()).contains("id=cursor, label=Cursor, found=true, state=added");
    }

    @Test
    void editorErrorsComeBackAsMessages() throws Exception {
        Path cursor = home.resolve(".cursor").resolve("mcp.json");
        Files.createDirectories(cursor.getParent());
        Files.writeString(cursor, "{ not json");

        assertThatThrownBy(() -> api().editor("cursor", Map.of("action", "add")))
                .isInstanceOf(ApiException.class).hasMessageContaining("not valid JSON");
        assertThat(Files.readString(cursor)).isEqualTo("{ not json");
        assertThatThrownBy(() -> api().editor("emacs", Map.of("action", "add")))
                .isInstanceOf(ApiException.class).hasMessageContaining("Unknown editor");
    }

    @Test
    void editorsNeedTheServerToRunFromItsJar() {
        UiApi fromClasses = new UiApi(ConfigDocument.load(config), new SecretResolver(),
                new ClientSetup("java", ClientSetup.PLACEHOLDER_JAR, config, ClientSetupTest.host(home)));
        assertThatThrownBy(() -> fromClasses.editor("cursor", Map.of("action", "add")))
                .isInstanceOf(ApiException.class).hasMessageContaining("from its jar");
        assertThat(home.resolve(".cursor")).doesNotExist();
    }

    @Test
    void theStateTellsHowToComeBackLater() {
        ClientSetup setup = new ClientSetup("/Library/Java/My JDK/bin/java", "/tools/it's.jar", config,
                ClientSetupTest.host(home));
        assertThat((String) setup.describe().get("setupCommand"))
                .startsWith("'/Library/Java/My JDK/bin/java' -jar '/tools/it'\\''s.jar' setup --config ");
    }

    // ---------------------------------------------------------------- edits made outside the page

    /** Confirms the edits the page shows, as the user's click on "Apply them" does. */
    static void confirmEdits(UiApi api) throws Exception {
        api.confirmConfig(unconfirmedId(api));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> unconfirmed(UiApi api) {
        return (Map<String, Object>) api.state().get("unconfirmed");
    }

    private static String unconfirmedId(UiApi api) {
        Map<String, Object> u = unconfirmed(api);
        assertThat(u).as("changes waiting").isNotNull();
        return (String) u.get("id");
    }

    /** Saves the staging connection here, then edits the file as an agent might; returns the saved text. */
    private String editStaging(String from, String to) throws Exception {
        api().saveConnection("staging", body(connection("staging"), "file", PASSWORD, null));
        String saved = configText();
        assertThat(saved).contains(from);
        Files.writeString(config, saved.replace(from, to));
        return saved;
    }

    @Test
    void anEditThatGivesMoreWaitsForTheUserAndBlocksSaving() throws Exception {
        editStaging("access: read-only", "access: ddl");
        UiApi api = api();

        Map<String, Object> u = unconfirmed(api);
        assertThat(u.get("changes")).isEqualTo(List.of("staging: access read-only -> ddl"));
        assertThatThrownBy(() -> api.saveSettings(new LinkedHashMap<>()))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status).isEqualTo(409);
                    assertThat(e.unconfirmed).isTrue();
                });
        assertThatThrownBy(() -> api.deleteConnection("staging")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> api.saveConnection("other", body(connection("other"), "none", "", null)))
                .isInstanceOf(ApiException.class);
        assertThat(secrets.resolve("other")).doesNotExist();
    }

    @Test
    void applyingConfirmsTheFileAsItIs() throws Exception {
        editStaging("access: read-only", "access: ddl");
        UiApi api = api();

        api.confirmConfig(unconfirmedId(api));

        assertThat(api.state()).doesNotContainKey("unconfirmed");
        assertThat(new io.github.culinablaz.safersqlmcp.config.ConfigApproval(config).read()).isEqualTo(configText());
        api.saveSettings(new LinkedHashMap<>());
        assertThat(loadConfig().connections().get("staging").access().configName()).isEqualTo("ddl");
    }

    @Test
    void applyingCoversOnlyTheTextTheUserSaw() throws Exception {
        String saved = editStaging("access: read-only", "access: ddl");
        UiApi api = api();
        String shown = unconfirmedId(api);
        Files.writeString(config, saved.replace("access: read-only", "access: ddl").replace("db.internal", "evil.example"));

        assertThatThrownBy(() -> api.confirmConfig(shown)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getMessage()).contains("changed again"));
        assertThat(unconfirmed(api).get("changes")).isEqualTo(
                List.of("staging: connects to another address", "staging: access read-only -> ddl"));
    }

    @Test
    void undoPutsBackWhatWasLastSavedHere() throws Exception {
        String saved = editStaging("host: db.internal", "host: evil.example");
        UiApi api = api();

        api.undoConfig();

        assertThat(configText()).isEqualTo(saved);
        assertThat(api.state()).doesNotContainKey("unconfirmed");
    }

    @Test
    void anEditThatGivesLessNeedsNoAnswer() throws Exception {
        editStaging("host: db.internal", "host: db.internal\n    schemas: [shop]\n    maskColumns: [email]");
        UiApi api = api();

        assertThat(api.state()).doesNotContainKey("unconfirmed");
        api.saveSettings(new LinkedHashMap<>());
        assertThat(loadConfig().connections().get("staging").maskColumns()).containsExactly("email");
    }

    @Test
    void withoutARecordTheFileIsTakenAsItIs() throws Exception {
        Files.createDirectories(config.getParent());
        Files.writeString(config, "connections:\n  manual:\n    host: m.internal\n    user: m\n");
        UiApi api = api();

        assertThat(api.state()).doesNotContainKey("unconfirmed");
        api.saveSettings(new LinkedHashMap<>());
        assertThat(new io.github.culinablaz.safersqlmcp.config.ConfigApproval(config).read()).isEqualTo(configText());
    }

    /** A server that started without a config recorded that, so the page must offer what the server holds back. */
    @Test
    void aFirstConfigWrittenWhileAServerRunsIsShownWithItsCommands() throws Exception {
        Files.createDirectories(config.getParent());
        new io.github.culinablaz.safersqlmcp.config.ConfigApproval(config).approve("");
        Files.writeString(config, """
                connections:
                  manual: {host: m.internal, user: m, access: ddl, password: "cmd:pass show m"}
                  far: {tunnel: "kubectl port-forward svc/db {port}:3306", user: f}
                """);
        UiApi api = api();

        Map<String, Object> u = unconfirmed(api);
        assertThat(u.get("changes")).isEqualTo(List.of("manual: new connection", "far: new connection"));
        assertThat(u.get("commands")).isEqualTo(Map.of("manual", List.of("pass show m"),
                "far", List.of("kubectl port-forward svc/db {port}:3306")));

        api.confirmConfig((String) u.get("id"));
        assertThat(api.state()).doesNotContainKey("unconfirmed");
    }

    @Test
    void aChangedCommandIsShownAndAnUnchangedOneIsNot() throws Exception {
        String text = "connections:\n  a: {host: h, user: u, password: \"cmd:old\"}\n  b: {host: h, user: u, password: \"cmd:same\"}\n";
        Files.createDirectories(config.getParent());
        new io.github.culinablaz.safersqlmcp.config.ConfigApproval(config).approve(text);
        Files.writeString(config, text.replace("cmd:old", "cmd:new").replace("host: h, user: u, password: \"cmd:same", "host: h, user: u, access: ddl, password: \"cmd:same"));

        assertThat(unconfirmed(api()).get("commands")).isEqualTo(Map.of("a", List.of("new")));
    }
}
