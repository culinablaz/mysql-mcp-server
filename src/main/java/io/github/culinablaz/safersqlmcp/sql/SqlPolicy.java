package io.github.culinablaz.safersqlmcp.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;

/**
 * Applies one connection profile's rules to a classified statement: the tool's tier, the
 * profile's access level, {@code allowDrop} and {@code allowCall}, the {@code schemas}
 * allowlist, {@code denyTableData}, {@code maskColumns}, and the system schemas that writes and
 * DDL may never touch.
 *
 * <p>Data reach is best effort: a view, a trigger or a procedure run with CALL can reach tables the
 * statement does not name. Stored functions are refused when the profile limits reach, since what
 * they read cannot be seen from the statement. The account's grants are what actually limit it.
 *
 * <p>These rules are the same for every database; the driver's {@link SqlEngine} reads the SQL.
 */
public final class SqlPolicy {

    /**
     * Ends every message about the connection's settings. Agents read a bare "only the user can change
     * them" as "the user can allow it in chat", and offer that.
     */
    public static final String ONLY_THE_USER = "Only the user can change them, in the setup page or the config "
            + "file; a go-ahead in chat does not.";

    private final SqlEngine engine;
    private final String connection;
    private final AccessLevel access;
    private final boolean allowDrop;
    private final boolean allowCall;
    private final String defaultSchema;
    private final List<String> schemas;
    private final List<TablePattern> denyTableData;
    private final List<GlobPattern> masks;
    private volatile StoredFunctions storedFunctions = StoredFunctions.NONE;

    private volatile ActingFunctions actingFunctions = ActingFunctions.NONE;

    /** A policy whose unqualified names are in the profile's {@code database}, as in MySQL. */
    public SqlPolicy(SqlEngine engine, ConnectionProfile profile) {
        this(engine, profile, profile.database());
    }

    /** @param defaultSchema the schema an unqualified name is in, or {@code null} when there is none */
    public SqlPolicy(SqlEngine engine, ConnectionProfile profile, String defaultSchema) {
        this.engine = engine;
        this.connection = profile.name();
        this.access = profile.access();
        this.allowDrop = profile.allowDrop();
        this.allowCall = profile.allowCall();
        this.defaultSchema = defaultSchema;
        this.schemas = profile.schemas();
        this.denyTableData = profile.denyTableData().stream().map(TablePattern::new).toList();
        this.masks = profile.maskColumns().stream().map(GlobPattern::new).toList();
    }

    /** Where the names of the server's stored functions come from; set once the profile has a connection pool. */
    public void storedFunctions(StoredFunctions source) {
        this.storedFunctions = source == null ? StoredFunctions.NONE : source;
    }

    /** Where a statement's functions are looked up; set once the profile has a connection pool. */
    public void actingFunctions(ActingFunctions source) {
        this.actingFunctions = source == null ? ActingFunctions.NONE : source;
    }

    /**
     * True when the profile limits which schemas, tables, rows or column values the agent may use.
     * Such a profile also refuses the places where the server keeps copies of values.
     */
    public boolean restrictsReach() {
        return !schemas.isEmpty() || !denyTableData.isEmpty() || !masks.isEmpty();
    }

    /** Checks a statement for {@code run_query} ({@link Tier#READ}), {@code execute_write} or {@code execute_ddl}. */
    public Classification check(String sql, Tier toolTier) throws SqlRejectedException {
        Classification c = engine.classify(sql);
        checkTier(c, toolTier);
        checkAccess(c);
        checkReach(c);
        checkFunctions(c);
        checkActingFunctions(c);
        checkMasks(c);
        return c;
    }

    /**
     * Checks the statement given to {@code explain_query}: a query, or a DML statement when the
     * profile allows writes and {@code analyze} is off.
     */
    public Classification checkExplainable(String sql, boolean analyze) throws SqlRejectedException {
        Classification c = engine.classify(sql);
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
        checkFunctions(c);
        checkActingFunctions(c);
        checkMasks(c);
        return c;
    }

