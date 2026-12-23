package io.github.culinablaz.safersqlmcp.ui.editors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup.Host;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup.Os;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup.Runner;
import tools.jackson.databind.json.JsonMapper;

/** Adding the server to each editor: every other entry and setting stays as it was. */
public class ClientSetupTest {

    private static final String JAVA = "/opt/jdk/bin/java";
    private static final String JAR = "/tools/safer-sql-mcp.jar";

    /** A Linux home folder with no editor programs installed and no commands run. */
    public static Host host(Path home) {
        return new Host(home, Os.LINUX, Map.of(), n -> null, (c, s) -> new Runner.Result(0, ""));
    }

    /** The rules {@link ClientSetup#add} writes for Claude Code's read tools. */
    public static List<String> claudeReadRules() {
        return ClientSetup.CLAUDE_ALLOWED.stream().map(t -> "mcp__safer-sql__" + t).toList();
    }

    @TempDir
    Path dir;

    private Path home;
    private Path config;
    private final List<List<String>> commands = new ArrayList<>();
    private final List<String> stdins = new ArrayList<>();

    @BeforeEach
    void paths() {
        home = dir.resolve("home");
        config = dir.resolve("conf").resolve("config.yaml");
    }

    private ClientSetup setup() {
        return setup(Os.LINUX, Map.of(), n -> null);
    }

    private ClientSetup setup(Os os, Map<String, String> env, Function<String, Path> which) {
        Runner runner = (command, stdin) -> {
            commands.add(command);
            stdins.add(stdin);
            return new Runner.Result(0, "");
        };
        return new ClientSetup(JAVA, JAR, config, new Host(home, os, env, which, runner));
    }

    private static List<String> strings(Object list) {
        return ((List<?>) list).stream().map(String::valueOf).toList();
    }

    private static Map<?, ?> json(Path file) throws IOException {
        return JsonMapper.builder().build().readValue(file.toFile(), Map.class);
    }

    @Test
    void cursorKeepsOtherServersOtherKeysAndABackup() throws IOException {
        Path file = home.resolve(".cursor/mcp.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\n  // mine\n  \"mcpServers\": {\"other\": {\"command\": \"x\"},},\n  \"keep\": 1\n}");

        setup().add("cursor", false, true, null);

        Map<?, ?> written = json(file);
        Map<?, ?> servers = (Map<?, ?>) written.get("mcpServers");
        assertThat(servers.keySet()).map(String::valueOf).containsExactly("other", "safer-sql");
        assertThat(servers.get("safer-sql")).isEqualTo(Map.of("command", JAVA, "args", setup().args()));
        assertThat(written.get("keep")).isEqualTo(1);
        assertThat(file.resolveSibling("mcp.json.bak")).exists();
        assertThat(setup().state("cursor")).isEqualTo("added");

        setup().remove("cursor", null);
        assertThat(((Map<?, ?>) json(file).get("mcpServers")).keySet()).map(String::valueOf).containsExactly("other");
        assertThat(setup().state("cursor")).isEqualTo("none");
    }

    @Test
    void aBrokenFileIsLeftAlone() throws IOException {
        Path file = home.resolve(".cursor/mcp.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ not json");

        assertThatThrownBy(() -> setup().add("cursor", false, true, null)).hasMessageContaining("not valid JSON");
        assertThat(Files.readString(file)).isEqualTo("{ not json");
        assertThat(setup().state("cursor")).isEqualTo("none");
    }

    @Test
    void anotherServerOfTheSameNameIsReplacedOnlyWhenAsked() throws IOException {
        Path file = home.resolve(".cursor/mcp.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"mcpServers\": {\"safer-sql\": {\"command\": \"npx\", \"args\": [\"some-mysql-mcp\"]}}}");

        assertThat(setup().state("cursor")).isEqualTo("other");
        assertThatThrownBy(() -> setup().add("cursor", false, true, null)).hasMessageContaining("different server");
        assertThatThrownBy(() -> setup().remove("cursor", null)).hasMessageContaining("is not this one");
        assertThat(Files.readString(file)).contains("some-mysql-mcp");

        setup().add("cursor", true, true, null);
        assertThat(setup().state("cursor")).isEqualTo("added");
    }

