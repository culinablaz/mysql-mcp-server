package io.github.culinablaz.mysqlmcp.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.ChangeShape;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.GlobPattern;

/**
 * Collects a {@link ChangePreview} around a trial run of a write, on the write's own connection and
 * inside its transaction: {@link #before} runs just before the statement, {@link #after} just after
 * it, and the caller rolls back. Rows are found again by the table's primary key (or a unique key
 * on NOT NULL columns); INSERTs are found by their AUTO_INCREMENT values.
 *
 * <p>A preview is a convenience: if one of its queries fails, the write still runs and the preview
 * says the rows cannot be shown.
 */
final class PreviewCapture {

    static final int MAX_ROWS = 20;
    private static final int MAX_CELL_CHARS = 200;
    private static final Logger LOG = LoggerFactory.getLogger(PreviewCapture.class);

    private final Connection connection;
    private final ConnectionProfile profile;
    private final ChangeShape shape;
    private final String schema;
    private List<String> key = List.of();
    private QueryResult beforeRows;
    private final List<List<Object>> beforeKeys = new ArrayList<>();
    private String failure;

    PreviewCapture(Connection connection, ConnectionProfile profile, ChangeShape shape) {
        this.connection = connection;
        this.profile = profile;
        this.shape = shape;
        this.schema = shape.target() == null ? null : shape.target().schemaOr(profile.database());
    }

    /** Reads the rows an UPDATE or DELETE would touch, before it runs. */
    void before() {
        if (shape.rowsSql() == null || schema == null) {
            return;
        }
        try {
            if (shape.kind() == ChangeShape.Kind.UPDATE) {
                key = keyColumns();
            }
            try (Statement s = connection.createStatement()) {
                prepare(s);
                s.setMaxRows(MAX_ROWS);
                try (ResultSet rs = s.executeQuery(shape.rowsSql())) {
                    beforeRows = reader().read(rs, System.nanoTime(), key, beforeKeys);
                }
            }
        } catch (SQLException e) {
            fail(e);
        }
    }

    /**
     * Builds the preview once the statement ran.
     *
     * @param affected rows the statement changed
     * @param generatedKeys AUTO_INCREMENT values it created
     */
    ChangePreview after(long affected, List<String> generatedKeys) {
        if (failure != null) {
            return ChangePreview.other(failure);
        }
        try {
            return switch (shape.kind()) {
                case UPDATE -> update(affected);
                case DELETE -> beforeRows == null ? none() : new ChangePreview("delete", names(beforeRows), List.of(),
                        beforeRows.rows(), null, Math.max(0, affected - beforeRows.rows().size()), maskNote(beforeRows));
                case INSERT -> insert(affected, generatedKeys);
                case OTHER -> none();
            };
        } catch (SQLException e) {
            fail(e);
            return ChangePreview.other(failure);
        }
    }

    private ChangePreview update(long affected) throws SQLException {
        if (beforeRows == null) {
            return none();
        }
        long notShown = Math.max(0, affected - beforeRows.rows().size());
        List<String> all = names(beforeRows);
        if (key.isEmpty() || beforeKeys.size() != beforeRows.rows().size()) {
            return new ChangePreview("update", all, List.of(), beforeRows.rows(), null, notShown,
                    join("The table has no primary key, so only the rows as they are now are shown.",
                            maskNote(beforeRows)));
        }
        Map<String, List<Object>> afterByKey = new HashMap<>();
        if (!beforeKeys.isEmpty()) {
            List<List<Object>> afterKeys = new ArrayList<>();
            QueryResult afterRows = byKey(key, beforeKeys, afterKeys);
            for (int i = 0; i < afterRows.rows().size() && i < afterKeys.size(); i++) {
                afterByKey.put(keyString(afterKeys.get(i)), afterRows.rows().get(i));
            }
        }
        List<List<Object>> after = new ArrayList<>();
        for (List<Object> k : beforeKeys) {
            List<Object> row = afterByKey.get(keyString(k));
            if (row == null) {
                return new ChangePreview("update", all, key, beforeRows.rows(), null, notShown,
                        join("It changes the rows' key, so only the rows as they are now are shown.",
                                maskNote(beforeRows)));
            }
            after.add(row);
        }
        // Show the key and the columns that change; the rest only makes the table wider.
        List<Integer> shown = new ArrayList<>();
        for (int c = 0; c < all.size(); c++) {
            boolean changes = false;
            for (int r = 0; r < after.size() && !changes; r++) {
                changes = !Objects.equals(beforeRows.rows().get(r).get(c), after.get(r).get(c));
            }
            if (changes || key.stream().anyMatch(all.get(c)::equalsIgnoreCase)) {
                shown.add(c);
            }
        }
        String note = maskNote(beforeRows);
        if (shown.size() == key.size() && !after.isEmpty()) {
            // A masked column can change without showing it, so only claim "no change" without masks.
            note = join(note == null ? "No values change: the rows already hold the new values."
                    : "No visible values change.", note);
        }
        return new ChangePreview("update", pick(all, shown), keyNames(all), pickRows(beforeRows.rows(), shown),
                pickRows(after, shown), notShown, note);
    }

