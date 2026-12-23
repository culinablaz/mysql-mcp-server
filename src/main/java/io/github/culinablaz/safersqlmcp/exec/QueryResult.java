package io.github.culinablaz.safersqlmcp.exec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Rows from a read.
 *
 * @param columns column names and types
 * @param rows each row as a list of values in column order
 * @param truncated whether more rows existed than were returned
 * @param truncatedBy {@code rows} (row limit) or {@code size} (response size limit) when truncated
 * @param elapsedMs time spent running the statement and reading rows
 */
public record QueryResult(List<ColumnInfo> columns, List<List<Object>> rows, boolean truncated, String truncatedBy,
        long elapsedMs) {

    public int rowCount() {
        return rows.size();
    }

    /** Names of the columns whose values the connection masks. */
    public List<String> maskedColumns() {
        return columns.stream().filter(ColumnInfo::masked).map(ColumnInfo::name).toList();
    }

    /** Explains masked values, or {@code null} when no column is masked. */
    public String maskNote() {
        List<String> masked = maskedColumns();
        return masked.isEmpty() ? null : "*** marks values this connection hides (maskColumns: "
                + String.join(", ", masked) + "). They exist in the database; statements may not use them (WHERE, "
                + "ORDER BY, functions), and only the user can change the connection's settings, in the setup page "
                + "or the config file.";
    }

    /**
     * Explains cut text and how to read the rest, or {@code null} when nothing was cut. Agents that
     * were not told ask for pieces longer than the limit, which are cut again.
     */
    public String cutNote() {
        List<ColumnInfo> cut = columns.stream().filter(c -> c.cutAt() > 0).toList();
        if (cut.isEmpty()) {
            return null;
        }
        int n = cut.get(0).cutAt();
        String name = cut.get(0).name();
        String col = SIMPLE_NAME.matcher(name).matches() ? name : "<column>";
        return "Text over " + n + " characters was cut (" + String.join(", ", cut.stream().map(ColumnInfo::name).toList())
                + "). To read the rest, select the next pieces as columns of one query: SUBSTRING(" + col + ", "
                + (n + 1) + ", " + n + "), SUBSTRING(" + col + ", " + (2 * n + 1) + ", " + n + "), and so on.";
    }

    /** The notes that go with the rows: truncation, masked values, then cut text. */
    public List<String> notes() {
        List<String> notes = new ArrayList<>(3);
        if (truncated) {
            notes.add("More rows exist: the " + ("size".equals(truncatedBy) ? "response size" : "row")
                    + " limit cut the result. Add LIMIT or narrow the query.");
        }
        if (maskNote() != null) {
            notes.add(maskNote());
        }
        if (cutNote() != null) {
            notes.add(cutNote());
        }
        return notes;
    }

    private static final Pattern SIMPLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    /** The result as a map shaped as {@code {columns, rows, truncated, rowCount, elapsedMs}}. */
    public Map<String, Object> toStructured() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> cols = new ArrayList<>();
        for (ColumnInfo c : columns) {
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", c.name());
            col.put("type", c.type());
            cols.add(col);
        }
        out.put("columns", cols);
        out.put("rows", rows);
        out.put("truncated", truncated);
        out.put("rowCount", rows.size());
        out.put("elapsedMs", elapsedMs);
        List<String> notes = notes();
        if (!notes.isEmpty()) {
            out.put("note", String.join(" ", notes));
        }
        return out;
    }
}
