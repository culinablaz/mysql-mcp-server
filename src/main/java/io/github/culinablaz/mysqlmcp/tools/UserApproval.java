package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlPolicy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import io.modelcontextprotocol.spec.McpSchema;

/**
 * Asks the user to approve a change on a connection with {@code confirmChanges}: in the setup page,
 * which shows what the change would do; failing that, in the editor's own dialog (an MCP form
 * elicitation); failing both, the change is refused. With {@code setup.approveIn: editor} the editor's
 * dialog comes first and the page is the fallback. The agent cannot answer the page: its link never
 * reaches it. The editor shows its dialog to the user, though an editor can be set to answer it itself
 * (hooks, autopilot modes), which is why the page is the default.
 */
final class UserApproval {

    /**
     * The outcome.
     *
     * @param status approved, rejected, expired, dismissed, busy or unavailable
     * @param note what the user wrote to the agent, or {@code null}
     */
    record Outcome(ChangeStatus status, String note) {

        boolean approved() {
            return status == ChangeStatus.APPROVED;
        }
    }

    private static final Map<String, Object> NOTE_SCHEMA = Map.of("type", "object", "properties", Map.of("note",
            Map.of("type", "string", "title", "Message to the agent (optional)", "maxLength", 500)));

    private UserApproval() {
    }

    static Outcome ask(ToolContext context, AbstractTool.Invocation call, SetupHost.Change change) {
        SetupHost setup = context.setup();
        if (setup.approvesInEditor()) {
            Outcome o = askInEditor(call, change);
            if (o.status() != ChangeStatus.UNAVAILABLE) {
                return unlessWithdrawn(setup, call, o);
            }
        }
        try {
            SetupHost.Approval a = setup.confirmChange(change, call::progress);
            return new Outcome(a.status(), a.note());
        } catch (SetupHost.UnavailableException e) {
            return setup.approvesInEditor() ? new Outcome(ChangeStatus.UNAVAILABLE, null)
                    : unlessWithdrawn(setup, call, askInEditor(call, change));
        }
    }

    /** Accepted after the client stopped waiting for the call: nobody would see the result, so it does not run. */
    private static Outcome unlessWithdrawn(SetupHost setup, AbstractTool.Invocation call, Outcome o) {
        return o.approved() && setup.withdrawn(call.callKey()) ? new Outcome(ChangeStatus.EXPIRED, null) : o;
    }

    private static Outcome askInEditor(AbstractTool.Invocation call, SetupHost.Change change) {
        McpSchema.ElicitResult r;
        try {
            r = call.askInEditor(editorMessage(change), NOTE_SCHEMA, SetupHost.CHANGE_WAIT);
        } catch (TimeoutException e) {
            return new Outcome(ChangeStatus.EXPIRED, null);
        }
        if (r == null) {
            return new Outcome(ChangeStatus.UNAVAILABLE, null);
        }
        Object note = r.content() == null ? null : r.content().get("note");
        String text = note instanceof String s && !s.isBlank() ? s.strip() : null;
        return switch (r.action()) {
            case ACCEPT -> new Outcome(ChangeStatus.APPROVED, text);
            case DECLINE -> new Outcome(ChangeStatus.REJECTED, text);
            default -> new Outcome(ChangeStatus.DISMISSED, null);
        };
    }

    private static String editorMessage(SetupHost.Change change) {
        if (change.longRead()) {
            StringBuilder sb = new StringBuilder("Your agent's query on connection '").append(change.connection())
                    .append("' ran too long:\n\n").append(change.sql().strip()).append("\n\n")
                    .append(change.warning()).append('\n');
            if (change.previewText() != null) {
                sb.append('\n').append(change.previewText()).append('\n');
            }
            return sb.append("\nAccept runs it once more, for up to ").append(change.runSeconds())
                    .append(" seconds; decline leaves it stopped.").toString();
        }
        StringBuilder sb = new StringBuilder("Your agent wants to run this on connection '").append(change.connection())
                .append("':\n\n").append(change.sql().strip()).append("\n\n");
        if (change.affectedRows() >= 0) {
            sb.append("A trial run, rolled back, changed ").append(change.affectedRows())
                    .append(change.affectedRows() == 1 ? " row." : " rows.").append('\n');
        }
        if (change.warning() != null) {
            sb.append(change.warning()).append('\n');
        }
        if (change.previewText() != null && !change.previewText().isBlank()) {
            sb.append('\n').append(change.previewText()).append('\n');
        }
        return sb.append("\nAccept runs it; decline stops it.").toString();
    }

    /** What to tell the agent when the change did not run, or {@code null} if it was approved. */
    static String refusal(Outcome o, String connection) {
        String note = o.note() == null ? "" : " They wrote: \"" + o.note() + "\"";
        return switch (o.status()) {
            case APPROVED -> null;
            case REJECTED -> "The user rejected this change, so nothing was changed." + note
                    + " Ask them how to go on rather than sending it again.";
            case EXPIRED, WITHDRAWN -> "The user did not answer within " + SetupHost.CHANGE_WAIT.toMinutes() + " minutes, so "
                    + "nothing was changed. Ask them before trying again.";
            case DISMISSED -> "The question was closed without an answer, so nothing was changed. Ask the user "
                    + "before trying again.";
            case BUSY -> "Another change is waiting for the user's approval. Wait for its answer, then send this one.";
            case UNAVAILABLE -> "Connection '" + connection + "' needs the user's approval for every change, and there is no "
                    + "way to ask them here: no browser could be opened, and the editor cannot show a question. "
                    + "Nothing was changed. " + SqlPolicy.ONLY_THE_USER.replace("them", "this setting");
        };
    }

    /** What to tell the agent when the user did not let a slow read run longer. */
    static String longReadRefusal(Outcome o) {
        String note = o.note() == null ? "" : " They wrote: \"" + o.note() + "\"";
        String why = switch (o.status()) {
            case REJECTED -> "the user chose not to let it run longer." + note;
            case EXPIRED, WITHDRAWN -> "the user did not answer within " + SetupHost.CHANGE_WAIT.toMinutes()
                    + " minutes.";
            case BUSY -> "another question is waiting for the user's answer.";
            case APPROVED, DISMISSED, UNAVAILABLE -> "the question was closed without an answer.";
        };
        return "The statement ran past the connection's time limit and was stopped, and " + why + " Do not split it "
                + "into smaller pieces to get around the limit: the pieces read different moments, so totals can be "
                + "wrong. Ask the user how to go on.";
    }

    /** Fields for the result of a change that did not run. */
    static Map<String, Object> refusedStructured(Outcome o) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("approval", o.status().wireName());
        if (o.note() != null) {
            out.put("userNote", o.note());
        }
        return out;
    }
}
