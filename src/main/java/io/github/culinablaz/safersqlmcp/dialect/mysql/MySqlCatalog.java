package io.github.culinablaz.safersqlmcp.dialect.mysql;

import java.util.ArrayList;
import java.util.List;

import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.MySqlEngine;

/** {@code information_schema} as MySQL and MariaDB have it. */
final class MySqlCatalog implements Catalog {

    private final String indexColumn;

    /** @param indexColumn SQL for one column of an index in {@code STATISTICS} ({@link MySqlQuirk#INDEX_EXPRESSIONS}) */
    MySqlCatalog(String indexColumn) {
        this.indexColumn = indexColumn;
    }

    String indexColumn() {
        return indexColumn;
    }

    @Override
    public String tableInfo() {
        return "SELECT TABLE_TYPE AS table_type, ENGINE AS engine, TABLE_ROWS AS row_estimate, "
                + "TABLE_COMMENT AS comment, TABLE_COLLATION AS collation_name "
                + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
    }

    @Override
    public String columns() {
        return "SELECT COLUMN_NAME AS name, COLUMN_TYPE AS type, IS_NULLABLE AS nullable, COLUMN_DEFAULT AS dflt, "
                + "COLUMN_KEY AS col_key, EXTRA AS extra, COLUMN_COMMENT AS comment, "
                + "COLLATION_NAME AS collation_name FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
    }

    @Override
    public String indexes() {
        return "SELECT INDEX_NAME AS name, NON_UNIQUE AS non_unique, INDEX_TYPE AS type, "
                + indexColumn + " AS col FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY INDEX_NAME = 'PRIMARY' DESC, INDEX_NAME, "
                + "SEQ_IN_INDEX";
    }

    @Override
    public String foreignKeys() {
        return "SELECT k.CONSTRAINT_NAME AS name, k.COLUMN_NAME AS col, k.REFERENCED_TABLE_SCHEMA AS ref_schema, "
                + "k.REFERENCED_TABLE_NAME AS ref_table, k.REFERENCED_COLUMN_NAME AS ref_col, "
                + "r.UPDATE_RULE AS on_update, r.DELETE_RULE AS on_delete "
                + "FROM information_schema.KEY_COLUMN_USAGE k JOIN information_schema.REFERENTIAL_CONSTRAINTS r "
                + "ON r.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = k.CONSTRAINT_NAME "
                + "AND r.TABLE_NAME = k.TABLE_NAME WHERE k.TABLE_SCHEMA = ? AND k.TABLE_NAME = ? "
                + "AND k.REFERENCED_TABLE_NAME IS NOT NULL ORDER BY k.CONSTRAINT_NAME, k.ORDINAL_POSITION";
    }

    /** Keys between tables of one database only. */
    @Override
    public String actingForeignKeys() {
        return "SELECT k.TABLE_SCHEMA AS child_schema, k.TABLE_NAME AS child, k.CONSTRAINT_NAME AS name, "
                + "k.COLUMN_NAME AS col, k.REFERENCED_TABLE_SCHEMA AS parent_schema, k.REFERENCED_TABLE_NAME AS parent, "
                + "k.REFERENCED_COLUMN_NAME AS parent_col, r.DELETE_RULE AS on_delete, r.UPDATE_RULE AS on_update "
                + "FROM information_schema.REFERENTIAL_CONSTRAINTS r JOIN information_schema.KEY_COLUMN_USAGE k "
                + "ON k.CONSTRAINT_SCHEMA = r.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = r.CONSTRAINT_NAME "
                + "AND k.TABLE_NAME = r.TABLE_NAME "
                + "WHERE r.CONSTRAINT_SCHEMA = ? AND k.TABLE_SCHEMA = r.CONSTRAINT_SCHEMA "
                + "AND k.REFERENCED_TABLE_SCHEMA = r.CONSTRAINT_SCHEMA "
                + "AND (r.DELETE_RULE IN ('CASCADE', 'SET NULL') OR r.UPDATE_RULE IN ('CASCADE', 'SET NULL')) "
                + "ORDER BY k.TABLE_NAME, k.CONSTRAINT_NAME, k.ORDINAL_POSITION";
    }

