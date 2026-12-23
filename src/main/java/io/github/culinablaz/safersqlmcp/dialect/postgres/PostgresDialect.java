package io.github.culinablaz.safersqlmcp.dialect.postgres;

import static io.github.culinablaz.safersqlmcp.dialect.postgres.PostgresQuirk.TRANSACTION_TIMEOUT;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.dialect.Explain;
import io.github.culinablaz.safersqlmcp.dialect.GrantReport;
import io.github.culinablaz.safersqlmcp.dialect.PlanStep;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;
import io.github.culinablaz.safersqlmcp.dialect.ServerIdentity;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;

/** A PostgreSQL server, with the flags {@link PostgresQuirk#TABLE} sets for its version. */
final class PostgresDialect implements ServerDialect {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final PostgresCatalog CATALOG = new PostgresCatalog();

    private final ServerIdentity identity;
    private final Set<PostgresQuirk> quirks;

    PostgresDialect(ServerIdentity identity, Set<PostgresQuirk> quirks) {
        this.identity = identity;
        this.quirks = Set.copyOf(quirks);
    }

    Set<PostgresQuirk> quirks() {
        return quirks;
    }

    @Override
    public ServerIdentity identity() {
        return identity;
    }

    @Override
    public String productName() {
        return "PostgreSQL";
    }

