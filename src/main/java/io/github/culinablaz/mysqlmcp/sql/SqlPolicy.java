package io.github.culinablaz.mysqlmcp.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;

/**
 * Applies one connection profile's rules to a classified statement: the tool's tier, the
 * profile's access level, {@code allowDrop} and {@code allowCall}, the {@code schemas}
 * allowlist, {@code denyTables}, and the system schemas that writes and DDL may never touch.
 *
 * <p>Data reach is best effort: a view or stored routine can reach tables the statement does
 * not name. The MySQL grants are what actually limit the account.
 */
public final class SqlPolicy {

    /** Schemas whose objects writes and DDL may never change. */
    public static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "sys", "information_schema", "performance_schema");

    private final StatementClassifier classifier;
    private final String connection;
    private final AccessLevel access;
    private final boolean allowDrop;
    private final boolean allowCall;
    private final String defaultSchema;
    private final List<String> schemas;
    private final List<TablePattern> denyTables;

    public SqlPolicy(StatementClassifier classifier, ConnectionProfile profile) {
        this.classifier = classifier;
        this.connection = profile.name();
        this.access = profile.access();
        this.allowDrop = profile.allowDrop();
        this.allowCall = profile.allowCall();
        this.defaultSchema = profile.database();
        this.schemas = profile.schemas();
        this.denyTables = profile.denyTables().stream().map(TablePattern::new).toList();
    }

    /** True when the profile limits which schemas or tables the agent may use. */
    public boolean restrictsReach() {
        return !schemas.isEmpty() || !denyTables.isEmpty();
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
        for (String cte : c.cteNames()) {
            for (TablePattern pattern : denyTables) {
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
                checkTable(table);
            }
        }
        for (TableRef target : c.targets()) {
            String schema = target.schemaOr(defaultSchema);
            if (schema != null && SYSTEM_SCHEMAS.contains(schema.toLowerCase(Locale.ROOT))) {
                throw new SqlRejectedException("Changing objects in the system schema `" + schema + "` is not allowed.");
            }
        }
    }

    private void checkTable(TableRef table) throws SqlRejectedException {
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
                        + "it. Only the user can change them.");
            }
        }
    }

    /** Applies the schema allowlist and {@code denyTables} to one table, as describe_table does. */
    public void checkTableAccess(String schema, String table) throws SqlRejectedException {
        checkTable(new TableRef(schema, table));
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
