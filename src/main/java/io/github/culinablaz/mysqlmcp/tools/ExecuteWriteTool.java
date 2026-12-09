package io.github.culinablaz.mysqlmcp.tools;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.exec.ChangePreview;
import io.github.culinablaz.mysqlmcp.exec.WriteResult;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.StatementKind;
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
                        "dry_run", Schemas.bool("Run, show the rows it would change, then roll back")),
                        "connection", "sql"))
                .title("Execute write")
                .description("Run one INSERT, UPDATE, DELETE or REPLACE in its own transaction, committed when the call "
                        + "returns: changes that must succeed together belong in one statement. UPDATE and DELETE "
                        + "need a WHERE on a key column or a LIMIT. Rolled back if it changes more than "
                        + "max_affected_rows. Some connections ask the user to approve each change first; the call "
                        + "waits for the answer.")
                .outputSchema(Schemas.output(Schemas.props(
                        "affectedRows", Schemas.type("integer"),
                        "generatedKeys", Schemas.arrayOf(Schemas.type("string")),
                        "committed", Schemas.type("boolean"),
                        "rolledBack", Schemas.type("boolean"),
                        "dryRun", Schemas.type("boolean"),
                        "message", Schemas.type("string"),
                        "elapsedMs", Schemas.type("integer"),
                        "preview", Schemas.type("object"),
                        "approval", Schemas.type("string"),
                        "userNote", Schemas.type("string")), "affectedRows", "committed", "rolledBack", "message"))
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
        if (dryRun || !runtime.profile().confirmChanges()) {
            return result(call, context.executor().write(runtime, c, maxAffected, dryRun), null);
        }
        // Ask first: a trial run that is rolled back shows the user what would change.
        WriteResult trial = context.executor().write(runtime, c, maxAffected, true);
        if (trial.affectedRows() > maxAffected) {
            return result(call, trial, null);
        }
        if (trial.affectedRows() == 0 && c.kind() != StatementKind.CALL) {
            // Nothing to approve: asking the user about a change of no rows is only noise.
            call.affectedRows = 0L;
            String message = "It changes no rows, so nothing was run and the user was not asked.";
            Map<String, Object> structured = new LinkedHashMap<>();
            structured.put("affectedRows", 0);
            structured.put("committed", false);
            structured.put("rolledBack", true);
            structured.put("dryRun", false);
            structured.put("message", message);
            return success(message, structured);
        }
        ChangePreview preview = trial.preview();
        SetupHost.Change change = new SetupHost.Change(runtime.name(), c.label(), sql.strip(), trial.affectedRows(),
                preview == null ? null : preview.toMap(), preview == null ? null : preview.toText(), null,
                call.callKey());
        UserApproval.Outcome answer = UserApproval.ask(context, call, change);
        if (!answer.approved()) {
            call.statementType = c.label() + " (" + answer.status() + ")";
            String message = UserApproval.refusal(answer, runtime.name());
            if (answer.status().equals("busy") || answer.status().equals("unavailable")) {
                return error(message);
            }
            Map<String, Object> structured = new LinkedHashMap<>();
            structured.put("affectedRows", 0);
            structured.put("committed", false);
            structured.put("rolledBack", true);
            structured.put("dryRun", false);
            structured.put("message", message);
            structured.putAll(UserApproval.refusedStructured(answer));
            return success(message, structured);
        }
        call.statementType = c.label() + " (approved)";
        // Approved for this many rows: if the data changed meanwhile, roll back rather than surprise the user.
        long expected = c.kind() == StatementKind.CALL ? -1 : trial.affectedRows();
        return result(call, context.executor().write(runtime, c, maxAffected, false, expected), answer);
    }

    private CallToolResult result(Invocation call, WriteResult result, UserApproval.Outcome approval) {
        call.affectedRows = result.affectedRows();
        StringBuilder text = new StringBuilder();
        if (approval != null) {
            text.append(UserApproval.approvedLine(approval));
        }
        text.append(result.message());
        if (!result.generatedKeys().isEmpty()) {
            text.append(" Generated keys: ").append(String.join(", ", result.generatedKeys())).append('.');
        }
        if (result.preview() != null) {
            String shown = result.preview().toText();
            if (!shown.isEmpty()) {
                text.append('\n').append(shown);
            }
        }
        Map<String, Object> structured = result.toStructured();
        if (approval != null) {
            structured.put("approval", "approved");
            if (approval.note() != null) {
                structured.put("userNote", approval.note());
            }
        }
        return success(text.toString(), structured);
    }
}
