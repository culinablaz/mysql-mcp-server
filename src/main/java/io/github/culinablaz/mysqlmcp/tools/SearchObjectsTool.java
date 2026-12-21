package io.github.culinablaz.mysqlmcp.tools;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema;

import io.github.culinablaz.mysqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.Catalog;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;

/**
 * {@code search_objects}: finds schemas, tables, views, columns, indexes and routines in
 * the server's catalog, so the model looks names up instead of guessing them.
 */
public final class SearchObjectsTool extends AbstractTool {

    public static final String NAME = "search_objects";

    private final List<String> connections;

    public SearchObjectsTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "type", Schemas.enumOf("Default table", "schema", "table", "view", "column", "index", "routine"),
                        "pattern", Schemas.string("Name pattern, SQL LIKE (% and _); without % it matches anywhere. "
                                + "Default %"),
                        "query", Schemas.string("Same as pattern"),
                        "schema", Schemas.string("Only search this schema"),
                        "detail", Schemas.enumOf("names (default) or summary", "names", "summary"),
                        "limit", Schemas.integer("Default 100", 1, 1000)),
                        Schemas.readRequired(connections)))
                .title("Search database objects")
                .description("Find database schemas, tables, views, columns, indexes or routines by name. Start with "
                        + "detail=names; describe_table gives a table's full structure.")
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String type = Objects.requireNonNullElse(call.optionalString("type"), "table");
        String pattern = call.optionalString("pattern");
        if (pattern == null) {
            pattern = call.optionalString("query");
        }
        String schema = call.optionalString("schema");
        String detail = call.optionalString("detail");
        int limit = call.optionalInt("limit", 100, 1, 1000);
        if (pattern == null || pattern.isBlank()) {
            pattern = "%";
        }
        String like = pattern.contains("%") ? pattern : "%" + pattern + "%";
        if (detail == null) {
            detail = "names";
        }
        if (!List.of("names", "summary").contains(detail)) {
            throw new InvalidArgumentException("'detail' must be names or summary.");
        }
        SqlPolicy policy = runtime.policy();
        if (schema != null && policy.isSchemaDenied(schema)) {
            throw new SqlRejectedException("Schema `" + schema + "` is not available on connection '" + runtime.name()
                    + "'. Available schemas: " + String.join(", ", policy.schemas()) + ".");
        }
        call.statementType = "SEARCH " + type.toUpperCase(Locale.ROOT);
        Catalog catalog = runtime.dialect().catalog();
        Catalog.Scope scope = new Catalog.Scope(schema, policy.schemas());
        Catalog.Query query = switch (type) {
            case "schema" -> catalog.searchSchemas(like, scope, limit);
            case "table", "view" -> catalog.searchTables(type.equals("view"), like, scope, limit);
            case "column" -> catalog.searchColumns(like, scope, limit);
            case "index" -> catalog.searchIndexes(like, scope, limit);
            case "routine" -> catalog.searchRoutines(like, scope, limit);
            default -> throw new InvalidArgumentException("'type' must be schema, table, view, column, index or routine.");
        };
        String level = detail;
        List<Object> objects = new ArrayList<>();
        boolean[] truncated = {false};
        Set<String> structureOnly = new TreeSet<>();
        List<String> maskedNames = new ArrayList<>();
        List<String> otherKind = new ArrayList<>();
        String otherType = type.equals("column") ? "table" : type.equals("table") || type.equals("view") ? "column" : null;
        context.executor().inReadTransaction(runtime, connection -> {
            List<Map<String, Object>> rows = fetch(connection, runtime, query);
            if (rows.size() > limit) {
                truncated[0] = true;
                rows = rows.subList(0, limit);
            }
            boolean tableLevel = !type.equals("schema") && !type.equals("routine");
            for (Map<String, Object> row : rows) {
                String rowSchema = (String) row.get("schema_name");
                String rowTable = (String) row.get("table_name");
                if (isHidden(row, policy)) {
                    continue;
                }
                if (tableLevel && policy.isDataDenied(rowSchema, rowTable)) {
                    structureOnly.add(rowSchema + "." + rowTable);
                }
                objects.add(shape(type, level, row, policy));
                if (type.equals("column") && level.equals("names") && policy.isMasked((String) row.get("column_name"))) {
                    maskedNames.add((String) shape(type, level, row, policy));
                }
            }
            if (objects.isEmpty() && otherType != null) {
                // Nothing of the asked kind: say whether the name belongs to another kind, which saves a second search.
                Catalog.Query other = otherType.equals("table") ? catalog.searchTables(false, like, scope, 10)
                        : catalog.searchColumns(like, scope, 10);
                for (Map<String, Object> row : fetch(connection, runtime, other)) {
                    if (!isHidden(row, policy) && otherKind.size() < 10) {
                        otherKind.add((String) shape(otherType, "names", row, policy));
                    }
                }
            }
            return null;
        });
        call.rows = (long) objects.size();
        List<String> notes = new ArrayList<>();
        if (truncated[0]) {
            notes.add("More exist: narrow the pattern or raise limit.");
        }
        if (!otherKind.isEmpty()) {
            notes.add("No " + type + "s match '" + pattern + "'. " + capitalize(otherType) + "s that match: "
                    + String.join(", ", otherKind) + ".");
        }
        if (!maskedNames.isEmpty()) {
            notes.add("Masked on connection '" + runtime.name() + "' (values show as ***): "
                    + String.join(", ", maskedNames.subList(0, Math.min(20, maskedNames.size())))
                    + (maskedNames.size() > 20 ? " and " + (maskedNames.size() - 20) + " more" : "") + ".");
        }
        if (!structureOnly.isEmpty()) {
            notes.add("Only the structure of " + String.join(", ", structureOnly) + " is available: the connection's "
                    + "settings refuse statements that use " + (structureOnly.size() == 1 ? "its" : "their") + " rows.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("objects", objects);
        out.put("truncated", truncated[0]);
        if (!notes.isEmpty()) {
            out.put("note", String.join(" ", notes));
        }
        return data(out);
    }

    private List<Map<String, Object>> fetch(Connection connection, ProfileRuntime runtime, Catalog.Query query)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(query.sql())) {
            ps.setQueryTimeout(runtime.profile().limits().queryTimeoutSeconds());
            for (int i = 0; i < query.params().size(); i++) {
                ps.setObject(i + 1, query.params().get(i));
            }
            return rows(ps);
        }
    }

    static List<Map<String, Object>> rows(PreparedStatement ps) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= n; i++) {
                    Object v = rs.getObject(i);
                    row.put(rs.getMetaData().getColumnLabel(i), v instanceof Number num && !(v instanceof Long)
                            ? Long.valueOf(num.longValue()) : v);
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static String capitalize(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Objects in schemas outside the connection's {@code schemas} list are left out. */
    private static boolean isHidden(Map<String, Object> row, SqlPolicy policy) {
        return policy.isSchemaDenied((String) row.get("schema_name"));
    }

    private static Object shape(String type, String detail, Map<String, Object> row, SqlPolicy policy) {
        String schema = (String) row.get("schema_name");
        String name = switch (type) {
            case "schema" -> schema;
            case "table", "view" -> schema + "." + row.get("table_name");
            case "column" -> schema + "." + row.get("table_name") + "." + row.get("column_name");
            case "index" -> schema + "." + row.get("table_name") + "." + row.get("index_name");
            default -> schema + "." + row.get("routine_name");
        };
        if (detail.equals("names")) {
            return name;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        switch (type) {
            case "schema" -> {
                out.put("charset", row.get("charset"));
                out.put("tables", row.get("tables"));
            }
            case "table", "view" -> {
                out.put("type", row.get("table_type"));
                out.put("engine", row.get("engine"));
                out.put("rowEstimate", row.get("row_estimate"));
                out.put("comment", emptyToNull(row.get("comment")));
            }
            case "column" -> {
                boolean masked = policy.isMasked((String) row.get("column_name"));
                out.put("type", row.get("column_type"));
                out.put("nullable", "YES".equals(row.get("nullable")));
                out.put("key", emptyToNull(row.get("column_key")));
                out.put("comment", emptyToNull(row.get("comment")));
                if (masked) {
                    out.put("masked", true);
                }
            }
            case "index" -> {
                out.put("columns", List.of(String.valueOf(row.get("index_columns")).split(",")));
                out.put("unique", Long.valueOf(0).equals(row.get("non_unique")));
            }
            default -> {
                out.put("type", row.get("routine_type"));
                out.put("returns", emptyToNull(row.get("returns_type")));
            }
        }
        out.values().removeIf(v -> v == null);
        return out;
    }

    private static Object emptyToNull(Object v) {
        return v instanceof String s && s.isEmpty() ? null : v;
    }
}
