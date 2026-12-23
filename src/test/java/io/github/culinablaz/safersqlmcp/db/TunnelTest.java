package io.github.culinablaz.safersqlmcp.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.config.TunnelCommand;

class TunnelTest {

    private ServerSocket echo;
    private Thread echoThread;

    @BeforeEach
    void startEcho() throws IOException {
        echo = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        echoThread = new Thread(() -> {
            while (!echo.isClosed()) {
                try (Socket s = echo.accept(); InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
                    out.write(in.readNBytes(5));
                } catch (IOException e) {
                    // Closed.
                }
            }
        });
        echoThread.setDaemon(true);
        echoThread.start();
    }

    @AfterEach
    void stopEcho() throws IOException {
        echo.close();
    }

    private Tunnel tunnel(String... mode) {
        return new Tunnel("test", TunnelCommand.parse(FakeTunnel.command("127.0.0.1", echo.getLocalPort(), mode)),
                Tunnel.freePort(), Duration.ofSeconds(20));
    }

    private static String roundTrip(int port) throws IOException {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            s.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
            return new String(s.getInputStream().readNBytes(5), StandardCharsets.UTF_8);
        }
    }

    private static boolean accepts(int port) {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void startsOnceAndRelays() throws Exception {
        try (Tunnel t = tunnel()) {
            assertFalse(t.running());
            t.ensureUp();
            assertTrue(t.running());
            assertEquals("hello", roundTrip(t.port()));
            long children = ProcessHandle.current().children().count();
            t.ensureUp();
            assertEquals(children, ProcessHandle.current().children().count(), "a running tunnel is reused");
            t.stop();
            assertFalse(t.running());
            assertFalse(accepts(t.port()));
        }
    }

    @Test
    void startsAgainOnTheSamePortAfterItDied() throws Exception {
        try (Tunnel t = tunnel()) {
            t.ensureUp();
            int port = t.port();
            for (ProcessHandle child : ProcessHandle.current().children().toList()) {
                if (child.info().commandLine().orElse("").contains(FakeTunnel.class.getName())) {
                    child.destroyForcibly();
                    child.onExit().get();
                }
            }
            assertFalse(t.running());
            t.ensureUp();
            assertTrue(t.running());
            assertEquals(port, t.port());
            assertEquals("hello", roundTrip(port));
        }
    }

    @Test
    void reportsAnExitWithTheOutputForTheUserOnly() {
        try (Tunnel t = tunnel("fail")) {
            Tunnel.TunnelException e = assertThrows(Tunnel.TunnelException.class, t::ensureUp);
            assertEquals("the tunnel command exited with code 3", e.getMessage());
            assertTrue(e.output().contains("error: pods \"mysql-0\" is forbidden"), e.output().toString());
            assertTrue(e.output().contains("unable to forward port"), e.output().toString());
            assertFalse(e.getMessage().contains("mysql-0"), "the output stays out of the message");
            assertFalse(t.running());
        }
    }

    @Test
    void givesUpWhenThePortNeverOpensAndStopsTheCommand() throws Exception {
        Tunnel t = new Tunnel("test", TunnelCommand.parse(FakeTunnel.command("127.0.0.1", echo.getLocalPort(),
                "silent")), Tunnel.freePort(), Duration.ofSeconds(3));
        Tunnel.TunnelException e = assertThrows(Tunnel.TunnelException.class, t::ensureUp);
        assertEquals("the tunnel did not open its local port within 3 seconds", e.getMessage());
        assertTrue(e.output().contains("waiting for the pod"), e.output().toString());
        assertFalse(t.running());
        Thread.sleep(500);
        // Other test classes run their own tunnels in this JVM at the same time: look for this one's port only.
        String own = FakeTunnel.class.getName() + " " + t.port() + " ";
        assertTrue(ProcessHandle.current().children()
                .noneMatch(p -> p.info().commandLine().orElse("").contains(own)), "the command was stopped");
    }

    @Test
    void refusesAPortSomethingElseListensOn() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Tunnel t = new Tunnel("test", TunnelCommand.parse(FakeTunnel.command("127.0.0.1", echo.getLocalPort())),
                    other.getLocalPort(), Duration.ofSeconds(5));
            Tunnel.TunnelException e = assertThrows(Tunnel.TunnelException.class, t::ensureUp);
            assertTrue(e.getMessage().contains("already in use"), e.getMessage());
            assertFalse(t.running());
        }
    }

    @Test
    void saysWhenTheProgramIsMissing() {
        Tunnel t = new Tunnel("test", TunnelCommand.parse("no-such-tunnel-program-xyz {port}"), Tunnel.freePort(),
                Duration.ofSeconds(5));
        Tunnel.TunnelException e = assertThrows(Tunnel.TunnelException.class, t::ensureUp);
        assertTrue(e.getMessage().startsWith("no-such-tunnel-program-xyz was not found on PATH"), e.getMessage());
    }

    @Test
    void neverUsesAProgramFromARelativePathEntry() {
        assertThrows(Tunnel.TunnelException.class, () -> Tunnel.findProgram("pom.xml"));
    }
}
