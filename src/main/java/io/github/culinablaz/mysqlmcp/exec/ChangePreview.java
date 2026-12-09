package io.github.culinablaz.mysqlmcp.exec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a write would change, from a trial run that was rolled back: for UPDATE each row before and
 * after (only the key and the columns that change), for DELETE the rows that would go, for INSERT
 * the rows that would be added. Masked columns stay masked.
 *
 * @param kind {@code update}, {@code delete}, {@code insert} or {@code other} (no rows shown)
 * @param columns the columns shown
 * @param keyColumns the columns that identify a row, when known
 * @param before each shown row as it is now ({@code null} for INSERT)
 * @param after each shown row after the change ({@code null} for DELETE, and when it cannot be found)
 * @param notShown rows that change but are not shown
 * @param note what the preview leaves out, or {@code null}
 */
public record ChangePreview(String kind, List<String> columns, List<String> keyColumns, List<List<Object>> before,
        List<List<Object>> after, long notShown, String note) {

    static final int MAX_TEXT_CELL = 40;

    static ChangePreview other(String note) {
        return new ChangePreview("other", List.of(), List.of(), null, null, 0, note);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("columns", columns);
        out.put("keyColumns", keyColumns);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < rowCount(); i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("before", before == null ? null : before.get(i));
            row.put("after", after == null ? null : after.get(i));
            rows.add(row);
        }
        out.put("rows", rows);
        out.put("notShown", notShown);
        if (note != null) {
            out.put("note", note);
        }
        return out;
    }

    private int rowCount() {
        return before != null ? before.size() : after != null ? after.size() : 0;
    }

    /**
     * A plain-text rendering: a heading line, then one line per row with {@code old → new} in the
     * cells that change.
     */
    public String toText() {
        StringBuilder sb = new StringBuilder();
        int rows = rowCount();
        if (rows > 0) {
            sb.append(switch (kind) {
                case "delete" -> "Rows it would delete:";
                case "insert" -> "Rows it would add:";
                default -> after == null ? "Rows it would change, as they are now:" : "Rows it would change:";
            }).append('\n');
            List<List<String>> cells = new ArrayList<>();
            cells.add(columns);
            for (int i = 0; i < rows; i++) {
                List<String> line = new ArrayList<>();
                for (int c = 0; c < columns.size(); c++) {
                    line.add(cell(i, c));
                }
                cells.add(line);
            }
            int[] width = new int[columns.size()];
            for (List<String> line : cells) {
                for (int c = 0; c < line.size(); c++) {
                    width[c] = Math.max(width[c], line.get(c).length());
                }
            }
            for (List<String> line : cells) {
                StringBuilder l = new StringBuilder();
                for (int c = 0; c < line.size(); c++) {
                    if (c > 0) {
                        l.append(" | ");
                    }
                    l.append(line.get(c));
                    if (c < line.size() - 1) {
                        l.append(" ".repeat(width[c] - line.get(c).length()));
                    }
                }
                sb.append(l.toString().stripTrailing()).append('\n');
            }
        }
        if (notShown > 0) {
            sb.append("… and ").append(notShown).append(notShown == 1 ? " more row." : " more rows.").append('\n');
        }
        if (note != null) {
            sb.append(note).append('\n');
        }
        return sb.toString().strip();
    }

    private String cell(int row, int column) {
        Object old = before == null ? null : before.get(row).get(column);
        Object now = after == null ? null : after.get(row).get(column);
        if (before == null) {
            return shorten(now);
        }
        if (after == null || keyColumns.contains(columns.get(column)) || Objects.equals(old, now)) {
            return shorten(old);
        }
        return shorten(old) + " → " + shorten(now);
    }

    private static String shorten(Object value) {
        String s = value == null ? "NULL" : String.valueOf(value).replace('\n', ' ');
        return s.length() <= MAX_TEXT_CELL ? s : s.substring(0, MAX_TEXT_CELL - 1) + "…";
    }
}
