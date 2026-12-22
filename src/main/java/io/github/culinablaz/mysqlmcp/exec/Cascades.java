package io.github.culinablaz.mysqlmcp.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.ChangeShape;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Classification;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.StatementKind;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.TableRef;

/**
 * The rows a write changes in other tables through foreign keys ({@code ON DELETE CASCADE},
 * {@code ON UPDATE CASCADE}, {@code SET NULL}). The server changes them without counting them, so they are
 * counted here before the statement runs, with SELECTs built from {@link ChangeShape#rowsSql}.
 *
 * <p>Only foreign keys between tables of the written table's own database are looked at, and only those the
 * account can see. Where rows cannot be counted (a multi-table DELETE, REPLACE, a view, tables that refer to
 * each other in a circle, or a count that takes too long) the table is named without a number.
 */
final class Cascades {

    private static final Logger LOG = LoggerFactory.getLogger(Cascades.class);
    private static final int COUNT_SECONDS = 5;
    private static final int MAX_TABLES = 20;

    /**
     * What happens in one other table.
     *
     * @param table the table
     * @param rows how many of its rows, or -1 when they could not be counted
     * @param deleted whether the rows are deleted; otherwise only their foreign key changes
     */
    record Effect(TableRef table, long rows, boolean deleted) {

        String describe() {
            String what = table.schema() + "." + table.name();
            if (rows < 0) {
                return (deleted ? "may delete rows in " : "may change rows in ") + what;
            }
            return (deleted ? "deletes " : "changes ") + rows + (rows == 1 ? " row in " : " rows in ") + what;
        }

        Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("table", table.schema() + "." + table.name());
            out.put("effect", deleted ? "deleted" : "foreign key changed");
            out.put("rows", rows < 0 ? null : rows);
            return out;
        }
    }

    private record ForeignKey(String child, List<String> columns, String parent, List<String> parentColumns,
            boolean onDelete, boolean deletes, boolean onUpdate) {
    }

    private final Connection connection;
    private final ConnectionProfile profile;
    private final String schema;
    private final List<ForeignKey> keys;

    private Cascades(Connection connection, ConnectionProfile profile, String schema) throws SQLException {
        this.connection = connection;
        this.profile = profile;
        this.schema = schema;
        this.keys = load();
    }

    /**
     * What {@code c} would change through foreign keys, seen from inside its transaction before it runs.
     *
     * @param tables the tables it writes to, with the ones behind a view
     */
    static List<Effect> of(Connection connection, ConnectionProfile profile, Classification c, Collection<TableRef> tables)
            throws SQLException {
        boolean update = c.kind() == StatementKind.UPDATE;
        if (!update && c.kind() != StatementKind.DELETE && c.kind() != StatementKind.REPLACE) {
            return List.of();
        }
        ChangeShape shape = ChangeShape.of(c);
        Set<String> set = update ? ChangeShape.setColumns(c) : Set.of();
        List<Effect> out = new ArrayList<>();
        for (String schema : tables.stream().map(TableRef::schema).collect(Collectors.toSet())) {
            Cascades cascades = new Cascades(connection, profile, schema);
            if (cascades.keys.isEmpty()) {
                continue;
            }
            for (TableRef t : tables) {
                if (!schema.equals(t.schema())) {
                    continue;
                }
                boolean direct = shape.rowsSql() != null && shape.target().name().equalsIgnoreCase(t.name())
                        && schema.equalsIgnoreCase(shape.target().schemaOr(profile.database()));
                String rows = direct ? shape.rowsSql() : null;
                out.addAll(update ? cascades.updated(t.name(), rows, set) : cascades.deleted(t.name(), rows));
            }
        }
        return out.stream().filter(e -> e.rows() != 0).toList();
    }

    /** "It also deletes 900 rows in app.child, through foreign keys.", or {@code null} when there are none. */
    static String describe(List<Effect> effects) {
        return effects.isEmpty() ? null : "It also "
                + effects.stream().map(Effect::describe).collect(Collectors.joining(", ")) + ", through foreign keys.";
    }

    /** The counted rows. */
    static long rows(List<Effect> effects) {
        return effects.stream().mapToLong(e -> Math.max(0, e.rows())).sum();
    }

    private List<ForeignKey> load() throws SQLException {
        String sql = "SELECT k.TABLE_NAME, k.CONSTRAINT_NAME, k.COLUMN_NAME, k.REFERENCED_TABLE_NAME, "
                + "k.REFERENCED_COLUMN_NAME, r.DELETE_RULE, r.UPDATE_RULE "
                + "FROM information_schema.REFERENTIAL_CONSTRAINTS r JOIN information_schema.KEY_COLUMN_USAGE k "
                + "ON k.CONSTRAINT_SCHEMA = r.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = r.CONSTRAINT_NAME "
                + "AND k.TABLE_NAME = r.TABLE_NAME "
                + "WHERE r.CONSTRAINT_SCHEMA = ? AND k.TABLE_SCHEMA = ? AND k.REFERENCED_TABLE_SCHEMA = ? "
                + "AND (r.DELETE_RULE IN ('CASCADE', 'SET NULL') OR r.UPDATE_RULE IN ('CASCADE', 'SET NULL')) "
                + "ORDER BY k.TABLE_NAME, k.CONSTRAINT_NAME, k.ORDINAL_POSITION";
        Map<List<String>, ForeignKey> out = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setQueryTimeout(profile.limits().queryTimeoutSeconds());
            for (int i = 1; i <= 3; i++) {
                ps.setString(i, schema);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String child = rs.getString(1);
                    String onDelete = rs.getString(6);
                    boolean onUpdate = acts(rs.getString(7));
                    String parent = rs.getString(4);
                    ForeignKey key = out.computeIfAbsent(List.of(child, rs.getString(2)), k -> new ForeignKey(child,
                            new ArrayList<>(), parent, new ArrayList<>(), acts(onDelete), "CASCADE".equals(onDelete),
                            onUpdate));
                    key.columns().add(rs.getString(3));
                    key.parentColumns().add(rs.getString(5));
                }
            }
        }
        return List.copyOf(out.values());
    }

    private static boolean acts(String rule) {
        return "CASCADE".equals(rule) || "SET NULL".equals(rule);
    }

    /** @param rows a SELECT of the parent rows that go, or {@code null} when they are not known */
    private List<Effect> deleted(String table, String rows) {
        // Every table that loses rows, the written one first.
        Set<String> losing = new LinkedHashSet<>(List.of(lower(table)));
        Deque<String> next = new ArrayDeque<>(losing);
        while (!next.isEmpty()) {
            String parent = next.poll();
            for (ForeignKey k : keys) {
                if (k.deletes() && lower(k.parent()).equals(parent) && losing.add(lower(k.child()))) {
                    next.add(lower(k.child()));
                }
            }
        }
        List<Effect> out = new ArrayList<>();
        for (boolean deletes : new boolean[] {true, false}) {
            Map<String, List<ForeignKey>> byChild = new LinkedHashMap<>();
            for (ForeignKey k : keys) {
                if (k.onDelete() && k.deletes() == deletes && losing.contains(lower(k.parent()))) {
                    byChild.computeIfAbsent(k.child(), c -> new ArrayList<>()).add(k);
                }
            }
            for (Map.Entry<String, List<ForeignKey>> e : byChild.entrySet()) {
                String select = rows == null || losing.size() > MAX_TABLES ? null
                        : referring(e.getKey(), e.getValue(), lower(table), rows, losing, new HashSet<>());
                out.add(new Effect(new TableRef(schema, e.getKey()), count(select), deletes));
            }
        }
        return out;
    }

    /**
     * A SELECT of the rows of {@code child} that refer, through {@code via}, to rows that go; {@code null} when
     * the tables refer to each other in a circle.
     */
    private String referring(String child, List<ForeignKey> via, String root, String rootRows, Set<String> losing,
            Set<String> path) {
        if (lower(child).equals(root) || !path.add(lower(child))) {
            return null;
        }
        List<String> conditions = new ArrayList<>();
        for (ForeignKey k : via) {
            String parent = lower(k.parent());
            String parentRows = rootRows;
            if (!parent.equals(root)) {
                List<ForeignKey> up = keys.stream().filter(u -> u.deletes() && lower(u.child()).equals(parent)
                        && losing.contains(lower(u.parent()))).toList();
                parentRows = referring(k.parent(), up, root, rootRows, losing, path);
            } else if (keys.stream().anyMatch(u -> u.deletes() && lower(u.child()).equals(root)
                    && losing.contains(lower(u.parent())))) {
                parentRows = null; // more rows of the written table go than its WHERE names
            }
            if (parentRows == null) {
                return null;
            }
            conditions.add(condition(k, parentRows));
        }
        path.remove(lower(child));
        return select(child, conditions);
    }

    private List<Effect> updated(String table, String rows, Set<String> set) {
        Map<String, List<ForeignKey>> byChild = new LinkedHashMap<>();
        for (ForeignKey k : keys) {
            if (k.onUpdate() && k.parent().equalsIgnoreCase(table)
                    && k.parentColumns().stream().anyMatch(c -> set.contains(lower(c)))) {
                byChild.computeIfAbsent(k.child(), c -> new ArrayList<>()).add(k);
            }
        }
        List<Effect> out = new ArrayList<>();
        byChild.forEach((child, via) -> out.add(new Effect(new TableRef(schema, child), count(rows == null ? null
                : select(child, via.stream().map(k -> condition(k, rows)).toList())), false)));
        return out;
    }

    private String select(String child, List<String> conditions) {
        return "SELECT * FROM " + PreviewCapture.quote(schema) + "." + PreviewCapture.quote(child) + " WHERE "
                + String.join(" OR ", conditions);
    }

    private static String condition(ForeignKey k, String parentRows) {
        return "(" + columns(k.columns()) + ") IN (SELECT " + columns(k.parentColumns()) + " FROM (" + parentRows
                + ") AS going)";
    }

    private static String columns(List<String> names) {
        return names.stream().map(PreviewCapture::quote).collect(Collectors.joining(", "));
    }

    private long count(String select) {
        if (select == null) {
            return -1;
        }
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.setQueryTimeout(Math.min(COUNT_SECONDS, profile.limits().queryTimeoutSeconds()));
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM" + select.substring("SELECT * FROM".length()))) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            LOG.debug("Counting rows behind foreign keys on connection '{}' failed: {}", profile.name(), e.toString());
            return -1;
        }
    }

    private static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
