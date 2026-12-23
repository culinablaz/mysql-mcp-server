package io.github.culinablaz.safersqlmcp.dialect.mysql;

import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.ANALYZE_STATEMENT;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXECUTION_TIME_MILLIS;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_ANALYZE;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_TREE;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.INDEX_EXPRESSIONS;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.ROLES_NEED_USING;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.STATEMENT_TIME_SECONDS;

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
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.dialect.Explain;
import io.github.culinablaz.safersqlmcp.dialect.GrantReport;
import io.github.culinablaz.safersqlmcp.dialect.PlanStep;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;
import io.github.culinablaz.safersqlmcp.dialect.ServerIdentity;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.MySqlEngine;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;

/** A MySQL or MariaDB server, with the flags {@link MySqlQuirk#TABLE} sets for its version. */
final class MySqlDialect implements ServerDialect {

    private static final Logger LOG = LoggerFactory.getLogger(MySqlDialect.class);

    private final ServerIdentity identity;
    private final Set<MySqlQuirk> quirks;
    private final MySqlCatalog catalog;

    MySqlDialect(ServerIdentity identity, Set<MySqlQuirk> quirks) {
        this.identity = identity;
        this.quirks = Set.copyOf(quirks);
        this.catalog = new MySqlCatalog(indexColumnExpression());
    }

    Set<MySqlQuirk> quirks() {
        return quirks;
    }

    @Override
    public ServerIdentity identity() {
        return identity;
    }

    @Override
    public String productName() {
        return identity.product().equals(MySqlQuirk.MARIADB) ? "MariaDB" : "MySQL";
    }

    @Override
    public void resetSession(Connection connection, Limits limits, boolean readOnly, String defaultSchema)
            throws SQLException {
        SessionGuard.apply(connection, limits, readOnly, timeLimitAssignment(limits.queryTimeoutSeconds()));
    }

    /**
     * The session assignment that limits statement run time: {@code max_execution_time} in milliseconds on
     * MySQL (SELECT only), {@code max_statement_time} in seconds on MariaDB (every statement), or {@code null}
     * on a server with neither.
     */
    String timeLimitAssignment(int seconds) {
        if (quirks.contains(STATEMENT_TIME_SECONDS)) {
            return "max_statement_time = " + seconds;
        }
        if (quirks.contains(EXECUTION_TIME_MILLIS)) {
            return "max_execution_time = " + (seconds * 1000L);
        }
        return null;
    }

    @Override
    public GrantReport grants(Connection connection) throws SQLException {
        return GrantChecker.check(connection, quirks.contains(ROLES_NEED_USING));
    }