    @Test
    void anOlderEntryOfThisServerIsOutdated() throws IOException {
        Path file = home.resolve(".cursor/mcp.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"mcpServers\": {\"safer-sql\": {\"command\": \"java\", "
                + "\"args\": [\"-jar\", \"/old/safer-sql-mcp-0.1.jar\"]}}}");

        assertThat(setup().state("cursor")).isEqualTo("outdated");
        setup().add("cursor", false, true, null);
        assertThat(setup().state("cursor")).isEqualTo("added");
    }

    @Test
    void theEntryUnderTheOldNameIsReplacedByUpdate() throws IOException {
        Path cursor = write(".cursor/mcp.json", "{\"mcpServers\": {\"other\": {\"command\": \"x\"}, \"mysql\": "
                + "{\"command\": \"/opt/homebrew/bin/mysql-mcp-server\", \"args\": [\"serve\", \"--config\", \"/c.yaml\"]}}}");
        Path codex = write(".codex/config.toml", "[mcp_servers.other]\ncommand = \"x\"\n\n[mcp_servers.mysql]\n"
                + "command = \"/opt/jdk/bin/java\"\nargs = [\"-jar\", \"/t/mysql-mcp-server-0.7.0.jar\", \"serve\"]\n\n"
                + "[mcp_servers.mysql.env]\nX = \"1\"\n\n[later]\nkeep = true\n");

        for (String editor : List.of("cursor", "codex")) {
            assertThat(setup().state(editor)).isEqualTo("outdated");
            setup().add(editor, false, true, null);
            assertThat(setup().state(editor)).isEqualTo("added");
        }
        assertThat(((Map<?, ?>) json(cursor).get("mcpServers")).keySet()).map(String::valueOf)
                .containsExactly("other", "safer-sql");
        assertThat(Files.readString(codex)).contains("[mcp_servers.other]", "[later]\nkeep = true")
                .doesNotContain("mcp_servers.mysql", "mysql-mcp-server").endsWith(setup().tomlEntry());
    }

    @Test
    void removeTakesOutTheEntryUnderTheOldNameToo() throws IOException {
        Path cursor = write(".cursor/mcp.json", "{\"mcpServers\": {\"mysql\": {\"command\": \"java\", "
                + "\"args\": [\"-jar\", \"C:\\\\t\\\\lib\\\\mysql-mcp-server.jar\"]}}}");
        Path codex = write(".codex/config.toml",
                "[mcp_servers.mysql]\ncommand = \"/b/bin/mysql-mcp-server\"\nargs = [\"serve\"]\n");

        setup().remove("cursor", null);
        setup().remove("codex", null);

        assertThat(json(cursor).get("mcpServers")).isEqualTo(Map.of());
        assertThat(Files.readString(codex)).isBlank();
    }

    /** Other projects publish servers called mysql-mcp-server, and people name them mysql. */
    @Test
    void anotherServerCalledMysqlIsLeftAlone() throws IOException {
        for (String entry : List.of("{\"command\":\"npx\",\"args\":[\"-y\",\"mysql-mcp-server\",\"serve\"]}",
                "{\"command\":\"npx\",\"args\":[\"@x/mysql-mcp-server\",\"--config\",\"y\"]}",
                "{\"command\":\"uvx\",\"args\":[\"mysql_mcp_server\"]}",
                "{\"command\":\"/usr/local/bin/mysql-mcp-server\",\"args\":[]}")) {
            Path file = write(".cursor/mcp.json", "{\"mcpServers\": {\"mysql\": " + entry + "}}");
            assertThat(setup().state("cursor")).as(entry).isEqualTo("none");
            setup().add("cursor", false, true, null);
            setup().remove("cursor", null);
            assertThat(((Map<?, ?>) json(file).get("mcpServers")).keySet()).as(entry).map(String::valueOf)
                    .containsExactly("mysql");
        }
        Path codex = write(".codex/config.toml",
                "[mcp_servers.mysql]\ncommand = \"/usr/local/bin/mysql-mcp-server\"\nargs = []\n");
        assertThat(setup().state("codex")).isEqualTo("none");
        setup().add("codex", false, true, null);
        assertThat(Files.readString(codex)).contains("[mcp_servers.mysql]\ncommand", "[mcp_servers.safer-sql]");
    }