    /**
     * On every profile: a function whose effects neither a read-only transaction nor a rollback holds back would
     * make a read a write, and a dry run a real change. CALL is left out, since {@code allowCall} is the user's
     * word that procedures may do what their author wrote.
     */
    private void checkActingFunctions(Classification c) throws SqlRejectedException {
        if (!engine.functionsMayAct() || c.kind() == StatementKind.CALL || c.kind() == StatementKind.SHOW) {
            return;
        }
        Set<String> calls = c.calls().stream().map(FunctionCall::name).collect(Collectors.toUnmodifiableSet());
        Set<String> acting = actingFunctions.among(calls, c.identifiers());
        if (!acting.isEmpty()) {
            String name = acting.iterator().next();
            throw new SqlRejectedException("The function " + name + "() is not available through this server: it can "
                    + "act outside the transaction (it runs SQL built as text, uses COPY, dblink or a similar function, "
                    + "or is written in a language the server cannot check), so read-only mode and rollback do not "
                    + "hold it back. Query the tables directly, without " + name + ".");
        }
    }

    /**
     * A stored function reads whatever its author wrote, with no table named in the statement, so a
     * profile that limits reach refuses them: every schema-qualified call (only stored functions
     * are called that way), and a bare name that is a stored function on the server. A built-in
     * function wins over a stored one of the same name when called bare, so that case is only
     * refused more than needed, never less.
     */
    private void checkFunctions(Classification c) throws SqlRejectedException {
        if (!restrictsReach() || c.calls().isEmpty()) {
            return;
        }
        Set<String> stored = null;
        for (FunctionCall call : c.calls()) {
            if (!call.qualified()) {
                if (stored == null) {
                    stored = storedFunctions.names();
                }
                if (!mayBeStored(call.name(), stored)) {
                    continue;
                }
            }
            throw new SqlRejectedException("The stored function " + call + " is not available on connection '"
                    + connection + "': the connection's settings limit which schemas, tables or column values can "
                    + "be read, and what a stored function reads cannot be checked. Query the tables directly. "
                    + ONLY_THE_USER);
        }
    }