    @Override
    public String uniqueKeyColumns() {
        return "SELECT INDEX_NAME, COLUMN_NAME, NULLABLE FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND NON_UNIQUE = 0 "
                + "ORDER BY INDEX_NAME = 'PRIMARY' DESC, INDEX_NAME, SEQ_IN_INDEX";
    }

    @Override
    public String generatedKeyColumn() {
        return "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "AND EXTRA LIKE '%auto_increment%'";
    }

    @Override
    public String rowEstimate() {
        return "SELECT TABLE_ROWS FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
    }

    @Override
    public String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    @Override
    public Query searchSchemas(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT s.SCHEMA_NAME AS schema_name, s.DEFAULT_CHARACTER_SET_NAME AS charset, "
                + "s.DEFAULT_COLLATION_NAME AS collation_name, "
                + "(SELECT COUNT(*) FROM information_schema.TABLES t WHERE t.TABLE_SCHEMA = s.SCHEMA_NAME) AS tables "
                + "FROM information_schema.SCHEMATA s WHERE LOWER(s.SCHEMA_NAME) LIKE LOWER(?)"
                + filter("s.SCHEMA_NAME", new Scope(null, scope.allowlist()), params)
                + " ORDER BY s.SCHEMA_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchTables(boolean views, String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String types = views ? "('VIEW')" : "('BASE TABLE', 'SYSTEM VIEW')";
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, TABLE_TYPE AS table_type, "
                + "ENGINE AS engine, TABLE_ROWS AS row_estimate, TABLE_COMMENT AS comment "
                + "FROM information_schema.TABLES WHERE LOWER(TABLE_NAME) LIKE LOWER(?) AND TABLE_TYPE IN " + types
                + filter("TABLE_SCHEMA", scope, params)
                + " ORDER BY TABLE_SCHEMA, TABLE_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchColumns(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, COLUMN_NAME AS column_name, "
                + "COLUMN_TYPE AS column_type, IS_NULLABLE AS nullable, COLUMN_KEY AS column_key, "
                + "COLUMN_DEFAULT AS column_default, EXTRA AS extra, COLUMN_COMMENT AS comment "
                + "FROM information_schema.COLUMNS WHERE LOWER(COLUMN_NAME) LIKE LOWER(?)"
                + filter("TABLE_SCHEMA", scope, params)
                + " ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchIndexes(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, INDEX_NAME AS index_name, "
                + "MIN(NON_UNIQUE) AS non_unique, MIN(INDEX_TYPE) AS index_type, "
                + "GROUP_CONCAT(" + indexColumn + " ORDER BY SEQ_IN_INDEX SEPARATOR ',') "
                + "AS index_columns FROM information_schema.STATISTICS WHERE LOWER(INDEX_NAME) LIKE LOWER(?)"
                + filter("TABLE_SCHEMA", scope, params)
                + " GROUP BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    @Override
    public Query searchRoutines(String like, Scope scope, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT ROUTINE_SCHEMA AS schema_name, ROUTINE_NAME AS routine_name, ROUTINE_TYPE AS routine_type, "
                + "DTD_IDENTIFIER AS returns_type, ROUTINE_COMMENT AS comment "
                + "FROM information_schema.ROUTINES WHERE LOWER(ROUTINE_NAME) LIKE LOWER(?)"
                + filter("ROUTINE_SCHEMA", scope, params)
                + " ORDER BY ROUTINE_SCHEMA, ROUTINE_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static String filter(String column, Scope scope, List<Object> params) {
        return scope.filter(column, MySqlEngine.SYSTEM_SCHEMAS, params);
    }
}
