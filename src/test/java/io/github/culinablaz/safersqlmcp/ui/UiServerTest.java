package io.github.culinablaz.safersqlmcp.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetupTest;

/** The setup UI's web server: who may reach it, and with what. */
class UiServerTest {

    @TempDir
    Path dir;

    private UiServer server;
    private final CountDownLatch closed = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = UiServer.start(newApi(), 0, Duration.ofMinutes(5), closed::countDown);
    }

    private UiApi newApi() {
        Path config = dir.resolve("config.yaml");
        return new UiApi(ConfigDocument.load(config), new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { }),
                new ClientSetup("java", "/x.jar", config, ClientSetupTest.host(dir.resolve("home"))));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private record Response(int status, Map<String, String> headers, String body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** A raw HTTP/1.1 request, so tests can send any Host and Origin. */
    private Response request(String method, String path, Map<String, String> headers, String body) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(10_000);
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            StringBuilder req = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            Map<String, String> all = new LinkedHashMap<>();
            all.put("Host", "127.0.0.1:" + server.port());
            all.putAll(headers);
            all.put("Connection", "close");
            if (body != null) {
                all.put("Content-Length", String.valueOf(bytes.length));
            }
            all.forEach((k, v) -> {
                if (v != null) {
                    req.append(k).append(": ").append(v).append("\r\n");
                }
            });
            req.append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.flush();
            return parse(socket.getInputStream());
        }
    }

    private static Response parse(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            in.transferTo(buffer);
        } catch (SocketException e) {
            // The server may reset after replying; what arrived is enough.
        }
        String text = buffer.toString(StandardCharsets.UTF_8);
        int split = text.indexOf("\r\n\r\n");
        String[] head = text.substring(0, split).split("\r\n");
        int status = Integer.parseInt(head[0].split(" ")[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < head.length; i++) {
            int colon = head[i].indexOf(':');
            headers.put(head[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), head[i].substring(colon + 1).trim());
        }
        return new Response(status, headers, text.substring(split + 4));
    }

    private Response get(String path, Map<String, String> headers) throws IOException {
        return request("GET", path, headers, null);
    }

    private Response postJson(String path, Map<String, String> headers, String body) throws IOException {
        Map<String, String> h = new LinkedHashMap<>(headers);
        h.putIfAbsent("Content-Type", "application/json");
        return request("POST", path, h, body);
    }

    private String launchCode() {
        Matcher m = Pattern.compile("#code=([A-Za-z0-9_-]+)$").matcher(server.url());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private String signIn() throws IOException {
        Response r = postJson("/api/session", Map.of(), "{\"code\":\"" + launchCode() + "\"}");
        assertThat(r.status()).isEqualTo(200);
        Matcher m = Pattern.compile("\"token\":\"([A-Za-z0-9_-]+)\"").matcher(r.body());
        assertThat(m.find()).isTrue();
        return m.group(1);
    }

    private static Map<String, String> bearer(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }

    // ---------------------------------------------------------------- reachability

    @Test
    void linkPointsAtLoopbackAndKeepsTheCodeOutOfRequests() {
        assertThat(server.url()).startsWith("http://127.0.0.1:" + server.port() + "/#code=");
    }

    @Test
    void notReachableFromOtherNetworkAddresses() throws IOException {
        Optional<InetAddress> lan = Collections.list(NetworkInterface.getNetworkInterfaces()).stream()
                .flatMap(n -> Collections.list(n.getInetAddresses()).stream())
                .filter(a -> a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress())
                .findFirst();
        assumeTrue(lan.isPresent(), "no non-loopback address on this machine");
        try (Socket s = new Socket()) {
            assertThatThrownBy(() -> s.connect(new InetSocketAddress(lan.get(), server.port()), 2000))
                    .isInstanceOfAny(ConnectException.class, SocketTimeoutException.class);
        }
    }

    @Test
    void foreignHostHeadersAreRefusedEvenForThePage() throws IOException {
        // DNS rebinding: evil.example resolving to 127.0.0.1 still sends its own name.
        assertThat(get("/", Map.of("Host", "evil.example:" + server.port())).status()).isEqualTo(403);
        assertThat(get("/", Map.of("Host", "127.0.0.1:1")).status()).isEqualTo(403);
        assertThat(get("/", Map.of("Host", "localhost:" + server.port())).status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- page

    @Test
    void pageIsServedWithAStrictPolicy() throws IOException {
        Response page = get("/", Map.of());
        assertThat(page.status()).isEqualTo(200);
        assertThat(page.header("Content-Type")).startsWith("text/html");
        assertThat(page.header("Content-Security-Policy"))
                .contains("default-src 'none'", "script-src 'self'", "frame-ancestors 'none'")
                .doesNotContain("unsafe");
        assertThat(page.header("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(page.header("X-Frame-Options")).isEqualTo("DENY");
        assertThat(page.header("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(page.header("Cache-Control")).isEqualTo("no-store");
        assertThat(page.body()).doesNotContain("<script>").contains("<script type=\"module\" src=\"/app.js\"></script>");

        assertThat(get("/app.js", Map.of()).header("Content-Type")).startsWith("text/javascript");
        assertThat(get("/connection.js", Map.of()).body()).contains("export function schemaList");
        assertThat(get("/app.css", Map.of()).header("Content-Type")).startsWith("text/css");
        assertThat(get("/../pom.xml", Map.of()).status()).isEqualTo(404);
        assertThat(get("/ui/app.js", Map.of()).status()).isEqualTo(404);
    }

    @Test
    void servesTheVendoredComponentsAndIconsOnly() throws IOException {
        Response lib = get("/wa/webawesome.js", Map.of());
        assertThat(lib.status()).isEqualTo(200);
        assertThat(lib.header("Content-Type")).startsWith("text/javascript");
        assertThat(lib.header("Content-Security-Policy")).contains("default-src 'none'");
        assertThat(get("/wa/styles/webawesome.css", Map.of()).header("Content-Type")).startsWith("text/css");
        assertThat(get("/icons/plus.svg", Map.of()).header("Content-Type")).startsWith("image/svg+xml");
        assertThat(get("/icons/system/xmark.svg", Map.of()).status()).isEqualTo(200);

        assertThat(get("/fonts/sans-latin-400.woff2", Map.of()).header("Content-Type")).isEqualTo("font/woff2");
        assertThat(get("/fonts/LICENSE-sans.txt", Map.of()).status()).isEqualTo(404);

        assertThat(get("/wa/LICENSE.md", Map.of()).status()).isEqualTo(404);
        assertThat(get("/wa/../app.js", Map.of()).status()).isEqualTo(404);
        assertThat(get("/wa/..%2Fapp.js", Map.of()).status()).isEqualTo(404);
        assertThat(get("/wa/missing.js", Map.of()).status()).isEqualTo(404);
        assertThat(get("/icons/../../ui/app.js", Map.of()).status()).isEqualTo(404);
        assertThat(get("/other/app.js", Map.of()).status()).isEqualTo(404);
    }

    // ---------------------------------------------------------------- sign-in

    @Test
    void apiNeedsTheTokenFromTheOneTimeLink() throws IOException {
        assertThat(get("/api/state", Map.of()).status()).isEqualTo(401);
        assertThat(get("/api/state", bearer("guess")).status()).isEqualTo(401);

        String token = signIn();
        Response state = get("/api/state", bearer(token));
        assertThat(state.status()).isEqualTo(200);
        assertThat(state.body()).contains("\"connections\":[]");
    }

    @Test
    void theLaunchCodeWorksOnce() throws IOException {
        String code = launchCode();
        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"wrong\"}").status()).isEqualTo(401);
        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"" + code + "\"}").status()).isEqualTo(200);
        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"" + code + "\"}").status()).isEqualTo(401);
    }

    @Test
    void everyNewLinkHasItsOwnOneTimeCode() throws IOException {
        String again = server.newLaunchUrl("proposal=0a1b");
        Matcher m = Pattern.compile("#code=([A-Za-z0-9_-]+)&proposal=0a1b$").matcher(again);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).isNotEqualTo(launchCode());

        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"" + m.group(1) + "\"}").status()).isEqualTo(200);
        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"" + m.group(1) + "\"}").status()).isEqualTo(401);
        // The first link still works, once.
        assertThat(postJson("/api/session", Map.of(), "{\"code\":\"" + launchCode() + "\"}").status()).isEqualTo(200);
    }

    @Test
    void proposalsCanOnlyBeRejectedWhenOpen() throws IOException {
        String token = signIn();
        Response r = postJson("/api/proposals/abc/reject", bearer(token), "{}");
        assertThat(r.status()).isEqualTo(409);
        assertThat(postJson("/api/proposals/abc/reject", Map.of(), "{}").status()).isEqualTo(401);
    }

    @Test
    void editorsAreChangedOnlyWithTheToken() throws IOException {
        assertThat(postJson("/api/editors/cursor", Map.of(), "{\"action\":\"add\"}").status()).isEqualTo(401);
        assertThat(dir.resolve("home/.cursor/mcp.json")).doesNotExist();
        String token = signIn();
        Response r = postJson("/api/editors/cursor", bearer(token), "{\"action\":\"add\"}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("\"id\":\"cursor\"").contains("\"state\":\"added\"");
        assertThat(dir.resolve("home/.cursor/mcp.json")).exists();
        assertThat(postJson("/api/editors/nope", bearer(token), "{\"action\":\"add\"}").status()).isEqualTo(404);
        assertThat(postJson("/api/editors/cursor", bearer(token), "{}").status()).isEqualTo(400);
    }

    @Test
    void otherSitesCannotCallTheApi() throws IOException {
        String token = signIn();
        Map<String, String> foreign = new LinkedHashMap<>(bearer(token));
        foreign.put("Origin", "https://evil.example");
        assertThat(get("/api/state", foreign).status()).isEqualTo(403);
        assertThat(postJson("/api/session", Map.of("Origin", "null"), "{}").status()).isEqualTo(403);

        Map<String, String> same = new LinkedHashMap<>(bearer(token));
        same.put("Origin", "http://127.0.0.1:" + server.port());
        assertThat(get("/api/state", same).status()).isEqualTo(200);
    }

    @Test
    void changesMustBeJson() throws IOException {
        String token = signIn();
        Map<String, String> form = new LinkedHashMap<>(bearer(token));
        form.put("Content-Type", "application/x-www-form-urlencoded");
        assertThat(request("PUT", "/api/settings", form, "a=b").status()).isEqualTo(415);
        assertThat(request("PUT", "/api/settings", bearer(token), "{}").status()).isEqualTo(415);
        assertThat(postJson("/api/test", bearer(token), "not json").status()).isEqualTo(400);
        assertThat(postJson("/api/test", bearer(token), "{\"x\":\"" + "a".repeat(300 * 1024) + "\"}").status())
                .isEqualTo(413);
    }

    @Test
    void errorsComeBackAsJsonMessages() throws IOException {
        String token = signIn();
        Response r = request("DELETE", "/api/connections/nope",
                Map.of("Authorization", "Bearer " + token, "Content-Type", "application/json"), "{}");
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.body()).contains("There is no connection named 'nope'");
    }

    @Test
    void closeStopsTheServer() throws Exception {
        String token = signIn();
        assertThat(postJson("/api/shutdown", bearer(token), "{}").status()).isEqualTo(200);
        assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> get("/", Map.of())).isInstanceOf(IOException.class);
    }

    // ---------------------------------------------------------------- lifetime

    /** Replaces the server with one that stops {@code grace} after its last window closes. */
    private void restart(Duration grace, CountDownLatch stopped) throws IOException {
        server.close();
        server = UiServer.start(newApi(), 0, Duration.ofMinutes(5), grace, Duration.ofMillis(100), stopped::countDown);
    }

    /** What the page does while its window is open: holds {@code /api/window} and reads its lines. */
    private Socket openWindow(String token) throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
        socket.setSoTimeout(10_000);
        String req = "GET /api/window HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nAuthorization: Bearer "
                + token + "\r\n\r\n";
        socket.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        assertThat(readUntil(socket.getInputStream(), "\r\n\r\n")).startsWith("HTTP/1.1 200");
        readUntil(socket.getInputStream(), "\n");
        return socket;
    }

    private static String readUntil(InputStream in, String end) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        while (!buffer.toString(StandardCharsets.UTF_8).endsWith(end)) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("The server closed the connection.");
            }
            buffer.write(b);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    @Test
    void closingTheWindowStopsTheServer() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        restart(Duration.ofMillis(200), stopped);
        Socket window = openWindow(signIn());
        assertThat(stopped.await(1, TimeUnit.SECONDS)).as("running while the window is open").isFalse();
        window.close();
        assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aReloadWithinTheGraceKeepsItRunning() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        restart(Duration.ofSeconds(2), stopped);
        String token = signIn();
        openWindow(token).close();
        Socket reloaded = openWindow(token);
        assertThat(stopped.await(3, TimeUnit.SECONDS)).isFalse();
        reloaded.close();
        assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aLinkNotOpenedYetWaitsForTheIdleTimeout() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        restart(Duration.ofMillis(100), stopped);
        signIn();
        assertThat(stopped.await(1, TimeUnit.SECONDS)).isFalse();
    }

    @Test
    void theWindowRequestNeedsTheToken() throws IOException {
        assertThat(get("/api/window", Map.of()).status()).isEqualTo(401);
    }
}
