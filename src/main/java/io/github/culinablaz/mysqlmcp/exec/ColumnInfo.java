package io.github.culinablaz.mysqlmcp.exec;

/**
 * A result column.
 *
 * @param name the column label (alias if given)
 * @param type MySQL type name, such as {@code VARCHAR} or {@code BIGINT UNSIGNED}
 */
public record ColumnInfo(String name, String type) {
}