    @Test
    void claudeCodeLosesTheOldEntryAndItsRules() throws IOException {
        Path claude = dir.resolve("bin/claude");
        write(".claude.json", "{\"mcpServers\": {\"mysql\": {\"command\": \"/opt/homebrew/bin/mysql-mcp-server\", "
                + "\"args\": [\"serve\"]}}}");
        List<String> old = ClientSetup.CLAUDE_ALLOWED.stream().map(t -> "mcp__mysql__" + t).toList();
        Path settings = write(".claude/settings.json", "{\"permissions\": {\"allow\": [\"Bash(ls)\", \"mcp__mysql__execute_ddl\", \""
                + String.join("\", \"", old) + "\"]}}");
        ClientSetup setup = setup(Os.LINUX, Map.of(), n -> claude);
        assertThat(setup.state("claude-code")).isEqualTo("outdated");

        // Until the update, the editor runs the server as mysql: its rules follow what the connections allow.
        assertThat(setup.allowWriteTools(false)).isTrue();
        assertThat(Files.readString(settings)).contains("mcp__mysql__run_query").doesNotContain("execute_ddl");

        setup.add("claude-code", false, true, home.resolve("secrets"));

        assertThat(commands.get(commands.size() - 1))
                .containsExactly(claude.toString(), "mcp", "remove", "-s", "user", "mysql");
        assertThat(Files.readString(settings)).contains("Bash(ls)", "mcp__safer-sql__run_query")
                .doesNotContain("mcp__mysql__");
    }

    @Test
    void theNewPasswordFolderIsProtectedBeforeTheMoveWhereTheOldOneWas() throws IOException {
        Path old = home.resolve(".config/mysql-mcp-server");
        Path now = home.resolve(".config/safer-sql-mcp");
        ClientSetup.protectMovedPasswords(host(home), old, now);
        assertThat(home.resolve(".claude/settings.json")).doesNotExist();

        Path settings = write(".claude/settings.json", "{\"permissions\": {\"deny\": [\"Read(x)\"]}}");
        ClientSetup.protectMovedPasswords(host(home), old, now);
        assertThat(Files.readString(settings)).doesNotContain("safer-sql-mcp");

        write(".claude/settings.json", "{\"permissions\": {\"deny\": [\"Read(~/.config/mysql-mcp-server/secrets/**)\", \"Read(x)\"]}}");
        for (int i = 0; i < 2; i++) {
            ClientSetup.protectMovedPasswords(host(home), old, now);
            assertThat(strings(((Map<?, ?>) json(settings).get("permissions")).get("deny"))).containsExactly(
                    "Read(~/.config/mysql-mcp-server/secrets/**)", "Read(~/.config/safer-sql-mcp/secrets/**)", "Read(x)");
        }
    }

