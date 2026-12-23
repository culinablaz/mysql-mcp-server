package io.github.culinablaz.safersqlmcp.dialect.mysql;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import com.mysql.cj.jdbc.JdbcConnection;

import io.github.culinablaz.safersqlmcp.config.Limits;

/**
 * Re-applies session settings every time a connection is taken from the pool, so nothing one
 * call changes can carry into the next. The statement policy already rejects SET; this is the
 * second line.
 */
final class SessionGuard {

    private SessionGuard() {
    }

    /**
     * Ends any transaction left open, then sets the time limits, {@code sql_safe_updates}, the collation and
     * the session's transaction access mode. {@code sql_select_limit} is left to Connector/J, which
     * tracks it for {@code setMaxRows}.
     *
     * @param timeLimit the session assignment that limits statement run time, or {@code null} when the server
     *     has none (the JDBC query timeout still applies)
     */
    static void apply(Connection connection, Limits limits, boolean readOnly, String timeLimit) throws SQLException {
        try (Statement s = connection.createStatement()) {
            if (inTransaction(connection)) {
                s.execute("ROLLBACK");
            }
            s.execute("SET SESSION " + (timeLimit == null ? "" : timeLimit + ", ")
                    + "innodb_lock_wait_timeout = " + limits.lockWaitTimeoutSeconds()
                    + ", lock_wait_timeout = " + limits.lockWaitTimeoutSeconds()
                    + ", sql_safe_updates = 1"
                    // A converted value, such as CAST(id AS CHAR), takes the connection's collation, and comparing
                    // it with a column in another collation fails with error 1267. Connector/J picks a collation
                    // by server version, so use the database's own, which its columns normally have. Only
                    // for utf8mb4: another character set here would lose characters in the statement's text.
                    + ", collation_connection = IF(@@character_set_database = 'utf8mb4', @@collation_database, "
                    + "@@collation_connection)");
            // Sent explicitly instead of trusting setReadOnly(): Connector/J reads MariaDB 10.x as
            // version 5.5.5 and then never tells the server. DDL commits the current transaction
            // implicitly, so this session-level flag is what keeps DROP or TRUNCATE out of reads.
            s.execute(readOnly ? "SET SESSION TRANSACTION READ ONLY" : "SET SESSION TRANSACTION READ WRITE");
        }
        if (!connection.getAutoCommit()) {
            connection.setAutoCommit(true);
        }
        // Also mark the connection read-only in the driver, which then refuses some writes itself.
        connection.setReadOnly(readOnly);
    }

    /** Whether the server reported an open transaction on this connection; unknown counts as yes. */
    static boolean inTransaction(Connection connection) {
        try {
            return connection.unwrap(JdbcConnection.class).getSession().getServerSession().inTransactionOnServer();
        } catch (SQLException | RuntimeException e) {
            return true;
        }
    }
}
