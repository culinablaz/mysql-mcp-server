package io.github.culinablaz.mysqlmcp.tools;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.Tier;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code execute_ddl}: CREATE, ALTER, DROP, TRUNCATE or RENAME of a table, view or index.
 * Registered only when at least one connection has {@code access: ddl}. DROP and TRUNCATE also
 * need {@code allowDrop: true}.
 */
public final class ExecuteDdlTool extends AbstractTool {

    public static final String NAME = "execute_ddl";
    static final String NOTE = "DDL commits immediately and cannot be rolled back.";

    private final List<String> connections;

    public ExecuteDdlTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("One CREATE, ALTER, DROP, TRUNCATE or RENAME statement")),
                        "connection", "sql"))
                .title("Execute DDL")
                .description("Create, alter, drop, truncate or rename a table, view or index. " + NOTE
                        + " If the user expects to undo it, tell them before running it.")
                .outputSchema(Schemas.output(Schemas.props(
                        "success", Schemas.type("boolean"),
                        "statementType", Schemas.type("string"),
                        "warnings", Schemas.arrayOf(Schemas.type("string")),
                        "note", Schemas.type("string"),
                        "elapsedMs", Schemas.type("integer")), "success", "note"))
                .annotations(DESTRUCTIVE)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.connection();
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        Classification c = runtime.policy().check(sql, Tier.DDL);
        call.statementType = c.label();
        long start = System.nanoTime();
        List<String> warnings = context.executor().ddl(runtime, c);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("success", true);
        structured.put("statementType", c.label());
        structured.put("warnings", warnings);
        String note = runtime.profile().allowDrop() ? NOTE : NOTE + " Undoing it needs DROP or ALTER ... DROP, "
                + "which connection '" + runtime.name() + "' does not allow.";
        structured.put("note", note);
        structured.put("elapsedMs", elapsedMs);
        StringBuilder text = new StringBuilder(c.label()).append(" done in ").append(elapsedMs).append(" ms. ")
                .append(note);
        for (String w : warnings) {
            text.append("\nWarning: ").append(w);
        }
        return success(text.toString(), structured);
    }
}
