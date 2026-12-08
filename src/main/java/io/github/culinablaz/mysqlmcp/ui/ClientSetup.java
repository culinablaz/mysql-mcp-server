package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.app.Main;
import io.github.culinablaz.mysqlmcp.config.FilePermissions;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Editor setup: the command an MCP client should run, as a Cursor {@code mcp.json} entry and a
 * Claude Code command. It uses the absolute path of the running {@code java}, so clients started
 * from the Dock (which do not see the shell's PATH) still find it.
 */
final class ClientSetup {

    static final String SERVER_NAME = "mysql";
    static final String PLACEHOLDER_JAR = "/path/to/mysql-mcp-server.jar";
    private static final List<String> JVM_FLAGS = List.of("-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    private final String java;
    private final String jar;
    private final Path config;
    private final Path cursorFile;

    ClientSetup(String java, String jar, Path config, Path cursorFile) {
        this.java = java;
        this.jar = jar;
        this.config = config;
        this.cursorFile = cursorFile;
    }

    static ClientSetup detect(Path config) {
        String java = ProcessHandle.current().info().command().orElse("java");
        String jar = PLACEHOLDER_JAR;
        try {
            Path location = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (location.toString().endsWith(".jar")) {
                jar = location.toAbsolutePath().toString();
            }
        } catch (URISyntaxException | RuntimeException e) {
            // Keep the placeholder; the UI shows it.
        }
        return new ClientSetup(java, jar, config.toAbsolutePath(),
                Path.of(System.getProperty("user.home"), ".cursor", "mcp.json"));
    }

    List<String> args() {
        List<String> args = new ArrayList<>(JVM_FLAGS);
        args.addAll(List.of("-jar", jar, "--config", config.toString()));
        return args;
    }

    /** The arguments that open the setup page for the same config, as an app launcher runs them. */
    List<String> uiArgs() {
        List<String> args = new ArrayList<>(JVM_FLAGS);
        args.addAll(List.of("-jar", jar, "--ui", "--config", config.toString()));
        return args;
    }

    String java() {
        return java;
    }

    /** Whether the server runs from its jar, so there is a command to point a launcher at. */
    boolean fromJar() {
        return jar.endsWith(".jar") && !jar.equals(PLACEHOLDER_JAR);
    }

    Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverName", SERVER_NAME);
        out.put("java", java);
        out.put("jar", jar);
        out.put("cursorFile", cursorFile.toString());
        out.put("cursorConfigured", cursorConfigured());
        out.put("cursorSnippet", JSON.writerWithDefaultPrettyPrinter().writeValueAsString(
                Map.of("mcpServers", Map.of(SERVER_NAME, entry()))));
        out.put("claudeCommand", "claude mcp add " + SERVER_NAME + " -s user -- " + shell(java) + " "
                + String.join(" ", args().stream().map(ClientSetup::shell).toList()));
        return out;
    }

    private Map<String, Object> entry() {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("command", java);
        entry.put("args", args());
        return entry;
    }

    boolean cursorConfigured() {
        try {
            Object servers = readCursor().get("mcpServers");
            return servers instanceof Map<?, ?> map && entry().equals(map.get(SERVER_NAME));
        } catch (IOException | JacksonException e) {
            return false;
        }
    }

    /**
     * Adds or replaces the {@value #SERVER_NAME} entry in Cursor's global {@code mcp.json}, keeping
     * every other server. The previous file is kept as {@code mcp.json.bak}.
     */
    @SuppressWarnings("unchecked")
    Path writeCursor() throws IOException {
        Map<String, Object> root;
        try {
            root = readCursor();
        } catch (JacksonException e) {
            throw new IOException(cursorFile + " is not valid JSON; fix or remove it first");
        }
        Object servers = root.get("mcpServers");
        Map<String, Object> map = servers instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        map.put(SERVER_NAME, entry());
        root.put("mcpServers", map);
        FilePermissions.createPrivateDirectories(cursorFile.getParent());
        if (Files.exists(cursorFile)) {
            Files.copy(cursorFile, cursorFile.resolveSibling("mcp.json.bak"), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(cursorFile, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8);
        return cursorFile;
    }

    private Map<String, Object> readCursor() throws IOException {
        if (!Files.exists(cursorFile)) {
            return new LinkedHashMap<>();
        }
        String text = Files.readString(cursorFile, StandardCharsets.UTF_8);
        return text.isBlank() ? new LinkedHashMap<>() : JSON.readValue(text, MAP);
    }

    /** Quotes for a POSIX shell when needed. */
    static String shell(String s) {
        return s.matches("[A-Za-z0-9_@%+=:,./-]+") ? s : "'" + s.replace("'", "'\\''") + "'";
    }
}
