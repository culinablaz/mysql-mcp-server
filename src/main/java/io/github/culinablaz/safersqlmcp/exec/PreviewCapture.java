package io.github.culinablaz.safersqlmcp.exec;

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

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.GlobPattern;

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
    /** How far into a long value an UPDATE's old and new versions are compared. */
    static final int COMPARED_CHARS = 20_000;
    private static final int COMPARED_TOTAL = 4 * 1024 * 1024;
    /** How much of a long value is kept in front of the place where it changes. */
    private static final int CONTEXT_CHARS = 60;
    private static final Logger LOG = LoggerFactory.getLogger(PreviewCapture.class);

    private final Connection connection;
    private final Catalog catalog;
    private final ConnectionProfile profile;
    private final ChangeShape shape;
    private final String schema;
    private List<String> key = List.of();
    private QueryResult beforeRows;
    private final List<List<Object>> beforeKeys = new ArrayList<>();
    private String failure;

    PreviewCapture(Connection connection, ConnectionProfile profile, String defaultSchema, Catalog catalog,
            ChangeShape shape) {
        this.connection = connection;
        this.catalog = catalog;
        this.profile = profile;
        this.shape = shape;
        this.schema = shape.target() == null ? null : shape.target().schemaOr(defaultSchema);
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
                    beforeRows = (shape.kind() == ChangeShape.Kind.UPDATE ? comparer() : reader()).read(rs, System.nanoTime(), key, beforeKeys);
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
            return new ChangePreview("update", all, List.of(), shortRows(), null, notShown,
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
                return new ChangePreview("update", all, key, shortRows(), null, notShown,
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
            boolean cut = beforeRows.columns().stream().anyMatch(c -> c.cutAt() > 0);
            note = join(cut ? "No values change in the first " + COMPARED_CHARS + " characters, which is as far as they "
                    + "are compared." : note == null ? "No values change: the rows already hold the new values."
                    : "No visible values change.", note);
        }
        List<List<Object>> was = pickRows(beforeRows.rows(), shown);
        List<List<Object>> is = pickRows(after, shown);
        shorten(was, is, shownChars());
        return new ChangePreview("update", pick(all, shown), keyNames(all), was, is, notShown, note);
    }

    /**
     * Cuts long values down to {@code max} characters, in place: around the first difference where a value changes,
     * so that the change is never in the part that is left out.
     */
    static void shorten(List<List<Object>> before, List<List<Object>> after, int max) {
        for (int r = 0; r < before.size(); r++) {
            for (int c = 0; c < before.get(r).size(); c++) {
                Object old = before.get(r).get(c);
                Object now = after.get(r).get(c);
                int from = 0;
                if (old instanceof String a && now instanceof String b && Math.max(a.length(), b.length()) > max) {
                    int same = 0;
                    while (same < Math.min(a.length(), b.length()) && a.charAt(same) == b.charAt(same)) {
                        same++;
                    }
                    boolean equal = same == a.length() && same == b.length();
                    from = equal || same < max / 2 ? 0 : same - Math.min(CONTEXT_CHARS, max / 2);
                }
                before.get(r).set(c, part(old, from, max));
                after.get(r).set(c, part(now, from, max));
            }
        }
    }

    /** {@code max} characters of a text from {@code from}, with an ellipsis where something is left out. */
    private static Object part(Object value, int from, int max) {
        if (!(value instanceof String s) || s.length() <= max && from == 0) {
            return value;
        }
        int start = Math.min(from, s.length());
        if (start > 0 && start < s.length() && Character.isLowSurrogate(s.charAt(start))) {
            start--;
        }
        int end = Math.min(s.length(), start + max);
        if (end < s.length() && Character.isLowSurrogate(s.charAt(end))) {
            end--;
        }
        return (start > 0 ? "…" : "") + s.substring(start, end) + (end < s.length() ? "…" : "");
    }

    /** The rows as they are now, for an UPDATE whose new values cannot be shown next to them. */
    private List<List<Object>> shortRows() {
        int max = shownChars();
        return beforeRows.rows().stream().map(row -> row.stream().map(v -> part(v, 0, max)).toList()).toList();
    }

    private ChangePreview insert(long affected, List<String> generatedKeys) throws SQLException {
        ChangePreview named = insertedByKey(affected);
        if (named != null) {
            return named;
        }
        String autoIncrement = autoIncrementColumn();
        if (autoIncrement == null || generatedKeys.isEmpty()) {
            return ChangePreview.other("The new rows cannot be found again to show them here; the values are in "
                    + "the statement.");
        }
        List<List<Object>> keys = new ArrayList<>();
        for (String k : generatedKeys.subList(0, Math.min(MAX_ROWS, generatedKeys.size()))) {
            keys.add(List.of(k));
        }
        QueryResult rows = byKey(List.of(autoIncrement), keys, null);
        return new ChangePreview("insert", names(rows), List.of(autoIncrement), null, rows.rows(),
                Math.max(0, affected - rows.rows().size()), maskNote(rows));
    }

    /**
     * The new rows of an {@code INSERT ... VALUES} that gives the key itself, or {@code null} when they cannot be
     * found by it for certain: a key that is not a plain literal, or a row the server left out (INSERT IGNORE).
     */
    private ChangePreview insertedByKey(long affected) throws SQLException {
        ChangeShape.Values values = shape.values();
        if (values == null || schema == null || affected != values.rows().size()) {
            return null;
        }
        List<String> columns = keyColumns();
        List<String> listed = values.columns();
        if (columns.isEmpty() || listed.isEmpty()) {
            return null;
        }
        List<List<String>> keys = new ArrayList<>();
        for (List<String> row : values.rows().subList(0, Math.min(MAX_ROWS, values.rows().size()))) {
            List<String> one = new ArrayList<>();
            for (String column : columns) {
                int at = 0;
                while (at < listed.size() && !listed.get(at).equalsIgnoreCase(column)) {
                    at++;
                }
                if (at >= Math.min(listed.size(), row.size()) || row.get(at) == null) {
                    return null;
                }
                one.add(row.get(at));
            }
            keys.add(one);
        }
        // The literals are the statement's own text, so the server reads them here as it does there.
        String sql = byKeySql(columns, keys.stream().map(k -> k.size() == 1 ? k.get(0)
                : "(" + String.join(", ", k) + ")").toList());
        QueryResult rows;
        try (Statement s = connection.createStatement()) {
            prepare(s);
            s.setMaxRows(MAX_ROWS + 1);
            try (ResultSet rs = s.executeQuery(sql)) {
                rows = reader().read(rs, System.nanoTime(), List.of(), null);
            }
        }
        if (rows.truncated() || rows.rows().size() != keys.size()) {
            return null;
        }
        return new ChangePreview("insert", names(rows), names(rows).stream()
                .filter(n -> columns.stream().anyMatch(n::equalsIgnoreCase)).toList(), null, rows.rows(),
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
        String one = columns.size() == 1 ? "?" : "(" + String.join(", ", columns.stream().map(c -> "?").toList()) + ")";
        String sql = byKeySql(columns, keys.stream().map(k -> one).toList());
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
                return (shape.kind() == ChangeShape.Kind.UPDATE ? comparer() : reader())
                        .read(rs, System.nanoTime(), columns, rawOut);
            }
        }
    }

    private String byKeySql(List<String> columns, List<String> keys) {
        String names = String.join(", ", columns.stream().map(catalog::quote).toList());
        return "SELECT * FROM " + catalog.quote(schema) + "." + catalog.quote(shape.target().name()) + " WHERE "
                + (columns.size() == 1 ? names : "(" + names + ")") + " IN (" + String.join(", ", keys) + ") ORDER BY "
                + names;
    }

    /** The primary key, else the first unique key on NOT NULL columns, else empty. */
    private List<String> keyColumns() throws SQLException {
        String sql = catalog.uniqueKeyColumns();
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
        String sql = catalog.generatedKeyColumn();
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
        return new ResultReader(MAX_ROWS, shownChars(), 256 * 1024, masks());
    }

    /** Reads much more of each value than is shown, to find where an UPDATE changes it. */
    private ResultReader comparer() {
        return new ResultReader(MAX_ROWS, COMPARED_CHARS, COMPARED_TOTAL, masks());
    }

    private int shownChars() {
        return Math.min(MAX_CELL_CHARS, profile.limits().maxCellChars());
    }

    private List<GlobPattern> masks() {
        return profile.maskColumns().stream().map(GlobPattern::new).toList();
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
}
