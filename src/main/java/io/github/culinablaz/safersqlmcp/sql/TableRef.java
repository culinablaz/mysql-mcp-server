package io.github.culinablaz.safersqlmcp.sql;

/**
 * A table (or view) named in a statement.
 *
 * @param schema the qualifier as written, or {@code null} when unqualified
 * @param name the table name, unquoted
 */
public record TableRef(String schema, String name) {

    /** The schema the server will use: the qualifier, or {@code defaultSchema} when unqualified. */
    public String schemaOr(String defaultSchema) {
        return schema != null ? schema : defaultSchema;
    }

    public TableRef withDefaultSchema(String defaultSchema) {
        return schema != null || defaultSchema == null ? this : new TableRef(defaultSchema, name);
    }

    @Override
    public String toString() {
        return schema == null ? "`" + name + "`" : "`" + schema + "`.`" + name + "`";
    }
}
