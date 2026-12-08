package io.github.culinablaz.mysqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Starts the shaded jar as a subprocess and talks to it over stdio, like Cursor or Claude Code
 * would. The tests that need a database skip themselves when Docker is not available.
 */
class StdioEndToEndIT {

    private static final JsonMapper JSON = JsonMapper.shared();
    /** The plan's budget for the read tier is about 2k tokens; 4 bytes per token is a conservative estimate. */
    private static final int READ_TIER_TOOLS_LIST_MAX_BYTES = 8_800;

    private static Path jar;

    @TempDir
    Path dir;

    @BeforeAll
    static void findJar() {
        jar = Path.of(System.getProperty("server.jar", "target/mysql-mcp-server.jar"));
        assertThat(jar).as("run through Maven so the shaded jar exists").exists();
    }

    @Test
    void stdoutCarriesOnlyJsonRpcAndLogsGoToStderr() throws Exception {
        Path config = config("""
                connections:
                  offline: {host: 127.0.0.1, port: 1, user: u, password: "p", connectTimeoutSeconds: 1}
                """);
        Path stderrFile = dir.resolve("stderr.log");
        Process process = new ProcessBuilder(java(), "-jar", jar.toString(), "--config", config.toString())
                .redirectError(stderrFile.toFile())
                .start();
        BufferedReader stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        try (OutputStream in = process.getOutputStream()) {
            send(in, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of(
                    "protocolVersion", "2025-11-25", "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "e2e", "version", "1"))));
            send(in, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
            send(in, Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list"));
            send(in, Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call", "params", Map.of(
                    "name", "run_query", "arguments", Map.of("connection", "offline", "sql", "SELECT 1"))));
            send(in, Map.of("jsonrpc", "2.0", "id", 4, "method", "tools/call", "params", Map.of(
                    "name", "run_query", "arguments", Map.of("connection", "offline", "sql", "DROP TABLE t"))));
            List<JsonNode> responses = readResponses(stdout, 4);
            assertThat(responses).extracting(r -> r.get("id").asInt()).containsExactlyInAnyOrder(1, 2, 3, 4);
        }
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).as("exits when stdin closes").isTrue();
        assertThat(process.exitValue()).isZero();
        String rest;
        StringBuilder remaining = new StringBuilder();
        while ((rest = stdout.readLine()) != null) {
            remaining.append(rest);
        }
        assertThat(remaining.toString().strip()).as("nothing after the responses").isEmpty();
        assertThat(Files.readString(stderrFile)).contains("ready on stdio").contains("could not connect");
    }

    @Test
    void readTierToolListFitsTheTokenBudget() throws Exception {
        Path config = config("""
                connections:
                  staging: {host: 127.0.0.1, port: 1, user: u, connectTimeoutSeconds: 1}
                """);
        try (McpSyncClient client = client(config)) {
            client.initialize();
            McpSchema.ListToolsResult tools = client.listTools();
            assertThat(tools.tools()).extracting(McpSchema.Tool::name).containsExactly(
                    "list_connections", "search_objects", "describe_table", "run_query", "explain_query", "open_setup");
            int bytes = JSON.writeValueAsString(tools).getBytes(StandardCharsets.UTF_8).length;
            System.out.printf("tools/list for the read tier: %d bytes, about %d tokens%n", bytes, bytes / 4);
            assertThat(bytes).isLessThanOrEqualTo(READ_TIER_TOOLS_LIST_MAX_BYTES);
            for (McpSchema.Tool tool : tools.tools()) {
                assertThat(tool.annotations().readOnlyHint()).as(tool.name()).isTrue();
                assertThat(tool.annotations().openWorldHint()).as(tool.name()).isFalse();
            }
        }
    }

    @Test
    void writeToolsAreAnnotatedDestructiveAndOnlyListWritableConnections() throws Exception {
        Path config = config("""
                connections:
                  ro: {host: 127.0.0.1, port: 1, user: u, connectTimeoutSeconds: 1}
                  rw: {host: 127.0.0.1, port: 1, user: u, access: read-write, connectTimeoutSeconds: 1}
                  admin: {host: 127.0.0.1, port: 1, user: u, access: ddl, connectTimeoutSeconds: 1}
                """);
        try (McpSyncClient client = client(config)) {
            client.initialize();
            Map<String, McpSchema.Tool> tools = new java.util.HashMap<>();
            client.listTools().tools().forEach(t -> tools.put(t.name(), t));
            assertThat(tools).containsKeys("execute_write", "execute_ddl");
            assertThat(tools.get("execute_write").annotations().destructiveHint()).isTrue();
            assertThat(connectionEnum(tools.get("execute_write"))).containsExactly("rw", "admin");
            assertThat(connectionEnum(tools.get("execute_ddl"))).containsExactly("admin");
            assertThat(connectionEnum(tools.get("run_query"))).containsExactly("ro", "rw", "admin");
        }
    }

    @Test
    void answersQueriesThroughTheSdkClient() throws Exception {
        MySqlServers.Server server = dockerServer();
        if (server == null) {
            return;
        }
        Path config = config("""
                connections:
                  staging:
                    description: test replica
                    host: %s
                    port: %d
                    database: app
                    user: mcp_ro
                    password: "file:%s"
                    requireReadOnlyGrants: true
                    allowPublicKeyRetrieval: true
                """.formatted(server.host(), server.port(), secret("ro_pw")));
        long start = System.nanoTime();
        try (McpSyncClient client = client(config)) {
            McpSchema.InitializeResult init = client.initialize();
            client.listTools();
            long millis = (System.nanoTime() - start) / 1_000_000;
            System.out.printf("startup to first tools/list: %d ms%n", millis);
            assertThat(init.serverInfo().name()).isEqualTo("mysql-mcp-server");
            assertThat(init.instructions()).contains("list_connections");

            McpSchema.CallToolResult listed = client.callTool(McpSchema.CallToolRequest.builder("list_connections")
                    .arguments(Map.of()).build());
            assertThat(text(listed)).contains("staging [read-only]").doesNotContain(server.host() + ":");

            McpSchema.CallToolResult result = client.callTool(McpSchema.CallToolRequest.builder("run_query")
                    .arguments(Map.of("connection", "staging", "sql", "SELECT id, name FROM customers ORDER BY id LIMIT 2"))
                    .build());
            assertThat(result.isError()).as(text(result)).isFalse();
            @SuppressWarnings("unchecked")
            Map<String, Object> structured = (Map<String, Object>) result.structuredContent();
            assertThat(structured.get("rows").toString()).isEqualTo("[[1, Ana], [2, Bo]]");

            McpSchema.CallToolResult denied = client.callTool(McpSchema.CallToolRequest.builder("run_query")
                    .arguments(Map.of("connection", "staging", "sql", "DELETE FROM customers WHERE id = 1")).build());
            assertThat(denied.isError()).isTrue();
        }
    }

    @Test
    void firstRunWithoutAConfigFileOffersTheSetupPage() throws Exception {
        Path missing = dir.resolve("not-there").resolve("config.yaml");
        try (McpSyncClient client = client(missing, Map.of())) {
            client.initialize();
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                    .containsExactly("list_connections", "open_setup");
            McpSchema.CallToolResult listed = client.callTool(McpSchema.CallToolRequest.builder("list_connections")
                    .arguments(Map.of()).build());
            assertThat(text(listed)).contains("open_setup");
        }
        assertThat(missing).doesNotExist();
    }

    /**
     * The whole agent setup flow through the jar: the agent proposes a connection, the user (here,
     * HTTP calls standing in for the browser) types the password and saves, and the agent uses the
     * connection at once, without a restart.
     */
    @Test
    void agentProposesAConnectionTheUserApprovesAndItWorksWithoutARestart() throws Exception {
        MySqlServers.Server server = dockerServer();
        if (server == null) {
            return;
        }
        Path config = config("setup: {agentProposals: true}\n");
        Path opened = dir.resolve("opened.txt");
        Path browser = dir.resolve("browser.sh");
        Files.writeString(browser, "#!/bin/sh\necho \"$1\" >> '" + opened + "'\n");
        Files.setPosixFilePermissions(browser, PosixFilePermissions.fromString("rwx------"));

        List<List<McpSchema.Tool>> changes = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (McpSyncClient client = client(config, Map.of("BROWSER", browser.toString()), changes::add)) {
            client.initialize();
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                    .containsExactly("list_connections", "open_setup", "propose_connection");

            java.util.concurrent.CompletableFuture<McpSchema.CallToolResult> proposed =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> client.callTool(McpSchema.CallToolRequest
                            .builder("propose_connection").arguments(Map.of(
                                    "name", "staging", "reason", "To answer your question about customers.",
                                    "host", server.host(), "port", server.port(), "user", "mcp_ro", "database", "app",
                                    "allowPublicKeyRetrieval", true)).build()));

            // The user's browser: the link was handed to $BROWSER, never to the agent.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!(Files.exists(opened) && !Files.readString(opened).isBlank()) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            java.util.regex.Matcher link = java.util.regex.Pattern
                    .compile("http://127\\.0\\.0\\.1:(\\d+)/#code=([A-Za-z0-9_-]+)&proposal=([0-9a-f]+)")
                    .matcher(Files.readString(opened));
            assertThat(link.find()).as("the setup page was opened with the proposal").isTrue();
            String base = "http://127.0.0.1:" + link.group(1);
            JsonNode session = post(base + "/api/session", null, Map.of("code", link.group(2)));
            String token = session.get("token").asString();
            JsonNode state = get(base + "/api/state", token);
            assertThat(state.get("proposal").get("reason").asString()).isEqualTo("To answer your question about customers.");
            assertThat(state.get("proposal").get("needsConfirmation").asBoolean()).as("public key retrieval").isTrue();

            Map<String, Object> connection = new java.util.LinkedHashMap<>();
            connection.put("name", "staging");
            connection.put("host", server.host());
            connection.put("port", server.port());
            connection.put("user", "mcp_ro");
            connection.put("database", "app");
            connection.put("access", "read-only");
            connection.put("allowPublicKeyRetrieval", true);
            JsonNode saved = put(base + "/api/connections/staging", token, Map.of("connection", connection,
                    "secret", Map.of("mode", "file", "password", "ro_pw"), "proposal", link.group(3),
                    "confirmEscalation", true));
            assertThat(saved.get("problems").size()).isZero();

            McpSchema.CallToolResult answer = proposed.get(30, TimeUnit.SECONDS);
            assertThat(answer.isError()).as(text(answer)).isFalse();
            assertThat(text(answer)).contains("approved", "ready to use").doesNotContain("ro_pw", server.host() + ":");

            List<String> names = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
            assertThat(names).contains("run_query", "search_objects", "open_setup");
            assertThat(changes).as("the client was told the tool list changed").isNotEmpty();
            McpSchema.CallToolResult rows = client.callTool(McpSchema.CallToolRequest.builder("run_query")
                    .arguments(Map.of("connection", "staging", "sql", "SELECT name FROM customers ORDER BY id LIMIT 1"))
                    .build());
            assertThat(rows.isError()).as(text(rows)).isFalse();
            assertThat(text(rows)).contains("Ana");
            assertThat(Files.readString(config)).doesNotContain("ro_pw");
        }
    }

