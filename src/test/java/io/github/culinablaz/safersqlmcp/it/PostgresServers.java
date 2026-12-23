package io.github.culinablaz.safersqlmcp.it;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;

/**
 * One PostgreSQL container per image in the {@code it.postgres.images} system property (default PostgreSQL 18;
 * CI adds 15), started once per test JVM and loaded with {@code it/postgres-fixture.sql}.
 */
public final class PostgresServers {

    public static final String SUPERUSER_PASSWORD = "postgres_pw";
    public static final String DEFAULT_IMAGES = "postgres:18";
    private static final Map<String, CompletableFuture<Server>> SERVERS = new ConcurrentHashMap<>();

    private PostgresServers() {
    }

    /** A running server. {@link #toString()} is the image, which names parameterized tests. */
    public record Server(String image, PostgreSQLContainer container) {

        public String host() {
            return container.getHost();
        }

        public int port() {
            return container.getMappedPort(5432);
        }

        /** The major version, from the image tag. */
        public int major() {
            String tag = image.substring(image.indexOf(':') + 1);
            return Integer.parseInt(tag.split("[.-]")[0]);
        }

        public Connection superuser() throws SQLException {
            return DriverManager.getConnection("jdbc:postgresql://" + host() + ":" + port() + "/app", "postgres",
                    SUPERUSER_PASSWORD);
        }

        public Connection as(String user, String password) throws SQLException {
            return DriverManager.getConnection("jdbc:postgresql://" + host() + ":" + port() + "/app", user, password);
        }

        /** A postgres profile pointing at this server's {@code app} database with the given account. */
        public TestProfiles.Builder profile(String name, String user, String password) {
            return TestProfiles.builder(name).type("postgres").host(host(), port()).database("app")
                    .user(user, password).access(AccessLevel.READ_ONLY);
        }

        public ProfileRuntime runtime(ConnectionProfile profile, String password) {
            return ProfileRuntime.open(profile, password);
        }

        @Override
        public String toString() {
            return image;
        }
    }

    public static List<String> images() {
        return Arrays.stream(System.getProperty("it.postgres.images", DEFAULT_IMAGES).split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** All servers; they start side by side on first use. */
    public static Stream<Server> all() {
        List<CompletableFuture<Server>> starting = images().stream().map(PostgresServers::starting).toList();
        return starting.stream().map(PostgresServers::await);
    }

    private static CompletableFuture<Server> starting(String image) {
        return SERVERS.computeIfAbsent(image, i -> CompletableFuture.supplyAsync(() -> start(i),
                task -> Thread.ofPlatform().daemon().name("start-" + i).start(task)));
    }

    private static Server await(CompletableFuture<Server> server) {
        try {
            return server.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException r ? r : e;
        }
    }

    private static Server start(String image) {
        @SuppressWarnings("resource")
        PostgreSQLContainer container = new PostgreSQLContainer(DockerImageName.parse(image)
                .asCompatibleSubstituteFor("postgres"))
                .withUsername("postgres")
                .withPassword(SUPERUSER_PASSWORD)
                .withDatabaseName("app")
                .withTmpFs(Map.of("/var/lib/postgresql", "rw"));
        container.start();
        Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        Server server = new Server(image, container);
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            for (String statement : fixtureStatements()) {
                s.execute(statement);
            }
        } catch (SQLException | IOException e) {
            container.stop();
            throw new IllegalStateException("Loading the fixture into " + image + " failed", e);
        }
        return server;
    }

    private static List<String> fixtureStatements() throws IOException {
        try (InputStream in = PostgresServers.class.getResourceAsStream("/it/postgres-fixture.sql")) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return Arrays.stream(text.split(";\\s*\\n"))
                    .map(s -> s.lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).strip())
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
    }
}
