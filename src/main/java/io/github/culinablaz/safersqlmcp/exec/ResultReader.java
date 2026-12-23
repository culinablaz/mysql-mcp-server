package io.github.culinablaz.safersqlmcp.exec;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import io.github.culinablaz.safersqlmcp.sql.GlobPattern;

/**
 * Reads a result set into JSON-friendly values within the row, cell and size limits.
 *
 * <ul>
 *   <li>Integers up to INT become numbers; BIGINT and DECIMAL become strings so no precision is lost.</li>
 *   <li>Dates and times use ISO 8601 ({@code 2024-05-01}, {@code 2024-05-01T13:45:00}).</li>
 *   <li>Binary values become {@code <binary N bytes>}.</li>
 *   <li>Text longer than {@code maxCellChars} is cut and marked.</li>
 *   <li>Columns whose name matches a {@code maskColumns} pattern show {@value #MASK}.</li>
 * </ul>
 */
public final class ResultReader {

    public static final String MASK = "***";
    private static final Pattern DATETIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2} \\d");

    private enum Kind { INTEGER, EXACT_AS_STRING, FLOAT, BOOLEAN, BITS, DATE_OR_TIME, DATETIME, BINARY, TEXT }

    private final int maxRows;
    private final int maxCellChars;
    private final long maxChars;
    private final List<GlobPattern> maskColumns;
    /** Set by {@link #cut} when it shortened the value it was given. */
    private boolean lastCut;

    /**
     * @param maxRows rows to return; the statement should fetch one more to detect truncation
     * @param maxCellChars longest text value before cutting
     * @param maxChars approximate budget for the serialized rows
     * @param maskColumns column-name patterns to mask
     */
    public ResultReader(int maxRows, int maxCellChars, long maxChars, List<GlobPattern> maskColumns) {
        this.maxRows = maxRows;
        this.maxCellChars = maxCellChars;
        this.maxChars = maxChars;
        this.maskColumns = maskColumns;
    }

    public QueryResult read(ResultSet rs, long startNanos) throws SQLException {
        return read(rs, startNanos, List.of(), null);
    }

    /**
     * Like {@link #read(ResultSet, long)}, and also adds to {@code rawOut}, for each row it returns,
     * the unformatted values of the columns labelled {@code rawColumns} (unmasked: callers use them
     * to find rows again, never to show them). Nothing is added if a label is missing.
     */
    public QueryResult read(ResultSet rs, long startNanos, List<String> rawColumns, List<List<Object>> rawOut)
            throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        Kind[] kinds = new Kind[n];
        boolean[] masked = new boolean[n];
        List<ColumnInfo> columns = new ArrayList<>(n);
        long used = 64;
        for (int i = 0; i < n; i++) {
            String label = md.getColumnLabel(i + 1);
            String name = md.getColumnName(i + 1);
            String typeName = md.getColumnTypeName(i + 1);
            kinds[i] = kindOf(md.getColumnType(i + 1), typeName, md.getPrecision(i + 1));
            masked[i] = isMasked(label) || isMasked(name);
            columns.add(new ColumnInfo(label, typeName, masked[i]));
            used += label.length() + typeName.length() + 24;
        }
        int[] raw = rawIndexes(columns, rawColumns);
        List<List<Object>> rows = new ArrayList<>();
        boolean[] cutColumn = new boolean[n];
        boolean truncated = false;
        String truncatedBy = null;
        while (rs.next()) {
            if (rows.size() >= maxRows) {
                truncated = true;
                truncatedBy = "rows";
                break;
            }
            List<Object> row = new ArrayList<>(n);
            long size = 2;
            for (int i = 0; i < n; i++) {
                lastCut = false;
                Object value = value(rs, i + 1, kinds[i]);
                if (masked[i] && value != null) {
                    value = MASK;
                } else if (lastCut) {
                    cutColumn[i] = true;
                }
                row.add(value);
                size += sizeOf(value) + 1;
            }
            if (!rows.isEmpty() && used + size > maxChars) {
                truncated = true;
                truncatedBy = "size";
                break;
            }
            rows.add(row);
            used += size;
            if (raw != null && rawOut != null) {
                List<Object> key = new ArrayList<>(raw.length);
                for (int i : raw) {
                    key.add(rs.getObject(i + 1));
                }
                rawOut.add(key);
            }
        }
        for (int i = 0; i < n; i++) {
            if (cutColumn[i]) {
                ColumnInfo c = columns.get(i);
                columns.set(i, new ColumnInfo(c.name(), c.type(), c.masked(), maxCellChars));
            }
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        return new QueryResult(columns, rows, truncated, truncatedBy, elapsedMs);
    }

    /** Positions of {@code labels} among the columns (case-insensitive), or {@code null} if one is missing. */
    private static int[] rawIndexes(List<ColumnInfo> columns, List<String> labels) {
        if (labels.isEmpty()) {
            return null;
        }
        int[] out = new int[labels.size()];
        for (int k = 0; k < labels.size(); k++) {
            out[k] = -1;
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).name().equalsIgnoreCase(labels.get(k))) {
                    out[k] = i;
                    break;
                }
            }
            if (out[k] < 0) {
                return null;
            }
        }
        return out;
    }

    private boolean isMasked(String column) {
        if (column == null || column.isEmpty()) {
            return false;
        }
        for (GlobPattern p : maskColumns) {
            if (p.matches(column)) {
                return true;
            }
        }
        return false;
    }

    private static Kind kindOf(int jdbcType, String typeName, int precision) {
        String type = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
        if (type.startsWith("BIGINT") || type.equals("INT8") || type.equals("BIGSERIAL")) {
            return Kind.EXACT_AS_STRING; // PgJDBC calls PostgreSQL's bigint int8
        }
        if ("bit".equals(typeName)) {
            return Kind.TEXT; // PostgreSQL's bit(n) reads as its digits; MySQL's BIT (upper case) is a number
        }
        return switch (jdbcType) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> Kind.INTEGER;
            case Types.DECIMAL, Types.NUMERIC -> Kind.EXACT_AS_STRING;
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> Kind.FLOAT;
            case Types.BIT, Types.BOOLEAN -> precision <= 1 ? Kind.BOOLEAN : Kind.BITS;
            case Types.DATE, Types.TIME, Types.TIME_WITH_TIMEZONE -> Kind.DATE_OR_TIME;
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> Kind.DATETIME;
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> Kind.BINARY;
            default -> Kind.TEXT;
        };
    }

    private Object value(ResultSet rs, int i, Kind kind) throws SQLException {
        switch (kind) {
            case INTEGER -> {
                long v = rs.getLong(i);
                return rs.wasNull() ? null : v;
            }
            case FLOAT -> {
                double v = rs.getDouble(i);
                return rs.wasNull() ? null : v;
            }
            case BOOLEAN -> {
                boolean v = rs.getBoolean(i);
                return rs.wasNull() ? null : v;
            }
            case BITS -> {
                long v = rs.getLong(i);
                return rs.wasNull() ? null : v;
            }
            case EXACT_AS_STRING, DATE_OR_TIME -> {
                return rs.getString(i);
            }
            case DATETIME -> {
                String v = rs.getString(i);
                return v != null && DATETIME.matcher(v).find() ? v.substring(0, 10) + "T" + v.substring(11) : v;
            }
            case BINARY -> {
                byte[] v = rs.getBytes(i);
                return v == null ? null : "<binary " + v.length + " bytes>";
            }
            default -> {
                return cut(rs.getString(i));
            }
        }
    }

    /** Cuts text to {@code maxCellChars}, never inside a surrogate pair, and says how much was cut. */
    String cut(String s) {
        if (s == null || s.length() <= maxCellChars) {
            return s;
        }
        int end = maxCellChars;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        lastCut = true;
        return s.substring(0, end) + "…[cut " + (s.length() - end) + " chars]";
    }

    private static long sizeOf(Object value) {
        if (value == null) {
            return 4;
        }
        if (value instanceof String s) {
            return s.length() + 2L;
        }
        return String.valueOf(value).length();
    }
}
