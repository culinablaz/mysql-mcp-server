package io.github.culinablaz.mysqlmcp.tools;

import java.sql.SQLException;
import java.util.List;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.exec.WriteResult;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.Tier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code execute_write}: one INSERT, UPDATE, DELETE or REPLACE in its own transaction, with
 * {@code sql_safe_updates=1}, rolled back if it changes too many rows. Registered only when at
 * least one connection allows writes.
 */
public final class ExecuteWriteTool extends AbstractTool {

    public static final String NAME = "execute_write";

    private final List<String> connections;

    public ExecuteWriteTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("One INSERT, UPDATE, DELETE or REPLACE statement"),
                        "max_affected_rows", Schemas.integer("Roll back if more rows change (can only lower the connection's limit)",
                                1, 10_000_000),
                        "dry_run", Schemas.bool("Run, report affected rows, then roll back")),
                        "connection", "sql"))
                .title("Execute write")
                .description("Run one INSERT, UPDATE, DELETE or REPLACE in its own transaction, committed when the call "
                        + "returns: changes that must succeed together belong in one statement. UPDATE and DELETE "
                        + "need a WHERE on a key column or a LIMIT. Rolled back if it changes more than "
                        + "max_affected_rows.")
                .outputSchema(Schemas.output(Schemas.props(
                        "affectedRows", Schemas.type("integer"),
                        "generatedKeys", Schemas.arrayOf(Schemas.type("string")),
                        "committed", Schemas.type("boolean"),
                        "rolledBack", Schemas.type("boolean"),
                        "dryRun", Schemas.type("boolean"),
                        "message", Schemas.type("string"),
                        "elapsedMs", Schemas.type("integer")), "affectedRows", "committed", "rolledBack", "message"))
                .annotations(DESTRUCTIVE)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.connection();
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        int cap = runtime.profile().limits().maxAffectedRows();
        int maxAffected = Math.min(cap, call.optionalInt("max_affected_rows", cap, 1, 10_000_000));
        boolean dryRun = call.optionalBool("dry_run", false);
        Classification c = runtime.policy().check(sql, Tier.WRITE);
        call.statementType = c.label() + (dryRun ? " (dry run)" : "");
        WriteResult result = context.executor().write(runtime, c, maxAffected, dryRun);
        call.affectedRows = result.affectedRows();
        StringBuilder text = new StringBuilder(result.message());
        if (!result.generatedKeys().isEmpty()) {
            text.append(" Generated keys: ").append(String.join(", ", result.generatedKeys())).append('.');
        }
        return success(text.toString(), result.toStructured());
    }
}
