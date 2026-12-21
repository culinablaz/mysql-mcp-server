package io.github.culinablaz.mysqlmcp.dialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;

/**
 * A driver bound to one server it has identified ({@link DialectDriver#attach}): everything that depends on the
 * product and version goes through here, decided by the driver's quirk flags for that server.
 */
public interface ServerDialect {

    ServerIdentity identity();

    /** {@code MySQL}, {@code MariaDB}: the product's name for people. */
    String productName();

    /**
     * Resets a connection that was just taken from the pool, so nothing an earlier call changed carries over:
     * ends any open transaction, sets the time and lock limits and the session's read-only mode. Runs on every
     * borrow; the statement policy already rejects session changes, so this is the second line.
     */
    void resetSession(Connection connection, Limits limits, boolean readOnly) throws SQLException;

    /** The account's effective privileges, sorted into read-safe, extra, write-capable and risky. */
    GrantReport grants(Connection connection) throws SQLException;

    /** The schemas the account can see, without the server's own (system) schemas. */
    List<String> userSchemas(Connection connection) throws SQLException;

    /**
     * The names, lower-cased, that a bare {@code name(...)} on this connection can call besides the built-in
     * functions: the stored functions of its default schema that the account may run, and loadable functions
     * where the account can list them. A profile that limits what can be read refuses calls to them.
     */
    Set<String> storedFunctions(Connection connection) throws SQLException;

    /**
     * The statement that explains {@code sql}.
     *
     * @param format {@code tree} or {@code json}
     * @param analyze run the statement and report real timings
     * @throws IllegalArgumentException when this server cannot explain that way; the message says why
     */
    Explain explain(String format, boolean analyze, String sql);

    /**
     * SQL for one column of an index in {@code information_schema.STATISTICS}, for the catalog queries of
     * {@code describe_table} and {@code search_objects}.
     */
    String indexColumnExpression();

    /**
     * Refuses a write whose targets cannot roll back (MySQL's MyISAM and other non-transactional engines):
     * dry runs and the affected-row limit depend on ROLLBACK. Runs on the write's connection, before it starts.
     *
     * @param defaultSchema the profile's default schema, for unqualified targets
     */
    void requireRollback(Connection connection, String defaultSchema, Classification write)
            throws SQLException, SqlRejectedException;

    /**
     * Runs an INSERT, UPDATE, DELETE or similar inside the write's transaction and returns how many rows it
     * changed, asking for generated keys on {@code s}.
     */
    long executeUpdate(Statement s, Classification write) throws SQLException;
}
