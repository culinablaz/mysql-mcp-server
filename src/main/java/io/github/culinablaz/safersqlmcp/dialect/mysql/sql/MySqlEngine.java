package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.GlobPattern;
import io.github.culinablaz.safersqlmcp.sql.SqlEngine;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.token.MaskedColumns;
import io.github.culinablaz.safersqlmcp.sql.token.TableScan;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/** MySQL and MariaDB SQL: {@link StatementClassifier}, {@link MaskedColumns}, and where these servers keep values. */
public final class MySqlEngine implements SqlEngine {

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

    /** MySQL has no whole-row values, and RENAME always needs COLUMN to rename a column. */
    private static final MaskedColumns.Rules MASK_RULES = new MaskedColumns.Rules(MaskedColumns.MYSQL_RESERVED, false,
            false);

    private final StatementClassifier classifier = new StatementClassifier();

    @Override
    public Classification classify(String sql) throws SqlRejectedException {
        return classifier.classify(sql);
    }

    @Override
    public void checkMasks(Classification statement, List<GlobPattern> masks, String connection)
            throws SqlRejectedException {
        MaskedColumns.check(statement, SqlLexer.tokenize(statement.sql(), true), MASK_RULES, masks, connection);
    }

    @Override
    public ChangeShape changeShape(Classification write) {
        return ChangeShapes.of(write);
    }

    @Override
    public ColumnChange columnChange(Classification ddl) {
        try {
            return ddl.kind() == StatementKind.ALTER_TABLE ? ColumnChange.read(SqlLexer.tokenize(ddl.sql(), true)) : null;
        } catch (SqlRejectedException e) {
            return null;
        }
    }

    @Override
    public Set<String> setColumns(Classification write) {
        return ChangeShapes.setColumns(write);
    }

    /**
     * Whether an UPDATE or DELETE has its own WHERE clause with a subquery in it, which
     * {@code sql_safe_updates} refuses even when the key is compared.
     */
    public static boolean whereHasSubquery(Classification c) {
        return ChangeShapes.whereHasSubquery(c);
    }

    /**
     * The tables a view's definition reads, as {@code information_schema.VIEWS} prints it: names with their
     * schema, except the view's own CTEs. Empty when none can be found.
     */
    public static Set<TableRef> viewTables(String definition) {
        try {
            TableScan.Result r = TableScan.scan(SqlLexer.tokenize(definition, true));
            Set<TableRef> out = new LinkedHashSet<>(r.tables());
            out.removeIf(t -> t.schema() == null && r.cteNames().contains(t.name().toLowerCase(Locale.ROOT)));
            return out;
        } catch (SqlRejectedException e) {
            return Set.of();
        }
    }

    /** The tables behind a query's aliases, by alias in lower case; an alias that stands for two tables is left out. */
    public static Map<String, TableRef> aliases(String sql) {
        try {
            return TableScan.scan(SqlLexer.tokenize(sql, true)).aliases();
        } catch (SqlRejectedException e) {
            return Map.of();
        }
    }

    @Override
    public boolean showsThroughSubquery(Classification c) throws SqlRejectedException {
        return c.kind() == StatementKind.SHOW && ShowAnalyzer.hasSubquery(SqlLexer.tokenize(c.sql(), true));
    }

    @Override
    public Set<String> systemSchemas() {
        return SYSTEM_SCHEMAS;
    }

    @Override
    public String catalogSchema() {
        return "information_schema";
    }

    @Override
    public boolean holdsCopiedValues(String schema, String table) {
        String lower = schema.toLowerCase(Locale.ROOT);
        return VALUE_HOLDING_SCHEMAS.contains(lower)
                || (lower.equals("information_schema") && !STRUCTURE_VIEWS.contains(table.toUpperCase(Locale.ROOT)));
    }

    @Override
    public String structureTablesHint() {
        return "information_schema's structure tables (TABLES, COLUMNS, STATISTICS and similar)";
    }

    /** SHOW forms that print SQL text or row data from outside the statement; any other unknown-table statement. */
    private static final Set<String> VALUE_SHOWING = Set.of("PROCESSLIST", "ENGINE", "REPLICA", "SLAVE", "BINLOG",
            "RELAYLOG");

    @Override
    public boolean mayShowValues(Classification c) throws SqlRejectedException {
        if (c.kind() != StatementKind.SHOW) {
            return true;
        }
        for (Token t : SqlLexer.tokenize(c.sql(), true)) {
            if (t.is(TokenType.WORD) && VALUE_SHOWING.contains(t.upper())) {
                return true;
            }
        }
        return false;
    }
}