    @Test
    void editsToTheConfigFileApplyWhileTheServerRuns() throws Exception {
        Path config = config("""
                connections:
                  ro: {host: 127.0.0.1, port: 1, user: u, connectTimeoutSeconds: 1}
                """);
        List<List<McpSchema.Tool>> changes = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (McpSyncClient client = client(config, Map.of(), changes::add)) {
            client.initialize();
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name).doesNotContain("execute_write");

            Files.writeString(config, Files.readString(config)
                    + "  rw: {host: 127.0.0.1, port: 1, user: u, access: read-write, connectTimeoutSeconds: 1}\n");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (changes.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertThat(changes).as("tools/list_changed after the edit").isNotEmpty();
            McpSchema.Tool write = client.listTools().tools().stream().filter(t -> t.name().equals("execute_write"))
                    .findFirst().orElseThrow();
            assertThat(connectionEnum(write)).containsExactly("rw");
            assertThat(text(client.callTool(McpSchema.CallToolRequest.builder("list_connections").arguments(Map.of())
                    .build()))).contains("rw [read-write]");

            // A broken edit is ignored; the server keeps the last good config.
            Files.writeString(config, Files.readString(config) + "  bad: {host: 127.0.0.1, usr: typo}\n");
            Thread.sleep(3000);
            assertThat(text(client.callTool(McpSchema.CallToolRequest.builder("list_connections").arguments(Map.of())
                    .build()))).contains("rw [read-write]", "ro [read-only]");
        }
    }