    @Override
    public List<String> userSchemas(Connection connection) throws SQLException {
        List<String> schemas = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery("SHOW DATABASES")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (!MySqlEngine.SYSTEM_SCHEMAS.contains(name.toLowerCase(Locale.ROOT))) {
                    schemas.add(name);
                }
            }
        }
        return schemas;
    }

    /**
     * Both servers list in {@code information_schema.ROUTINES} only the routines the account may run or alter,
     * and resolve a bare name in the default schema only. Loadable functions (UDFs) are server-wide and listed
     * in {@code mysql.func}, which an agent's account normally cannot read: then they are left out, and the
     * deny-list of {@code StatementClassifier} and the grants are what covers them. Covered by
     * {@code ReadPathIT.storedFunctionsAreRefusedWhereReachIsLimited}.
     */
    @Override
    public Set<String> storedFunctions(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement s = connection.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT ROUTINE_NAME FROM information_schema.ROUTINES "
                    + "WHERE ROUTINE_TYPE = 'FUNCTION' AND ROUTINE_SCHEMA = DATABASE()")) {
                while (rs.next()) {
                    names.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT name FROM mysql.func")) {
                while (rs.next()) {
                    names.add(rs.getString(1).toLowerCase(Locale.ROOT));
                }
            } catch (SQLException e) {
                LOG.debug("The account cannot list loadable functions: {}", e.getMessage());
            }
        }
        return Set.copyOf(names);
    }

    /**
     * MySQL: {@code EXPLAIN FORMAT=TREE|JSON} and {@code EXPLAIN ANALYZE} (tree only). MariaDB has no tree
     * format and spells the analyzing form {@code ANALYZE [FORMAT=JSON]}. Without a tree format the plan comes
     * back as the traditional table.
     */
    @Override
    public Explain explain(String format, boolean analyze, String sql) {
        boolean json = format.equals("json");
        if (quirks.contains(ANALYZE_STATEMENT)) {
            return new Explain((analyze ? "ANALYZE " : "EXPLAIN ") + (json ? "FORMAT=JSON " : "") + sql,
                    json ? "json" : "traditional");
        }
        if (analyze) {
            if (!quirks.contains(EXPLAIN_ANALYZE)) {
                throw new IllegalArgumentException(productName() + " " + identity.version()
                        + " has no EXPLAIN ANALYZE (it came in MySQL 8.0.18).");
            }
            if (json) {
                throw new IllegalArgumentException("On MySQL, analyze only works with format tree.");
            }
            return new Explain("EXPLAIN ANALYZE " + sql, "tree");
        }
        if (json) {
            return new Explain("EXPLAIN FORMAT=JSON " + sql, "json");
        }
        return quirks.contains(EXPLAIN_TREE) ? new Explain("EXPLAIN FORMAT=TREE " + sql, "tree")
                : new Explain("EXPLAIN " + sql, "traditional");
    }

    @Override
    public Catalog catalog() {
        return catalog;
    }

    /** MySQL 8.0.13+ stores functional index parts in {@code EXPRESSION}; MariaDB has no such column. */
    private String indexColumnExpression() {
        return quirks.contains(INDEX_EXPRESSIONS) ? "COALESCE(COLUMN_NAME, CONCAT('(', EXPRESSION, ')'))" : "COLUMN_NAME";
    }

    @Override
    public List<PlanStep> planFacts(Connection connection, String select, int timeoutSeconds) throws SQLException {
        List<PlanStep> out = new ArrayList<>();
        Map<String, TableRef> aliases = MySqlEngine.aliases(select); // EXPLAIN names a table by its alias
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.setQueryTimeout(timeoutSeconds);
            try (ResultSet rs = s.executeQuery("EXPLAIN " + select)) {
                while (rs.next() && out.size() < 6) {
                    PlanStep fact = planFact(rs.getString("table"), aliases, rs.getString("type"), rs.getString("key"),
                            rs.getObject("rows"));
                    if (fact != null) {
                        out.add(fact);
                    }
                }
            }
        }
        return out;
    }

    /** One step of {@link #planFacts} from a row of the traditional EXPLAIN table. */
    static PlanStep planFact(String table, Map<String, TableRef> aliases, String type, String key, Object rows) {
        if (table == null || rows == null) {
            return null;
        }
        String how = switch (type == null ? "" : type) {
            case "ALL" -> "reads every row, no index used";
            case "index" -> "reads the whole index " + key;
            default -> key == null ? "reads rows" : "uses index " + key;
        };
        TableRef behind = aliases.get(table.toLowerCase(Locale.ROOT));
        return new PlanStep(behind == null ? table : behind.name(), behind == null ? null : table, how,
                Long.parseLong(rows.toString()));
    }

    /** ER_UPDATE_WITHOUT_KEY_IN_SAFE_MODE */
    private static final int SAFE_UPDATES_ERROR = 1175;
    /** ER_WARNING_NOT_COMPLETE_ROLLBACK */
    private static final int NOT_ROLLED_BACK = 1196;
    private static final Set<String> TRANSACTIONAL_ENGINES = Set.of("innodb", "ndbcluster", "ndb");

    /**
     * Writes and dry runs depend on ROLLBACK, which non-transactional engines such as MyISAM
     * ignore. Refuse those targets instead of reporting a rollback that did not happen. A view is
     * looked through to its tables; a target whose engine cannot be seen is refused too.
     */
    @Override
    public Set<TableRef> requireRollback(Connection connection, String defaultSchema, Classification c, int timeoutSeconds)
            throws SQLException, SqlRejectedException {
        Set<TableRef> seen = new HashSet<>();
        for (TableRef target : c.targets()) {
            String schema = target.schemaOr(defaultSchema);
            if (schema == null) {
                continue; // the server refuses it: no database selected
            }
            boolean mayBeCte = target.schema() == null && c.cteNames().contains(target.name().toLowerCase(Locale.ROOT));
            requireTransactional(connection, new TableRef(schema, target.name()), null, mayBeCte, seen, timeoutSeconds);
        }
        return seen;
    }

    /** @param view the view that led to {@code table}, or {@code null} when the statement names it */
    private static void requireTransactional(Connection connection, TableRef table,
            TableRef view, boolean mayBeCte, Set<TableRef> seen, int timeoutSeconds) throws SQLException, SqlRejectedException {
        if (!seen.add(table)) {
            return;
        }
        String type = null;
        String engine = null;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT TABLE_TYPE, ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setQueryTimeout(timeoutSeconds);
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
            Set<TableRef> tables = viewTables(connection, table, timeoutSeconds);
            if (tables.isEmpty()) {
                throw unseenEngine(table);
            }
            for (TableRef t : tables) {
                requireTransactional(connection, t.withDefaultSchema(table.schema()), table, false, seen,
                        timeoutSeconds);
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

    private static Set<TableRef> viewTables(Connection connection, TableRef view, int timeoutSeconds)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT VIEW_DEFINITION FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setQueryTimeout(timeoutSeconds);
            ps.setString(1, view.schema());
            ps.setString(2, view.name());
            try (ResultSet rs = ps.executeQuery()) {
                String definition = rs.next() ? rs.getString(1) : null;
                return definition == null ? Set.of() : MySqlEngine.viewTables(definition);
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
    @Override
    public void requireAllUndone(Statement s) throws SQLException {
        for (SQLWarning w = s.getWarnings(); w != null; w = w.getNextWarning()) {
            if (w.getErrorCode() == NOT_ROLLED_BACK) {
                throw new SQLException("The change was rolled back, but not all of it: a trigger or procedure also "
                        + "changed a table whose engine cannot roll back (such as MyISAM), and that part stays. "
                        + "Tell the user.");
            }
        }
    }

    /**
     * Runs an INSERT, UPDATE, DELETE or REPLACE. {@code sql_safe_updates} also refuses a WHERE
     * clause that compares the key with a subquery ({@code WHERE id IN (SELECT ...)}); such a
     * statement is run again with it off for that one statement. The affected-row limit still
     * applies, and a missing WHERE or a plain non-key condition is still refused.
     */
    @Override
    public long executeUpdate(Statement s, String defaultSchema, Classification c) throws SQLException {
        try {
            return s.executeLargeUpdate(c.sql(), Statement.RETURN_GENERATED_KEYS);
        } catch (SQLException e) {
            if (e.getErrorCode() != SAFE_UPDATES_ERROR || !MySqlEngine.whereHasSubquery(c)) {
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
}
