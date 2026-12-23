package io.github.culinablaz.safersqlmcp.dialect.postgres.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.GlobPattern;
import io.github.culinablaz.safersqlmcp.sql.SqlEngine;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.token.MaskedColumns;

/** PostgreSQL SQL: {@link PostgresClassifier}, and where PostgreSQL keeps values. */
public final class PostgresEngine implements SqlEngine {

    /** Schemas whose objects writes and DDL may never change. */
    public static final Set<String> SYSTEM_SCHEMAS = Set.of("pg_catalog", "information_schema", "pg_toast");

    /**
     * The {@code pg_catalog} tables and views that only describe structure. With limited reach the others are
     * refused: some hold values ({@code pg_statistic} and {@code pg_stats} have column histograms,
     * {@code pg_stat_activity} the SQL other sessions run, {@code pg_largeobject} data, {@code pg_sequences} the
     * sequences' values), and new ones appear with new versions. {@code information_schema} only describes
     * structure in PostgreSQL.
     */
    static final Set<String> STRUCTURE_TABLES = Set.of(
            "pg_namespace", "pg_class", "pg_attribute", "pg_attrdef", "pg_index", "pg_constraint", "pg_type",
            "pg_proc", "pg_description", "pg_inherits", "pg_depend", "pg_am", "pg_opclass", "pg_operator", "pg_cast",
            "pg_collation", "pg_enum", "pg_range", "pg_extension", "pg_trigger", "pg_policy", "pg_rewrite",
            "pg_language", "pg_partitioned_table", "pg_foreign_table", "pg_foreign_server", "pg_foreign_data_wrapper",
            "pg_tablespace", "pg_database", "pg_roles", "pg_auth_members", "pg_tables", "pg_views", "pg_matviews",
            "pg_indexes", "pg_policies", "pg_rules", "pg_settings", "pg_event_trigger", "pg_publication",
            "pg_publication_tables", "pg_sequence",
            // counts of rows, scans and blocks per table and index: no values
            "pg_stat_user_tables", "pg_stat_user_indexes", "pg_stat_all_tables", "pg_stat_all_indexes",
            "pg_statio_user_tables", "pg_statio_user_indexes", "pg_statio_all_tables", "pg_statio_all_indexes");

    /**
     * PostgreSQL's reserved words, which never name a column unquoted. Non-reserved keywords ({@code key},
     * {@code name}, {@code value}) can, so they are not here.
     */
    static final Set<String> RESERVED = Set.of("ALL", "ANALYSE", "ANALYZE", "AND", "ANY", "ARRAY", "AS", "ASC",
            "ASYMMETRIC", "BOTH", "CASE", "CAST", "CHECK", "COLLATE", "COLUMN", "CONSTRAINT", "CREATE",
            "CURRENT_CATALOG", "CURRENT_DATE", "CURRENT_ROLE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER",
            "DEFAULT", "DEFERRABLE", "DESC", "DISTINCT", "DO", "ELSE", "END", "EXCEPT", "FALSE", "FETCH", "FOR",
            "FOREIGN", "FROM", "GRANT", "GROUP", "HAVING", "IN", "INITIALLY", "INTERSECT", "INTO", "LATERAL", "LEADING",
            "LIMIT", "LOCALTIME", "LOCALTIMESTAMP", "NOT", "NULL", "OFFSET", "ON", "ONLY", "OR", "ORDER", "PLACING",
            "PRIMARY", "REFERENCES", "RETURNING", "SELECT", "SESSION_USER", "SOME", "SYMMETRIC", "SYSTEM_USER",
            "TABLE", "THEN", "TO", "TRAILING", "TRUE", "UNION", "UNIQUE", "USER", "USING", "VARIADIC", "WHEN", "WHERE",
            "WINDOW", "WITH");

    /** A table name or alias alone is its whole row, and RENAME without COLUMN renames a column. */
    private static final MaskedColumns.Rules MASK_RULES = new MaskedColumns.Rules(RESERVED, true, true);

    private final PostgresClassifier classifier = new PostgresClassifier();

    @Override
    public Classification classify(String sql) throws SqlRejectedException {
        return classifier.classify(sql);
    }

    @Override
    public void checkMasks(Classification statement, List<GlobPattern> masks, String connection)
            throws SqlRejectedException {
        MaskedColumns.check(statement, PostgresLexer.tokenize(statement.sql()), MASK_RULES, masks, connection);
    }

    @Override
    public ChangeShape changeShape(Classification write) {
        return PostgresChangeShapes.of(write);
    }

    @Override
    public ColumnChange columnChange(Classification ddl) {
        try {
            return ddl.kind() == StatementKind.ALTER_TABLE ? ColumnChange.read(PostgresLexer.tokenize(ddl.sql())) : null;
        } catch (SqlRejectedException e) {
            return null;
        }
    }

    @Override
    public Set<String> setColumns(Classification write) {
        return PostgresChangeShapes.setColumns(write);
    }

    @Override
    public String nameKey(String name) {
        return name;
    }

    @Override
    public Set<String> systemSchemas() {
        return SYSTEM_SCHEMAS;
    }

    @Override
    public String catalogSchema() {
        return "information_schema";
    }

    /**
     * {@code pg_catalog} is searched first whatever {@code search_path} says, so an unqualified {@code pg_stats}
     * is the catalog's: every name that starts with {@code pg_} counts as a catalog table, wherever it is.
     */
    @Override
    public boolean holdsCopiedValues(String schema, String table) {
        String s = schema.toLowerCase(Locale.ROOT);
        String t = table.toLowerCase(Locale.ROOT);
        if (s.equals("information_schema")) {
            return false;
        }
        return (s.equals("pg_catalog") || s.equals("pg_toast") || t.startsWith("pg_")) && !STRUCTURE_TABLES.contains(t);
    }

    @Override
    public String structureTablesHint() {
        return "information_schema, or pg_catalog's structure tables (pg_class, pg_attribute, pg_index and similar)";
    }

    /** {@code dblink}, {@code COPY ... TO PROGRAM} and untrusted languages work in a read-only transaction too. */
    @Override
    public boolean functionsMayAct() {
        return true;
    }

    @Override
    public boolean mayShowValues(Classification c) {
        return c.kind() != StatementKind.SHOW;
    }
}
