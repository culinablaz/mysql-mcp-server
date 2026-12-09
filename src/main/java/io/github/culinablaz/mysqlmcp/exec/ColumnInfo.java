package io.github.culinablaz.mysqlmcp.exec;

/**
 * A result column.
 *
 * @param name the column label (alias if given)
 * @param type MySQL type name, such as {@code VARCHAR} or {@code BIGINT UNSIGNED}
 * @param masked whether the connection's {@code maskColumns} replaced its values with {@code ***}
 */
public record ColumnInfo(String name, String type, boolean masked) {

    public ColumnInfo(String name, String type) {
        this(name, type, false);
    }
}
