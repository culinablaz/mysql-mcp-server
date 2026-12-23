package io.github.culinablaz.safersqlmcp.dialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;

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
     *
     * @param defaultSchema the schema unqualified names are in ({@link io.github.culinablaz.safersqlmcp.sql.SqlPolicy#defaultSchema}),
     *     for a server that resolves them through the session ({@code search_path}); may be {@code null}
     */
    void resetSession(Connection connection, Limits limits, boolean readOnly, String defaultSchema)
            throws SQLException;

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
     * The user-defined functions among these names that can act outside their transaction; none by default. Asked
     * only for a database whose {@link io.github.culinablaz.safersqlmcp.sql.SqlEngine#functionsMayAct()} is true.
     *
     * @param calls names called with parentheses, lower-cased
     * @param attributes names used without them, lower-cased
     */
    default Set<String> actingFunctions(Connection connection, Set<String> calls, Set<String> attributes)
            throws SQLException {
        return Set.of();
    }

    /**
     * The statement that explains {@code sql}.
     *
     * @param format {@code tree} or {@code json}
     * @param analyze run the statement and report real timings
     * @throws IllegalArgumentException when this server cannot explain that way; the message says why
     */
    Explain explain(String format, boolean analyze, String sql);

    /** The SQL that describes this server's objects. */
    Catalog catalog();

    /**
     * What the server's plan for a SELECT expects to read, one step per table, for the question whether a slow read may run longer. Runs inside a
     * read-only transaction on {@code connection}.
     */
    List<PlanStep> planFacts(Connection connection, String select, int timeoutSeconds) throws SQLException;

    /**
     * Refuses a write whose targets cannot roll back (MySQL's MyISAM and other non-transactional engines):
     * dry runs and the affected-row limit depend on ROLLBACK. Runs on the write's connection, before it starts.
     *
     * @param defaultSchema the profile's default schema, for unqualified targets
     * @return the tables the write changes, with their schema: its targets, and the tables behind a view
     */
    Set<TableRef> requireRollback(Connection connection, String defaultSchema, Classification write, int timeoutSeconds)
            throws SQLException, SqlRejectedException;

    /**
     * Called after a ROLLBACK on {@code s}: throws when the server says that part of the change stays (a trigger
     * or procedure changed a table that cannot roll back), so that nobody is told nothing changed.
     */
    default void requireAllUndone(Statement s) throws SQLException {
    }

    /**
     * Runs an INSERT, UPDATE, DELETE or similar inside the write's transaction and returns how many rows it
     * changed, asking for generated keys on {@code s}.
     *
     * @param defaultSchema the profile's default schema, for an unqualified target
     */
    long executeUpdate(Statement s, String defaultSchema, Classification write) throws SQLException;
}
