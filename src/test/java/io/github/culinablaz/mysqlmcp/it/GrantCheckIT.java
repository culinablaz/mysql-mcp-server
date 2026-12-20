package io.github.culinablaz.mysqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime.GrantState;
import io.github.culinablaz.mysqlmcp.db.ServerFlavor;
import io.github.culinablaz.mysqlmcp.it.MySqlServers.Server;

/** The startup grant self-check against real accounts and roles. */
@Testcontainers(disabledWithoutDocker = true)
class GrantCheckIT {

    static Stream<Server> servers() {
        return MySqlServers.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void selectOnlyAccountPasses(Server server) throws Exception {
        try (ProfileRuntime runtime = runtime(server, "mcp_ro", "ro_pw", true)) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.VERIFIED);
            assertThat(runtime.serverVersion()).contains(server.tag() + ".");
            assertThat(runtime.flavor()).isEqualTo(server.mariadb() ? ServerFlavor.MARIADB : ServerFlavor.MYSQL);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writeCapableAccountOnlyWarnsWhenTheCheckIsOff(Server server) throws Exception {
        try (ProfileRuntime runtime = runtime(server, "bad_ro", "bad_pw", false)) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.VERIFIED);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writeCapableAccountIsRefusedWhenReadOnlyGrantsAreRequired(Server server) throws Exception {
        try (ProfileRuntime runtime = runtime(server, "bad_ro", "bad_pw", true)) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.BLOCKED);
            assertThat(runtime.blockedReason()).contains("INSERT").doesNotContain("'bad_ro'", "@");
            assertThatThrownBy(runtime::borrow)
                    .isInstanceOf(ConnectionUnavailableException.class)
                    .hasMessageContaining("is disabled");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void connectionsThatMayWriteAreCheckedButNeverRefused(Server server) throws Exception {
        try (ProfileRuntime runtime = server.runtime(server.profile("rw", "bad_ro", "bad_pw", AccessLevel.READ_WRITE)
                .build(), "bad_pw")) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.VERIFIED);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void privilegesFromActiveRolesCount(Server server) throws Exception {
        try (ProfileRuntime runtime = runtime(server, "role_ro", "role_pw", true)) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.BLOCKED);
            assertThat(runtime.blockedReason()).contains("INSERT", "UPDATE");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void nonWritingExtrasOnlyWarn(Server server) throws Exception {
        try (ProfileRuntime runtime = runtime(server, "extra_ro", "extra_pw", true)) {
            runtime.probe();
            assertThat(runtime.grantState()).isEqualTo(GrantState.VERIFIED);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void startupProbeReportsBlockedProfilesAndKeepsGoodOnes(Server server) {
        try (ConnectionRegistry registry = new ConnectionRegistry(List.of(
                runtime(server, "mcp_ro", "ro_pw", true),
                runtime(server, "bad_ro", "bad_pw", true),
                runtime(server, "mcp_ro", "wrong-password", true)))) {
            List<ProfileRuntime> blocked = registry.probeAll(Duration.ofSeconds(30), false);
            assertThat(blocked).extracting(ProfileRuntime::name).containsExactly("bad_ro-true");
            assertThat(registry.all()).extracting(ProfileRuntime::grantState)
                    .containsExactly(GrantState.VERIFIED, GrantState.BLOCKED, GrantState.UNCHECKED);
        }
    }

    private static ProfileRuntime runtime(Server server, String user, String password, boolean require) {
        String name = user + "-" + require + (password.startsWith("wrong") ? "-wrong" : "");
        return server.runtime(server.profile(name, user, password, AccessLevel.READ_ONLY)
                .requireReadOnlyGrants(require).build(), password);
    }
}
