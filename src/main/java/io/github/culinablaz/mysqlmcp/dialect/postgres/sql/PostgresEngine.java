package io.github.culinablaz.mysqlmcp.dialect.postgres.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.sql.ChangeShape;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.GlobPattern;
import io.github.culinablaz.mysqlmcp.sql.SqlEngine;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.StatementKind;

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
            "pg_publication_tables", "pg_sequence");

    private final PostgresClassifier classifier = new PostgresClassifier();

    @Override
    public Classification classify(String sql) throws SqlRejectedException {
        return classifier.classify(sql);
    }

    /** Masked columns come with the write path; until then a postgres profile with masks does not load. */
    @Override
    public void checkMasks(Classification statement, List<GlobPattern> masks, String connection)
            throws SqlRejectedException {
        if (!masks.isEmpty()) {
            throw new SqlRejectedException("Masked columns are not supported on PostgreSQL connections yet.");
        }
    }

    @Override
    public ChangeShape changeShape(Classification write) {
        return ChangeShape.OTHER;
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

    @Override
    public boolean mayShowValues(Classification c) {
        return c.kind() != StatementKind.SHOW;
    }
}