    @Test
    void versionHelpAndConfigErrors() throws Exception {
        Process version = new ProcessBuilder(java(), "-jar", jar.toString(), "--version").start();
        assertThat(version.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(new String(version.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .startsWith("mysql-mcp-server ");
        assertThat(version.exitValue()).isZero();

        Path bad = config("connections: {a: {host: db, user: u, requireReadOnlyGrant: true}}");
        Process failing = new ProcessBuilder(java(), "-jar", jar.toString(), "--config", bad.toString()).start();
        assertThat(failing.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(failing.exitValue()).isEqualTo(78);
        assertThat(new String(failing.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEmpty();
        assertThat(new String(failing.getErrorStream().readAllBytes(), StandardCharsets.UTF_8))
                .contains("unknown key 'requireReadOnlyGrant'");
    }

    // ---------------------------------------------------------------- helpers

    private Path config(String yaml) throws IOException {
        Path file = dir.resolve("config-" + System.nanoTime() + ".yaml");
        Files.writeString(file, "audit: {file: " + dir.resolve("audit.jsonl") + "}\n" + yaml);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private Path secret(String value) throws IOException {
        Path file = dir.resolve("secret-" + System.nanoTime());
        Files.writeString(file, value + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static McpSyncClient client(Path config) {
        return client(config, Map.of());
    }

    private static McpSyncClient client(Path config, Map<String, String> env) {
        return client(config, env, tools -> { });
    }

    private static McpSyncClient client(Path config, Map<String, String> env,
            java.util.function.Consumer<List<McpSchema.Tool>> toolsChanged) {
        ServerParameters params = ServerParameters.builder(java())
                .args("-jar", jar.toString(), "--config", config.toString())
                .env(env)
                .build();
        StdioClientTransport transport = new StdioClientTransport(params, io.github.culinablaz.mysqlmcp.mcp.McpServerFactory
                .jsonMapper());
        transport.setStdErrorHandler(line -> { });
        return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(60))
                .initializationTimeout(Duration.ofSeconds(60)).toolsChangeConsumer(toolsChanged).build();
    }

    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newHttpClient();

    private static JsonNode get(String url, String token) throws Exception {
        return send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).header("Authorization", "Bearer " + token)
                .GET());
    }

    private static JsonNode post(String url, String token, Object body) throws Exception {
        return send(json(url, token, body).POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                JSON.writeValueAsString(body))));
    }

    private static JsonNode put(String url, String token, Object body) throws Exception {
        return send(json(url, token, body).PUT(java.net.http.HttpRequest.BodyPublishers.ofString(
                JSON.writeValueAsString(body))));
    }

    private static java.net.http.HttpRequest.Builder json(String url, String token, Object body) {
        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .header("Content-Type", "application/json");
        return token == null ? b : b.header("Authorization", "Bearer " + token);
    }

    private static JsonNode send(java.net.http.HttpRequest.Builder request) throws Exception {
        java.net.http.HttpResponse<String> r = HTTP.send(request.timeout(Duration.ofSeconds(30)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return JSON.readTree(r.body());
    }

    private static void send(OutputStream in, Map<String, Object> message) throws IOException {
        in.write((JSON.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
        in.flush();
    }

    /** Reads lines from stdout until {@code count} responses arrived; every line must be JSON-RPC. */
    private static List<JsonNode> readResponses(BufferedReader out, int count) throws IOException {
        List<JsonNode> responses = new ArrayList<>();
        while (responses.size() < count) {
            String line = out.readLine();
            assertThat(line).as("stdout closed early").isNotNull();
            JsonNode node = JSON.readTree(line);
            assertThat(node.get("jsonrpc").asString()).as(line).isEqualTo("2.0");
            if (node.has("id")) {
                responses.add(node);
            }
        }
        return responses;
    }

    @SuppressWarnings("unchecked")
    private static List<String> connectionEnum(McpSchema.Tool tool) {
        Map<String, Object> props = (Map<String, Object>) tool.inputSchema().get("properties");
        return (List<String>) ((Map<String, Object>) props.get("connection")).get("enum");
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static MySqlServers.Server dockerServer() {
        if (!org.testcontainers.DockerClientFactory.instance().isDockerAvailable()) {
            return null;
        }
        List<String> images = MySqlServers.images();
        return MySqlServers.server(images.get(images.size() - 1));
    }
}
