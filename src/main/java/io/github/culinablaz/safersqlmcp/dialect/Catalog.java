package io.github.culinablaz.safersqlmcp.dialect;

import java.util.List;
import java.util.Set;

/**
 * The SQL a driver runs to describe a server's objects, for {@code describe_table}, {@code search_objects},
 * write previews and approval prompts. Every query names its result columns as documented here, so the tools
 * that shape the answer are the same for every database.
 *
 * <p>The per-table queries take two parameters, schema and table, in that order.
 */
public interface Catalog {

    /**
     * One row, or none when the table does not exist: {@code table_type, engine, row_estimate, comment,
     * collation_name} (the default for the table's columns, or null).
     */
    String tableInfo();

    /**
     * One row per column, in table order: {@code name, type, nullable} ({@code YES} or {@code NO}),
     * {@code dflt, col_key, extra, comment, collation_name} (null when it does not matter to the agent).
     */
    String columns();

    /**
     * One row per index column: {@code name, non_unique} (0 or 1), {@code type, col}; the primary key first,
     * then by index name and position.
     */
    String indexes();

    /**
     * One row per foreign key column: {@code name, col, ref_schema, ref_table, ref_col, on_update, on_delete},
     * by key name and position.
     */
    String foreignKeys();

    /**
     * The foreign keys that change rows by themselves when a row they refer to is deleted or changed
     * ({@code CASCADE}, {@code SET NULL}, {@code SET DEFAULT}), as far as a write in one schema can set them off.
     * One parameter, the schema; one row per key column, by key and position: {@code child_schema, child, name, col,
     * parent_schema, parent, parent_col, on_delete, on_update}.
     */
    String actingForeignKeys();

    /**
     * The columns of the unique keys, three columns (index, column, nullable as {@code YES} or other): the
     * primary key first, then by index name and position. A dry run's preview finds the changed rows by them.
     */
    String uniqueKeyColumns();

    /** The column the server fills in by itself on INSERT (MySQL's {@code AUTO_INCREMENT}), if any: one column. */
    String generatedKeyColumn();

    /** One row with the server's estimate of the table's row count, or none when the table does not exist. */
    String rowEstimate();

    /** A name quoted for this server's SQL. */
    String quote(String identifier);

    /**
     * Schemas whose names match {@code like}: {@code schema_name, charset, collation_name, tables}.
     */
    Query searchSchemas(String like, Scope scope, int limit);

    /**
     * Tables ({@code views} false) or views: {@code schema_name, table_name, table_type, engine, row_estimate,
     * comment}.
     */
    Query searchTables(boolean views, String like, Scope scope, int limit);

    /**
     * Columns: {@code schema_name, table_name, column_name, column_type, nullable, column_key, column_default,
     * extra, comment}.
     */
    Query searchColumns(String like, Scope scope, int limit);

    /** Indexes: {@code schema_name, table_name, index_name, non_unique, index_type, index_columns} (comma-separated). */
    Query searchIndexes(String like, Scope scope, int limit);

    /** Routines: {@code schema_name, routine_name, routine_type, returns_type, comment}. */
    Query searchRoutines(String like, Scope scope, int limit);

    /** A catalog query and its parameters. */
    record Query(String sql, List<Object> params) {

        public Query {
            params = List.copyOf(params);
        }
    }

    /**
     * Which schemas a search looks in: the one asked for; otherwise the profile's allowlist; otherwise every
     * schema but the server's own.
     *
     * @param schema the schema the agent asked for, or {@code null}
     * @param allowlist the profile's {@code schemas}, empty when it has none
     */
    record Scope(String schema, List<String> allowlist) {

        public Scope {
            allowlist = List.copyOf(allowlist);
        }

        /** {@code " AND <column> ..."}, adding its parameters to {@code params}. */
        public String filter(String column, Set<String> systemSchemas, List<Object> params) {
            if (schema != null) {
                params.add(schema);
                return " AND " + column + " = ?";
            }
            if (!allowlist.isEmpty()) {
                params.addAll(allowlist);
                return " AND " + column + " IN (" + "?, ".repeat(allowlist.size() - 1) + "?)";
            }
            params.addAll(systemSchemas.stream().sorted().toList());
            return " AND " + column + " NOT IN (" + "?, ".repeat(systemSchemas.size() - 1) + "?)";
        }
    }
}
