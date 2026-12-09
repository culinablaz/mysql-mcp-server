package io.github.culinablaz.mysqlmcp.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;

/**
 * Applies one connection profile's rules to a classified statement: the tool's tier, the
 * profile's access level, {@code allowDrop} and {@code allowCall}, the {@code schemas}
 * allowlist, {@code denyTables}, {@code denyTableData}, and the system schemas that writes and
 * DDL may never touch.
 *
 * <p>Data reach is best effort: a view or stored routine can reach tables the statement does
 * not name. The MySQL grants are what actually limit the account.
 */
public final class SqlPolicy {

    /**
     * Ends every message about the connection's settings. Agents read a bare "only the user can change
     * them" as "the user can allow it in chat", and offer that.
     */
    public static final String ONLY_THE_USER = "Only the user can change them, in the setup page or the config "
            + "file; a go-ahead in chat does not.";

    /** Schemas whose objects writes and DDL may never change. */
    public static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "sys", "information_schema", "performance_schema");

    /**
     * Schemas that can hold values copied from any table: column statistics and histograms
     * ({@code mysql.column_stats}), recent SQL text ({@code performance_schema}) and views over both
     * ({@code sys}). A profile that limits reach may not read them.
     */
    private static final Set<String> VALUE_HOLDING_SCHEMAS = Set.of("mysql", "sys", "performance_schema");

    /**
     * The {@code information_schema} tables that only describe structure. With limited reach the
     * others are refused: some hold values (COLUMN_STATISTICS has histograms, PROCESSLIST and
     * INNODB_TRX the SQL other sessions run, MariaDB's INNODB_LOCKS key values), and new ones appear
     * with new server versions.
     */
    private static final Set<String> STRUCTURE_VIEWS = Set.of(
            "SCHEMATA", "SCHEMATA_EXTENSIONS", "TABLES", "TABLES_EXTENSIONS", "COLUMNS", "COLUMNS_EXTENSIONS",
            "STATISTICS", "KEY_COLUMN_USAGE", "REFERENTIAL_CONSTRAINTS", "TABLE_CONSTRAINTS",
            "TABLE_CONSTRAINTS_EXTENSIONS", "CHECK_CONSTRAINTS", "VIEWS", "VIEW_TABLE_USAGE", "VIEW_ROUTINE_USAGE",
            "ROUTINES", "PARAMETERS", "TRIGGERS", "EVENTS", "PARTITIONS", "ENGINES", "CHARACTER_SETS", "COLLATIONS",
            "COLLATION_CHARACTER_SET_APPLICABILITY", "KEYWORDS", "SQL_FUNCTIONS", "PLUGINS", "TABLE_PRIVILEGES",
            "COLUMN_PRIVILEGES", "SCHEMA_PRIVILEGES", "USER_PRIVILEGES", "ENABLED_ROLES", "APPLICABLE_ROLES",
            "ST_GEOMETRY_COLUMNS", "ST_SPATIAL_REFERENCE_SYSTEMS", "ST_UNITS_OF_MEASURE", "GEOMETRY_COLUMNS",
            "SPATIAL_REF_SYS");

    private final StatementClassifier classifier;
    private final String connection;
    private final AccessLevel access;
    private final boolean allowDrop;
    private final boolean allowCall;
    private final String defaultSchema;
    private final List<String> schemas;
    private final List<TablePattern> denyTables;
    private final List<TablePattern> denyTableData;

    public SqlPolicy(StatementClassifier classifier, ConnectionProfile profile) {
        this.classifier = classifier;
        this.connection = profile.name();
        this.access = profile.access();
        this.allowDrop = profile.allowDrop();
        this.allowCall = profile.allowCall();
        this.defaultSchema = profile.database();
        this.schemas = profile.schemas();
        this.denyTables = profile.denyTables().stream().map(TablePattern::new).toList();
        this.denyTableData = profile.denyTableData().stream().map(TablePattern::new).toList();
    }

    /** True when the profile limits which schemas, tables or rows the agent may use. */
    public boolean restrictsReach() {
        return !schemas.isEmpty() || !denyTables.isEmpty() || !denyTableData.isEmpty();
    }

    /** Checks a statement for {@code run_query} ({@link Tier#READ}), {@code execute_write} or {@code execute_ddl}. */
    public Classification check(String sql, Tier toolTier) throws SqlRejectedException {
        Classification c = classifier.classify(sql);
        checkTier(c, toolTier);
        checkAccess(c);
        checkReach(c);
        return c;
    }

    /**
     * Checks the statement given to {@code explain_query}: a query, or a DML statement when the
     * profile allows writes and {@code analyze} is off.
     */
    public Classification checkExplainable(String sql, boolean analyze) throws SqlRejectedException {
        Classification c = classifier.classify(sql);
        StatementKind kind = c.kind();
        if (kind == StatementKind.EXPLAIN) {
            throw new SqlRejectedException("Pass the statement without EXPLAIN; explain_query adds it.");
        }
        if (kind.isDml()) {
            if (analyze) {
                throw new SqlRejectedException("analyze runs the statement, so it is only allowed for SELECT, TABLE "
                        + "and VALUES.");
            }
            if (!access.allowsWrites()) {
                throw new SqlRejectedException("Connection '" + connection + "' is read-only, so explain_query only "
                        + "explains SELECT, TABLE and VALUES statements on it.");
            }
        } else if (!kind.isQuery()) {
            throw new SqlRejectedException("explain_query explains SELECT, TABLE, VALUES, INSERT, REPLACE, UPDATE and "
                    + "DELETE statements; this is " + c.label() + ".");
        }
        checkReach(c);
        return c;
    }

    private void checkTier(Classification c, Tier toolTier) throws SqlRejectedException {
        Tier tier = c.kind().tier();
        if (tier == toolTier) {
            return;
        }
        String what = c.label();
        String hint = switch (tier) {
            case READ -> "Use run_query.";
            case WRITE -> access.allowsWrites() ? "Use execute_write."
                    : "Connection '" + connection + "' is read-only, so it does not accept writes.";
            case DDL -> access.allowsDdl() ? "Use execute_ddl."
                    : "Connection '" + connection + "' does not allow DDL (access: " + access + ").";
        };
        String tool = switch (toolTier) {
            case READ -> "run_query only runs reads (SELECT, WITH ... SELECT, TABLE, VALUES, SHOW, DESCRIBE, EXPLAIN)";
            case WRITE -> "execute_write only runs INSERT, UPDATE, DELETE and REPLACE";
            case DDL -> "execute_ddl only runs CREATE, ALTER, DROP, TRUNCATE and RENAME for tables, views and indexes";
        };
        throw new SqlRejectedException("This is " + what + ", and " + tool + ". " + hint);
    }

    private void checkAccess(Classification c) throws SqlRejectedException {
        Tier tier = c.kind().tier();
        if (tier == Tier.WRITE && !access.allowsWrites()) {
            throw new SqlRejectedException("Connection '" + connection + "' is read-only, so it does not accept writes.");
        }
        if (tier == Tier.DDL && !access.allowsDdl()) {
            throw new SqlRejectedException("Connection '" + connection + "' does not allow DDL (access: " + access + ").");
        }
        if (c.kind() == StatementKind.CALL && !allowCall) {
            throw new SqlRejectedException("CALL is not enabled for connection '" + connection + "'.");
        }
        if (c.dropsData() && !allowDrop) {
            String what = c.kind() == StatementKind.CREATE_TABLE || c.kind() == StatementKind.CREATE_INDEX
                    ? "CREATE OR REPLACE drops the existing " + (c.kind() == StatementKind.CREATE_TABLE ? "table" : "index")
                            + " first"
                    : c.label() + " can destroy data";
            throw new SqlRejectedException(what + ", which needs allowDrop: true on connection '" + connection + "'.");
        }
    }

    private void checkReach(Classification c) throws SqlRejectedException {
        // SHOW and DESCRIBE <table> only read definitions; everything else may read rows.
        boolean readsRows = c.kind() != StatementKind.SHOW && c.kind() != StatementKind.DESCRIBE;
        for (String cte : c.cteNames()) {
            for (TablePattern pattern : readsRows ? concat(denyTables, denyTableData) : denyTables) {
                if (pattern.matchesTableName(cte)) {
                    // Inside its own definition (and outside its scope) the name means the real table.
                    throw new SqlRejectedException("The CTE name `" + cte + "` matches a table that is not available "
                            + "on connection '" + connection + "'. Use another name for the CTE.");
                }
            }
        }
        Set<TableRef> tables = c.tables();
        if (tables == null) {
            if (restrictsReach()) {
                throw new SqlRejectedException("The tables this statement uses could not be determined, and connection '"
                        + connection + "' limits which schemas or tables can be used. Use search_objects or "
                        + "describe_table instead.");
            }
        } else {
            for (TableRef table : tables) {
                checkTable(table, readsRows);
            }
        }
        for (TableRef target : c.targets()) {
            String schema = target.schemaOr(defaultSchema);
            if (schema != null && SYSTEM_SCHEMAS.contains(schema.toLowerCase(Locale.ROOT))) {
                throw new SqlRejectedException("Changing objects in the system schema `" + schema + "` is not allowed.");
            }
        }
    }

    private void checkTable(TableRef table, boolean readsRows) throws SqlRejectedException {
        String schema = table.schemaOr(defaultSchema);
        if (!schemas.isEmpty()) {
            if (schema == null) {
                throw new SqlRejectedException("Qualify " + table + " with its schema: connection '" + connection
                        + "' has no default schema.");
            }
            if (!schemas.contains(schema) && !schema.equalsIgnoreCase("information_schema")) {
                throw new SqlRejectedException("Schema `" + schema + "` is not available on connection '" + connection
                        + "'. Available schemas: " + String.join(", ", schemas) + ".");
            }
        }
        for (TablePattern pattern : denyTables) {
            if (pattern.matches(schema, table.name())) {
                throw new SqlRejectedException("Table " + new TableRef(schema, table.name())
                        + " is not available on connection '" + connection + "': the connection's settings block "
                        + "it. " + ONLY_THE_USER);
            }
        }
        if (!readsRows) {
            return;
        }
        if (schema != null && restrictsReach()) {
            String lower = schema.toLowerCase(Locale.ROOT);
            if (VALUE_HOLDING_SCHEMAS.contains(lower)
                    || (lower.equals("information_schema") && !STRUCTURE_VIEWS.contains(table.name().toUpperCase(Locale.ROOT)))) {
                throw new SqlRejectedException(new TableRef(schema, table.name()) + " is not available on connection '"
                        + connection + "': it can hold values from tables the connection's settings block. Use "
                        + "search_objects, describe_table or information_schema's structure tables (TABLES, COLUMNS, "
                        + "STATISTICS and similar).");
            }
        }
        for (TablePattern pattern : denyTableData) {
            if (pattern.matches(schema, table.name())) {
                throw new SqlRejectedException("The rows of table " + new TableRef(schema, table.name())
                        + " are not available on connection '" + connection + "': the connection's settings allow "
                        + "only its structure (describe_table). " + ONLY_THE_USER);
            }
        }
    }

    /** Applies the schema allowlist and {@code denyTables} to one table, as describe_table does. */
    public void checkTableAccess(String schema, String table) throws SqlRejectedException {
        checkTable(new TableRef(schema, table), false);
    }

    /** Whether the profile shows this table's structure but refuses statements that use its rows. */
    public boolean isDataDenied(String schema, String table) {
        for (TablePattern pattern : denyTableData) {
            if (pattern.matches(schema, table)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code denyTables} (not the schema allowlist) hides this table. */
    public boolean isTableDenied(String schema, String table) {
        for (TablePattern pattern : denyTables) {
            if (pattern.matches(schema, table)) {
                return true;
            }
        }
        return false;
    }

    private static List<TablePattern> concat(List<TablePattern> a, List<TablePattern> b) {
        if (b.isEmpty()) {
            return a;
        }
        List<TablePattern> out = new java.util.ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    /** Whether a schema is outside the allowlist ({@code information_schema} is always allowed). */
    public boolean isSchemaDenied(String schema) {
        return !schemas.isEmpty() && schema != null && !schemas.contains(schema)
                && !schema.equalsIgnoreCase("information_schema");
    }

    /** Whether the profile hides this table from search results and descriptions. */
    public boolean isDenied(String schema, String table) {
        if (isSchemaDenied(schema)) {
            return true;
        }
        for (TablePattern pattern : denyTables) {
            if (pattern.matches(schema, table)) {
                return true;
            }
        }
        return false;
    }

    public List<String> schemas() {
        return schemas;
    }

    public String defaultSchema() {
        return defaultSchema;
    }

    public String connection() {
        return connection;
    }
}
