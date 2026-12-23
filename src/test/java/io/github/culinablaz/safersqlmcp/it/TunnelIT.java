package io.github.culinablaz.safersqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.db.FakeTunnel;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.it.MySqlServers.Server;

/**
 * Connections through a tunnel command: started on first use, again after it dies, stopped when idle.
 * The tunnel only relays bytes and does nothing that depends on the server, so one server is enough.
 */
@Testcontainers(disabledWithoutDocker = true)
class TunnelIT {

    private static Server server() {
        return MySqlServers.server(MySqlServers.images().get(0));
    }

    private static ConnectionProfile profile(Server server, String name) {
        return server.profile(name, "mcp_ro", "ro_pw", AccessLevel.READ_ONLY)
                .tunnel(FakeTunnel.command(server.host(), server.port())).build();
    }

    private static int count(ProfileRuntime runtime) throws Exception {
        try (Connection c = runtime.borrow(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM app.customers")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void killTunnelProcesses() throws Exception {
        for (ProcessHandle child : ProcessHandle.current().children().toList()) {
            if (child.info().commandLine().orElse("").contains(FakeTunnel.class.getName())) {
                child.destroyForcibly();
                child.onExit().get();
            }
        }
    }

    @Test
    void queriesGoThroughTheTunnelWhichStartsAgainAfterItDies() throws Exception {
        Server server = server();
        try (ProfileRuntime runtime = server.runtime(profile(server, "k8s"), "ro_pw")) {
            assertThat(runtime.tunnel().running()).as("not started before the first use").isFalse();
            int customers = count(runtime);
            assertThat(customers).isPositive();
            assertThat(runtime.tunnel().running()).isTrue();
            assertThat(runtime.dialect().productName()).isEqualTo(server.mariadb() ? "MariaDB" : "MySQL");

            killTunnelProcesses();
            assertThat(runtime.tunnel().running()).isFalse();
            // The pooled connection died with the tunnel; the pool replaces it.
            assertThat(countAllowingOneBrokenConnection(runtime)).isEqualTo(customers);
            assertThat(runtime.tunnel().running()).isTrue();
        }
        assertThat(ProcessHandle.current().children()
                .noneMatch(p -> p.info().commandLine().orElse("").contains(FakeTunnel.class.getName())))
                .as("closing the connection stops its tunnel").isTrue();
    }

    @Test
    void anIdleTunnelStopsAndStartsAgainWhenNeeded() throws Exception {
        Server server = server();
        try (ProfileRuntime runtime = ProfileRuntime.open(profile(server, "idle"), "ro_pw",
                Duration.ofSeconds(2))) {
            int customers = count(runtime);
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (runtime.tunnel().running() && System.nanoTime() < deadline) {
                Thread.sleep(200);
            }
            assertThat(runtime.tunnel().running()).as("stopped after the idle time").isFalse();
            assertThat(count(runtime)).isEqualTo(customers);
            assertThat(runtime.tunnel().running()).isTrue();
        }
    }

    /** The pool may hand out one connection that died with the old tunnel before it notices. */
    private static int countAllowingOneBrokenConnection(ProfileRuntime runtime) throws Exception {
        try {
            return count(runtime);
        } catch (SQLException e) {
            return count(runtime);
        }
    }
}
