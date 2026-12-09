package io.github.culinablaz.mysqlmcp.tools;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.exec.TextTable;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code search_objects}: finds schemas, tables, views, columns, indexes and routines in
 * {@code information_schema}, so the model looks names up instead of guessing them.
 */
public final class SearchObjectsTool extends AbstractTool {

    public static final String NAME = "search_objects";
    private static final int FULL_DETAIL_MAX_TABLES = 50;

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
                        "detail", Schemas.enumOf("names (default), summary or full", "names", "summary", "full"),
                        "limit", Schemas.integer("Default 100", 1, 1000)),
                        Schemas.readRequired(connections)))
                .title("Search database objects")
                .description("Find schemas, tables, views, columns, indexes or routines by name. Start with "
                        + "detail=names, then ask for more on the few that matter.")
                .outputSchema(Schemas.output(Schemas.props(
                        "objects", Schemas.type("array"),
                        "truncated", Schemas.type("boolean")), "objects", "truncated"))
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String type = java.util.Objects.requireNonNullElse(call.optionalString("type"), "table");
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
        if (!List.of("names", "summary", "full").contains(detail)) {
            throw new InvalidArgumentException("'detail' must be names, summary or full.");
        }
        SqlPolicy policy = runtime.policy();
        if (schema != null && policy.isSchemaDenied(schema)) {
            throw new SqlRejectedException("Schema `" + schema + "` is not available on connection '" + runtime.name()
                    + "'. Available schemas: " + String.join(", ", policy.schemas()) + ".");
        }
        call.statementType = "SEARCH " + type.toUpperCase(java.util.Locale.ROOT);
        Query query = switch (type) {
            case "schema" -> schemaQuery(like, policy, limit);
            case "table", "view" -> tableQuery(type, like, schema, policy, limit);
            case "column" -> columnQuery(like, schema, policy, limit);
            case "index" -> indexQuery(like, schema, policy, limit, runtime.flavor().indexColumnExpression());
            case "routine" -> routineQuery(like, schema, policy, limit);
            default -> throw new InvalidArgumentException("'type' must be schema, table, view, column, index or routine.");
        };
        String level = detail;
        List<Object> objects = new ArrayList<>();
        boolean[] truncated = {false};
        Set<String> structureOnly = new TreeSet<>();
        List<String> maskedNames = new ArrayList<>();
        List<String> otherKind = new ArrayList<>();
        String otherType = type.equals("column") ? "table" : type.equals("table") || type.equals("view") ? "column" : null;
        String searchedSchema = schema;
        context.executor().inReadTransaction(runtime, connection -> {
            List<Map<String, Object>> rows = fetch(connection, runtime, query);
            if (rows.size() > limit) {
                truncated[0] = true;
                rows = rows.subList(0, limit);
            }
            if (level.equals("full") && (type.equals("table") || type.equals("view"))) {
                addColumns(connection, runtime, rows);
            }
            if (level.equals("full") && type.equals("routine")) {
                addParameters(connection, runtime, rows);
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
                Query other = otherType.equals("table") ? tableQuery("table", like, searchedSchema, policy, 10)
                        : columnQuery(like, searchedSchema, policy, 10);
                for (Map<String, Object> row : fetch(connection, runtime, other)) {
                    if (!isHidden(row, policy) && otherKind.size() < 10) {
                        otherKind.add((String) shape(otherType, "names", row, policy));
                    }
                }
            }
            return null;
        });
        call.rows = (long) objects.size();
        StringBuilder text = new StringBuilder(TextTable.DATA_NOTICE).append('\n');
        for (Object o : objects) {
            text.append(o instanceof String s ? s : compact(o)).append('\n');
        }
        text.append('(').append(objects.size()).append(objects.size() == 1 ? " match" : " matches");
        if (truncated[0]) {
            text.append(", more exist: narrow the pattern or raise limit");
        }
        text.append(')');
        List<String> notes = new ArrayList<>();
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
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("objects", objects);
        structured.put("truncated", truncated[0]);
        if (!notes.isEmpty()) {
            text.append('\n').append(String.join("\n", notes));
            structured.put("note", String.join(" ", notes));
        }
        return success(text.toString(), structured);
    }

    private record Query(String sql, List<Object> params) {
    }

    private static Query schemaQuery(String like, SqlPolicy policy, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT s.SCHEMA_NAME AS schema_name, s.DEFAULT_CHARACTER_SET_NAME AS charset, "
                + "s.DEFAULT_COLLATION_NAME AS collation_name, "
                + "(SELECT COUNT(*) FROM information_schema.TABLES t WHERE t.TABLE_SCHEMA = s.SCHEMA_NAME) AS tables "
                + "FROM information_schema.SCHEMATA s WHERE LOWER(s.SCHEMA_NAME) LIKE LOWER(?)"
                + schemaFilter("s.SCHEMA_NAME", null, policy, params)
                + " ORDER BY s.SCHEMA_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static Query tableQuery(String type, String like, String schema, SqlPolicy policy, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String types = type.equals("view") ? "('VIEW')" : "('BASE TABLE', 'SYSTEM VIEW')";
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, TABLE_TYPE AS table_type, "
                + "ENGINE AS engine, TABLE_ROWS AS row_estimate, TABLE_COMMENT AS comment "
                + "FROM information_schema.TABLES WHERE LOWER(TABLE_NAME) LIKE LOWER(?) AND TABLE_TYPE IN " + types
                + schemaFilter("TABLE_SCHEMA", schema, policy, params)
                + " ORDER BY TABLE_SCHEMA, TABLE_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static Query columnQuery(String like, String schema, SqlPolicy policy, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, COLUMN_NAME AS column_name, "
                + "COLUMN_TYPE AS column_type, IS_NULLABLE AS nullable, COLUMN_KEY AS column_key, "
                + "COLUMN_DEFAULT AS column_default, EXTRA AS extra, COLUMN_COMMENT AS comment "
                + "FROM information_schema.COLUMNS WHERE LOWER(COLUMN_NAME) LIKE LOWER(?)"
                + schemaFilter("TABLE_SCHEMA", schema, policy, params)
                + " ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static Query indexQuery(String like, String schema, SqlPolicy policy, int limit, String indexColumn) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, INDEX_NAME AS index_name, "
                + "MIN(NON_UNIQUE) AS non_unique, MIN(INDEX_TYPE) AS index_type, "
                + "GROUP_CONCAT(" + indexColumn + " ORDER BY SEQ_IN_INDEX SEPARATOR ',') "
                + "AS index_columns FROM information_schema.STATISTICS WHERE LOWER(INDEX_NAME) LIKE LOWER(?)"
                + schemaFilter("TABLE_SCHEMA", schema, policy, params)
                + " GROUP BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    private static Query routineQuery(String like, String schema, SqlPolicy policy, int limit) {
        List<Object> params = new ArrayList<>();
        params.add(like);
        String sql = "SELECT ROUTINE_SCHEMA AS schema_name, ROUTINE_NAME AS routine_name, ROUTINE_TYPE AS routine_type, "
                + "DTD_IDENTIFIER AS returns_type, ROUTINE_COMMENT AS comment "
                + "FROM information_schema.ROUTINES WHERE LOWER(ROUTINE_NAME) LIKE LOWER(?)"
                + schemaFilter("ROUTINE_SCHEMA", schema, policy, params)
                + " ORDER BY ROUTINE_SCHEMA, ROUTINE_NAME LIMIT ?";
        params.add(limit + 1);
        return new Query(sql, params);
    }

    /**
     * An explicit schema wins; otherwise the profile's allowlist; otherwise every schema except the
     * system ones.
     */
    private static String schemaFilter(String column, String schema, SqlPolicy policy, List<Object> params) {
        if (schema != null) {
            params.add(schema);
            return " AND " + column + " = ?";
        }
        if (!policy.schemas().isEmpty()) {
            params.addAll(policy.schemas());
            return " AND " + column + " IN (" + "?, ".repeat(policy.schemas().size() - 1) + "?)";
        }
        return " AND " + column + " NOT IN ('mysql', 'sys', 'information_schema', 'performance_schema')";
    }

    private List<Map<String, Object>> fetch(Connection connection, ProfileRuntime runtime, Query query)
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

    private void addColumns(Connection connection, ProfileRuntime runtime, List<Map<String, Object>> tables)
            throws SQLException {
        List<Map<String, Object>> targets = tables.subList(0, Math.min(tables.size(), FULL_DETAIL_MAX_TABLES));
        if (targets.isEmpty()) {
            return;
        }
        String sql = "SELECT TABLE_SCHEMA AS schema_name, TABLE_NAME AS table_name, COLUMN_NAME AS column_name, "
                + "COLUMN_TYPE AS column_type, IS_NULLABLE AS nullable, COLUMN_KEY AS column_key "
                + "FROM information_schema.COLUMNS WHERE (TABLE_SCHEMA, TABLE_NAME) IN ("
                + "(?, ?), ".repeat(targets.size() - 1) + "(?, ?)) ORDER BY TABLE_SCHEMA, TABLE_NAME, ORDINAL_POSITION";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setQueryTimeout(runtime.profile().limits().queryTimeoutSeconds());
            int i = 1;
            for (Map<String, Object> t : targets) {
                ps.setObject(i++, t.get("schema_name"));
                ps.setObject(i++, t.get("table_name"));
            }
            for (Map<String, Object> c : rows(ps)) {
                for (Map<String, Object> t : targets) {
                    if (t.get("schema_name").equals(c.get("schema_name")) && t.get("table_name").equals(c.get("table_name"))) {
                        @SuppressWarnings("unchecked")
                        List<String> cols = (List<String>) t.computeIfAbsent("columns", k -> new ArrayList<String>());
                        cols.add(columnSummary(c) + (runtime.policy().isMasked((String) c.get("column_name"))
                                ? " (masked)" : ""));
                    }
                }
            }
        }
    }

    private void addParameters(Connection connection, ProfileRuntime runtime, List<Map<String, Object>> routines)
            throws SQLException {
        String sql = "SELECT PARAMETER_MODE AS mode, PARAMETER_NAME AS name, DTD_IDENTIFIER AS type "
                + "FROM information_schema.PARAMETERS WHERE SPECIFIC_SCHEMA = ? AND SPECIFIC_NAME = ? "
                + "AND ORDINAL_POSITION > 0 ORDER BY ORDINAL_POSITION";
        for (Map<String, Object> r : routines.subList(0, Math.min(routines.size(), FULL_DETAIL_MAX_TABLES))) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setQueryTimeout(runtime.profile().limits().queryTimeoutSeconds());
                ps.setObject(1, r.get("schema_name"));
                ps.setObject(2, r.get("routine_name"));
                List<String> params = new ArrayList<>();
                for (Map<String, Object> p : rows(ps)) {
                    String mode = p.get("mode") == null ? "" : p.get("mode") + " ";
                    params.add(mode + p.get("name") + " " + p.get("type"));
                }
                r.put("parameters", params);
            }
        }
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
        boolean full = detail.equals("full");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        switch (type) {
            case "schema" -> {
                out.put("charset", row.get("charset"));
                out.put("tables", row.get("tables"));
                if (full) {
                    out.put("collation", row.get("collation_name"));
                }
            }
            case "table", "view" -> {
                out.put("type", row.get("table_type"));
                out.put("engine", row.get("engine"));
                out.put("rowEstimate", row.get("row_estimate"));
                out.put("comment", emptyToNull(row.get("comment")));
                if (full) {
                    out.put("columns", row.getOrDefault("columns", List.of()));
                }
            }
            case "column" -> {
                boolean masked = policy.isMasked((String) row.get("column_name"));
                out.put("type", row.get("column_type"));
                out.put("nullable", "YES".equals(row.get("nullable")));
                out.put("key", emptyToNull(row.get("column_key")));
                if (masked) {
                    out.put("masked", true);
                }
                if (full) {
                    Object def = row.get("column_default");
                    // A masked column's default is a value too (MariaDB reports a missing one as "NULL").
                    out.put("default", masked && def != null && !"NULL".equals(def) ? "***" : def);
                    out.put("extra", emptyToNull(row.get("extra")));
                    out.put("comment", emptyToNull(row.get("comment")));
                }
            }
            case "index" -> {
                out.put("columns", List.of(String.valueOf(row.get("index_columns")).split(",")));
                out.put("unique", Long.valueOf(0).equals(row.get("non_unique")));
                if (full) {
                    out.put("type", row.get("index_type"));
                }
            }
            default -> {
                out.put("type", row.get("routine_type"));
                out.put("returns", emptyToNull(row.get("returns_type")));
                if (full) {
                    out.put("parameters", row.getOrDefault("parameters", List.of()));
                    out.put("comment", emptyToNull(row.get("comment")));
                }
            }
        }
        out.values().removeIf(v -> v == null);
        return out;
    }

    static String columnSummary(Map<String, Object> c) {
        StringBuilder sb = new StringBuilder();
        sb.append(c.get("column_name")).append(' ').append(c.get("column_type"));
        if ("NO".equals(c.get("nullable"))) {
            sb.append(" NOT NULL");
        }
        Object key = c.get("column_key");
        if ("PRI".equals(key)) {
            sb.append(" PK");
        } else if ("UNI".equals(key)) {
            sb.append(" UNIQUE");
        } else if ("MUL".equals(key)) {
            sb.append(" INDEXED");
        }
        return sb.toString();
    }

    private static Object emptyToNull(Object v) {
        return v instanceof String s && s.isEmpty() ? null : v;
    }

    /** {@code app.orders: type=BASE TABLE; engine=InnoDB; rowEstimate=1200} */
    private static String compact(Object o) {
        if (!(o instanceof Map<?, ?> map)) {
            return String.valueOf(o);
        }
        StringBuilder sb = new StringBuilder(String.valueOf(map.get("name")));
        String separator = ": ";
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey().equals("name")) {
                continue;
            }
            sb.append(separator).append(e.getKey()).append('=').append(TextTable.escapeCell(String.valueOf(e.getValue())));
            separator = "; ";
        }
        return sb.toString();
    }
}
