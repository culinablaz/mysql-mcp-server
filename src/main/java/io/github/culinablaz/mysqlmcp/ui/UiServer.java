package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The setup UI's web server. Only the person who started it can use it:
 * <ul>
 *   <li>It listens on 127.0.0.1 only, so nothing on the network can connect.</li>
 *   <li>Every API call needs a random token. The browser gets it by trading a one-time launch code
 *       from the link printed in your terminal (or opened for you), so other user accounts on the
 *       same machine cannot use the UI.</li>
 *   <li>The Host header must name 127.0.0.1 or localhost with this port, which defeats DNS
 *       rebinding, and a foreign Origin is refused, which stops other websites from calling it.</li>
 *   <li>A strict Content-Security-Policy allows only this server's own scripts and styles.</li>
 *   <li>It shuts down when you click Close, or after a period without requests.</li>
 * </ul>
 */
public final class UiServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(UiServer.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };
    private static final int MAX_BODY = 256 * 1024;
    private static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    private static final Map<String, String> STATIC = Map.of(
            "/", "index.html",
            "/index.html", "index.html",
            "/app.css", "app.css",
            "/app.js", "app.js",
            "/favicon.svg", "favicon.svg");
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "svg", "image/svg+xml");
    /** The vendored component library and icons, served as files under {@code /ui/wa} and {@code /ui/icons}. */
    private static final Pattern LIBRARY = Pattern.compile("/(?:wa|icons)/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_.-]+\\.(?:js|css|svg)");
    private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "connect-src 'self'; font-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private final HttpServer http;
    private final ExecutorService workers;
    private final ScheduledExecutorService idleWatch;
    private final UiApi api;
    private final int port;
    private final Set<String> allowedHosts;
    private final Set<String> allowedOrigins;
    private final String sessionToken;
    /** Unused launch codes and when each expires. */
    private final Map<String, Instant> launchCodes = new LinkedHashMap<>();
    private final String firstUrl;
    private final AtomicLong lastActivity = new AtomicLong(System.nanoTime());
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private final Runnable onClose;

    private UiServer(HttpServer http, ExecutorService workers, UiApi api, Duration idleTimeout, Runnable onClose) {
        this.http = http;
        this.workers = workers;
        this.api = api;
        this.onClose = onClose;
        this.port = http.getAddress().getPort();
        this.allowedHosts = Set.of("127.0.0.1:" + port, "localhost:" + port);
        this.allowedOrigins = Set.of("http://127.0.0.1:" + port, "http://localhost:" + port);
        this.sessionToken = randomToken(32);
        this.firstUrl = newLaunchUrl(null);
        this.idleWatch = Executors.newSingleThreadScheduledExecutor(daemon("ui-idle"));
        long idleNanos = idleTimeout.toNanos();
        idleWatch.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastActivity.get() > idleNanos) {
                LOG.info("Setup UI idle for {} minutes; stopping it.", idleTimeout.toMinutes());
                close();
            }
        }, 30, 30, TimeUnit.SECONDS);
    }

    /** Starts the UI on 127.0.0.1 ({@code port} 0 picks a free one). */
    public static UiServer start(UiApi api, int port, Duration idleTimeout, Runnable onClose) throws IOException {
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        HttpServer http = HttpServer.create(new InetSocketAddress(loopback, port), 0);
        ExecutorService workers = Executors.newFixedThreadPool(4, daemon("ui-http"));
        http.setExecutor(workers);
        UiServer server = new UiServer(http, workers, api, idleTimeout, onClose);
        http.createContext("/", server::handle);
        http.start();
        return server;
    }

    /** The address to open: the launch code is in the fragment, which browsers never send to servers. */
    public String url() {
        return firstUrl;
    }

    /**
     * A new one-time link, for opening the page again while it runs.
     *
     * @param extra more fragment parameters, such as {@code proposal=ID}, or {@code null}
     */
    public synchronized String newLaunchUrl(String extra) {
        Instant now = Instant.now();
        launchCodes.values().removeIf(expires -> now.isAfter(expires));
        String code = randomToken(24);
        launchCodes.put(code, now.plus(CODE_LIFETIME));
        return "http://127.0.0.1:" + port + "/#code=" + code + (extra == null ? "" : "&" + extra);
    }

    public boolean isClosed() {
        return closed.get();
    }

    UiApi api() {
        return api;
    }

    public int port() {
        return port;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        idleWatch.shutdownNow();
        http.stop(0);
        workers.shutdownNow();
        onClose.run();
    }

    // ---------------------------------------------------------------- request handling

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            lastActivity.set(System.nanoTime());
            Headers out = ex.getResponseHeaders();
            out.set("Content-Security-Policy", CSP);
            out.set("X-Content-Type-Options", "nosniff");
            out.set("X-Frame-Options", "DENY");
            out.set("Referrer-Policy", "no-referrer");
            out.set("Cache-Control", "no-store");
            out.set("Cross-Origin-Opener-Policy", "same-origin");
            out.set("Cross-Origin-Resource-Policy", "same-origin");

            String host = ex.getRequestHeaders().getFirst("Host");
            if (host == null || !allowedHosts.contains(host.toLowerCase(java.util.Locale.ROOT))) {
                sendText(ex, 403, "Forbidden: use http://127.0.0.1:" + port);
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (!path.startsWith("/api/")) {
                serveStatic(ex, path, method);
                return;
            }
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null && !allowedOrigins.contains(origin)) {
                sendJson(ex, 403, Map.of("error", "Requests from other sites are not allowed."));
                return;
            }
            if (!method.equals("GET")) {
                String type = ex.getRequestHeaders().getFirst("Content-Type");
                if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
                    sendJson(ex, 415, Map.of("error", "Send JSON."));
                    return;
                }
            }
            if (path.equals("/api/session") && method.equals("POST")) {
                exchangeCode(ex);
                return;
            }
            if (!authorized(ex)) {
                sendJson(ex, 401, Map.of("error", "This page is not signed in. Open the setup page again: run "
                        + "--ui, or ask your agent to open it."));
                return;
            }
            route(ex, method, path);
        } catch (RuntimeException e) {
            LOG.error("Setup UI request failed", e);
            try {
                sendJson(ex, 500, Map.of("error", "Something went wrong; see the terminal for details."));
            } catch (IOException | RuntimeException ignored) {
                // The response had already started.
            }
        }
    }

    private void route(HttpExchange ex, String method, String path) throws IOException {
        try {
            Object result;
            if (method.equals("GET") && path.equals("/api/state")) {
                result = api.state();
            } else if (method.equals("POST") && path.equals("/api/test")) {
                result = api.test(body(ex));
            } else if (method.equals("PUT") && path.startsWith("/api/connections/")) {
                result = api.saveConnection(name(path), body(ex));
            } else if (method.equals("DELETE") && path.startsWith("/api/connections/")) {
                result = api.deleteConnection(name(path));
            } else if (method.equals("PUT") && path.equals("/api/settings")) {
                result = api.saveSettings(body(ex));
            } else if (method.equals("POST") && path.equals("/api/config/confirm")) {
                result = api.confirmConfig(String.valueOf(body(ex).get("id")));
            } else if (method.equals("POST") && path.equals("/api/config/undo")) {
                result = api.undoConfig();
            } else if (method.equals("POST") && path.startsWith("/api/proposals/") && path.endsWith("/reject")) {
                result = api.rejectProposal(path.substring("/api/proposals/".length(), path.length() - "/reject".length()));
            } else if (method.equals("GET") && path.startsWith("/api/changes/")) {
                result = api.change(path.substring("/api/changes/".length()));
            } else if (method.equals("POST") && path.startsWith("/api/changes/") && path.endsWith("/approve")) {
                result = api.answerChange(path.substring("/api/changes/".length(), path.length() - "/approve".length()),
                        true, body(ex));
            } else if (method.equals("POST") && path.startsWith("/api/changes/") && path.endsWith("/reject")) {
                result = api.answerChange(path.substring("/api/changes/".length(), path.length() - "/reject".length()),
                        false, body(ex));
            } else if (method.equals("POST") && path.startsWith("/api/editors/")) {
                result = api.editor(path.substring("/api/editors/".length()), body(ex));
            } else if (method.equals("POST") && path.equals("/api/shutdown")) {
                sendJson(ex, 200, Map.of("stopped", true));
                Thread.ofVirtual().start(this::close);
                return;
            } else {
                sendJson(ex, 404, Map.of("error", "Not found."));
                return;
            }
            sendJson(ex, 200, result);
        } catch (UiApi.ApiException e) {
            sendJson(ex, e.status, e.unconfirmed ? Map.of("error", e.getMessage(), "unconfirmed", true)
                    : Map.of("error", e.getMessage()));
        } catch (JacksonException e) {
            sendJson(ex, 400, Map.of("error", "The request was not valid JSON."));
        }
    }

    private void exchangeCode(HttpExchange ex) throws IOException {
        Map<String, Object> body;
        try {
            body = body(ex);
        } catch (JacksonException e) {
            sendJson(ex, 400, Map.of("error", "The request was not valid JSON."));
            return;
        } catch (UiApi.ApiException e) {
            sendJson(ex, e.status, Map.of("error", e.getMessage()));
            return;
        }
        String code = body.get("code") == null ? "" : String.valueOf(body.get("code"));
        boolean valid = false;
        synchronized (this) {
            Instant now = Instant.now();
            for (var it = launchCodes.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                // Compare against every code, so the time taken does not depend on which one matched.
                if (constantTimeEquals(entry.getKey(), code) && !now.isAfter(entry.getValue())) {
                    valid = true;
                    it.remove();
                }
            }
        }
        if (!valid) {
            sendJson(ex, 401, Map.of("error", "This link was already used or has expired. Open the setup page "
                    + "again: run --ui, or ask your agent to open it."));
            return;
        }
        sendJson(ex, 200, Map.of("token", sessionToken));
    }

    private boolean authorized(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ")
                && constantTimeEquals(sessionToken, header.substring("Bearer ".length()));
    }

    private void serveStatic(HttpExchange ex, String path, String method) throws IOException {
        String resource = STATIC.get(path);
        if (resource == null && LIBRARY.matcher(path).matches() && !path.contains("..")) {
            resource = path.substring(1);
        }
        if (!method.equals("GET") || resource == null) {
            sendText(ex, 404, "Not found");
            return;
        }
        byte[] bytes;
        try (InputStream in = UiServer.class.getResourceAsStream("/ui/" + resource)) {
            if (in == null) {
                sendText(ex, 404, "Not found");
                return;
            }
            bytes = in.readAllBytes();
        }
        String ext = resource.substring(resource.lastIndexOf('.') + 1);
        ex.getResponseHeaders().set("Content-Type", TYPES.get(ext));
        send(ex, 200, bytes);
    }

    private static Map<String, Object> body(HttpExchange ex) throws IOException, UiApi.ApiException {
        byte[] bytes;
        try (InputStream in = ex.getRequestBody()) {
            bytes = in.readNBytes(MAX_BODY + 1);
        }
        if (bytes.length > MAX_BODY) {
            throw new UiApi.ApiException(413, "The request is too large.");
        }
        if (bytes.length == 0) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> map = JSON.readValue(bytes, MAP);
        return map == null ? new LinkedHashMap<>() : map;
    }

    private static String name(String path) {
        return URLDecoder.decode(path.substring("/api/connections/".length()), StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        send(ex, status, JSON.writeValueAsBytes(body));
    }

    private static void sendText(HttpExchange ex, int status, String text) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        send(ex, status, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int status, byte[] bytes) throws IOException {
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        }
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String randomToken(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
