package io.github.culinablaz.mysqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.db.FakeTunnel;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.it.MySqlServers.Server;
import io.github.culinablaz.mysqlmcp.sql.StatementClassifier;

/** Connections through a tunnel command: started on first use, again after it dies, stopped when idle. */
@Testcontainers(disabledWithoutDocker = true)
class TunnelIT {

    static Stream<Server> servers() {
        return MySqlServers.all();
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void queriesGoThroughTheTunnelWhichStartsAgainAfterItDies(Server server) throws Exception {
        try (ProfileRuntime runtime = server.runtime(profile(server, "k8s"), "ro_pw")) {
            assertThat(runtime.tunnel().running()).as("not started before the first use").isFalse();
            int customers = count(runtime);
            assertThat(customers).isPositive();
            assertThat(runtime.tunnel().running()).isTrue();
            assertThat(runtime.flavor().name()).isEqualTo(server.mariadb() ? "MARIADB" : "MYSQL");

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

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void anIdleTunnelStopsAndStartsAgainWhenNeeded(Server server) throws Exception {
        try (ProfileRuntime runtime = ProfileRuntime.open(profile(server, "idle"), "ro_pw", new StatementClassifier(),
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