    /**
     * Whether a bare call may run a stored function. MySQL and MariaDB ignore accents in routine names, so
     * {@code gét_token(1)} runs {@code get_token}. No built-in function has a name outside ASCII, so such a
     * call is always taken for a stored one; and an accented stored name matches whatever stands in its
     * accented places.
     */
    private static boolean mayBeStored(String name, Set<String> stored) {
        if (!isAscii(name) || stored.contains(name)) {
            return true;
        }
        for (String s : stored) {
            if (!isAscii(s) && s.length() == name.length() && IntStream.range(0, s.length())
                    .allMatch(i -> s.charAt(i) == name.charAt(i) || s.charAt(i) >= 0x80)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAscii(String s) {
        return s.chars().allMatch(c -> c < 0x80);
    }

    /** Masked columns show *** and may not be used in any way that reveals their values. */
    private void checkMasks(Classification c) throws SqlRejectedException {
        if (masks.isEmpty()) {
            return;
        }
        Classification statement = c.kind() == StatementKind.EXPLAIN && c.inner() != null ? c.inner() : c;
        engine.checkMasks(statement, masks, connection);
    }

    /** Ends a refusal the agent can only get past by asking the user to change the connection. */
    private static final String ONLY_USER = " If the task needs it, tell the user: only they can change a connection's "
            + "settings, in the setup page.";

    private void checkTier(Classification c, Tier toolTier) throws SqlRejectedException {
        Tier tier = c.kind().tier();
        if (tier == toolTier) {
            return;
        }
        String what = c.label();
        String hint = switch (tier) {
            case READ -> "Use run_query.";
            case WRITE -> access.allowsWrites() ? "Use execute_write."
                    : "Connection '" + connection + "' is read-only, so it does not accept writes." + ONLY_USER;
            case DDL -> access.allowsDdl() ? "Use execute_ddl."
                    : "Connection '" + connection + "' does not allow DDL (access: " + access + ")." + ONLY_USER;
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
            throw new SqlRejectedException("Connection '" + connection + "' is read-only, so it does not accept writes."
                    + ONLY_USER);
        }
        if (tier == Tier.DDL && !access.allowsDdl()) {
            throw new SqlRejectedException("Connection '" + connection + "' does not allow DDL (access: " + access + ")."
                    + ONLY_USER);
        }
        if (c.kind() == StatementKind.CALL && !allowCall) {
            throw new SqlRejectedException("CALL is not enabled for connection '" + connection + "'." + ONLY_USER);
        }
        if (c.dropsData() && !allowDrop) {
            String what = c.kind() == StatementKind.CREATE_TABLE || c.kind() == StatementKind.CREATE_INDEX
                    ? "CREATE OR REPLACE drops the existing " + (c.kind() == StatementKind.CREATE_TABLE ? "table" : "index")
                            + " first"
                    : c.label() + " can destroy data";
            throw new SqlRejectedException(what + ", which needs allowDrop: true on connection '" + connection + "'."
                    + ONLY_USER);
        }
    }

    private void checkReach(Classification c) throws SqlRejectedException {
        // SHOW and DESCRIBE <table> only read definitions; everything else may read rows.
        boolean readsRows = c.kind() != StatementKind.SHOW && c.kind() != StatementKind.DESCRIBE;
        for (String cte : readsRows ? c.cteNames() : Set.<String>of()) {
            for (TablePattern pattern : denyTableData) {
                if (pattern.matchesTableName(cte)) {
                    // Inside its own definition (and outside its scope) the name means the real table.
                    throw new SqlRejectedException("The CTE name `" + cte + "` matches a table whose rows are not "
                            + "available on connection '" + connection + "'. Use another name for the CTE.");
                }
            }
        }
        if (restrictsReach() && engine.showsThroughSubquery(c)) {
            throw new SqlRejectedException("SHOW with a subquery is not available on connection '" + connection
                    + "': the subquery could read values the connection's settings hide. Use LIKE or a plain WHERE, "
                    + "or query information_schema.");
        }
        if (!c.tablesKnown()) {
            if (!schemas.isEmpty() || !denyTableData.isEmpty()) {
                throw new SqlRejectedException("The tables this statement uses could not be determined, and connection '"
                        + connection + "' limits which schemas or tables can be used. Use search_objects or "
                        + "describe_table instead.");
            }
            if (!masks.isEmpty() && engine.mayShowValues(c)) {
                throw new SqlRejectedException(c.label() + " is not available on connection '" + connection
                        + "': it can show values of masked columns (other sessions' SQL, lock data or replication "
                        + "errors). " + ONLY_THE_USER);
            }
        } else {
            for (TableRef table : c.tables()) {
                checkTable(table, readsRows);
            }
        }
        for (TableRef target : c.targets()) {
            String schema = target.schemaOr(defaultSchema);
            if (schema != null && engine.systemSchemas().contains(schema.toLowerCase(Locale.ROOT))) {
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
            if (!schemas.contains(schema) && !schema.equalsIgnoreCase(engine.catalogSchema())) {
                throw new SqlRejectedException("Schema `" + schema + "` is not available on connection '" + connection
                        + "'. Available schemas: " + String.join(", ", schemas) + ".");
            }
        }
        if (!readsRows) {
            return;
        }
        if (schema != null && restrictsReach() && engine.holdsCopiedValues(schema, table.name())) {
            throw new SqlRejectedException(new TableRef(schema, table.name()) + " is not available on connection '"
                    + connection + "': it can hold values from tables the connection's settings block. Use "
                    + "search_objects, describe_table or " + engine.structureTablesHint() + ".");
        }
        for (TablePattern pattern : denyTableData) {
            if (pattern.matches(schema, table.name())) {
                throw new SqlRejectedException("The rows of table " + new TableRef(schema, table.name())
                        + " are not available on connection '" + connection + "': the connection's settings allow "
                        + "only its structure (describe_table). " + ONLY_THE_USER);
            }
        }
    }

    /** Applies the schema allowlist to one table, as describe_table does. */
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

    /** Whether a column's values are masked on this connection. */
    public boolean isMasked(String column) {
        for (GlobPattern pattern : masks) {
            if (pattern.matches(column)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a schema is outside the allowlist (the catalog schema is always allowed). */
    public boolean isSchemaDenied(String schema) {
        return !schemas.isEmpty() && schema != null && !schemas.contains(schema)
                && !schema.equalsIgnoreCase(engine.catalogSchema());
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

    /** The driver's SQL reader this policy applies its rules on top of. */
    public SqlEngine engine() {
        return engine;
    }
}
