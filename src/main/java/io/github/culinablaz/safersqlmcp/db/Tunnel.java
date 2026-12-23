package io.github.culinablaz.safersqlmcp.db;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.Paths;
import io.github.culinablaz.safersqlmcp.config.TunnelCommand;

/**
 * A running tunnel command for one connection. It starts when the connection is first used, is
 * ready once its local port accepts connections, starts again if it has died, and stops when the
 * server exits. Its output never reaches the agent: it may name hosts and pods.
 */
public final class Tunnel implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Tunnel.class);

    /** Folders searched after PATH: editors started from a desktop often get a short PATH. */
    private static final List<String> EXTRA_DIRS = List.of("/opt/homebrew/bin", "/usr/local/bin", "~/.local/bin",
            "~/bin", "/snap/bin", "~/google-cloud-sdk/bin", "/usr/bin", "/bin");
    private static final int OUTPUT_LINES = 20;

    /** Every live tunnel process, so a shutdown that skips {@link #close} still stops them. */
    private static final Set<Process> LIVE = ConcurrentHashMap.newKeySet();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> LIVE.forEach(Tunnel::kill), "stop-tunnels"));
    }

    private final String connection;
    private final TunnelCommand command;
    private final int port;
    private final Duration startTimeout;
    private final Deque<String> output = new ArrayDeque<>();
    private Process process;

    /**
     * @param connection the connection's name, for messages
     * @param port the local port, from {@link #freePort()}
     * @param startTimeout how long the command may take to open the port
     */
    public Tunnel(String connection, TunnelCommand command, int port, Duration startTimeout) {
        this.connection = connection;
        this.command = command;
        this.port = port;
        this.startTimeout = startTimeout;
    }

    public int port() {
        return port;
    }

    /** A port on 127.0.0.1 that nothing listens on right now. */
    public static int freePort() {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("no free local port", e);
        }
    }

    public synchronized boolean running() {
        return process != null && process.isAlive();
    }

    /**
     * Starts the command unless it is running, and waits until its port accepts connections.
     *
     * @throws TunnelException when it cannot start, exits, or does not open the port in time
     */
    public synchronized void ensureUp() throws TunnelException {
        if (process != null && process.isAlive()) {
            return;
        }
        if (process != null) {
            LOG.warn("The tunnel for connection '{}' stopped (exit code {}); starting it again.", connection,
                    process.exitValue());
            LIVE.remove(process);
            process = null;
        }
        if (accepts()) {
            // Something else listens on the port; the password must not go there.
            throw new TunnelException("local port " + port + " is already in use by another program", List.of());
        }
        List<String> argv = command.argv(port);
        Path program = findProgram(argv.get(0));
        argv.set(0, program.toString());
        synchronized (output) {
            output.clear();
        }
        Process started;
        try {
            // stdin is closed and stdout is read here: the MCP protocol owns this process's streams.
            started = new ProcessBuilder(argv).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new TunnelException("the tunnel command could not start (" + e.getMessage() + ")", List.of());
        }
        LIVE.add(started);
        try {
            started.getOutputStream().close();
        } catch (IOException e) {
            // Nothing to do: the command does not read its input.
        }
        Thread reader = new Thread(() -> drain(started), "tunnel-" + connection);
        reader.setDaemon(true);
        reader.start();
        long deadline = System.nanoTime() + startTimeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!started.isAlive()) {
                LIVE.remove(started);
                joinQuietly(reader);
                List<String> lines = lastOutput();
                LOG.warn("The tunnel for connection '{}' exited with code {}:{}", connection, started.exitValue(),
                        lines.isEmpty() ? " (no output)" : "\n  " + String.join("\n  ", lines));
                throw new TunnelException("the tunnel command exited with code " + started.exitValue(), lines);
            }
            if (accepts()) {
                process = started;
                LOG.info("Tunnel for connection '{}' is up on local port {}.", connection, port);
                return;
            }
            sleep(100);
        }
        kill(started);
        LIVE.remove(started);
        List<String> lines = lastOutput();
        LOG.warn("The tunnel for connection '{}' did not open local port {} within {} s:{}", connection, port,
                startTimeout.toSeconds(), lines.isEmpty() ? " (no output)" : "\n  " + String.join("\n  ", lines));
        throw new TunnelException("the tunnel did not open its local port within " + startTimeout.toSeconds()
                + " seconds", lines);
    }

    /** Stops the command if it runs. The next {@link #ensureUp} starts it again. */
    public synchronized void stop() {
        if (process != null) {
            kill(process);
            LIVE.remove(process);
            process = null;
            LOG.info("Tunnel for connection '{}' stopped.", connection);
        }
    }

    @Override
    public void close() {
        stop();
    }

    /** The last lines the command printed, for the user (never the agent). */
    public List<String> lastOutput() {
        synchronized (output) {
            return List.copyOf(output);
        }
    }

    private boolean accepts() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void drain(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                LOG.debug("tunnel {}: {}", connection, line);
                synchronized (output) {
                    if (output.size() == OUTPUT_LINES) {
                        output.removeFirst();
                    }
                    output.addLast(line.length() > 300 ? line.substring(0, 300) + "..." : line);
                }
            }
        } catch (IOException e) {
            // The process ended.
        }
    }

    /** Stops the process and anything it started (kubectl credential plugins, ssh's ProxyJump). */
    private static void kill(Process p) {
        List<ProcessHandle> children = p.descendants().toList();
        p.destroy();
        children.forEach(ProcessHandle::destroy);
        try {
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                children.forEach(ProcessHandle::destroyForcibly);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }

    /**
     * Finds the program on PATH, then in the usual install folders. Relative PATH entries are skipped,
     * so a file in the current folder never stands in for kubectl.
     */
    /** Where {@code name} is on PATH or in the usual install folders, or {@code null}. */
    public static Path which(String name) {
        try {
            return findProgram(name);
        } catch (TunnelException e) {
            return null;
        }
    }

    static Path findProgram(String name) throws TunnelException {
        if (name.contains("/") || name.contains("\\")) {
            Path p = Paths.expandHome(name);
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return p;
            }
            throw new TunnelException(name + " does not exist or cannot be run", List.of());
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        List<String> suffixes = new ArrayList<>(List.of(""));
        if (windows) {
            String pathext = System.getenv().getOrDefault("PATHEXT", ".COM;.EXE;.BAT;.CMD");
            for (String ext : pathext.split(";")) {
                if (!ext.isBlank()) {
                    suffixes.add(ext.toLowerCase(Locale.ROOT));
                }
            }
        }
        Set<String> dirs = new LinkedHashSet<>();
        String path = System.getenv("PATH");
        if (path != null) {
            dirs.addAll(List.of(path.split(File.pathSeparator)));
        }
        if (!windows) {
            dirs.addAll(EXTRA_DIRS);
        }
        for (String dir : dirs) {
            if (dir.isBlank()) {
                continue;
            }
            Path d = Paths.expandHome(dir);
            if (!d.isAbsolute()) {
                continue;
            }
            for (String suffix : suffixes) {
                Path candidate = d.resolve(name + suffix);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            }
        }
        throw new TunnelException(name + " was not found on PATH" + (windows ? "" : " or in "
                + String.join(", ", EXTRA_DIRS.subList(0, 4))) + "; give its full path in the tunnel command",
                List.of());
    }

    private static void sleep(long millis) throws TunnelException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TunnelException("interrupted while starting the tunnel", List.of());
        }
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Why a tunnel did not come up. The message is safe for the agent; {@link #output} is for the user only. */
    public static final class TunnelException extends Exception {

        private final List<String> output;

        public TunnelException(String message, List<String> output) {
            super(message);
            this.output = List.copyOf(output);
        }

        /** The command's last lines. They may name hosts, so they go to the user, never the agent. */
        public List<String> output() {
            return output;
        }
    }
}
