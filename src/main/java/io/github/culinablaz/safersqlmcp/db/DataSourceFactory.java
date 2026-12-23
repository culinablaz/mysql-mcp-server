package io.github.culinablaz.safersqlmcp.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.dialect.DialectDriver;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;

/**
 * Builds one small HikariCP pool per profile. The profile's driver writes the JDBC URL and the
 * driver settings that matter for safety ({@link DialectDriver#forcedProperties}), so no profile
 * can switch them on.
 */
public final class DataSourceFactory {

    private DataSourceFactory() {
    }

    public static HikariDataSource create(ConnectionProfile profile, String password) {
        return create(profile, password, profile.port());
    }

    /** A pool for {@code profile} that connects to {@code port} (a tunnel's local port) instead of the profile's. */
    public static HikariDataSource create(ConnectionProfile profile, String password, int port) {
        DialectDriver driver = Dialects.of(profile);
        HikariConfig config = new HikariConfig();
        config.setPoolName(driver.type() + "-" + profile.name());
        config.setDriverClassName(driver.jdbcDriverClass());
        config.setJdbcUrl(driver.jdbcUrl(profile, port));
        config.setUsername(profile.user());
        config.setPassword(password);
        driver.forcedProperties(profile).forEach(config::addDataSourceProperty);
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
    public static Connection connectDirectly(ConnectionProfile profile, String password) throws SQLException {
        return connectDirectly(profile, password, profile.port());
    }

    /** {@link #connectDirectly(ConnectionProfile, String)} to {@code port} instead of the profile's. */
    public static Connection connectDirectly(ConnectionProfile profile, String password, int port)
            throws SQLException {
        DialectDriver driver = Dialects.of(profile);
        Properties props = new Properties();
        props.putAll(driver.forcedProperties(profile));
        props.setProperty("user", profile.user());
        if (password != null) {
            props.setProperty("password", password);
        }
        return driver.connect(driver.jdbcUrl(profile, port), props);
    }
}
