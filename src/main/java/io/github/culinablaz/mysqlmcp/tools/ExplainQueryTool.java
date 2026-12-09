package io.github.culinablaz.mysqlmcp.tools;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.db.ServerFlavor;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code explain_query}: MySQL's plan for a statement, in tree or JSON format. EXPLAIN ANALYZE
 * actually runs the statement, so it is only allowed for SELECT, TABLE and VALUES.
 */
public final class ExplainQueryTool extends AbstractTool {

    public static final String NAME = "explain_query";

    private final List<String> connections;

    public ExplainQueryTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("The statement, without EXPLAIN"),
                        "format", Schemas.enumOf("Default tree", "tree", "json"),
                        "analyze", Schemas.bool("Run a SELECT and report actual times and rows")),
                        Schemas.readRequired(connections, "sql")))
                .title("Explain query")
                .description("Show the execution plan for a statement. Use before heavy joins. On MariaDB, tree "
                        + "gives the classic EXPLAIN table.")
                .outputSchema(Schemas.output(Schemas.props(
                        "plan", Schemas.type("string"),
                        "format", Schemas.type("string"),
                        "elapsedMs", Schemas.type("integer")), "plan", "format"))
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        String format = call.optionalString("format");
        format = format == null ? "tree" : format;
        if (!format.equals("tree") && !format.equals("json")) {
            throw new InvalidArgumentException("'format' must be tree or json.");
        }
        boolean analyze = call.optionalBool("analyze", false);
        ServerFlavor flavor = runtime.flavor();
        if (analyze && format.equals("json") && flavor == ServerFlavor.MYSQL) {
            throw new InvalidArgumentException("On MySQL, analyze only works with format tree.");
        }
        Classification c = runtime.policy().checkExplainable(sql, analyze);
        call.statementType = (analyze ? "EXPLAIN ANALYZE " : "EXPLAIN ") + c.label();
        String explain = explainSql(flavor, format, analyze, c.sql());
        if (flavor == ServerFlavor.MARIADB && format.equals("tree")) {
            format = "traditional";
        }
        long start = System.nanoTime();
        String plan = context.executor().explain(runtime, explain, c.kind().isQuery());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        int max = runtime.profile().limits().maxResponseBytes() / 2;
        if (plan.length() > max) {
            plan = plan.substring(0, max) + "\n…[plan cut at " + max + " characters]";
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("plan", plan);
        structured.put("format", format);
        structured.put("elapsedMs", elapsedMs);
        return success(plan, structured);
    }

    /**
     * MySQL: {@code EXPLAIN FORMAT=TREE|JSON} and {@code EXPLAIN ANALYZE}. MariaDB has no tree
     * format and spells the analyzing form {@code ANALYZE [FORMAT=JSON]}.
     */
    static String explainSql(ServerFlavor flavor, String format, boolean analyze, String sql) {
        boolean json = format.equals("json");
        if (flavor == ServerFlavor.MARIADB) {
            return (analyze ? "ANALYZE " : "EXPLAIN ") + (json ? "FORMAT=JSON " : "") + sql;
        }
        return analyze ? "EXPLAIN ANALYZE " + sql : "EXPLAIN FORMAT=" + (json ? "JSON " : "TREE ") + sql;
    }
}
