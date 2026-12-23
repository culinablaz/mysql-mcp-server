package io.github.culinablaz.safersqlmcp.dialect.postgres;

import java.util.ArrayList;
import java.util.List;

import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresEngine;

/**
 * {@code pg_catalog}, read so the answers have the columns {@link Catalog} documents. Keys read as MySQL's
 * {@code PRI}/{@code UNI}, and {@code engine} is always empty. Covered by {@code PostgresReadIT.searchesAndDescribes}.
 */
final class PostgresCatalog implements Catalog {

    private static final String RELATION = "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n "
            + "ON n.oid = c.relnamespace ";
    private static final String TABLE_TYPE = "CASE c.relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' "
            + "WHEN 'f' THEN 'FOREIGN TABLE' ELSE 'BASE TABLE' END";
    private static final String ROW_ESTIMATE = "CASE WHEN c.reltuples < 0 THEN NULL ELSE c.reltuples::bigint END";
    private static final String TABLE_KINDS = "('r', 'p', 'f')";
    private static final String VIEW_KINDS = "('v', 'm')";
    private static final String ALL_KINDS = "('r', 'p', 'f', 'v', 'm')";
    /**
     * As MySQL fills {@code COLUMN_KEY}: PRI for the primary key's columns, UNI for a column that is unique on its
     * own, MUL for the first column of another index, and nothing for a column no index starts with.
     */
    private static final String COLUMN_KEY = "(SELECT CASE WHEN bool_or(i.indisprimary) THEN 'PRI' "
            + "WHEN bool_or(i.indisunique AND i.indnkeyatts = 1 AND i.indpred IS NULL) THEN 'UNI' "
            + "WHEN bool_or(i.indkey[0] = a.attnum) THEN 'MUL' END FROM pg_catalog.pg_index i "
            + "WHERE i.indrelid = c.oid AND a.attnum = ANY (i.indkey[0:i.indnkeyatts - 1]))";
    private static final String EXTRA = "CASE WHEN a.attidentity IN ('a', 'd') THEN 'identity' "
            + "WHEN a.attgenerated = 's' THEN 'generated' WHEN a.attgenerated = 'v' THEN 'virtual generated' END";
    private static final String COLUMN_DEFAULT = "(SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid) "
            + "FROM pg_catalog.pg_attrdef d WHERE d.adrelid = a.attrelid AND d.adnum = a.attnum)";
    private static final String ATTRIBUTES = "FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c "
            + "ON c.oid = a.attrelid JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace ";

    @Override
    public String tableInfo() {
        return "SELECT " + TABLE_TYPE + " AS table_type, NULL AS engine, " + ROW_ESTIMATE + " AS row_estimate, "
                + "pg_catalog.obj_description(c.oid, 'pg_class') AS comment, NULL AS collation_name " + RELATION
                + "WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN " + ALL_KINDS;
    }

    @Override
    public String columns() {
        return "SELECT a.attname AS name, pg_catalog.format_type(a.atttypid, a.atttypmod) AS type, "
                + "CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END AS nullable, " + COLUMN_DEFAULT + " AS dflt, "
                + COLUMN_KEY + " AS col_key, " + EXTRA + " AS extra, "
                + "pg_catalog.col_description(c.oid, a.attnum) AS comment, NULL AS collation_name " + ATTRIBUTES
                + "WHERE n.nspname = ? AND c.relname = ? AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum";
    }

    @Override
    public String indexes() {
        return "SELECT ic.relname AS name, CASE WHEN i.indisunique THEN 0 ELSE 1 END AS non_unique, "
                + "am.amname AS type, pg_catalog.pg_get_indexdef(i.indexrelid, k.n, true) AS col "
                + "FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid JOIN pg_catalog.pg_am am ON am.oid = ic.relam "
                + "CROSS JOIN LATERAL generate_series(1, i.indnkeyatts) AS k(n) "
                + "WHERE n.nspname = ? AND c.relname = ? ORDER BY i.indisprimary DESC, ic.relname, k.n";
    }

