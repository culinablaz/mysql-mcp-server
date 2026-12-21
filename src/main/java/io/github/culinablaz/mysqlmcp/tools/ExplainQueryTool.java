package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.Explain;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Classification;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlRejectedException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
        Classification c = runtime.policy().checkExplainable(sql, analyze);
        call.statementType = (analyze ? "EXPLAIN ANALYZE " : "EXPLAIN ") + c.label();
        Explain explain;
        try {
            explain = runtime.dialect().explain(format, analyze, c.sql());
        } catch (IllegalArgumentException e) {
            throw new InvalidArgumentException(e.getMessage());
        }
        format = explain.format();
        long start = System.nanoTime();
        String plan = context.executor().explain(runtime, explain.sql(), c.kind().isQuery());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        int max = runtime.profile().limits().maxResponseBytes();
        if (plan.length() > max) {
            plan = plan.substring(0, max) + "\n…[plan cut at " + max + " characters]";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plan", plan);
        out.put("format", format);
        out.put("elapsedMs", elapsedMs);
        return success(out);
    }
}
