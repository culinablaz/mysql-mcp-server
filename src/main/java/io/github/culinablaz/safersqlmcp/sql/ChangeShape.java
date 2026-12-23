package io.github.culinablaz.safersqlmcp.sql;

import java.util.List;

/**
 * Where the rows of a write are, so the user can be shown what it would change before it runs.
 *
 * <p>For a single-table UPDATE or DELETE, {@link #rowsSql} selects the rows the statement would
 * touch. The driver cuts it from the statement's own text, not from a parse tree, so the condition
 * is exactly the one the server runs. Forms it cannot cut that way get {@link Kind#OTHER}: their
 * rows are not shown, only how many change.
 *
 * @param kind what the statement does to rows
 * @param target the one table it changes, or {@code null} for {@link Kind#OTHER}
 * @param rowsSql for UPDATE and DELETE, a SELECT of the rows it would touch; otherwise {@code null}
 * @param values for {@code INSERT ... VALUES}, the rows it names; otherwise {@code null}
 */
public record ChangeShape(Kind kind, TableRef target, String rowsSql, Values values) {

    public ChangeShape(Kind kind, TableRef target, String rowsSql) {
        this(kind, target, rowsSql, null);
    }

    /**
     * The rows of an {@code INSERT ... VALUES}.
     *
     * @param columns the columns it lists, or none when it leaves them out
     * @param rows each value as the statement spells it when it is a plain literal, otherwise {@code null}
     */
    public record Values(List<String> columns, List<List<String>> rows) {
    }

    /** What a write does to rows, as far as a preview can show it. */
    public enum Kind { UPDATE, DELETE, INSERT, OTHER }

    /** A write whose rows a preview cannot show. */
    public static final ChangeShape OTHER = new ChangeShape(Kind.OTHER, null, null);
}
