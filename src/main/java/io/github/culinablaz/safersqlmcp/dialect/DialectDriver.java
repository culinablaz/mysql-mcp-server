package io.github.culinablaz.safersqlmcp.dialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;

/**
 * One family of databases (MySQL and MariaDB share one): how to connect, how to tell which server answered,
 * and the safety engine for its SQL. A connection's {@code type} picks the driver; the driver's
 * {@link #identify probe} then reads the product and version, and {@link #attach} binds the driver to that
 * server, with the flags its quirk table sets for it.
 *
 * <p>Drivers are listed in {@code META-INF/services} and found with {@link java.util.ServiceLoader}; all of
 * them ship in the jar. There are no third-party drivers: a driver decides what an agent can reach.
 *
 * <p>A driver must fail closed. When its lexer and parser disagree, or a statement uses something it does
 * not know, the statement is rejected.
 */
public interface DialectDriver {

    /** The config's {@code type} for this driver, lowercase ({@code mysql}). */
    String type();

    /** Other {@code type} values that mean this driver ({@code mariadb}). */
    default Set<String> aliases() {
        return Set.of();
    }

    /** The port the database listens on when the config gives none. */
    int defaultPort();

    /** The JDBC URL for the profile on {@code port}, written by the server: no part of it comes from the config as text. */
    String jdbcUrl(ConnectionProfile profile, int port);

    /** The JDBC driver class, for the pool. */
    String jdbcDriverClass();

    /**
     * JDBC driver settings set on every connection, whatever the profile says: one statement per call, no
     * client-side file access, and so on. The config can never set these.
     */
    Map<String, String> forcedProperties(ConnectionProfile profile);

    /**
     * Whether a profile's {@code database} is one of the schemas the {@code schemas} list names (MySQL, where they
     * are the same thing) rather than a database that holds schemas (PostgreSQL).
     */
    default boolean databaseIsSchema() {
        return true;
    }

    /**
     * Why this driver cannot serve {@code profile} as configured, as a phrase that follows the profile's path in
     * the config error ({@code "needs a database"}), or {@code null} when it can.
     */
    default String unsupported(ConnectionProfile profile) {
        return null;
    }

    /** A connection outside any pool, with {@link #forcedProperties}; {@code properties} carries user and password. */
    Connection connect(String url, Properties properties) throws SQLException;

    /** Reads which product and version answered on {@code connection}. */
    ServerIdentity identify(Connection connection) throws SQLException;

    /** This driver bound to an identified server. */
    ServerDialect attach(ServerIdentity server);

    /** The statement policy (classifier, data reach, masks) for a profile of this type. */
    SqlPolicy policy(ConnectionProfile profile);

    /** Whether {@code e} says the statement ran past the server's time limit. */
    boolean isTimeout(SQLException e);

    /**
     * A clearer message for an error code the agent can act on (safe-update refusals, a rejected login), or
     * {@code null} to use the driver's own message, scrubbed.
     */
    String knownError(SQLException e, ConnectionProfile profile);

    /** A short reason for a failed login or a missing database ({@code access denied}), or {@code null}. */
    String loginProblem(SQLException e);
}
