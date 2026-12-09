package io.github.culinablaz.mysqlmcp.exec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
                + String.join(", ", masked) + "). They exist in the database; only the user can change the "
                + "connection's settings.";
    }

    /** Structured content shaped as {@code {columns, rows, truncated, rowCount, elapsedMs}}. */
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
        if (maskNote() != null) {
            out.put("note", maskNote());
        }
        return out;
    }
}