    @Override
    public String foreignKeys() {
        return "SELECT con.conname AS name, a.attname AS col, rn.nspname AS ref_schema, rc.relname AS ref_table, "
                + "ra.attname AS ref_col, " + action("con.confupdtype") + " AS on_update, "
                + action("con.confdeltype") + " AS on_delete "
                + "FROM pg_catalog.pg_constraint con JOIN pg_catalog.pg_class c ON c.oid = con.conrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_class rc ON rc.oid = con.confrelid "
                + "JOIN pg_catalog.pg_namespace rn ON rn.oid = rc.relnamespace "
                + "CROSS JOIN LATERAL unnest(con.conkey, con.confkey) WITH ORDINALITY AS k(col, refcol, pos) "
                + "JOIN pg_catalog.pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.col "
                + "JOIN pg_catalog.pg_attribute ra ON ra.attrelid = con.confrelid AND ra.attnum = k.refcol "
                + "WHERE con.contype = 'f' AND n.nspname = ? AND c.relname = ? ORDER BY con.conname, k.pos";
    }

    /**
     * Keys across schemas count, and so do those a deleted row's own children set off. A partitioned table's key is
     * listed once, not again for each partition that holds it.
     */
    @Override
    public String actingForeignKeys() {
        return "WITH RECURSIVE acting AS (SELECT con.* FROM pg_catalog.pg_constraint con WHERE con.contype = 'f' "
                + "AND (con.confdeltype IN ('c', 'n', 'd') OR con.confupdtype IN ('c', 'n', 'd')) "
                + "AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint up WHERE up.oid = con.conparentid "
                + "AND up.conrelid <> con.conrelid)), "
                + "reached(oid) AS (SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n "
                + "ON n.oid = c.relnamespace WHERE n.nspname = ? "
                + "UNION SELECT a.conrelid FROM reached r JOIN acting a ON a.confrelid = r.oid) "
                + "SELECT n.nspname AS child_schema, c.relname AS child, con.conname AS name, a.attname AS col, "
                + "rn.nspname AS parent_schema, rc.relname AS parent, ra.attname AS parent_col, "
                + action("con.confdeltype") + " AS on_delete, " + action("con.confupdtype") + " AS on_update "
                + "FROM acting con JOIN reached ON reached.oid = con.confrelid "
                + "JOIN pg_catalog.pg_class c ON c.oid = con.conrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_class rc ON rc.oid = con.confrelid "
                + "JOIN pg_catalog.pg_namespace rn ON rn.oid = rc.relnamespace "
                + "CROSS JOIN LATERAL unnest(con.conkey, con.confkey) WITH ORDINALITY AS k(col, refcol, pos) "
                + "JOIN pg_catalog.pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.col "
                + "JOIN pg_catalog.pg_attribute ra ON ra.attrelid = con.confrelid AND ra.attnum = k.refcol "
                + "ORDER BY n.nspname, c.relname, con.conname, k.pos";
    }

    private static String action(String column) {
        return "CASE " + column + " WHEN 'r' THEN 'RESTRICT' WHEN 'c' THEN 'CASCADE' WHEN 'n' THEN 'SET NULL' "
                + "WHEN 'd' THEN 'SET DEFAULT' ELSE 'NO ACTION' END";
    }

    /** An expression part of an index has no column, so such an index is never used to find rows. */
    @Override
    public String uniqueKeyColumns() {
        return "SELECT ic.relname, a.attname, CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END "
                + "FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid "
                + "CROSS JOIN LATERAL unnest(i.indkey[0:i.indnkeyatts - 1]) WITH ORDINALITY AS k(attnum, pos) "
                + "LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum "
                + "WHERE i.indisunique AND i.indpred IS NULL AND n.nspname = ? AND c.relname = ? "
                + "ORDER BY i.indisprimary DESC, ic.relname, k.pos";
    }

    @Override
    public String generatedKeyColumn() {
        return "SELECT a.attname " + ATTRIBUTES + "WHERE n.nspname = ? AND c.relname = ? AND a.attnum > 0 "
                + "AND NOT a.attisdropped AND (a.attidentity IN ('a', 'd') OR " + COLUMN_DEFAULT
                + " LIKE 'nextval(%') ORDER BY a.attnum LIMIT 1";
    }

