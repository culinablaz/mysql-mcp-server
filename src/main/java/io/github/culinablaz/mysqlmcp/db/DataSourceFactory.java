package io.github.culinablaz.mysqlmcp.db;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;

/**
 * Builds one small HikariCP pool per profile. The server writes the JDBC URL itself and forces
 * the driver settings that matter for safety, so no profile can switch them on.
 */
public final class DataSourceFactory {

    private DataSourceFactory() {
    }

    public static HikariDataSource create(ConnectionProfile profile, String password) {
        return create(profile, password, profile.port());
    }

    /** A pool for {@code profile} that connects to {@code port} (a tunnel's local port) instead of the profile's. */
    public static HikariDataSource create(ConnectionProfile profile, String password, int port) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("mysql-" + profile.name());
        config.setDriverClassName("com.mysql.cj.jdbc.Driver");
        config.setJdbcUrl(jdbcUrl(profile, port));
        config.setUsername(profile.user());
        config.setPassword(password);
        forcedProperties(profile).forEach(config::addDataSourceProperty);
        config.setMaximumPoolSize(profile.poolSize());
        config.setMinimumIdle(0);
        config.setConnectionTimeout(Duration.ofSeconds(profile.connectTimeoutSeconds() + 5L).toMillis());
        config.setValidationTimeout(Duration.ofSeconds(Math.min(5, profile.connectTimeoutSeconds())).toMillis());
        config.setIdleTimeout(Duration.ofMinutes(5).toMillis());
        config.setMaxLifetime(Duration.ofMinutes(30).toMillis());
        // Do not connect while starting: a database that is down must not stop the server.
        config.setInitializationFailTimeout(-1);
        config.setAutoCommit(true);
        config.setRegisterMbeans(false);
        return new HikariDataSource(config);
    }

    /**
     * One connection outside any pool, with the same forced settings. Used to test a profile: a
     * pool retries a refused login until its timeout, while this reports it at once.
     */
    public static java.sql.Connection connectDirectly(ConnectionProfile profile, String password)
            throws java.sql.SQLException {
        return connectDirectly(profile, password, profile.port());
    }

    /** {@link #connectDirectly(ConnectionProfile, String)} to {@code port} instead of the profile's. */
    public static java.sql.Connection connectDirectly(ConnectionProfile profile, String password, int port)
            throws java.sql.SQLException {
        java.util.Properties props = new java.util.Properties();
        props.putAll(forcedProperties(profile));
        props.setProperty("user", profile.user());
        if (password != null) {
            props.setProperty("password", password);
        }
        java.sql.Connection c = new com.mysql.cj.jdbc.Driver().connect(jdbcUrl(profile, port), props);
        if (c == null) {
            throw new java.sql.SQLException("the MySQL driver did not accept the connection URL");
        }
        return c;
    }

    /** {@code jdbc:mysql://host:port/database}, with no URL parameters. */
    static String jdbcUrl(ConnectionProfile profile) {
        return jdbcUrl(profile, profile.port());
    }

    static String jdbcUrl(ConnectionProfile profile, int port) {
        String host = profile.host().indexOf(':') >= 0 && !profile.host().startsWith("[")
                ? "[" + profile.host() + "]"
                : profile.host();
        String database = profile.database() == null ? ""
                : URLEncoder.encode(profile.database(), StandardCharsets.UTF_8).replace("+", "%20");
        return "jdbc:mysql://" + host + ":" + port + "/" + database;
    }

    /** Connector/J settings applied to every connection, whatever the profile says. */
    static Map<String, String> forcedProperties(ConnectionProfile profile) {
        Map<String, String> p = new LinkedHashMap<>();
        // One statement per call, and no client-side file access. These are Connector/J's defaults,
        // set explicitly so a later default change or a URL edit cannot turn them on.
        p.put("allowMultiQueries", "false");
        p.put("allowLoadLocalInfile", "false");
        p.put("allowUrlInLocalInfile", "false");
        p.put("autoDeserialize", "false");
        // SessionGuard sends SET SESSION TRANSACTION READ ONLY/WRITE itself on every borrow (the driver
        // skips it on MariaDB 10.x), so the driver's own copy would only be a duplicate round trip.
        p.put("readOnlyPropagatesToServer", "false");
        p.put("sslMode", profile.sslMode().name());
        p.put("allowPublicKeyRetrieval", String.valueOf(profile.allowPublicKeyRetrieval()));
        p.put("characterEncoding", "UTF-8");
        p.put("connectTimeout", String.valueOf(profile.connectTimeoutSeconds() * 1000));
        // The JDBC query timeout ends long queries; this only catches a dead network.
        p.put("socketTimeout", String.valueOf((profile.limits().queryTimeoutSeconds() + 60) * 1000));
        p.put("tcpKeepAlive", "true");
        // Report TINYINT(1) and YEAR as the numbers they are.
        p.put("tinyInt1isBit", "false");
        p.put("yearIsDateType", "false");
        p.put("useServerPrepStmts", "false");
        p.put("logger", "Slf4JLogger");
        p.put("connectionAttributes", "program_name:mysql-mcp-server");
        return p;
    }
}