    private Path write(String file, String text) throws IOException {
        Path path = home.resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, text);
    }

    @Test
    void aLauncherIsWhatEditorsRunAndReplacesAJavaEntry() throws IOException {
        String brew = "/opt/homebrew/bin/safer-sql-mcp";
        ClientSetup launcher = ClientSetup.launcher(brew, config, host(home));
        Path file = home.resolve(".cursor/mcp.json");

        setup().add("cursor", false, true, null);
        assertThat(launcher.state("cursor")).isEqualTo("outdated");

        launcher.add("cursor", false, true, null);
        Map<?, ?> entry = (Map<?, ?>) ((Map<?, ?>) json(file).get("mcpServers")).get("safer-sql");
        assertThat(entry.get("command")).isEqualTo(brew);
        assertThat(strings(entry.get("args"))).containsExactly("serve", "--config", config.toString());
        assertThat(launcher.state("cursor")).isEqualTo("added");
        // An entry written by the launcher is still recognised as ours by a jar run.
        assertThat(setup().state("cursor")).isEqualTo("outdated");

        assertThat(launcher.fromJar()).isTrue();
        assertThat(launcher.setupCommand()).isEqualTo(brew + " setup --config " + config);
        assertThat(launcher.tomlEntry()).contains("command = \"" + brew + "\"")
                .contains("args = [\"serve\", \"--config\", ");
    }

    @Test
    void codexWaitsAsLongAsTheServerMayTakeForACall() {
        // Codex's own default is 60 seconds, shorter than the wait for the user's approval.
        assertThat(ClientSetup.CODEX_TOOL_SECONDS).isGreaterThan(SetupHost.CHANGE_WAIT.toSeconds()
                + Limits.MAX_QUERY_TIMEOUT_SECONDS);
        assertThat(setup().tomlEntry()).endsWith("startup_timeout_sec = 30\ntool_timeout_sec = "
                + ClientSetup.CODEX_TOOL_SECONDS + "\n");
    }

    @Test
    void aHomebrewJavaIsNamedByItsOptPathThatSurvivesUpgrades() throws IOException {
        Path prefix = dir.resolve("homebrew");
        String tail = "libexec/openjdk.jdk/Contents/Home/bin/java";
        Path cellar = prefix.resolve("Cellar/openjdk@21/21.0.5").resolve(tail);
        Path opt = prefix.resolve("opt/openjdk@21").resolve(tail);

        // No opt link (not really Homebrew): keep the path as it is.
        assertThat(ClientSetup.stableJava(cellar.toString())).isEqualTo(cellar.toString());

        Files.createDirectories(opt.getParent());
        Files.createFile(opt);
        assertThat(opt.toFile().setExecutable(true)).isTrue();
        assertThat(ClientSetup.stableJava(cellar.toString())).isEqualTo(opt.toString());

        assertThat(ClientSetup.stableJava("/usr/lib/jvm/java-21/bin/java")).isEqualTo("/usr/lib/jvm/java-21/bin/java");
        assertThat(ClientSetup.stableJava("java")).isEqualTo("java");
    }

    @Test
    void vsCodeUsesItsServersKeyInTheUserFolder() throws IOException {
        setup(Os.LINUX, Map.of("XDG_CONFIG_HOME", dir.resolve("xdg").toString()), n -> null)
                .add("vscode", false, true, null);

        Map<?, ?> servers = (Map<?, ?>) json(dir.resolve("xdg/Code/User/mcp.json")).get("servers");
        assertThat(((Map<?, ?>) servers.get("safer-sql")).get("type")).isEqualTo("stdio");

        setup(Os.MAC, Map.of(), n -> null).add("vscode", false, true, null);
        assertThat(home.resolve("Library/Application Support/Code/User/mcp.json")).exists();

        setup(Os.WINDOWS, Map.of("APPDATA", dir.resolve("roaming").toString()), n -> null)
                .add("claude-desktop", false, true, null);
        assertThat(json(dir.resolve("roaming/Claude/claude_desktop_config.json")).get("mcpServers").toString())
                .contains("safer-sql={");
    }

    @Test
    void copilotCliEntriesAreLocalWithAllTools() throws IOException {
        setup(Os.LINUX, Map.of("COPILOT_HOME", dir.resolve("cp").toString()), n -> null)
                .add("copilot-cli", false, true, null);

        Map<?, ?> entry = (Map<?, ?>) ((Map<?, ?>) json(dir.resolve("cp/mcp-config.json")).get("mcpServers")).get("safer-sql");
        assertThat(entry.get("type")).isEqualTo("local");
        assertThat(entry.get("tools")).isEqualTo(List.of("*"));
        assertThat(entry.get("command")).isEqualTo(JAVA);
    }

    @Test
    void codexKeepsTheRestOfItsTomlFile() throws IOException {
        Path file = home.resolve(".codex/config.toml");
        Files.createDirectories(file.getParent());
        String before = "model = \"o4\"\n\n[mcp_servers.github]\ncommand = \"gh-mcp\"\n\n[profiles.fast]\nmodel = \"mini\"\n";
        Files.writeString(file, before);

        setup().add("codex", false, true, null);

        String after = Files.readString(file);
        assertThat(after).startsWith(before);
        assertThat(ClientSetup.tomlBlock(after, ClientSetup.SERVER_NAME)).isEqualTo(setup().tomlEntry());
        assertThat(setup().state("codex")).isEqualTo("added");

        // Updating replaces only our table and its sub-tables.
        Files.writeString(file, after.replace(JAR, "/old/safer-sql-mcp.jar")
                + "\n[mcp_servers.safer-sql.env]\nX = \"1\"\n\n[later]\nkeep = true\n");
        assertThat(setup().state("codex")).isEqualTo("outdated");
        setup().add("codex", false, true, null);
        String updated = Files.readString(file);
        assertThat(updated).contains("[mcp_servers.github]", "[profiles.fast]", "[later]\nkeep = true")
                .doesNotContain("/old/").doesNotContain("X = \"1\"").endsWith(setup().tomlEntry());

        setup().remove("codex", null);
        assertThat(Files.readString(file)).doesNotContain("mcp_servers.safer-sql").contains("[later]");
    }

    @Test
    void codexFormsThatCannotBeEditedSafelyAreRefused() throws IOException {
        Path file = home.resolve(".codex/config.toml");
        Files.createDirectories(file.getParent());
        for (String text : List.of("mcp_servers.safer-sql.command = \"x\"\n",
                "mcp_servers = { mysql = { command = \"x\" } }\n",
                "[mcp_servers]\nmysql = { command = \"x\" }\n")) {
            Files.writeString(file, text);
            assertThatThrownBy(() -> setup().add("codex", true, true, null)).hasMessageContaining("by hand");
            assertThat(Files.readString(file)).isEqualTo(text);
        }
    }

    @Test
    void tomlStringsAreEscaped() {
        assertThat(ClientSetup.toml("C:\\Program Files\\\"x\"\n")).isEqualTo("\"C:\\\\Program Files\\\\\\\"x\\\"\\n\"");
        ClientSetup quoted = new ClientSetup("C:\\Java\\bin\\java.exe", "C:\\tools\\safer-sql-mcp.jar", config,
                host(home));
        assertThat(quoted.tomlEntry()).contains("command = \"C:\\\\Java\\\\bin\\\\java.exe\"");
    }

    @Test
    void claudeCodeIsAddedWithItsOwnCommandAndPermissions() throws IOException {
        Path claude = dir.resolve("bin/claude");
        Path secrets = home.resolve(".config/safer-sql-mcp/secrets");
        Path settings = home.resolve(".claude/settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{\"theme\": \"dark\", \"permissions\": {\"allow\": [\"Bash(ls)\"]}}");
        ClientSetup setup = setup(Os.LINUX, Map.of(), n -> n.equals("claude") ? claude : null);

        setup.add("claude-code", false, true, secrets);

        List<String> add = new ArrayList<>(List.of(claude.toString(), "mcp", "add", "-s", "user", "safer-sql", "--", JAVA));
        add.addAll(setup.args());
        assertThat(commands).containsExactly(List.of(claude.toString(), "mcp", "remove", "-s", "user", "safer-sql"), add);
        assertThat(stdins).containsOnlyNulls();

        Map<?, ?> written = json(settings);
        Map<?, ?> perms = (Map<?, ?>) written.get("permissions");
        assertThat(written.get("theme")).isEqualTo("dark");
        assertThat(strings(perms.get("allow"))).contains("Bash(ls)", "mcp__safer-sql__run_query", "mcp__safer-sql__propose_connection")
                .doesNotContain("mcp__safer-sql__execute_write", "mcp__safer-sql__execute_ddl");
        assertThat(strings(perms.get("deny"))).containsExactly("Read(~/.config/safer-sql-mcp/secrets/**)");

        // Adding twice does not repeat the rules; removing takes out only ours.
        setup.add("claude-code", false, true, secrets);
        assertThat(strings(((Map<?, ?>) json(settings).get("permissions")).get("deny"))).hasSize(1);
        Files.writeString(home.resolve(".claude.json"), "{\"mcpServers\": {\"safer-sql\": {\"type\": \"stdio\", \"command\": \""
                + JAVA + "\", \"args\": " + JsonMapper.builder().build().writeValueAsString(setup.args()) + ", \"env\": {}}}}");
        assertThat(setup.state("claude-code")).isEqualTo("added");
        setup.remove("claude-code", secrets);
        perms = (Map<?, ?>) json(settings).get("permissions");
        assertThat(strings(perms.get("allow"))).containsExactly("Bash(ls)");
        assertThat(perms.containsKey("deny")).isFalse();
        assertThat(json(settings).get("theme")).isEqualTo("dark");
        assertThat(commands.get(commands.size() - 1)).containsExactly(claude.toString(), "mcp", "remove", "-s", "user", "safer-sql");
    }

    @Test
    void writeToolsRunWithoutClaudeCodesPromptOnlyWhileEveryChangeAsks() throws IOException {
        Path claude = dir.resolve("bin/claude");
        Path settings = home.resolve(".claude/settings.json");
        ClientSetup setup = setup(Os.LINUX, Map.of(), n -> claude);
        setup.add("claude-code", false, true, home.resolve("secrets"));

        assertThat(setup.allowWriteTools(true)).isTrue();
        assertThat(strings(((Map<?, ?>) json(settings).get("permissions")).get("allow")))
                .contains("mcp__safer-sql__run_query", "mcp__safer-sql__execute_write", "mcp__safer-sql__execute_ddl");
        assertThat(setup.allowWriteTools(true)).as("already so").isFalse();

        assertThat(setup.allowWriteTools(false)).isTrue();
        assertThat(strings(((Map<?, ?>) json(settings).get("permissions")).get("allow")))
                .contains("mcp__safer-sql__run_query").doesNotContain("mcp__safer-sql__execute_write", "mcp__safer-sql__execute_ddl");

        // Removing the server takes them out with the read tools.
        setup.allowWriteTools(true);
        setup.remove("claude-code", home.resolve("secrets"));
        assertThat(json(settings).containsKey("permissions")).isFalse();
    }

    @Test
    void writeToolsAreLeftAloneWhereTheReadToolsAreNotAllowed() throws IOException {
        Path settings = home.resolve(".claude/settings.json");
        assertThat(setup().allowWriteTools(true)).as("no settings file").isFalse();
        Files.createDirectories(settings.getParent());
        String own = "{\"permissions\": {\"allow\": [\"Bash(ls)\"]}}";
        Files.writeString(settings, own);
        assertThat(setup().allowWriteTools(true)).isFalse();
        assertThat(Files.readString(settings)).isEqualTo(own);
    }

    @Test
    void claudeCodePermissionsAreOptional() throws IOException {
        Path claude = dir.resolve("bin/claude");
        setup(Os.LINUX, Map.of(), n -> claude).add("claude-code", false, false, home.resolve("secrets"));
        assertThat(home.resolve(".claude/settings.json")).doesNotExist();
    }

    @Test
    void claudeCodeWithoutItsCommandShowsWhatToRun() {
        ClientSetup setup = setup();
        assertThatThrownBy(() -> setup.add("claude-code", false, true, null)).hasMessageContaining("not found");
        Map<?, ?> row = ((List<?>) setup.describe().get("clients")).stream().map(Map.class::cast)
                .filter(r -> r.get("id").equals("claude-code")).findFirst().orElseThrow();
        assertThat(row.get("cannotAdd")).isNotNull();
        assertThat((String) row.get("manual")).isEqualTo("claude mcp add -s user safer-sql -- " + JAVA + " "
                + String.join(" ", setup.args()));
    }

    @Test
    void readRulesUseHomeOrAbsolutePaths() {
        ClientSetup setup = setup();
        assertThat(setup.readRule(home.resolve("a b/secrets"))).isEqualTo("Read(~/a b/secrets/**)");
        assertThat(setup.readRule(Path.of("/srv/mcp/secrets"))).isEqualTo("Read(//srv/mcp/secrets/**)");
    }

    @Test
    void editorsAreFoundByTheirFolderOrProgram() throws IOException {
        Files.createDirectories(home.resolve(".cursor"));
        Map<String, Object> described = setup(Os.LINUX, Map.of(), n -> n.equals("codex") ? Path.of("/bin/codex") : null)
                .describe();
        List<Map<?, ?>> rows = ((List<?>) described.get("clients")).stream().<Map<?, ?>>map(r -> (Map<?, ?>) r).toList();
        assertThat(rows.stream().map(r -> String.valueOf(r.get("id")))).containsExactly("claude-code", "cursor", "vscode",
                "copilot-cli", "codex", "claude-desktop");
        assertThat(rows.stream().filter(r -> Boolean.TRUE.equals(r.get("found"))).map(r -> String.valueOf(r.get("id"))))
                .containsExactly("cursor", "codex");
        assertThat(described.get("setupCommand")).isEqualTo(JAVA + " -jar " + JAR + " setup --config " + config);
    }

    @Test
    void windowsBatchFilesRunThroughCmd() throws IOException {
        Path claude = Path.of("C:\\Users\\me\\AppData\\Roaming\\npm\\claude.cmd");
        setup(Os.WINDOWS, Map.of(), n -> claude).add("claude-code", false, true, dir.resolve("secrets"));
        assertThat(commands.get(0)).startsWith("cmd.exe", "/c");
        // No deny rule on Windows: its paths in rules are not handled.
        assertThat(((Map<?, ?>) json(home.resolve(".claude/settings.json")).get("permissions")).containsKey("deny"))
                .isFalse();
    }
}