    /**
     * Ends any open transaction, then resets every setting an earlier call could have changed ({@code RESET ALL})
     * and sets the limits, {@code standard_conforming_strings} (the lexer reads {@code '...'} without backslash
     * escapes), the session's transaction access mode and {@code search_path}. PostgreSQL searches
     * {@code pg_catalog} first whatever the path says, so a table or function in the schema cannot stand in for a
     * built-in one; {@code pg_temp} goes last for the same reason.
     */
    @Override
    public void resetSession(Connection connection, Limits limits, boolean readOnly, String defaultSchema)
            throws SQLException {
        if (!connection.getAutoCommit()) {
            connection.setAutoCommit(true);
        }
        long statementMs = limits.queryTimeoutSeconds() * 1000L;
        long lockMs = limits.lockWaitTimeoutSeconds() * 1000L;
        StringBuilder sql = new StringBuilder();
        if (inTransaction(connection)) {
            sql.append("ROLLBACK; ");
        }
        sql.append("RESET ALL; ");
        sql.append("SET SESSION statement_timeout = ").append(statementMs).append("; ");
        sql.append("SET SESSION lock_timeout = ").append(lockMs).append("; ");
        sql.append("SET SESSION idle_in_transaction_session_timeout = ").append(statementMs + 60_000).append("; ");
        if (quirks.contains(TRANSACTION_TIMEOUT)) {
            sql.append("SET SESSION transaction_timeout = ").append(statementMs + 60_000).append("; ");
        }
        sql.append("SET SESSION standard_conforming_strings = on; ");
        sql.append("SET SESSION search_path = ")
                .append(defaultSchema == null ? "" : CATALOG.quote(defaultSchema) + ", ").append("pg_temp; ");
        sql.append(readOnly ? "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"
                : "SET SESSION CHARACTERISTICS AS TRANSACTION READ WRITE");
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.execute(sql.toString());
        }
        connection.setReadOnly(readOnly);
    }

    /** Whether the connection has a transaction open; unknown counts as yes. */
    static boolean inTransaction(Connection connection) {
        try {
            return connection.unwrap(BaseConnection.class).getTransactionState() != TransactionState.IDLE;
        } catch (SQLException | RuntimeException e) {
            return true;
        }
    }

    @Override
    public GrantReport grants(Connection connection) throws SQLException {
        return PostgresGrants.check(connection);
    }

    @Override
    public List<String> userSchemas(Connection connection) throws SQLException {
        List<String> schemas = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT nspname FROM pg_catalog.pg_namespace WHERE nspname <> 'information_schema' "
                        + "AND nspname NOT LIKE 'pg\\_%' AND has_schema_privilege(oid, 'USAGE') ORDER BY nspname")) {
            while (rs.next()) {
                schemas.add(rs.getString(1));
            }
        }
        return schemas;
    }

    /**
     * Every function the account may run outside {@code pg_catalog} and {@code information_schema}, in any schema:
     * a qualified call is refused anyway, and a bare one resolves through {@code search_path}. Covered by
     * {@code PostgresReadIT.storedFunctionsAreRefusedWhereReachIsLimited}.
     */
    @Override
    public Set<String> storedFunctions(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT DISTINCT p.proname FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n "
                        + "ON n.oid = p.pronamespace WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') "
                        + "AND has_function_privilege(p.oid, 'EXECUTE')")) {
            while (rs.next()) {
                names.add(rs.getString(1).toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(names);
    }

    @Override
    public Set<String> actingFunctions(Connection connection, Set<String> calls, Set<String> attributes)
            throws SQLException {
        return PostgresFunctions.acting(connection, calls, attributes);
    }

    /** {@code EXPLAIN (FORMAT TEXT|JSON)}, with {@code ANALYZE} to run the statement. */
    @Override
    public Explain explain(String format, boolean analyze, String sql) {
        boolean json = format.equals("json");
        return new Explain("EXPLAIN (" + (analyze ? "ANALYZE, " : "") + "FORMAT " + (json ? "JSON" : "TEXT") + ") "
                + sql, json ? "json" : "text");
    }

    @Override
    public Catalog catalog() {
        return CATALOG;
    }

    @Override
    public List<PlanStep> planFacts(Connection connection, String select, int timeoutSeconds) throws SQLException {
        String plan;
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.setQueryTimeout(timeoutSeconds);
            // VERBOSE adds each table's schema.
            try (ResultSet rs = s.executeQuery("EXPLAIN (VERBOSE, FORMAT JSON) " + select)) {
                plan = rs.next() ? rs.getString(1) : null;
            }
        }
        List<PlanStep> out = new ArrayList<>();
        if (plan != null) {
            try {
                JsonNode root = JSON.readTree(plan);
                collect(connection, root.path(0).path("Plan"), out);
            } catch (RuntimeException e) {
                return List.of();
            }
        }
        return out;
    }

    private static void collect(Connection connection, JsonNode node, List<PlanStep> out) throws SQLException {
        if (node == null || node.isMissingNode() || out.size() >= 6) {
            return;
        }
        String table = node.path("Relation Name").asString(null);
        String type = node.path("Node Type").asString(null);
        Long rows = node.path("Plan Rows").isNumber() ? node.path("Plan Rows").asLong() : null;
        if (table != null && rows != null && "Seq Scan".equals(type)) {
            // The plan counts the rows left after the filter; the scan reads them all.
            Long all = rowEstimate(connection, node.path("Schema").asString(null), table);
            rows = all == null ? rows : Long.valueOf(Math.max(all, rows));
        }
        PlanStep fact = planFact(table, node.path("Alias").asString(null), type, node.path("Index Name").asString(null), rows);
        if (fact != null) {
            out.add(fact);
        }
        for (JsonNode child : node.path("Plans")) {
            collect(connection, child, out);
        }
    }

    /** About how many rows the table has, or {@code null} when it was never analyzed. */
    private static Long rowEstimate(Connection connection, String schema, String table) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(CATALOG.rowEstimate())) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                long rows = rs.next() ? rs.getLong(1) : 0;
                return rows > 0 ? rows : null;
            }
        }
    }

    /** One step of {@link #planFacts} from a plan node. */
    static PlanStep planFact(String table, String alias, String nodeType, String index, Long rows) {
        if (table == null || rows == null) {
            return null;
        }
        String how = switch (nodeType == null ? "" : nodeType) {
            case "Seq Scan" -> "reads every row, no index used";
            case "Index Only Scan", "Index Scan", "Bitmap Heap Scan" -> index == null ? "uses an index" : "uses index " + index;
            default -> "reads rows";
        };
        return new PlanStep(table, table.equals(alias) ? null : alias, how, rows);
    }

    /**
     * Every PostgreSQL table rolls back, but a foreign table's rows live in another server, which a ROLLBACK here
     * may not reach. Writes to foreign tables are refused, also through a view or a partitioned table.
     */
    @Override
    public Set<TableRef> requireRollback(Connection connection, String defaultSchema, Classification write,
            int timeoutSeconds) throws SQLException, SqlRejectedException {
        String sql = """
                WITH RECURSIVE reached(oid, part) AS (
                  SELECT c.oid, false FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname = ? AND c.relname = ?
                  UNION
                  SELECT next.oid, r.part OR next.part FROM reached r CROSS JOIN LATERAL (
                    SELECT d.refobjid, false FROM pg_catalog.pg_rewrite w JOIN pg_catalog.pg_depend d ON d.objid = w.oid
                    WHERE w.ev_class = r.oid AND d.classid = 'pg_catalog.pg_rewrite'::regclass
                      AND d.refclassid = 'pg_catalog.pg_class'::regclass
                    UNION ALL
                    SELECT i.inhrelid, true FROM pg_catalog.pg_inherits i WHERE i.inhparent = r.oid) next(oid, part))
                SELECT n.nspname, c.relname, c.relkind = 'f', r.part FROM reached r
                  JOIN pg_catalog.pg_class c ON c.oid = r.oid JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace""";
        Set<TableRef> written = new LinkedHashSet<>();
        for (TableRef target : write.targets()) {
            String schema = target.schemaOr(defaultSchema);
            if (schema == null) {
                continue;
            }
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setQueryTimeout(timeoutSeconds);
                ps.setString(1, schema);
                ps.setString(2, target.name());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rs.getBoolean(3)) {
                            throw new SqlRejectedException("Table " + new TableRef(schema, target.name()) + " is or uses "
                                    + "a foreign table, whose rows a rollback here may not reach, so the affected-row "
                                    + "limit and dry_run cannot be enforced. This server does not write to such tables.");
                        }
                        if (!rs.getBoolean(4)) { // a partition's rows are its parent's
                            written.add(new TableRef(rs.getString(1), rs.getString(2)));
                        }
                    }
                }
            }
        }
        return written;
    }

    /**
     * PgJDBC returns generated keys by adding {@code RETURNING} to the statement, with every column unless it is
     * told which: an INSERT asks for the table's identity or serial column only, so no other value comes back.
     */
    @Override
    public long executeUpdate(Statement s, String defaultSchema, Classification write) throws SQLException {
        String column = write.kind() == StatementKind.INSERT && write.targets().size() == 1
                ? generatedColumn(s.getConnection(), defaultSchema, write.targets().iterator().next())
                : null;
        return column == null ? s.executeLargeUpdate(write.sql())
                : s.executeLargeUpdate(write.sql(), new String[] {column});
    }

    private String generatedColumn(Connection connection, String defaultSchema, TableRef target) throws SQLException {
        String schema = target.schemaOr(defaultSchema);
        if (schema == null) {
            return null;
        }
        try (PreparedStatement ps = connection.prepareStatement(catalog().generatedKeyColumn())) {
            ps.setString(1, schema);
            ps.setString(2, target.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}