    @Override
    public String rowEstimate() {
        return "SELECT " + ROW_ESTIMATE + " " + RELATION + "WHERE n.nspname = ? AND c.relname = ?";
    }

    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    @Override
    public Query searchSchemas(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT n.nspname AS schema_name, pg_catalog.pg_encoding_to_char(d.encoding) AS charset, "
                + "d.datcollate AS collation_name, (SELECT count(*) FROM pg_catalog.pg_class c "
                + "WHERE c.relnamespace = n.oid AND c.relkind IN " + ALL_KINDS + ") AS tables "
                + "FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_database d ON d.datname = current_database() "
                + "WHERE LOWER(n.nspname) LIKE LOWER(?) AND n.nspname NOT LIKE 'pg\\_%'"
                + filter("n.nspname", new Scope(null, scope.allowlist()), params)
                + " ORDER BY n.nspname LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchTables(boolean views, String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT n.nspname AS schema_name, c.relname AS table_name, " + TABLE_TYPE + " AS table_type, "
                + "NULL AS engine, " + ROW_ESTIMATE + " AS row_estimate, "
                + "pg_catalog.obj_description(c.oid, 'pg_class') AS comment " + RELATION
                + "WHERE LOWER(c.relname) LIKE LOWER(?) AND c.relkind IN " + (views ? VIEW_KINDS : TABLE_KINDS)
                + " AND n.nspname NOT LIKE 'pg\\_toast%'" + filter("n.nspname", scope, params)
                + " ORDER BY n.nspname, c.relname LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchColumns(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT n.nspname AS schema_name, c.relname AS table_name, a.attname AS column_name, "
                + "pg_catalog.format_type(a.atttypid, a.atttypmod) AS column_type, "
                + "CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END AS nullable, " + COLUMN_KEY + " AS column_key, "
                + COLUMN_DEFAULT + " AS column_default, " + EXTRA + " AS extra, "
                + "pg_catalog.col_description(c.oid, a.attnum) AS comment " + ATTRIBUTES
                + "WHERE LOWER(a.attname) LIKE LOWER(?) AND a.attnum > 0 AND NOT a.attisdropped "
                + "AND c.relkind IN " + ALL_KINDS + filter("n.nspname", scope, params)
                + " ORDER BY n.nspname, c.relname, a.attnum LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchIndexes(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT n.nspname AS schema_name, c.relname AS table_name, ic.relname AS index_name, "
                + "CASE WHEN i.indisunique THEN 0 ELSE 1 END AS non_unique, am.amname AS index_type, "
                + "(SELECT string_agg(pg_catalog.pg_get_indexdef(i.indexrelid, k, true), ',' ORDER BY k) "
                + "FROM generate_series(1, i.indnkeyatts) AS k) AS index_columns "
                + "FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indrelid "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid JOIN pg_catalog.pg_am am ON am.oid = ic.relam "
                + "WHERE LOWER(ic.relname) LIKE LOWER(?) AND n.nspname NOT LIKE 'pg\\_toast%'"
                + filter("n.nspname", scope, params)
                + " ORDER BY n.nspname, c.relname, ic.relname LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchRoutines(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT n.nspname AS schema_name, p.proname AS routine_name, CASE p.prokind "
                + "WHEN 'p' THEN 'PROCEDURE' WHEN 'a' THEN 'AGGREGATE' WHEN 'w' THEN 'WINDOW' ELSE 'FUNCTION' END "
                + "AS routine_type, pg_catalog.pg_get_function_result(p.oid) AS returns_type, "
                + "pg_catalog.obj_description(p.oid, 'pg_proc') AS comment "
                + "FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace "
                + "WHERE LOWER(p.proname) LIKE LOWER(?)" + filter("n.nspname", scope, params)
                + " ORDER BY n.nspname, p.proname LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static String filter(String column, Scope scope, List<Object> params) {
        return scope.filter(column, PostgresEngine.SYSTEM_SCHEMAS, params);
    }
}
