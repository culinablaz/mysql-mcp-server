package io.github.culinablaz.mysqlmcp.tools;

import java.sql.SQLException;
import java.util.List;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.exec.QueryResult;
import io.github.culinablaz.mysqlmcp.exec.TextTable;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.Tier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** {@code run_query}: one read statement in a read-only transaction that is always rolled back. */
public final class RunQueryTool extends AbstractTool {

    public static final String NAME = "run_query";

    private final List<String> connections;

    public RunQueryTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("One SELECT, WITH, TABLE, VALUES, SHOW, DESCRIBE or EXPLAIN statement"),
                        "max_rows", Schemas.integer("Return at most this many rows (capped by the connection)", 1,
                                10_000)),
                        Schemas.readRequired(connections, "sql")))
                .title("Run read-only query")
                .description("Run one read-only SQL statement. Always add LIMIT. Rows come back as arrays in "
                        + "column order; BIGINT and DECIMAL as strings.")
                .outputSchema(Outputs.ROWS)
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        int cap = runtime.profile().limits().maxRows();
        int maxRows = Math.min(cap, call.optionalInt("max_rows", cap, 1, 10_000));
        Classification c = runtime.policy().check(sql, Tier.READ);
        call.statementType = c.label();
        QueryResult result = context.executor().query(runtime, c, maxRows);
        call.rows = (long) result.rowCount();
        return success(TextTable.render(result), result.toStructured());
    }
}
