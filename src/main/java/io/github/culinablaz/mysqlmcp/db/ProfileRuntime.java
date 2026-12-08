package io.github.culinablaz.mysqlmcp.db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zaxxer.hikari.HikariDataSource;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;

/**
 * A connection profile at runtime: its pool, its SQL policy, and the result of the startup
 * probe (server version and grant check).
 */
public final class ProfileRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileRuntime.class);

    /** Outcome of the grant check. */
    public enum GrantState {
        /** Not checked yet (the database was unreachable, or no call has been made). */
        UNCHECKED,
        /** Checked; read-only profiles have no write privileges, or only a warning was logged. */
        VERIFIED,
        /** A read-only profile with {@code requireReadOnlyGrants} whose account can write. */
        BLOCKED
    }

    private final ConnectionProfile profile;
    private final HikariDataSource dataSource;
    private final SqlPolicy policy;
    private volatile String serverVersion;
    private volatile ServerFlavor flavor = ServerFlavor.MYSQL;
    private volatile GrantState grantState = GrantState.UNCHECKED;
    private volatile String blockedReason;

    public ProfileRuntime(ConnectionProfile profile, HikariDataSource dataSource, SqlPolicy policy) {
        this.profile = profile;
        this.dataSource = dataSource;
        this.policy = policy;
    }

    public ConnectionProfile profile() {
        return profile;
    }

    public SqlPolicy policy() {
        return policy;
    }

    public String name() {
        return profile.name();
    }

    /** Server version from the last successful probe, or {@code null}. */
    public String serverVersion() {
        return serverVersion;
    }

    public GrantState grantState() {
        return grantState;
    }

    /** MySQL or MariaDB. Probes the server first if no connection has been made yet. */
    public ServerFlavor flavor() throws SQLException {
        if (grantState == GrantState.UNCHECKED) {
            probe();
        }
        return flavor;
    }

    /**
     * Takes a connection from the pool. The first call for a profile that has not been verified
     * runs the probe first, so a read-only profile is never used before its grants are checked.
     */
    public Connection borrow() throws SQLException, ConnectionUnavailableException {
        if (grantState == GrantState.UNCHECKED) {
            probe();
        }
        if (grantState == GrantState.BLOCKED) {
            throw new ConnectionUnavailableException(blockedReason);
        }
        return dataSource.getConnection();
    }

    /**
     * Connects, reads the server version and, for read-only profiles, checks the grants. Safe to
     * call more than once.
     *
     * @throws SQLException when the database cannot be reached
     */
    public synchronized void probe() throws SQLException {
        if (grantState != GrantState.UNCHECKED) {
            return;
        }
        // Connect directly rather than through the pool: the pool retries a refused login until
        // its timeout, while a direct connection reports "access denied" at once.
        try (Connection c = directConnection()) {
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT VERSION()")) {
                serverVersion = rs.next() ? rs.getString(1) : null;
            }
            flavor = ServerFlavor.fromVersion(serverVersion);
            if (profile.access() == AccessLevel.READ_ONLY) {
                applyGrantReport(GrantChecker.check(c, flavor));
            } else {
                grantState = GrantState.VERIFIED;
            }
        }
    }

    private void applyGrantReport(GrantReport report) {
        if (!report.extraPrivileges().isEmpty()) {
            LOG.warn("Connection '{}' is read-only, but its database account also has {}. A read-only account only "
                    + "needs SELECT (and SHOW VIEW).", profile.name(), String.join(", ", report.extraPrivileges()));
        }
        if (report.canWrite()) {
            String privileges = String.join(", ", report.writePrivileges());
            if (profile.requireReadOnlyGrants()) {
                blockedReason = "Connection '" + profile.name() + "' is disabled: it is configured read-only with "
                        + "requireReadOnlyGrants, but its database account has write privileges (" + privileges + ").";
                grantState = GrantState.BLOCKED;
                LOG.error(blockedReason);
                return;
            }
            LOG.warn("Connection '{}' is read-only, but its database account can write ({}). The server still blocks "
                    + "writes, but the grants are the real boundary: use an account with SELECT only, or set "
                    + "requireReadOnlyGrants: true to refuse this profile.", profile.name(), privileges);
        }
        grantState = GrantState.VERIFIED;
    }

    /** Reason the profile is disabled, or {@code null}. */
    public String blockedReason() {
        return blockedReason;
    }

    private Connection directConnection() throws SQLException {
        Properties props = new Properties();
        props.putAll(dataSource.getDataSourceProperties());
        props.setProperty("user", dataSource.getUsername());
        if (dataSource.getPassword() != null) {
            props.setProperty("password", dataSource.getPassword());
        }
        Connection c = new com.mysql.cj.jdbc.Driver().connect(dataSource.getJdbcUrl(), props);
        if (c == null) {
            throw new SQLException("the MySQL driver did not accept the connection URL");
        }
        return c;
    }

    /** Removes a connection whose state is uncertain (for example, a failed ROLLBACK) from the pool. */
    public void evict(Connection connection) {
        dataSource.evictConnection(connection);
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
