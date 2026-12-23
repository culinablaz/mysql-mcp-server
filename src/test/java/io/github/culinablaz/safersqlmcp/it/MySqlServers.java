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

import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;

/**
 * One container per image in the {@code it.mysql.images} system property (default MySQL 8.4 and
 * MariaDB 11.4; CI adds MySQL 8.0 and MariaDB 10.11), started side by side once per test JVM and
 * loaded with {@code it/fixture.sql}.
 * MariaDB images run through the same MySQL container class: they accept its MYSQL_* settings.
 */
public final class MySqlServers {

    public static final String ROOT_PASSWORD = "root_pw";
    /** One local server per flavor; CI runs all four with -Dit.mysql.images. */
    public static final String DEFAULT_IMAGES = "mysql:8.4,mariadb:11.4";
    private static final Map<String, CompletableFuture<Server>> SERVERS = new ConcurrentHashMap<>();

    private MySqlServers() {
    }

    /** A running server. {@link #toString()} is the image, which names parameterized tests. */
    public record Server(String image, MySQLContainer container) {

        public String host() {
            return container.getHost();
        }

        public int port() {
            return container.getMappedPort(3306);
        }

        /** A root connection with no default schema: qualify table names. */
        /** Whether this is a MariaDB image rather than MySQL. */
        public boolean mariadb() {
            return image.startsWith("mariadb");
        }

        /** The image tag, such as {@code 8.4} or {@code 11.4}. */
        public String tag() {
            return image.substring(image.indexOf(':') + 1);
        }

        public Connection root() throws SQLException {
            return DriverManager.getConnection("jdbc:mysql://" + host() + ":" + port()
                    + "/?allowPublicKeyRetrieval=true&sslMode=PREFERRED", "root", ROOT_PASSWORD);
        }

        /** A profile pointing at this server with the given account. */
        public TestProfiles.Builder profile(String name, String user, String password, AccessLevel access) {
            return TestProfiles.builder(name).host(host(), port()).database("app").user(user, password).access(access);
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
        return Arrays.stream(System.getProperty("it.mysql.images", DEFAULT_IMAGES).split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** All servers; they start side by side on first use. */
    public static Stream<Server> all() {
        List<CompletableFuture<Server>> starting = images().stream().map(MySqlServers::starting).toList();
        return starting.stream().map(MySqlServers::await);
    }

    public static Server server(String image) {
        return await(starting(image));
    }

    /** Started once per test JVM; a failed start stays failed. */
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
        MySQLContainer container = new MySQLContainer(DockerImageName.parse(image).asCompatibleSubstituteFor("mysql"))
                .withUsername("root")
                .withPassword(ROOT_PASSWORD)
                .withDatabaseName("bootstrap")
                // Statement digests for ServerOracleIT: on by default on MySQL, off on MariaDB.
                .withCommand("--performance-schema=ON")
                // Data in memory: the server initializes and loads the fixture much faster.
                .withTmpFs(Map.of("/var/lib/mysql", "rw"));
        container.start();
        Runtime.getRuntime().addShutdownHook(new Thread(container::stop));
        Server server = new Server(image, container);
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            for (String statement : fixtureStatements()) {
                s.execute(statement);
            }
            s.execute(server.mariadb()
                    ? "SET DEFAULT ROLE writer_role FOR 'role_ro'@'%'"
                    : "SET DEFAULT ROLE 'writer_role' TO 'role_ro'@'%'");
        } catch (SQLException | IOException e) {
            container.stop();
            throw new IllegalStateException("Loading the fixture into " + image + " failed", e);
        }
        return server;
    }

    private static List<String> fixtureStatements() throws IOException {
        try (InputStream in = MySqlServers.class.getResourceAsStream("/it/fixture.sql")) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return Arrays.stream(text.split(";\\s*\\n"))
                    .map(s -> s.lines().filter(l -> !l.strip().startsWith("--")).reduce("", (a, b) -> a + "\n" + b).strip())
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
    }
}
