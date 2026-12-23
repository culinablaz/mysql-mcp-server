package io.github.culinablaz.safersqlmcp.exec;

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
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.dialect.Catalog;
import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlEngine;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;

/**
 * The rows a write changes in other tables through foreign keys ({@code ON DELETE CASCADE},
 * {@code ON UPDATE CASCADE}, {@code SET NULL}, {@code SET DEFAULT}). The server changes them without counting them, so they are
 * counted here before the statement runs, with SELECTs built from {@link ChangeShape#rowsSql}.
 *
 * <p>Which foreign keys are looked at is up to {@link Catalog#actingForeignKeys}: on MySQL those within the
 * written table's own database that the account can see, on PostgreSQL those of every schema. Where rows cannot be counted (a multi-table DELETE, REPLACE, a view, tables that refer to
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

    private record ForeignKey(TableRef child, List<String> columns, TableRef parent, List<String> parentColumns,
            boolean onDelete, boolean deletes, boolean onUpdate) {
    }

    private final Connection connection;
    private final ConnectionProfile profile;
    private final Catalog catalog;
    private final SqlEngine engine;
    private final List<ForeignKey> keys;

    private Cascades(Connection connection, ConnectionProfile profile, Catalog catalog, SqlEngine engine,
            Set<String> schemas) throws SQLException {
        this.connection = connection;
        this.profile = profile;
        this.catalog = catalog;
        this.engine = engine;
        this.keys = load(schemas);
    }

    /**
     * What {@code c} would change through foreign keys, seen from inside its transaction before it runs.
     *
     * @param tables the tables it writes to, with their schema and with the ones behind a view
     */
    static List<Effect> of(Connection connection, ConnectionProfile profile, Catalog catalog, SqlPolicy policy,
            Classification c, Collection<TableRef> tables) throws SQLException {
        boolean update = c.kind() == StatementKind.UPDATE;
        if (!update && c.kind() != StatementKind.DELETE && c.kind() != StatementKind.REPLACE) {
            return List.of();
        }
        SqlEngine engine = policy.engine();
        Cascades cascades = new Cascades(connection, profile, catalog, engine,
                tables.stream().map(TableRef::schema).collect(Collectors.toCollection(LinkedHashSet::new)));
        if (cascades.keys.isEmpty()) {
            return List.of();
        }
        ChangeShape shape = engine.changeShape(c);
        Set<String> set = update ? engine.setColumns(c) : Set.of();
        List<Effect> out = new ArrayList<>();
        for (TableRef t : tables) {
            boolean direct = shape.rowsSql() != null
                    && cascades.key(shape.target().withDefaultSchema(policy.defaultSchema())).equals(cascades.key(t));
            String rows = direct ? shape.rowsSql() : null;
            out.addAll(update ? cascades.updated(t, rows, set) : cascades.deleted(t, rows));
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

    private List<ForeignKey> load(Set<String> schemas) throws SQLException {
        Map<List<String>, ForeignKey> out = new LinkedHashMap<>();
        for (String schema : schemas) {
            Map<List<String>, ForeignKey> found = new LinkedHashMap<>();
            try (PreparedStatement ps = connection.prepareStatement(catalog.actingForeignKeys())) {
                ps.setQueryTimeout(profile.limits().queryTimeoutSeconds());
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        TableRef child = new TableRef(rs.getString("child_schema"), rs.getString("child"));
                        TableRef parent = new TableRef(rs.getString("parent_schema"), rs.getString("parent"));
                        String onDelete = rs.getString("on_delete");
                        boolean onUpdate = acts(rs.getString("on_update"));
                        ForeignKey key = found.computeIfAbsent(List.of(child.schema(), child.name(),
                                rs.getString("name")), k -> new ForeignKey(child, new ArrayList<>(), parent,
                                        new ArrayList<>(), acts(onDelete), "CASCADE".equals(onDelete), onUpdate));
                        key.columns().add(rs.getString("col"));
                        key.parentColumns().add(rs.getString("parent_col"));
                    }
                }
            }
            found.forEach(out::putIfAbsent); // two schemas can lead to the same key
        }
        return List.copyOf(out.values());
    }

    private static boolean acts(String rule) {
        return "CASCADE".equals(rule) || "SET NULL".equals(rule) || "SET DEFAULT".equals(rule);
    }

    /** @param rows a SELECT of the parent rows that go, or {@code null} when they are not known */
    private List<Effect> deleted(TableRef table, String rows) throws SQLException {
        // Every table that loses rows, the written one first.
        Set<TableRef> losing = new LinkedHashSet<>(List.of(key(table)));
        Deque<TableRef> next = new ArrayDeque<>(losing);
        while (!next.isEmpty()) {
            TableRef parent = next.poll();
            for (ForeignKey k : keys) {
                if (k.deletes() && key(k.parent()).equals(parent) && losing.add(key(k.child()))) {
                    next.add(key(k.child()));
                }
            }
        }
        List<Effect> out = new ArrayList<>();
        for (boolean deletes : new boolean[] {true, false}) {
            Map<TableRef, List<ForeignKey>> byChild = new LinkedHashMap<>();
            for (ForeignKey k : keys) {
                if (k.onDelete() && k.deletes() == deletes && losing.contains(key(k.parent()))) {
                    byChild.computeIfAbsent(k.child(), c -> new ArrayList<>()).add(k);
                }
            }
            for (Map.Entry<TableRef, List<ForeignKey>> e : byChild.entrySet()) {
                String select = rows == null || losing.size() > MAX_TABLES ? null
                        : referring(e.getKey(), e.getValue(), key(table), rows, losing, new HashSet<>());
                out.add(new Effect(e.getKey(), count(select), deletes));
            }
        }
        return out;
    }

    /**
     * A SELECT of the rows of {@code child} that refer, through {@code via}, to rows that go; {@code null} when
     * the tables refer to each other in a circle.
     */
    private String referring(TableRef child, List<ForeignKey> via, TableRef root, String rootRows, Set<TableRef> losing,
            Set<TableRef> path) {
        if (key(child).equals(root) || !path.add(key(child))) {
            return null;
        }
        List<String> conditions = new ArrayList<>();
        for (ForeignKey k : via) {
            TableRef parent = key(k.parent());
            String parentRows = rootRows;
            if (!parent.equals(root)) {
                List<ForeignKey> up = keys.stream().filter(u -> u.deletes() && key(u.child()).equals(parent)
                        && losing.contains(key(u.parent()))).toList();
                parentRows = referring(k.parent(), up, root, rootRows, losing, path);
            } else if (keys.stream().anyMatch(u -> u.deletes() && key(u.child()).equals(root)
                    && losing.contains(key(u.parent())))) {
                parentRows = null; // more rows of the written table go than its WHERE names
            }
            if (parentRows == null) {
                return null;
            }
            conditions.add(condition(k, parentRows));
        }
        path.remove(key(child));
        return select(child, conditions);
    }

    private List<Effect> updated(TableRef table, String rows, Set<String> set) throws SQLException {
        Map<TableRef, List<ForeignKey>> byChild = new LinkedHashMap<>();
        for (ForeignKey k : keys) {
            if (k.onUpdate() && key(k.parent()).equals(key(table))
                    && k.parentColumns().stream().anyMatch(c -> set.contains(engine.nameKey(c)))) {
                byChild.computeIfAbsent(k.child(), c -> new ArrayList<>()).add(k);
            }
        }
        List<Effect> out = new ArrayList<>();
        for (Map.Entry<TableRef, List<ForeignKey>> e : byChild.entrySet()) {
            out.add(new Effect(e.getKey(), count(rows == null ? null
                    : select(e.getKey(), e.getValue().stream().map(k -> condition(k, rows)).toList())), false));
        }
        return out;
    }

    private String select(TableRef child, List<String> conditions) {
        return "SELECT * FROM " + catalog.quote(child.schema()) + "." + catalog.quote(child.name()) + " WHERE "
                + String.join(" OR ", conditions);
    }

    private String condition(ForeignKey k, String parentRows) {
        return "(" + columns(k.columns()) + ") IN (SELECT " + columns(k.parentColumns()) + " FROM (" + parentRows
                + ") AS going)";
    }

    private String columns(List<String> names) {
        return names.stream().map(catalog::quote).collect(Collectors.joining(", "));
    }

    private long count(String select) throws SQLException {
        if (select == null) {
            return -1;
        }
        try (Statement s = connection.createStatement()) {
            s.setEscapeProcessing(false);
            s.setQueryTimeout(Math.min(COUNT_SECONDS, profile.limits().queryTimeoutSeconds()));
            // On PostgreSQL a failed statement ends the transaction, and the write is still to come.
            s.execute("SAVEPOINT before_count");
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM" + select.substring("SELECT * FROM".length()))) {
                return rs.next() ? rs.getLong(1) : -1;
            } catch (SQLException e) {
                LOG.debug("Counting rows behind foreign keys on connection '{}' failed: {}", profile.name(),
                        e.toString());
                s.execute("ROLLBACK TO SAVEPOINT before_count");
                return -1;
            }
        }
    }

    /** The table under the names the database compares by. */
    private TableRef key(TableRef table) {
        return new TableRef(engine.nameKey(table.schema()), engine.nameKey(table.name()));
    }
}
