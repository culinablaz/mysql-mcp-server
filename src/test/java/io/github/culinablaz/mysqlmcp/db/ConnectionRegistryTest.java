package io.github.culinablaz.mysqlmcp.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.mysqlmcp.config.ConfigLoader;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.ServerConfig;
import io.github.culinablaz.mysqlmcp.sql.StatementClassifier;

/** Swapping in a changed config while the server runs. Nothing here connects to a database. */
class ConnectionRegistryTest {

    @TempDir
    Path dir;

    private final SecretResolver secrets = new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { });
    private final StatementClassifier classifier = new StatementClassifier();
    private ConnectionRegistry registry;

    private ServerConfig config(String yaml) throws Exception {
        return new ConfigLoader(w -> { }).parse(yaml, dir.resolve("config.yaml"));
    }

    @AfterEach
    void close() {
        if (registry != null) {
            registry.close();
        }
    }

    @Test
    void startingTheServerDoesNotStartTunnels() throws Exception {
        registry = ConnectionRegistry.open(config("""
                connections:
                  k8s: {tunnel: "%s", user: u}
                """.formatted(FakeTunnel.command("127.0.0.1", 1, "fail").replace("\"", "\\\""))), secrets, classifier);

        assertThat(registry.probeAll(Duration.ofSeconds(5), false)).isEmpty();
        assertThat(registry.get("k8s").tunnel().running()).isFalse();
        assertThat(registry.get("k8s").grantState()).isEqualTo(ProfileRuntime.GrantState.UNCHECKED);
    }

    @Test
    void aTunnelThatDoesNotStartTellsTheAgentWhyButNotItsOutput() throws Exception {
        registry = ConnectionRegistry.open(config("""
                connections:
                  k8s: {tunnel: "%s", user: u}
                """.formatted(FakeTunnel.command("127.0.0.1", 1, "fail").replace("\"", "\\\""))), secrets, classifier);
        ProfileRuntime runtime = registry.get("k8s");

        assertThatThrownBy(runtime::borrow).isInstanceOfSatisfying(java.sql.SQLException.class, e ->
                assertThat(ErrorMessages.describe(e, runtime.profile()))
                        .isEqualTo("The tunnel for connection 'k8s' did not start: the tunnel command exited with code "
                                + "3. The user can see its output with Test on the setup page (open_setup)."));
        // --check starts tunnels and reports the same.
        assertThat(registry.probeAll(Duration.ofSeconds(20), true)).isEmpty();
        assertThat(runtime.grantState()).isEqualTo(ProfileRuntime.GrantState.UNCHECKED);
    }

    @Test
    void unchangedConnectionsKeepTheirPools() throws Exception {
        registry = ConnectionRegistry.open(config("""
                connections:
                  a: {host: h, user: u, password: p1}
                  b: {host: h, user: u}
                """), secrets, classifier);
        ProfileRuntime a = registry.get("a");
        ProfileRuntime b = registry.get("b");

        ConnectionRegistry.Update update = registry.update(config("""
                connections:
                  a: {host: h, user: u, password: p1}
                  b: {host: h2, user: u}
                  c: {host: h, user: u, access: read-write}
                """), secrets, classifier);

        assertThat(registry.get("a")).isSameAs(a);
        assertThat(registry.get("b")).isNotSameAs(b);
        assertThat(update.added()).extracting(ProfileRuntime::name).containsExactly("b", "c");
        assertThat(update.removed()).isEmpty();
        assertThat(registry.all()).extracting(ProfileRuntime::name).containsExactly("a", "b", "c");

        update = registry.update(config("connections: {c: {host: h, user: u, access: read-write}}"), secrets, classifier);
        assertThat(update.removed()).containsExactly("a", "b");
        assertThat(update.added()).isEmpty();
        assertThatThrownBy(() -> registry.get("a")).hasMessageContaining("Unknown connection 'a'");
    }

    @Test
    void aChangedPasswordFileReplacesThePool() throws Exception {
        Path secret = dir.resolve("pw");
        Files.writeString(secret, "one");
        String yaml = "connections: {a: {host: h, user: u, password: 'file:" + secret + "'}}";
        registry = ConnectionRegistry.open(config(yaml), secrets, classifier);
        ProfileRuntime first = registry.get("a");

        assertThat(registry.update(config(yaml), secrets, classifier).changed()).isFalse();
        assertThat(registry.get("a")).isSameAs(first);

        Files.writeString(secret, "two");
        assertThat(registry.update(config(yaml), secrets, classifier).added()).extracting(ProfileRuntime::name)
                .containsExactly("a");
        assertThat(registry.get("a")).isNotSameAs(first);
    }

    @Test
    void aPasswordThatCannotBeReadLeavesTheConnectionOut() throws Exception {
        registry = ConnectionRegistry.open(config("connections: {a: {host: h, user: u}}"), secrets, classifier);

        ConnectionRegistry.Update update = registry.update(config("""
                connections:
                  a: {host: h, user: u, password: '${env:NOT_SET_ANYWHERE}'}
                """), secrets, classifier);

        assertThat(update.failed()).containsOnlyKeys("a");
        assertThat(update.failed().get("a")).contains("NOT_SET_ANYWHERE").contains("not set");
        assertThat(update.removed()).containsExactly("a");
        assertThatThrownBy(() -> registry.get("a")).isInstanceOf(ConnectionUnavailableException.class);
    }

    @Test
    void withoutConnectionsTheAgentIsPointedAtTheSetupPage() {
        registry = new ConnectionRegistry(List.of());
        assertThatThrownBy(() -> registry.get("staging")).hasMessageContaining("open_setup");
    }
}
