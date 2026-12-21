package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

/**
 * A {@code denyTables} entry: {@code schema.table}, {@code *.table} or a bare {@code table}
 * (any schema). Both parts are case-insensitive globs.
 */
public final class TablePattern {

    private final String source;
    private final GlobPattern schema;
    private final GlobPattern table;

    public TablePattern(String pattern) {
        this.source = pattern;
        int dot = pattern.indexOf('.');
        if (dot < 0) {
            this.schema = new GlobPattern("*");
            this.table = new GlobPattern(pattern);
        } else {
            this.schema = new GlobPattern(pattern.substring(0, dot));
            this.table = new GlobPattern(pattern.substring(dot + 1));
        }
    }

    /**
     * Whether a table in {@code schemaName} (may be {@code null} when unknown) matches. An
     * unknown schema matches any schema part, so an unqualified name cannot slip past a
     * qualified pattern.
     */
    public boolean matches(String schemaName, String tableName) {
        return table.matches(tableName) && (schemaName == null || schema.matches(schemaName));
    }

    /** Whether a bare identifier could be the table part of this pattern. */
    public boolean matchesTableName(String identifier) {
        return table.matches(identifier);
    }

    @Override
    public String toString() {
        return source;
    }
}
