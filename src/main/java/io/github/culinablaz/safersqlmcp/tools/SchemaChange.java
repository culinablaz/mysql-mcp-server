package io.github.culinablaz.safersqlmcp.tools;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;

/** Puts a schema change into words for the user who approves it: a title, a button, and what it adds or removes. */
final class SchemaChange {

    /**
     * A table the statement names.
     *
     * @param schema its schema, or {@code null} when it is not known
     * @param exists whether it is there now, or {@code null} when that could not be read
     * @param rows about how many rows it has, or {@code null}
     */
    record Table(String schema, String name, Boolean exists, Long rows) {

        String full() {
            return schema == null ? name : schema + "." + name;
        }

        private String about() {
            return rows == null ? "" : ", about " + number(rows) + (rows == 1 ? " row" : " rows");
        }

        /** As the editor's dialog shows it: "app.orders (about 3000 rows)". */
        String line() {
            return full() + (Boolean.FALSE.equals(exists) ? " (does not exist yet)"
                    : rows == null ? "" : " (about " + rows + " rows)");
        }
    }

    private SchemaChange() {
    }

    /**
     * @param column the one column it adds or drops, or {@code null}
     * @param columnType the dropped column's type, or {@code null} when it is not known
     */
    static ChangeDetails describe(Classification c, List<Table> tables, ColumnChange column, String columnType) {
        String names = tables.stream().map(Table::name).collect(Collectors.joining(", "));
        boolean one = tables.size() == 1;
        String table = (one ? "table " : "tables ") + names;
        boolean replaces = one && Boolean.TRUE.equals(tables.get(0).exists());
        String[] words = switch (c.kind()) {
            case CREATE_TABLE -> c.dropsData() ? words("Replace " + table, "Replace the table")
                    : words("Create " + table, "Create the table");
            case CREATE_VIEW -> replaces ? words("Replace view " + names, "Replace the view")
                    : words("Create view " + names, "Create the view");
            case ALTER_VIEW -> words("Change view " + names, "Change the view");
            case CREATE_INDEX -> words("Add an index to " + names, "Add the index");
            case DROP_INDEX -> words(tables.isEmpty() ? "Drop an index" : "Drop an index from " + names, "Drop the index");
            case DROP_TABLE -> words("Drop " + table, one ? "Drop the table" : "Drop " + tables.size() + " tables");
            case DROP_VIEW -> words("Drop " + (one ? "view " : "views ") + names, one ? "Drop the view"
                    : "Drop " + tables.size() + " views");
            case TRUNCATE -> words("Empty " + table, one ? "Empty the table" : "Empty " + tables.size() + " tables");
            case RENAME_TABLE -> tables.size() == 2 ? words("Rename a table", "Rename the table")
                    : words("Rename tables", "Rename the tables");
            case ALTER_TABLE -> column == null ? words("Change the definition of " + names, "Change the table")
                    : column.drops() ? words("Drop column " + column.column() + " from " + names, "Drop the column")
                            : words("Add column " + column.column() + " to " + names, "Add the column");
            default -> words(null, null);
        };
        return ChangeDetails.schema(tables.stream().map(Table::full).toList(), words[0], words[1],
                facts(c, tables, column, columnType));
    }

    private static List<List<String>> facts(Classification c, List<Table> tables, ColumnChange column,
            String columnType) {
        List<List<String>> out = new ArrayList<>();
        for (Table t : tables) {
            String rows = t.rows() == null ? "its rows" : "about " + number(t.rows()) + (t.rows() == 1 ? " row" : " rows");
            switch (c.kind()) {
                case DROP_TABLE -> {
                    out.add(List.of("Removes", "the table " + t.full()));
                    out.add(List.of("Deletes", rows));
                }
                case TRUNCATE -> out.add(List.of("Deletes", "every row in " + t.full()
                        + (t.rows() == null ? "" : ", " + rows)));
                case DROP_VIEW -> out.add(List.of("Removes", "the view " + t.full() + ", not the rows it shows"));
                case ALTER_TABLE -> {
                    if (column == null) {
                        out.add(List.of("Table", t.full() + t.about()));
                    } else if (column.drops()) {
                        out.add(List.of("Removes", "the column " + t.name() + "." + column.column()
                                + (columnType == null ? "" : " (" + columnType + ")")));
                        out.add(List.of("Deletes", "its value in " + (t.rows() == null ? "every row" : rows)));
                    } else {
                        out.add(List.of("Adds", "the column " + t.name() + "." + column.column()));
                        out.add(List.of("Table", t.full() + t.about()));
                    }
                }
                case CREATE_TABLE, CREATE_VIEW -> out.add(Boolean.TRUE.equals(t.exists())
                        ? List.of("There now", t.full() + t.about())
                        : List.of("Adds", (c.kind() == StatementKind.CREATE_VIEW
                                ? "the view " : "the table ") + t.full()));
                default -> out.add(List.of(Boolean.FALSE.equals(t.exists()) ? "New name" : "Table", t.full() + t.about()));
            }
        }
        return out;
    }

    private static String number(long n) {
        return NumberFormat.getIntegerInstance(Locale.ROOT).format(n);
    }

    private static String[] words(String summary, String button) {
        return new String[] {summary, button};
    }
}
