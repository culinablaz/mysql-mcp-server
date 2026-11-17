package io.github.culinablaz.mysqlmcp.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import com.mysql.cj.jdbc.JdbcConnection;

import io.github.culinablaz.mysqlmcp.config.Limits;

/**
 * Re-applies session settings every time a connection is taken from the pool, so nothing one
 * call changes can carry into the next. The statement policy already rejects SET; this is the
 * second line.
 */
public final class SessionGuard {

    private SessionGuard() {
    }

    /**
     * Ends any transaction left open, then sets time limits, {@code sql_safe_updates} and the
     * read-only flag. {@code sql_select_limit} is left to Connector/J, which tracks it for
     * {@code setMaxRows}.
     */
    public static void apply(Connection connection, Limits limits, boolean readOnly) throws SQLException {
        try (Statement s = connection.createStatement()) {
            if (inTransaction(connection)) {
                s.execute("ROLLBACK");
            }
            s.execute("SET SESSION max_execution_time = " + (limits.queryTimeoutSeconds() * 1000L)
                    + ", innodb_lock_wait_timeout = " + limits.lockWaitTimeoutSeconds()
                    + ", lock_wait_timeout = " + limits.lockWaitTimeoutSeconds()
                    + ", sql_safe_updates = 1");
        }
        if (!connection.getAutoCommit()) {
            connection.setAutoCommit(true);
        }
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
