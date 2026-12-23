package io.github.culinablaz.safersqlmcp.exec;

/**
 * A result column.
 *
 * @param name the column label (alias if given)
 * @param type MySQL type name, such as {@code VARCHAR} or {@code BIGINT UNSIGNED}
 * @param masked whether the connection's {@code maskColumns} replaced its values with {@code ***}
 * @param cutAt the length longer text values were cut to ({@code maxCellChars}), or 0 when none was cut
 */
public record ColumnInfo(String name, String type, boolean masked, int cutAt) {

    public ColumnInfo(String name, String type) {
        this(name, type, false, 0);
    }

    public ColumnInfo(String name, String type, boolean masked) {
        this(name, type, masked, 0);
    }
}
