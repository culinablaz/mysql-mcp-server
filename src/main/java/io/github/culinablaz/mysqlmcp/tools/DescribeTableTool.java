package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlPolicy;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlRejectedException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** {@code describe_table}: columns, keys, indexes, foreign keys and row estimate of one table or view. */
public final class DescribeTableTool extends AbstractTool {

    public static final String NAME = "describe_table";
    private static final Pattern QUALIFIED = Pattern.compile("^`?([^`.]+)`?\\.`?([^`.]+)`?$");

    private final List<String> connections;

    public DescribeTableTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "table", Schemas.string("Table or view name, optionally schema.table"),
                        "schema", Schemas.string("Defaults to the connection's schema")),
                        Schemas.readRequired(connections, "table")))
                .title("Describe table")
                .description("Columns, types, keys, indexes, foreign keys and row estimate of one table or view.")
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String table = call.requiredString("table").strip();
        String schema = call.optionalString("schema");
        Matcher qualified = QUALIFIED.matcher(table);
        if (schema == null && qualified.matches()) {
            schema = qualified.group(1);
            table = qualified.group(2);
        } else if (table.startsWith("`") && table.endsWith("`") && table.length() > 2) {
            table = table.substring(1, table.length() - 1);
        }
        if (schema == null) {
            schema = runtime.profile().database();
        }
        if (schema == null) {
            throw new InvalidArgumentException("Connection '" + runtime.name() + "' has no default schema: pass "
                    + "'schema' or use schema.table.");
        }
        runtime.policy().checkTableAccess(schema, table);
        call.statementType = "DESCRIBE";
        call.recordSql(schema + "." + table);
        String s = schema;
        String t = table;
        String indexColumn = runtime.dialect().indexColumnExpression();
        Map<String, Object> description = context.executor().inReadTransaction(runtime, connection -> {
            int timeout = runtime.profile().limits().queryTimeoutSeconds();
            List<Map<String, Object>> info = query(connection.prepareStatement(
                    "SELECT TABLE_TYPE AS table_type, ENGINE AS engine, TABLE_ROWS AS row_estimate, "
                    + "TABLE_COMMENT AS comment FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"),
                    timeout, s, t);
            if (info.isEmpty()) {
                return null;
            }
            List<Map<String, Object>> columns = query(connection.prepareStatement(
                    "SELECT COLUMN_NAME AS name, COLUMN_TYPE AS type, IS_NULLABLE AS nullable, COLUMN_DEFAULT AS dflt, "
                    + "COLUMN_KEY AS col_key, EXTRA AS extra, COLUMN_COMMENT AS comment FROM information_schema.COLUMNS "
                    + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION"), timeout, s, t);
            List<Map<String, Object>> indexRows = query(connection.prepareStatement(
                    "SELECT INDEX_NAME AS name, NON_UNIQUE AS non_unique, INDEX_TYPE AS type, "
                    + indexColumn + " AS col FROM information_schema.STATISTICS "
                    + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY INDEX_NAME = 'PRIMARY' DESC, INDEX_NAME, "
                    + "SEQ_IN_INDEX"), timeout, s, t);
            List<Map<String, Object>> fkRows = query(connection.prepareStatement(
                    "SELECT k.CONSTRAINT_NAME AS name, k.COLUMN_NAME AS col, k.REFERENCED_TABLE_SCHEMA AS ref_schema, "
                    + "k.REFERENCED_TABLE_NAME AS ref_table, k.REFERENCED_COLUMN_NAME AS ref_col, "
                    + "r.UPDATE_RULE AS on_update, r.DELETE_RULE AS on_delete "
                    + "FROM information_schema.KEY_COLUMN_USAGE k JOIN information_schema.REFERENTIAL_CONSTRAINTS r "
                    + "ON r.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = k.CONSTRAINT_NAME "
                    + "AND r.TABLE_NAME = k.TABLE_NAME WHERE k.TABLE_SCHEMA = ? AND k.TABLE_NAME = ? "
                    + "AND k.REFERENCED_TABLE_NAME IS NOT NULL ORDER BY k.CONSTRAINT_NAME, k.ORDINAL_POSITION"),
                    timeout, s, t);
            return build(s, t, info.get(0), columns, indexRows, fkRows);
        });
        if (description == null) {
            return error("Table " + schema + "." + table + " was not found, or the account cannot see it. Use "
                    + "search_objects to find the right name.");
        }
        List<String> notes = new ArrayList<>();
        if (runtime.policy().isDataDenied(schema, table)) {
            notes.add("Only the structure of this table is available on connection '" + runtime.name()
                    + "': its settings refuse statements that use its rows.");
        }
        List<String> masked = markMasked(description, runtime.policy());
        if (!masked.isEmpty()) {
            notes.add("Masked on connection '" + runtime.name() + "': " + String.join(", ", masked) + ". SELECT * "
                    + "shows them as ***; statements may not use them in WHERE, ORDER BY, joins or functions.");
        }
        if (!notes.isEmpty()) {
            description.put("note", String.join(" ", notes) + " " + SqlPolicy.ONLY_THE_USER);
        }
        return data(description);
    }

    /** Marks masked columns (and hides their defaults), returning their names. */
    @SuppressWarnings("unchecked")
    private static List<String> markMasked(Map<String, Object> description, SqlPolicy policy) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> c : (List<Map<String, Object>>) description.get("columns")) {
            String name = String.valueOf(c.get("name"));
            if (policy.isMasked(name)) {
                c.put("masked", true);
                // MariaDB reports "no default" as the text NULL, which reveals nothing.
                c.computeIfPresent("default", (k, v) -> "NULL".equals(v) ? v : "***");
                names.add(name);
            }
        }
        return names;
    }

    private static List<Map<String, Object>> query(PreparedStatement ps, int timeout, String schema, String table)
            throws SQLException {
        try (ps) {
            ps.setQueryTimeout(timeout);
            ps.setString(1, schema);
            ps.setString(2, table);
            return SearchObjectsTool.rows(ps);
        }
    }

    private static Map<String, Object> build(String schema, String table, Map<String, Object> info,
            List<Map<String, Object>> columnRows, List<Map<String, Object>> indexRows, List<Map<String, Object>> fkRows) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", schema);
        out.put("table", table);
        out.put("type", info.get("table_type"));
        out.put("engine", info.get("engine"));
        out.put("rowEstimate", info.get("row_estimate"));
        out.put("comment", blankToNull(info.get("comment")));

        List<Map<String, Object>> columns = new ArrayList<>();
        for (Map<String, Object> c : columnRows) {
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", c.get("name"));
            col.put("type", c.get("type"));
            col.put("nullable", "YES".equals(c.get("nullable")));
            col.put("default", c.get("dflt"));
            col.put("key", blankToNull(c.get("col_key")));
            col.put("extra", blankToNull(c.get("extra")));
            col.put("comment", blankToNull(c.get("comment")));
            col.values().removeIf(v -> v == null);
            columns.add(col);
        }
        out.put("columns", columns);

        Map<String, Map<String, Object>> indexes = new LinkedHashMap<>();
        for (Map<String, Object> r : indexRows) {
            Map<String, Object> index = indexes.computeIfAbsent((String) r.get("name"), name -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", name);
                m.put("columns", new ArrayList<String>());
                m.put("unique", Long.valueOf(0).equals(r.get("non_unique")));
                m.put("type", r.get("type"));
                return m;
            });
            @SuppressWarnings("unchecked")
            List<String> cols = (List<String>) index.get("columns");
            cols.add(String.valueOf(r.get("col")));
        }
        out.put("indexes", new ArrayList<>(indexes.values()));

        Map<String, Map<String, Object>> fks = new LinkedHashMap<>();
        for (Map<String, Object> r : fkRows) {
            Map<String, Object> fk = fks.computeIfAbsent((String) r.get("name"), name -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", name);
                m.put("columns", new ArrayList<String>());
                m.put("referencedTable", r.get("ref_schema") + "." + r.get("ref_table"));
                m.put("referencedColumns", new ArrayList<String>());
                m.put("onUpdate", r.get("on_update"));
                m.put("onDelete", r.get("on_delete"));
                return m;
            });
            @SuppressWarnings("unchecked")
            List<String> cols = (List<String>) fk.get("columns");
            cols.add(String.valueOf(r.get("col")));
            @SuppressWarnings("unchecked")
            List<String> refCols = (List<String>) fk.get("referencedColumns");
            refCols.add(String.valueOf(r.get("ref_col")));
        }
        out.put("foreignKeys", new ArrayList<>(fks.values()));
        out.values().removeIf(v -> v == null);
        return out;
    }

    private static Object blankToNull(Object v) {
        return v instanceof String s && s.isBlank() ? null : v;
    }
}
