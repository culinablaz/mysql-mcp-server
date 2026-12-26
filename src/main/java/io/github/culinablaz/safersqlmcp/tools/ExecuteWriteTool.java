package io.github.culinablaz.safersqlmcp.tools;

import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.exec.ChangePreview;
import io.github.culinablaz.safersqlmcp.exec.WriteResult;
import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code execute_write}: one INSERT, UPDATE, DELETE or REPLACE in its own transaction, with
 * {@code sql_safe_updates=1}, rolled back if it changes too many rows. Runs only on connections
 * whose access allows writes.
 */
public final class ExecuteWriteTool extends AbstractTool {

    public static final String NAME = "execute_write";

    public ExecuteWriteTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.connection(),
                        "sql", Schemas.string("One INSERT, UPDATE, DELETE or REPLACE statement"),
                        "max_affected_rows", Schemas.integer("Roll back if more rows change (can only lower the connection's limit)",
                                1, 10_000_000),
                        "dry_run", Schemas.bool("Run, show the rows it would change, then roll back")),
                        "connection", "sql"))
                .title("Execute write")
                .description("Run one INSERT, UPDATE, DELETE or REPLACE (MySQL), on a connection whose access allows writes "
                        + "(list_connections), in its own transaction, committed when the call "
                        + "returns: changes that must succeed together belong in one statement. UPDATE and DELETE "
                        + "need a WHERE (on MySQL on a key column, or a LIMIT). Rolled back if it changes more than "
                        + "max_affected_rows. Some connections ask the user to approve each change first; the call "
                        + "waits for the answer.")
                .annotations(DESTRUCTIVE)
                .meta(ApprovalCardTool.cardFor(context))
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
        if (trial.totalRows() > maxAffected) {
            return result(call, trial, null);
        }
        if (trial.affectedRows() == 0 && c.kind() != StatementKind.CALL) {
            // Nothing to approve: asking the user about a change of no rows is only noise.
            call.affectedRows = 0L;
            return notRun("It changes no rows, so nothing was run and the user was not asked.", Map.of());
        }
        ChangePreview preview = trial.preview();
        SetupHost.Change change = new SetupHost.Change(runtime.name(), c.label(), sql.strip(), trial.affectedRows(),
                preview == null ? null : preview.toMap(), preview == null ? null : preview.toText(),
                trial.cascadesText(),
                call.callKey()).with(ChangeDetails.write(verb(runtime, c), tables(runtime, c), trial.cascadesMaps()));
        UserApproval.Outcome answer = UserApproval.ask(context, call, change);
        if (!answer.approved()) {
            call.statementType = c.label() + " (" + answer.status().wireName() + ")";
            String message = UserApproval.refusal(answer, runtime.name());
            if (answer.status() == ChangeStatus.BUSY || answer.status() == ChangeStatus.UNAVAILABLE) {
                return error(message);
            }
            return notRun(message, UserApproval.refusedStructured(answer));
        }
        call.statementType = c.label() + " (approved)";
        // Approved for this many rows: if the data changed meanwhile, roll back rather than surprise the user.
        long expected = c.kind() == StatementKind.CALL ? -1 : trial.totalRows();
        WriteResult result = UserApproval.follow(context.setup(), change, runtime.profile(),
                () -> context.executor().write(runtime, c, maxAffected, false, expected),
                r -> r.committed() ? null : "The data changed while you were looking, so it would no longer change just "
                        + "the rows you saw. It was rolled back.",
                r -> null);
        return result(call, result, answer);
    }

    /** What it does to rows, as {@link ChangeDetails} names it. */
    private static String verb(ProfileRuntime runtime, Classification c) {
        if (c.kind() == StatementKind.INSERT
                && runtime.policy().engine().changeShape(c).kind() != ChangeShape.Kind.INSERT) {
            return "upsert";
        }
        return c.kind().name().toLowerCase(Locale.ROOT);
    }

    private static List<String> tables(ProfileRuntime runtime, Classification c) {
        return c.targets().stream().map(t -> {
            String schema = t.schemaOr(runtime.policy().defaultSchema());
            return schema == null ? t.name() : schema + "." + t.name();
        }).toList();
    }

    private static CallToolResult notRun(String message, Map<String, Object> answer) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("affectedRows", 0);
        out.put("committed", false);
        out.put("rolledBack", true);
        out.put("dryRun", false);
        out.put("message", message);
        out.putAll(answer);
        return success(out);
    }

    private CallToolResult result(Invocation call, WriteResult result, UserApproval.Outcome approval) {
        call.affectedRows = result.affectedRows();
        Map<String, Object> out = result.toStructured();
        if (approval != null) {
            out.put("approval", "approved");
            if (approval.note() != null) {
                out.put("userNote", approval.note());
            }
        }
        // A preview holds rows from the database.
        return result.preview() == null ? success(out) : data(out);
    }
}