    private ChangePreview insert(long affected, List<String> generatedKeys) throws SQLException {
        String autoIncrement = autoIncrementColumn();
        if (autoIncrement == null || generatedKeys.isEmpty()) {
            return ChangePreview.other("The table has no AUTO_INCREMENT column to find the new rows by; the values "
                    + "are in the statement.");
        }
        List<List<Object>> keys = new ArrayList<>();
        for (String k : generatedKeys.subList(0, Math.min(MAX_ROWS, generatedKeys.size()))) {
            keys.add(List.of(k));
        }
        QueryResult rows = byKey(List.of(autoIncrement), keys, null);
        return new ChangePreview("insert", names(rows), List.of(autoIncrement), null, rows.rows(),
                Math.max(0, affected - rows.rows().size()), maskNote(rows));
    }

    private ChangePreview none() {
        return ChangePreview.other(shape.kind() == ChangeShape.Kind.OTHER
                ? "No row preview for this kind of statement; the count comes from a trial run that was rolled back."
                : null);
    }

    /** {@code SELECT * FROM t WHERE (k1, k2) IN ((?, ?), ...)}, in the order the keys were given. */
    private QueryResult byKey(List<String> columns, List<List<Object>> keys, List<List<Object>> rawOut)
            throws SQLException {
        String target = quote(schema) + "." + quote(shape.target().name());
        String tuple = columns.size() == 1 ? quote(columns.get(0))
                : "(" + String.join(", ", columns.stream().map(PreviewCapture::quote).toList()) + ")";
        String one = columns.size() == 1 ? "?" : "(" + String.join(", ", columns.stream().map(c -> "?").toList()) + ")";
        String sql = "SELECT * FROM " + target + " WHERE " + tuple + " IN ("
                + String.join(", ", keys.stream().map(k -> one).toList()) + ") ORDER BY "
                + String.join(", ", columns.stream().map(PreviewCapture::quote).toList());
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            prepare(ps);
            ps.setMaxRows(MAX_ROWS + 1);
            int i = 1;
            for (List<Object> k : keys) {
                for (Object v : k) {
                    ps.setObject(i++, v);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                return reader().read(rs, System.nanoTime(), columns, rawOut);
            }
        }
    }

    /** The primary key, else the first unique key on NOT NULL columns, else empty. */
    private List<String> keyColumns() throws SQLException {
        String sql = "SELECT INDEX_NAME, COLUMN_NAME, NULLABLE FROM information_schema.STATISTICS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND NON_UNIQUE = 0 "
                + "ORDER BY INDEX_NAME = 'PRIMARY' DESC, INDEX_NAME, SEQ_IN_INDEX";
        Map<String, List<String>> indexes = new LinkedHashMap<>();
        Map<String, Boolean> usable = new HashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            prepare(ps);
            ps.setString(1, schema);
            ps.setString(2, shape.target().name());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String index = rs.getString(1);
                    String column = rs.getString(2);
                    indexes.computeIfAbsent(index, k -> new ArrayList<>()).add(column);
                    boolean ok = column != null && !"YES".equalsIgnoreCase(rs.getString(3));
                    usable.merge(index, ok, Boolean::logicalAnd);
                }
            }
        }
        for (Map.Entry<String, List<String>> e : indexes.entrySet()) {
            if (usable.getOrDefault(e.getKey(), false)) {
                return e.getValue();
            }
        }
        return List.of();
    }

    private String autoIncrementColumn() throws SQLException {
        String sql = "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "AND EXTRA LIKE '%auto_increment%'";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            prepare(ps);
            ps.setString(1, schema);
            ps.setString(2, shape.target().name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private ResultReader reader() {
        Limits limits = profile.limits();
        List<GlobPattern> mask = profile.maskColumns().stream().map(GlobPattern::new).toList();
        return new ResultReader(MAX_ROWS, Math.min(MAX_CELL_CHARS, limits.maxCellChars()), 256 * 1024, mask);
    }

    private void prepare(Statement s) throws SQLException {
        s.setEscapeProcessing(false);
        s.setQueryTimeout(profile.limits().queryTimeoutSeconds());
    }

    private void fail(SQLException e) {
        LOG.debug("Change preview on connection '{}' failed: {}", profile.name(), e.toString());
        failure = "The rows could not be shown (" + e.getErrorCode() + "); the count comes from a trial run that was "
                + "rolled back.";
    }

    private List<String> keyNames(List<String> all) {
        List<String> out = new ArrayList<>();
        for (String k : key) {
            all.stream().filter(k::equalsIgnoreCase).findFirst().ifPresent(out::add);
        }
        return out;
    }

    private static String maskNote(QueryResult rows) {
        List<String> masked = rows.columns().stream().filter(ColumnInfo::masked).map(ColumnInfo::name).toList();
        return masked.isEmpty() ? null : "Masked columns (" + String.join(", ", masked) + ") show *** and are not "
                + "compared.";
    }

    private static String join(String a, String b) {
        return a == null ? b : b == null ? a : a + " " + b;
    }

    private static List<String> names(QueryResult rows) {
        return rows.columns().stream().map(ColumnInfo::name).toList();
    }

    private static List<String> pick(List<String> all, List<Integer> shown) {
        return shown.stream().map(all::get).toList();
    }

    private static List<List<Object>> pickRows(List<List<Object>> rows, List<Integer> shown) {
        List<List<Object>> out = new ArrayList<>();
        for (List<Object> row : rows) {
            List<Object> r = new ArrayList<>();
            for (int c : shown) {
                r.add(row.get(c));
            }
            out.add(r);
        }
        return out;
    }

    private static String keyString(List<Object> key) {
        StringBuilder sb = new StringBuilder();
        for (Object v : key) {
            sb.append(v instanceof byte[] b ? "0x" + HexFormat.of().formatHex(b) : String.valueOf(v)).append('\u0000');
        }
        return sb.toString();
    }

    static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }
}
