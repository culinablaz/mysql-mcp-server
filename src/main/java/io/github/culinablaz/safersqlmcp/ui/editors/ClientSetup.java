package io.github.culinablaz.safersqlmcp.ui.editors;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.FilePermissions;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.Tunnel;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Editor setup: adds this server to the AI tools on this computer (Claude Code, Cursor, VS Code,
 * GitHub Copilot CLI, Codex, Claude Desktop), or removes it again. Each gets an absolute command, so tools
 * started from the Dock or Start menu (which do not see the shell's PATH) still find it: the command a
 * launcher names in {@value #LAUNCHER_ENV} (a bundle's or Homebrew's {@code safer-sql-mcp}), else the running
 * {@code java} and jar. A Homebrew Java is named by its {@code opt} path, which survives upgrades. Another
 * server that happens to be called {@value #SERVER_NAME} is never replaced or removed without the user asking
 * for it. Adding also takes out this server's entry under {@value #OLD_NAME}, its name in editors before
 * version 0.8.0; any other server of that name is left alone.
 */
public final class ClientSetup {

    static final String SERVER_NAME = "safer-sql";
    static final String OLD_NAME = "mysql";
    public static final String PLACEHOLDER_JAR = "/path/to/safer-sql-mcp.jar";
    /** Set by a launcher script (a bundle's, or the Homebrew formula's) to its own path, which editors then run. */
    static final String LAUNCHER_ENV = "SAFER_SQL_MCP_LAUNCHER";
    private static final List<String> JVM_FLAGS = List.of("-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1");
    /** Tools Claude Code may run without asking: they read, or open the setup page where the user decides. */
    static final List<String> CLAUDE_ALLOWED = List.of("list_connections", "search_objects", "describe_table",
            "run_query", "explain_query", "open_setup", "propose_connection");
    /**
     * Tools Claude Code may also run without asking while every connection that can change data asks the user
     * itself ({@code confirmChanges}): the server's own question shows the rows, so Claude Code's would only
     * be a second prompt for the same change.
     */
    static final List<String> CLAUDE_WRITE_TOOLS = List.of("execute_write", "execute_ddl");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS, JsonReadFeature.ALLOW_TRAILING_COMMA).build();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    enum Os { LINUX, MAC, WINDOWS, OTHER }

    /** Runs a command with the given standard input; returns its exit code and output. */
    @FunctionalInterface
    interface Runner {
        Result run(List<String> command, String stdin) throws IOException, InterruptedException;

        record Result(int exitCode, String output) {
        }
    }

    /** Where the editors keep their settings and how to run their command-line tools; replaced in tests. */
    public record Host(Path home, Os os, Map<String, String> env, Function<String, Path> which, Runner runner) {

        static Host current() {
            return new Host(Path.of(System.getProperty("user.home")), ClientSetup.os(System.getProperty("os.name", "")),
                    System.getenv(), Tunnel::which, ClientSetup::exec);
        }

        /** The per-user settings folder: Application Support, AppData\Roaming or XDG_CONFIG_HOME. */
        Path appData() {
            return switch (os) {
                case MAC -> home.resolve("Library").resolve("Application Support");
                case WINDOWS -> env.get("APPDATA") != null && !env.get("APPDATA").isBlank() ? Path.of(env.get("APPDATA"))
                        : home.resolve("AppData").resolve("Roaming");
                default -> env.get("XDG_CONFIG_HOME") != null && !env.get("XDG_CONFIG_HOME").isBlank()
                        ? Path.of(env.get("XDG_CONFIG_HOME")) : home.resolve(".config");
            };
        }

        Path envOr(String var, Path fallback) {
            String v = env.get(var);
            return v == null || v.isBlank() ? fallback : Path.of(v);
        }
    }

    private enum Kind { JSON_FILE, CODEX_TOML, CLAUDE_CLI }

    /** One AI tool: where its MCP servers are listed and what an entry looks like there. */
    private record Client(String id, String label, Kind kind, Path file, String key, Map<String, Object> extra,
            Path folder, String program) {
    }

    /** What editors run: the launcher, or {@code java} followed by {@link #JVM_FLAGS} and the jar. */
    private final String command;
    private final String jar;
    private final boolean launcher;
    private final Path config;
    private final Host host;

    public ClientSetup(String java, String jar, Path config, Host host) {
        this(java, jar, false, config, host);
    }

    private ClientSetup(String command, String jar, boolean launcher, Path config, Host host) {
        this.command = command;
        this.jar = jar;
        this.launcher = launcher;
        this.config = config;
        this.host = host;
    }

    /** Editors run the launcher itself, which brings its own Java and jar. */
    static ClientSetup launcher(String launcher, Path config, Host host) {
        return new ClientSetup(launcher, null, true, config, host);
    }

    public static ClientSetup detect(Path config) {
        Host host = Host.current();
        String launcher = host.env().get(LAUNCHER_ENV);
        if (launcher != null && !launcher.isBlank()) {
            Path p = Path.of(launcher);
            if (p.isAbsolute() && Files.isExecutable(p)) {
                return launcher(p.toString(), config.toAbsolutePath(), host);
            }
        }
        String java = stableJava(ProcessHandle.current().info().command().orElse("java"));
        String jar = PLACEHOLDER_JAR;
        try {
            Path location = Path.of(ClientSetup.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (location.toString().endsWith(".jar")) {
                jar = location.toAbsolutePath().toString();
            }
        } catch (URISyntaxException | RuntimeException e) {
            // Keep the placeholder; the UI shows it.
        }
        return new ClientSetup(java, jar, config.toAbsolutePath(), host);
    }

    private static final Pattern CELLAR = Pattern.compile("^(.*)/Cellar/([^/]+)/[^/]+/(.*)$");

    /**
     * The path of a Homebrew Java that outlives {@code brew upgrade}: {@code <prefix>/opt/<formula>/…}
     * instead of the versioned {@code <prefix>/Cellar/<formula>/<version>/…}, which an upgrade deletes.
     * Any other path, or one whose {@code opt} twin does not exist, is returned as it is.
     */
    static String stableJava(String java) {
        Matcher m = CELLAR.matcher(java.replace('\\', '/'));
        if (!m.matches()) {
            return java;
        }
        Path opt = Path.of(m.group(1), "opt", m.group(2)).resolve(m.group(3));
        return Files.isExecutable(opt) ? opt.toString() : java;
    }

    static Os os(String osName) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return Os.WINDOWS;
        }
        if (os.startsWith("mac")) {
            return Os.MAC;
        }
        if (os.contains("linux") || os.contains("bsd")) {
            return Os.LINUX;
        }
        return Os.OTHER;
    }

    List<String> args() {
        if (launcher) {
            return List.of("serve", "--config", config.toString());
        }
        List<String> args = new ArrayList<>(JVM_FLAGS);
        args.addAll(List.of("-jar", jar, "serve", "--config", config.toString()));
        return args;
    }

    /** The terminal command that opens the setup page for this config. */
    String setupCommand() {
        String run = launcher ? shell(command) : shell(command) + " -jar " + shell(jar);
        return run + " setup --config " + shell(config.toString());
    }

    private List<Client> clients() {
        Path home = host.home();
        Path copilot = host.envOr("COPILOT_HOME", home.resolve(".copilot"));
        Path codex = host.envOr("CODEX_HOME", home.resolve(".codex"));
        Path vscode = host.appData().resolve("Code").resolve("User");
        Path desktop = host.appData().resolve("Claude");
        return List.of(
                new Client("claude-code", "Claude Code", Kind.CLAUDE_CLI, home.resolve(".claude.json"), "mcpServers",
                        Map.of("type", "stdio"), home.resolve(".claude"), "claude"),
                new Client("cursor", "Cursor", Kind.JSON_FILE, home.resolve(".cursor").resolve("mcp.json"),
                        "mcpServers", Map.of(), home.resolve(".cursor"), null),
                new Client("vscode", "VS Code (GitHub Copilot)", Kind.JSON_FILE, vscode.resolve("mcp.json"), "servers",
                        Map.of("type", "stdio"), vscode, null),
                new Client("copilot-cli", "GitHub Copilot CLI", Kind.JSON_FILE, copilot.resolve("mcp-config.json"),
                        "mcpServers", Map.of("type", "local", "tools", List.of("*")), copilot, "copilot"),
                new Client("codex", "Codex", Kind.CODEX_TOML, codex.resolve("config.toml"), null, Map.of(), codex,
                        "codex"),
                new Client("claude-desktop", "Claude Desktop", Kind.JSON_FILE,
                        desktop.resolve("claude_desktop_config.json"), "mcpServers", Map.of(), desktop, null));
    }

    private Client client(String id) {
        return clients().stream().filter(c -> c.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown editor: " + id));
    }

    /** What the setup page shows: each tool, whether it is here, and whether this server is added to it. */
    public Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverName", SERVER_NAME);
        out.put("fromJar", fromJar());
        out.put("setupCommand", setupCommand());
        out.put("command", shell(command) + " " + String.join(" ", args().stream().map(ClientSetup::shell).toList()));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Client c : clients()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", c.id());
            row.put("label", c.label());
            row.put("found", found(c));
            row.put("state", state(c));
            row.put("where", c.kind() == Kind.CLAUDE_CLI ? "claude mcp (user scope)" : c.file().toString());
            row.put("manual", manual(c));
            if (c.kind() == Kind.CLAUDE_CLI && program(c) == null) {
                row.put("cannotAdd", "The claude command was not found. Run the command below in a terminal.");
            }
            list.add(row);
        }
        out.put("clients", list);
        return out;
    }

    /** Whether the server runs from its jar or a launcher, so editors have something to start. */
    public boolean fromJar() {
        return launcher || (jar.endsWith(".jar") && !jar.equals(PLACEHOLDER_JAR));
    }

    private boolean found(Client c) {
        return Files.isDirectory(c.folder()) || (c.program() != null && program(c) != null);
    }

    private Path program(Client c) {
        return c.program() == null ? null : host.which().apply(c.program());
    }

    /** {@code added} (as this server would write it), {@code outdated} (ours, older paths), {@code other}, {@code none}. */
    String state(String id) {
        return state(client(id));
    }

    private String state(Client c) {
        String state = stateOf(c);
        // Updating also takes the old entry out, so there is something to update while it is there.
        return hasOldEntry(c) && !state.equals("other") ? "outdated" : state;
    }

    private String stateOf(Client c) {
        try {
            if (c.kind() == Kind.CODEX_TOML) {
                String block = tomlBlock(read(c.file()), SERVER_NAME);
                if (block == null) {
                    return "none";
                }
                return block.strip().equals(tomlEntry().strip()) ? "added"
                        : block.contains("safer-sql-mcp") ? "outdated" : "other";
            }
            if (!servers(c).containsKey(SERVER_NAME)) {
                return "none";
            }
            if (!(servers(c).get(SERVER_NAME) instanceof Map<?, ?> e)) {
                return "other";
            }
            if (command.equals(e.get("command")) && args().equals(e.get("args"))) {
                return "added";
            }
            return (e.get("command") + " " + e.get("args")).contains("safer-sql-mcp") ? "outdated" : "other";
        } catch (IOException | JacksonException e) {
            return "none";
        }
    }

    private static Map<?, ?> servers(Client c) throws IOException {
        return readJson(c.file()).get(c.key()) instanceof Map<?, ?> map ? map : Map.of();
    }

    /** Whether this server is still listed as {@value #OLD_NAME}. */
    private static boolean hasOldEntry(Client c) {
        try {
            if (c.kind() == Kind.CODEX_TOML) {
                String block = tomlBlock(read(c.file()), OLD_NAME);
                Matcher m = TOML_COMMAND.matcher(block == null ? "" : block);
                return m.find() && ours(m.group(1), block);
            }
            return servers(c).get(OLD_NAME) instanceof Map<?, ?> e
                    && ours(String.valueOf(e.get("command")), String.valueOf(e.get("args")));
        } catch (IOException | JacksonException e) {
            return false;
        }
    }

    private static final Pattern TOML_COMMAND = Pattern.compile("(?m)^[ \\t]*command[ \\t]*=[ \\t]*[\"'](.*)[\"']");
    private static final Pattern OUR_COMMAND =
            Pattern.compile("(.*[/\\\\])?(mysql-mcp-server|safer-sql-mcp)(\\.cmd)?");
    private static final Pattern OUR_ARGS = Pattern.compile("\\bserve\\b|--config");
    private static final Pattern OUR_JAR = Pattern.compile("[/\\\\](mysql-mcp-server|safer-sql-mcp)[^/\\\\\"]*\\.jar");

    /**
     * Whether an entry called {@value #OLD_NAME} runs this server: our launcher with our arguments, or our jar.
     * Others publish packages called mysql-mcp-server too, so the name alone does not count.
     */
    private static boolean ours(String command, String args) {
        return OUR_JAR.matcher(args).find() || (OUR_COMMAND.matcher(command).matches()
                && OUR_ARGS.matcher(args).find());
    }

    private Map<String, Object> entry(Client c) {
        Map<String, Object> entry = new LinkedHashMap<>();
        if (c.extra().containsKey("type")) {
            entry.put("type", c.extra().get("type"));
        }
        entry.put("command", command);
        entry.put("args", args());
        if (c.extra().containsKey("tools")) {
            entry.put("tools", c.extra().get("tools"));
        }
        return entry;
    }

    /** The arguments of {@code claude} that add this server for the user (stdio, every project). */
    private List<String> claudeAdd() {
        List<String> out = new ArrayList<>(List.of("mcp", "add", "-s", "user", SERVER_NAME, "--", command));
        out.addAll(args());
        return out;
    }

    private String manual(Client c) {
        return switch (c.kind()) {
            case CLAUDE_CLI -> "claude " + String.join(" ", claudeAdd().stream().map(ClientSetup::shell).toList());
            case CODEX_TOML -> tomlEntry();
            case JSON_FILE -> JSON.writerWithDefaultPrettyPrinter().writeValueAsString(
                    Map.of(c.key(), Map.of(SERVER_NAME, entry(c))));
        };
    }

    // ---------------------------------------------------------------- add and remove

    /**
     * Adds this server to the tool, or replaces an older entry of it, also one under its old name. Another
     * server of the same name is replaced only with {@code replaceOther}. For Claude Code, {@code allowReadTools} also lets it run
     * the read tools without asking (and the write tools while every connection asks first, see
     * {@link #allowWriteTools}) and keeps its file tools out of the password folder.
     */
    public void add(String id, boolean replaceOther, boolean allowReadTools, Path secretsDir) throws IOException {
        Client c = client(id);
        if (state(c).equals("other") && !replaceOther) {
            throw new IOException(c.label() + " already has a different server called '" + SERVER_NAME + "'.");
        }
        boolean old = hasOldEntry(c);
        switch (c.kind()) {
            case JSON_FILE -> writeJson(c, true, old);
            case CODEX_TOML -> writeToml(c, true, old);
            case CLAUDE_CLI -> {
                Path claude = program(c);
                if (claude == null) {
                    throw new IOException("The claude command was not found. Run the command shown in a terminal.");
                }
                // Not add-json with the entry on stdin: Claude Code refuses that when the page runs inside one
                // of its sessions, which is where the agent opens it.
                run(claude, List.of("mcp", "remove", "-s", "user", SERVER_NAME), null);
                Runner.Result r = run(claude, claudeAdd(), null);
                if (r.exitCode() != 0) {
                    throw new IOException("claude mcp add failed: " + r.output().strip());
                }
                if (old) {
                    removeFromClaude(claude, OLD_NAME);
                    dropOldRules();
                }
                if (allowReadTools) {
                    writeClaudePermissions(secretsDir, true);
                }
            }
        }
    }

    /** Removes this server from the tool; another server of the same name is left alone. */
    public void remove(String id, Path secretsDir) throws IOException {
        Client c = client(id);
        String state = state(c);
        if (state.equals("other")) {
            throw new IOException("The '" + SERVER_NAME + "' server in " + c.label() + " is not this one; remove it there.");
        }
        boolean old = hasOldEntry(c);
        switch (c.kind()) {
            case JSON_FILE -> writeJson(c, false, old);
            case CODEX_TOML -> writeToml(c, false, old);
            case CLAUDE_CLI -> {
                Path claude = program(c);
                if (claude == null) {
                    throw new IOException("The claude command was not found. Run: claude mcp remove -s user "
                            + SERVER_NAME);
                }
                if (!stateOf(c).equals("none")) {
                    removeFromClaude(claude, SERVER_NAME);
                }
                if (old) {
                    removeFromClaude(claude, OLD_NAME);
                    dropOldRules();
                }
                writeClaudePermissions(secretsDir, false);
            }
        }
    }

    private void removeFromClaude(Path claude, String name) throws IOException {
        Runner.Result r = run(claude, List.of("mcp", "remove", "-s", "user", name), null);
        if (r.exitCode() != 0) {
            throw new IOException("claude mcp remove failed: " + r.output().strip());
        }
    }

    /** @param old whether {@value #OLD_NAME} is this server's old entry, which goes either way */
    @SuppressWarnings("unchecked")
    private void writeJson(Client c, boolean add, boolean old) throws IOException {
        Map<String, Object> root = readJsonOrFail(c.file());
        Object servers = root.get(c.key());
        Map<String, Object> map = servers instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        if (old) {
            map.remove(OLD_NAME);
        }
        if (add) {
            map.put(SERVER_NAME, entry(c));
        } else if (map.remove(SERVER_NAME) == null && !old) {
            return;
        }
        root.put(c.key(), map);
        write(c.file(), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    /**
     * Adds or removes the {@code permissions} entries in {@code ~/.claude/settings.json}: the tools that
     * may run without asking, and a deny rule that keeps Claude Code's own file tools out of the
     * password folder (macOS and Linux; Windows paths in rules are not handled).
     */
    @SuppressWarnings("unchecked")
    private void writeClaudePermissions(Path secretsDir, boolean add) throws IOException {
        Path settings = host.home().resolve(".claude").resolve("settings.json");
        if (!add && !Files.exists(settings)) {
            return;
        }
        Map<String, Object> root = readJsonOrFail(settings);
        Map<String, Object> perms = root.get("permissions") instanceof Map<?, ?> m ? (Map<String, Object>) m
                : new LinkedHashMap<>();
        List<String> allow = strings(perms.get("allow"));
        List<String> deny = strings(perms.get("deny"));
        List<String> ours = rules(SERVER_NAME, CLAUDE_ALLOWED);
        String denyRule = secretsDir == null || host.os() == Os.WINDOWS ? null : readRule(secretsDir);
        allow.removeAll(ours);
        if (!add) {
            allow.removeAll(rules(SERVER_NAME, CLAUDE_WRITE_TOOLS));
        }
        deny.remove(denyRule);
        if (add) {
            allow.addAll(ours);
            if (denyRule != null) {
                deny.add(denyRule);
            }
        }
        putOrDrop(perms, "allow", allow);
        putOrDrop(perms, "deny", deny);
        if (perms.isEmpty()) {
            root.remove("permissions");
        } else {
            root.put("permissions", perms);
        }
        write(settings, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    private static List<String> rules(String server, List<String> tools) {
        return tools.stream().map(t -> "mcp__" + server + "__" + t).toList();
    }

    /** Takes out what let the tools run without asking under {@value #OLD_NAME}, which no longer runs this server. */
    @SuppressWarnings("unchecked")
    private void dropOldRules() throws IOException {
        Path settings = host.home().resolve(".claude").resolve("settings.json");
        Map<String, Object> root = readJsonOrFail(settings);
        if (!(root.get("permissions") instanceof Map<?, ?> m)) {
            return;
        }
        Map<String, Object> perms = (Map<String, Object>) m;
        List<String> allow = strings(perms.get("allow"));
        if (allow.removeAll(rules(OLD_NAME, CLAUDE_ALLOWED)) | allow.removeAll(rules(OLD_NAME, CLAUDE_WRITE_TOOLS))) {
            putOrDrop(perms, "allow", allow);
            write(settings, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        }
    }

    /**
     * Before the config folder gets its new name: where Claude Code's file tools are kept out of the old password
     * folder, keeps them out of the new one too, so the passwords are not open to them after the move.
     */
    public static void protectMovedPasswords(Path oldFolder, Path newFolder) throws IOException {
        protectMovedPasswords(Host.current(), oldFolder, newFolder);
    }

    @SuppressWarnings("unchecked")
    static void protectMovedPasswords(Host host, Path oldFolder, Path newFolder) throws IOException {
        Path settings = host.home().resolve(".claude").resolve("settings.json");
        if (!Files.exists(settings)) {
            return;
        }
        Map<String, Object> root = readJsonOrFail(settings);
        if (!(root.get("permissions") instanceof Map<?, ?> m)) {
            return;
        }
        Map<String, Object> perms = (Map<String, Object>) m;
        List<String> deny = strings(perms.get("deny"));
        String now = readRule(host, newFolder.resolve("secrets"));
        int old = deny.indexOf(readRule(host, oldFolder.resolve("secrets")));
        if (old < 0 || deny.contains(now)) {
            return;
        }
        // The old rule stays: the move can still fail.
        deny.add(old + 1, now);
        perms.put("deny", deny);
        write(settings, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    /**
     * Lets Claude Code run the write tools without its own prompt when {@code everyChangeAsks}, and takes that
     * back when not, so a connection that runs changes without asking still gets Claude Code's question. Only
     * where the user let this server's read tools run without asking ({@link #add} with {@code allowReadTools});
     * otherwise the settings are left alone.
     *
     * @return whether the settings changed
     */
    @SuppressWarnings("unchecked")
    public boolean allowWriteTools(boolean everyChangeAsks) throws IOException {
        Path settings = host.home().resolve(".claude").resolve("settings.json");
        if (!Files.exists(settings)) {
            return false;
        }
        Map<String, Object> root = readJsonOrFail(settings);
        if (!(root.get("permissions") instanceof Map<?, ?> m)) {
            return false;
        }
        Map<String, Object> perms = (Map<String, Object>) m;
        List<String> allow = strings(perms.get("allow"));
        List<String> before = List.copyOf(allow);
        // Also under the old name: the editor runs the server as that until the user updates it there.
        for (String server : List.of(SERVER_NAME, OLD_NAME)) {
            if (allow.containsAll(rules(server, CLAUDE_ALLOWED))) {
                allow.removeAll(rules(server, CLAUDE_WRITE_TOOLS));
                if (everyChangeAsks) {
                    allow.addAll(rules(server, CLAUDE_WRITE_TOOLS));
                }
            }
        }
        if (allow.equals(before)) {
            return false;
        }
        perms.put("allow", allow);
        write(settings, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        return true;
    }

    /** A Claude Code rule for every file under {@code dir}: {@code ~/} under the home folder, {@code //} otherwise. */
    String readRule(Path dir) {
        return readRule(host, dir);
    }

    private static String readRule(Host host, Path dir) {
        Path abs = dir.toAbsolutePath().normalize();
        Path home = host.home().toAbsolutePath().normalize();
        String path = abs.startsWith(home) ? "~/" + home.relativize(abs).toString().replace('\\', '/')
                : "/" + abs.toString().replace('\\', '/');
        return "Read(" + path + "/**)";
    }

    private static void putOrDrop(Map<String, Object> map, String key, List<String> list) {
        if (list.isEmpty()) {
            map.remove(key);
        } else {
            map.put(key, list);
        }
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            list.forEach(v -> out.add(String.valueOf(v)));
        }
        return out;
    }

    // ---------------------------------------------------------------- Codex (TOML)

    /**
     * Codex gives a server 10 seconds to start; ours probes its connections for up to a few seconds first, and a
     * cold JVM on a slow disk adds more.
     */
    static final int CODEX_STARTUP_SECONDS = 30;

    /**
     * Codex stops waiting for a tool call after 60 seconds, which would cut off a change waiting for the user's
     * approval. The server bounds every call itself: the user's answer, then the longest run the config allows.
     */
    static final long CODEX_TOOL_SECONDS = SetupHost.CHANGE_WAIT.toSeconds() + Limits.MAX_QUERY_TIMEOUT_SECONDS + 60;

    /** The {@code [mcp_servers.safer-sql]} table, as written to Codex's {@code config.toml}. */
    String tomlEntry() {
        StringBuilder sb = new StringBuilder("[mcp_servers.").append(SERVER_NAME).append("]\n");
        sb.append("command = ").append(toml(command)).append('\n');
        sb.append("args = [").append(String.join(", ", args().stream().map(ClientSetup::toml).toList())).append("]\n");
        sb.append("startup_timeout_sec = ").append(CODEX_STARTUP_SECONDS).append('\n');
        sb.append("tool_timeout_sec = ").append(CODEX_TOOL_SECONDS).append('\n');
        return sb.toString();
    }

    private static final Pattern HEADER = Pattern.compile("(?m)^[ \\t]*\\[[^\\n]*$");

    private static boolean headerOf(String server, String line) {
        String l = line.strip().replace(" ", "").replace("\"" + server + "\"", server);
        return l.equals("[mcp_servers." + server + "]") || l.startsWith("[mcp_servers." + server + ".");
    }

    /** The text of the {@code [mcp_servers.<server>]} table and its sub-tables, or {@code null}. */
    static String tomlBlock(String text, String server) {
        int[] range = tomlRange(text, server);
        return range == null ? null : text.substring(range[0], range[1]);
    }

    private static int[] tomlRange(String text, String server) {
        Matcher m = HEADER.matcher(text);
        int start = -1;
        while (m.find()) {
            boolean ours = headerOf(server, m.group());
            if (start < 0 && ours) {
                start = m.start();
            } else if (start >= 0 && !ours) {
                return new int[] {start, m.start()};
            }
        }
        return start < 0 ? null : new int[] {start, text.length()};
    }

    private static String withoutTable(String text, String server) {
        int[] range = tomlRange(text, server);
        return range == null ? text : text.substring(0, range[0]) + text.substring(range[1]);
    }

    /** @param old whether {@value #OLD_NAME} is this server's old table, which goes either way */
    private void writeToml(Client c, boolean add, boolean old) throws IOException {
        String text = read(c.file());
        // A dotted key or inline table naming the server cannot be edited safely line by line.
        String outside = withoutTable(withoutTable(text, SERVER_NAME), OLD_NAME);
        if (Pattern.compile("(?m)^[ \\t]*mcp_servers[ \\t]*[.=]").matcher(outside).find()
                || Pattern.compile("(?m)^[ \\t]*\"?(" + SERVER_NAME + "|" + OLD_NAME + ")\"?[ \\t]*[.=]")
                        .matcher(outside).find()) {
            throw new IOException(c.file() + " lists MCP servers in a form this page cannot edit; add the lines "
                    + "shown by hand.");
        }
        String rest = withoutTable(old ? withoutTable(text, OLD_NAME) : text, SERVER_NAME);
        if (rest.equals(text) && !add) {
            return;
        }
        rest = rest.replaceAll("\\n{3,}\\z", "\n");
        if (add) {
            rest = rest.isBlank() ? "" : rest.endsWith("\n\n") ? rest : rest.endsWith("\n") ? rest + "\n" : rest + "\n\n";
            rest += tomlEntry();
        }
        write(c.file(), rest);
    }

    /** A TOML basic string. */
    static String toml(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20 || ch == 0x7f) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    // ---------------------------------------------------------------- files and commands

    private static String read(Path file) throws IOException {
        return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
    }

    private static Map<String, Object> readJson(Path file) throws IOException {
        String text = read(file);
        return text.isBlank() ? new LinkedHashMap<>() : JSON.readValue(text, MAP);
    }

    private static Map<String, Object> readJsonOrFail(Path file) throws IOException {
        try {
            return readJson(file);
        } catch (JacksonException e) {
            throw new IOException(file + " is not valid JSON; fix or remove it first");
        }
    }

    /** Writes {@code file}, keeping the previous version as {@code <name>.bak}. */
    private static void write(Path file, String text) throws IOException {
        FilePermissions.createPrivateDirectories(file.getParent());
        if (Files.exists(file)) {
            Files.copy(file, file.resolveSibling(file.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private Runner.Result run(Path program, List<String> args, String stdin) throws IOException {
        List<String> command = new ArrayList<>();
        String name = program.getFileName().toString().toLowerCase(Locale.ROOT);
        if (host.os() == Os.WINDOWS && (name.endsWith(".cmd") || name.endsWith(".bat"))) {
            command.addAll(List.of("cmd.exe", "/c"));
        }
        command.add(program.toString());
        command.addAll(args);
        try {
            return host.runner().run(command, stdin);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    private static Runner.Result exec(List<String> command, String stdin) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (OutputStream in = p.getOutputStream()) {
            if (stdin != null) {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
        }
        byte[] output;
        try (InputStream out = p.getInputStream()) {
            output = out.readNBytes(16 * 1024);
        }
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return new Runner.Result(-1, "timed out");
        }
        return new Runner.Result(p.exitValue(), new String(output, StandardCharsets.UTF_8));
    }

    /** Quotes for a POSIX shell when needed. */
    static String shell(String s) {
        return s.matches("[A-Za-z0-9_@%+=:,./-]+") ? s : "'" + s.replace("'", "'\\''") + "'";
    }
}
