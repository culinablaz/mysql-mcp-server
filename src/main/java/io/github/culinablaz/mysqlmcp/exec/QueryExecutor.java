package io.github.culinablaz.mysqlmcp.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ErrorMessages;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.ChangeShape;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Classification;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.GlobPattern;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.StatementKind;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.TableRef;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.TableScan;

/**
 * Runs statements that already passed the policy, inside the transaction wrapper for their tier:
 * <ul>
 *   <li>reads: read-only session, {@code START TRANSACTION READ ONLY}, always ROLLBACK;</li>
 *   <li>writes: one transaction with {@code sql_safe_updates=1} (off for a WHERE clause with a
 *       subquery, which it refuses even on a key), rolled back when too many rows
 *       change or on a dry run;</li>
 *   <li>DDL: run as is (MySQL commits DDL immediately).</li>
 * </ul>
 * Every statement gets the JDBC query timeout; reads also get the server's own limit, which ends them first
 * ({@link Limits#readBackstopSeconds}).
 */
public final class QueryExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(QueryExecutor.class);
    /** ER_UPDATE_WITHOUT_KEY_IN_SAFE_MODE */
    private static final int SAFE_UPDATES_ERROR = 1175;
    /** ER_WARNING_NOT_COMPLETE_ROLLBACK */
    private static final int NOT_ROLLED_BACK = 1196;
    private static final Set<String> TRANSACTIONAL_ENGINES = Set.of("innodb", "ndbcluster", "ndb");

    /** Work done on a connection inside a read-only transaction. */
    @FunctionalInterface
    public interface ReadWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Runs a classified read and returns its rows. */
    public QueryResult query(ProfileRuntime runtime, Classification c, int maxRows)
            throws SQLException, ConnectionUnavailableException {
        return query(runtime, c, maxRows, runtime.profile().limits());
    }

    /** Runs a classified read under {@code limits}: the connection's, or with a run time the user approved. */
    public QueryResult query(ProfileRuntime runtime, Classification c, int maxRows, Limits limits)
            throws SQLException, ConnectionUnavailableException {
        // A plan is one long text cell (FORMAT=TREE or JSON): only the response size limit cuts it.
        ResultReader reader = c.kind() == StatementKind.EXPLAIN ? reader(runtime.profile(), maxRows,
                runtime.profile().limits().maxResponseBytes()) : reader(runtime.profile(), maxRows);
        return inRolledBackTransaction(runtime, true, limits, connection -> {
            try (Statement s = connection.createStatement()) {
                prepare(s, limits);
                s.setQueryTimeout(limits.readBackstopSeconds());
                s.setMaxRows(maxRows + 1);
                long start = System.nanoTime();
                if (!s.execute(c.sql())) {
                    return new QueryResult(List.of(), List.of(), false, null, (System.nanoTime() - start) / 1_000_000);
                }
                try (ResultSet rs = s.getResultSet()) {
                    return reader.read(rs, start);
                }
            }
        });
    }

    /** Runs a server-written metadata query with bound parameters. */
    public QueryResult metadata(ProfileRuntime runtime, String sql, List<?> params, int maxRows)
            throws SQLException, ConnectionUnavailableException {
        ResultReader reader = reader(runtime.profile(), maxRows);
        return inReadTransaction(runtime, connection -> runPrepared(connection, runtime.profile().limits(), reader, sql,
                params, maxRows));
    }

    /** Runs a prepared metadata query on a connection already inside {@link #inReadTransaction}. */
    public QueryResult runPrepared(Connection connection, Limits limits, ResultReader reader, String sql,
            List<?> params, int maxRows) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setQueryTimeout(limits.readBackstopSeconds());
            ps.setMaxRows(maxRows + 1);
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            long start = System.nanoTime();
            try (ResultSet rs = ps.executeQuery()) {
                return reader.read(rs, start);
            }
        }
    }

    /**
     * Borrows a connection, puts it in a read-only transaction, runs {@code work}, and always rolls
     * back. A connection whose rollback fails is evicted rather than returned to the pool.
     */
    public <T> T inReadTransaction(ProfileRuntime runtime, ReadWork<T> work)
            throws SQLException, ConnectionUnavailableException {
        return inRolledBackTransaction(runtime, true, work);
    }

    private <T> T inRolledBackTransaction(ProfileRuntime runtime, boolean readOnly, ReadWork<T> work)
            throws SQLException, ConnectionUnavailableException {
        return inRolledBackTransaction(runtime, readOnly, runtime.profile().limits(), work);
    }

    private <T> T inRolledBackTransaction(ProfileRuntime runtime, boolean readOnly, Limits limits, ReadWork<T> work)
            throws SQLException, ConnectionUnavailableException {
        try (Connection connection = runtime.borrow()) {
            // Every borrow sets the session limits again, so a longer approved limit ends with this call.
            runtime.dialect().resetSession(connection, limits, readOnly);
            try (Statement s = connection.createStatement()) {
                s.execute(readOnly ? "START TRANSACTION READ ONLY" : "START TRANSACTION");
            }
            try {
                return work.run(connection);
            } finally {
                rollback(runtime, connection);
            }
        }
    }

    /**
     * Runs EXPLAIN text built by explain_query and joins the plan rows into one string. MySQL
     * refuses EXPLAIN of INSERT, UPDATE or DELETE inside a read-only transaction, so those run in
     * a read-write transaction that is always rolled back ({@code readOnly = false}).
     */
    public String explain(ProfileRuntime runtime, String explainSql, boolean readOnly)
            throws SQLException, ConnectionUnavailableException {
        return inRolledBackTransaction(runtime, readOnly, connection -> {
            try (Statement s = connection.createStatement()) {
                prepare(s, runtime.profile().limits());
                StringBuilder plan = new StringBuilder();
                try (ResultSet rs = s.executeQuery(explainSql)) {
                    int columns = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        if (columns == 1) {
                            plan.append(rs.getString(1)).append('\n');
                        } else {
                            for (int i = 1; i <= columns; i++) {
                                plan.append(i > 1 ? " | " : "").append(rs.getMetaData().getColumnLabel(i)).append('=')
                                        .append(rs.getString(i));
                            }
                            plan.append('\n');
                        }
                    }
                }
                return plan.toString().strip();
            }
        });
    }

    /**
     * Runs a classified write in its own transaction. It is rolled back when it changes more than
     * {@code maxAffectedRows} rows, and always on a dry run, which also shows what it would change.
     */
    public WriteResult write(ProfileRuntime runtime, Classification c, int maxAffectedRows, boolean dryRun)
            throws SQLException, ConnectionUnavailableException, SqlRejectedException {
        return write(runtime, c, maxAffectedRows, dryRun, -1);
    }

    /**
     * Like {@link #write(ProfileRuntime, Classification, int, boolean)}; with {@code expectedAffected}
     * of 0 or more, the change is also rolled back unless it changes exactly that many rows (the
     * number the user approved after a dry run).
     */
    public WriteResult write(ProfileRuntime runtime, Classification c, int maxAffectedRows, boolean dryRun,
            long expectedAffected) throws SQLException, ConnectionUnavailableException, SqlRejectedException {
        ConnectionProfile profile = runtime.profile();
        try (Connection connection = runtime.borrow()) {
            runtime.dialect().resetSession(connection, profile.limits(), false);
            Set<TableRef> written = requireTransactionalTargets(connection, profile, c);
            try (Statement s = connection.createStatement()) {
                prepare(s, profile.limits());
                s.execute("START TRANSACTION");
                boolean finished = false;
                try {
                    PreviewCapture preview = dryRun ? new PreviewCapture(connection, profile, ChangeShape.of(c)) : null;
                    if (preview != null) {
                        preview.before();
                    }
                    List<Cascades.Effect> cascades = Cascades.of(connection, profile, c, written);
                    long behindKeys = Cascades.rows(cascades);
                    String also = cascades.isEmpty() ? "" : " " + Cascades.describe(cascades);
                    long start = System.nanoTime();
                    long affected;
                    List<String> keys = new ArrayList<>();
                    if (c.kind() == StatementKind.CALL) {
                        s.execute(c.sql());
                        affected = Math.max(0, s.getLargeUpdateCount());
                    } else {
                        affected = executeUpdate(s, c);
                        try (ResultSet rs = s.getGeneratedKeys()) {
                            while (rs.next() && keys.size() < profile.limits().maxRows()) {
                                keys.add(rs.getString(1));
                            }
                        }
                    }
                    long elapsedMs = (System.nanoTime() - start) / 1_000_000;
                    if (affected + behindKeys > maxAffectedRows) {
                        s.execute("ROLLBACK");
                        finished = true;
                        requireAllUndone(s);
                        return new WriteResult(affected, List.of(), false, dryRun,
                                overLimit(profile, affected, behindKeys, maxAffectedRows), elapsedMs, null, cascades);
                    }
                    if (dryRun) {
                        ChangePreview shown = preview.after(affected, keys);
                        s.execute("ROLLBACK");
                        finished = true;
                        requireAllUndone(s);
                        return new WriteResult(affected, keys, false, true, "Dry run: " + affected
                                + (affected == 1 ? " row" : " rows") + " would change. Rolled back." + also, elapsedMs, shown,
                                cascades);
                    }
                    if (expectedAffected >= 0 && affected + behindKeys != expectedAffected) {
                        s.execute("ROLLBACK");
                        finished = true;
                        requireAllUndone(s);
                        return new WriteResult(affected, List.of(), false, false, "Rolled back: it now changes "
                                + (affected + behindKeys) + (affected + behindKeys == 1 ? " row" : " rows")
                                + ", but the user approved "
                                + expectedAffected + ". The data changed in between, so nothing was changed. Run it "
                                + "again to ask the user again.", elapsedMs);
                    }
                    s.execute("COMMIT");
                    finished = true;
                    return new WriteResult(affected, keys, true, false, "Committed: " + affected
                            + (affected == 1 ? " row" : " rows") + " changed." + also, elapsedMs, null, cascades);
                } finally {
                    if (!finished) {
                        rollback(runtime, connection);
                    }
                }
            }
        }
    }

    /**
     * What the agent is told about a write over the row limit. Over the connection's own limit the user decides:
     * without saying so, agents split the change into batches that each fit. A lower limit the agent set for this
     * call is its own to raise.
     */
    private static String overLimit(ConnectionProfile profile, long affected, long behindKeys, int maxAffectedRows) {
        int allowed = profile.limits().maxAffectedRows();
        String changed = "Rolled back: the statement changed " + (affected + behindKeys) + " rows"
                + (behindKeys == 0 ? "" : " (" + behindKeys + " of them through foreign keys)")
                + ", more than the limit of ";
        if (affected + behindKeys <= allowed) {
            return changed + maxAffectedRows + " set for this call. If it should change that many, raise "
                    + "max_affected_rows (the connection allows up to " + allowed + "); if not, correct the WHERE clause.";
        }
        return changed + allowed + " per write on connection '" + profile.name() + "'. If it matches rows you did not "
                + "mean, correct the WHERE clause. If it needs them all, do not split it into smaller writes to get "
                + "around the limit: ask the user. Only they can raise maxAffectedRows, in the setup page.";
    }

    /**
     * Runs an INSERT, UPDATE, DELETE or REPLACE. {@code sql_safe_updates} also refuses a WHERE
     * clause that compares the key with a subquery ({@code WHERE id IN (SELECT ...)}); such a
     * statement is run again with it off for that one statement. The affected-row limit still
     * applies, and a missing WHERE or a plain non-key condition is still refused.
     */
    private static long executeUpdate(Statement s, Classification c) throws SQLException {
        try {
            return s.executeLargeUpdate(c.sql(), Statement.RETURN_GENERATED_KEYS);
        } catch (SQLException e) {
            if (e.getErrorCode() != SAFE_UPDATES_ERROR || !ChangeShape.whereHasSubquery(c)) {
                throw e;
            }
        }
        // A separate statement, so the generated keys of the write stay readable from s.
        try (Statement session = s.getConnection().createStatement()) {
            session.execute("SET SESSION sql_safe_updates = 0");
            try {
                return s.executeLargeUpdate(c.sql(), Statement.RETURN_GENERATED_KEYS);
            } finally {
                session.execute("SET SESSION sql_safe_updates = 1");
            }
        }
    }

    /** Runs a classified DDL statement and returns the server's warnings, if any. */
    public List<String> ddl(ProfileRuntime runtime, Classification c) throws SQLException, ConnectionUnavailableException {
        ConnectionProfile profile = runtime.profile();
        try (Connection connection = runtime.borrow()) {
            runtime.dialect().resetSession(connection, profile.limits(), false);
            try (Statement s = connection.createStatement()) {
                prepare(s, profile.limits());
                s.execute(c.sql());
                List<String> warnings = new ArrayList<>();
                for (SQLWarning w = s.getWarnings(); w != null && warnings.size() < 5; w = w.getNextWarning()) {
                    warnings.add(ErrorMessages.scrub(w.getMessage(), w.getErrorCode(), profile));
                }
                return warnings;
            }
        }
    }

    /**
     * Writes and dry runs depend on ROLLBACK, which non-transactional engines such as MyISAM
     * ignore. Refuse those targets instead of reporting a rollback that did not happen. A view is
     * looked through to its tables; a target whose engine cannot be seen is refused too.
     *
     * @return the targets, with the tables behind views
     */
    private static Set<TableRef> requireTransactionalTargets(Connection connection, ConnectionProfile profile, Classification c)
            throws SQLException, SqlRejectedException {
        Set<TableRef> seen = new HashSet<>();
        for (TableRef target : c.targets()) {
            String schema = target.schemaOr(profile.database());
            if (schema == null) {
                continue; // the server refuses it: no database selected
            }
            boolean mayBeCte = target.schema() == null && c.cteNames().contains(target.name().toLowerCase(Locale.ROOT));
            requireTransactional(connection, profile, new TableRef(schema, target.name()), null, mayBeCte, seen);
        }
        return seen;
    }

    /** @param view the view that led to {@code table}, or {@code null} when the statement names it */
    private static void requireTransactional(Connection connection, ConnectionProfile profile, TableRef table,
            TableRef view, boolean mayBeCte, Set<TableRef> seen) throws SQLException, SqlRejectedException {
        if (!seen.add(table)) {
            return;
        }
        String type = null;
        String engine = null;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT TABLE_TYPE, ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setQueryTimeout(profile.limits().queryTimeoutSeconds());
            ps.setString(1, table.schema());
            ps.setString(2, table.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    type = rs.getString(1);
                    engine = rs.getString(2);
                }
            }
        }
        if (type == null) {
            if (view != null) {
                throw unseenEngine(view);
            }
            if (mayBeCte) {
                return;
            }
            throw new SqlRejectedException("Table " + table + " was not found, or the account cannot see it. Use "
                    + "search_objects to find the right name.");
        }
        if (type.equals("VIEW")) {
            Set<TableRef> tables = viewTables(connection, profile, table);
            if (tables.isEmpty()) {
                throw unseenEngine(table);
            }
            for (TableRef t : tables) {
                requireTransactional(connection, profile, t.withDefaultSchema(table.schema()), table, false, seen);
            }
            return;
        }
        if (engine == null || !TRANSACTIONAL_ENGINES.contains(engine.toLowerCase(Locale.ROOT))) {
            throw new SqlRejectedException("Table " + table + (view == null ? "" : ", which view " + view + " reads,")
                    + " uses the " + engine + " engine, which cannot roll back, so the affected-row limit and dry_run "
                    + "cannot be enforced. This server does not write to such tables (a rule of this server, not a MySQL "
                    + "permission).");
        }
    }

    private static Set<TableRef> viewTables(Connection connection, ConnectionProfile profile, TableRef view)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT VIEW_DEFINITION FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setQueryTimeout(profile.limits().queryTimeoutSeconds());
            ps.setString(1, view.schema());
            ps.setString(2, view.name());
            try (ResultSet rs = ps.executeQuery()) {
                String definition = rs.next() ? rs.getString(1) : null;
                return definition == null ? Set.of() : TableScan.ofView(definition);
            }
        }
    }

    private static SqlRejectedException unseenEngine(TableRef view) {
        return new SqlRejectedException("The account cannot see which tables view " + view + " writes to, so the "
                + "server cannot tell whether a change could be rolled back. Write to the table itself, or tell the "
                + "user: the account needs SHOW VIEW on the view and some privilege on its tables.");
    }

    /**
     * After a ROLLBACK on {@code s}. The engine check covers the tables a statement names, but a trigger or a
     * procedure can still change a table that cannot roll back; the server then says so in a warning, and the
     * caller must not report that nothing changed.
     */
    private static void requireAllUndone(Statement s) throws SQLException {
        for (SQLWarning w = s.getWarnings(); w != null; w = w.getNextWarning()) {
            if (w.getErrorCode() == NOT_ROLLED_BACK) {
                throw new SQLException("The change was rolled back, but not all of it: a trigger or procedure also "
                        + "changed a table whose engine cannot roll back (such as MyISAM), and that part stays. "
                        + "Tell the user.");
            }
        }
    }

    private static void prepare(Statement s, Limits limits) throws SQLException {
        // Send the text exactly as classified: no JDBC {escape} rewriting.
        s.setEscapeProcessing(false);
        s.setQueryTimeout(limits.queryTimeoutSeconds());
    }

    private static void rollback(ProfileRuntime runtime, Connection connection) {
        try (Statement s = connection.createStatement()) {
            s.execute("ROLLBACK");
        } catch (SQLException e) {
            LOG.warn("ROLLBACK failed on connection '{}'; dropping the pooled connection: {}", runtime.name(),
                    e.getMessage());
            runtime.evict(connection);
        }
    }

    private static ResultReader reader(ConnectionProfile profile, int maxRows) {
        return reader(profile, maxRows, profile.limits().maxCellChars());
    }

    private static ResultReader reader(ConnectionProfile profile, int maxRows, int maxCellChars) {
        Limits limits = profile.limits();
        List<GlobPattern> mask = profile.maskColumns().stream().map(GlobPattern::new).toList();
        return new ResultReader(maxRows, maxCellChars, limits.maxResponseBytes(), mask);
    }
}
