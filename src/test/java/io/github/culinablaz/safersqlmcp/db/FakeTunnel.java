package io.github.culinablaz.safersqlmcp.db;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A stand-in for {@code kubectl port-forward} in tests: listens on 127.0.0.1:{@code localPort} and
 * relays each connection to {@code host:port}. Modes: {@code fail} prints two lines and exits with
 * code 3; {@code silent} prints a line and never opens the port.
 */
public final class FakeTunnel {

    private FakeTunnel() {
    }

    public static void main(String[] args) throws Exception {
        int localPort = Integer.parseInt(args[0]);
        String host = args[1];
        int port = Integer.parseInt(args[2]);
        String mode = args.length > 3 ? args[3] : "relay";
        switch (mode) {
            case "fail" -> {
                System.out.println("error: pods \"mysql-0\" is forbidden");
                System.err.println("unable to forward port");
                System.exit(3);
            }
            case "silent" -> {
                System.out.println("waiting for the pod");
                Thread.sleep(Long.MAX_VALUE);
            }
            default -> relay(localPort, host, port);
        }
    }

    private static void relay(int localPort, String host, int port) throws IOException {
        try (ServerSocket server = new ServerSocket(localPort, 50, InetAddress.getLoopbackAddress())) {
            System.out.println("Forwarding from 127.0.0.1:" + localPort + " -> " + port);
            while (true) {
                Socket in = server.accept();
                Socket out = new Socket(host, port);
                pipe(in, out);
                pipe(out, in);
            }
        }
    }

    private static void pipe(Socket from, Socket to) {
        Thread t = new Thread(() -> {
            try (InputStream i = from.getInputStream(); OutputStream o = to.getOutputStream()) {
                i.transferTo(o);
            } catch (IOException e) {
                // One side closed.
            } finally {
                close(from);
                close(to);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void close(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // Already closed.
        }
    }

    /** The tunnel command that runs this class with the current Java, relaying to {@code host:port}. */
    public static String command(String host, int port, String... mode) {
        List<String> words = new ArrayList<>();
        words.add(ProcessHandle.current().info().command().orElse("java"));
        words.add("-cp");
        try {
            words.add(Path.of(FakeTunnel.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toString());
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        words.add(FakeTunnel.class.getName());
        words.add("{port}");
        words.add(host);
        words.add(Integer.toString(port));
        words.addAll(List.of(mode));
        return String.join(" ", words.stream().map(w -> "\"" + w + "\"").toList());
    }
}
