package io.github.culinablaz.safersqlmcp.tools;

import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.approval.ApprovalCard;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.safersqlmcp.db.ErrorMessages;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;

/**
 * Asks the user to approve a change on a connection with {@code confirmChanges}: in the setup page
 * first, and in the editor's own dialog (an MCP form elicitation) when the page cannot open; failing
 * both, the change is refused. With {@code setup.approveIn: editor} the editor's dialog comes first,
 * and the page whenever the editor gives no answer a person could have given. In an editor of
 * {@link io.github.culinablaz.safersqlmcp.approval.CardEditors} the {@link ApprovalCard} in the chat comes first, unless
 * {@code approveIn} says otherwise, and the page when the editor does not draw it.
 *
 * <p>An editor can say it shows dialogs and then answer them itself (a run nobody watches, an approval
 * policy that declines, a hook), or show nothing at all. The server cannot see which, so it goes by
 * time: an answer that comes back within {@link #TOO_FAST} was not read by anyone and does not count,
 * and after {@link #QUIET} without an answer the page opens as well and the first answer wins. The
 * agent cannot answer the page: its link never reaches it. Only the page proves that a person answered,
 * which is why it is the default.
 */
final class UserApproval {

    /** An answer from the editor sooner than this was not given by a person who read the question. */
    static final Duration TOO_FAST = Duration.ofSeconds(1);

    /** How long the editor has the question to itself before the setup page opens too. */
    static final Duration QUIET = Duration.ofSeconds(30);

    /** How long the card in the chat may take to appear before the setup page asks instead. */
    static final Duration CARD_APPEARS = Duration.ofSeconds(10);

    private static final Logger LOG = LoggerFactory.getLogger(UserApproval.class);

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

        /** Whether this settles the question; otherwise the other place to ask is worth waiting for. */
        private boolean answer() {
            return status != ChangeStatus.UNAVAILABLE && status != ChangeStatus.BUSY;
        }
    }

    /** The editor's dialog: {@code null} when the client cannot show one. */
    @FunctionalInterface
    interface Editor {
        McpSchema.ElicitResult ask(String message, Map<String, Object> schema, Duration wait) throws TimeoutException;
    }

    private static final Map<String, Object> NOTE_SCHEMA = Map.of("type", "object", "properties", Map.of("note",
            Map.of("type", "string", "title", "Message to the agent (optional)", "maxLength", 500)));

    private UserApproval() {
    }

    static Outcome ask(ToolContext context, AbstractTool.Invocation call, SetupHost.Change change) {
        ApprovalCard card = context.setup().card();
        // A slow read is asked in the window: run_query has no card, which would sit above every query.
        if (card != null && !change.longRead() && call.showsCards()) {
            SetupHost.Approval a = card.ask(change, CARD_APPEARS, SetupHost.CHANGE_WAIT);
            if (a != null) {
                return unlessWithdrawn(context.setup(), change, new Outcome(a.status(), a.note()));
            }
            LOG.info("The editor drew no approval card within {} seconds; asking in the setup page.",
                    CARD_APPEARS.toSeconds());
        }
        return ask(context.setup(), call::askInEditor, call::progress, change, TOO_FAST, QUIET);
    }

    static Outcome ask(SetupHost setup, Editor editor, Consumer<String> progress, SetupHost.Change change,
            Duration tooFast, Duration quiet) {
        Outcome o = setup.approvesInEditor() ? editorFirst(setup, editor, progress, change, tooFast, quiet)
                : windowFirst(setup, editor, progress, change, tooFast);
        return unlessWithdrawn(setup, change, o);
    }

    private static Outcome unlessWithdrawn(SetupHost setup, SetupHost.Change change, Outcome o) {
        // Accepted after the client stopped waiting for the call: nobody would see the result, so it does not run.
        if (o.approved() && setup.withdrawn(change.callKey())) {
            setup.changeRan(change, false, "The agent had stopped waiting, so it was not run.");
            return new Outcome(ChangeStatus.EXPIRED, null);
        }
        return o;
    }

    /** Running a change the user approved. */
    @FunctionalInterface
    interface Run<T> {
        T run() throws SQLException, ConnectionUnavailableException, SqlRejectedException;
    }

    /**
     * Runs an approved {@code change} and tells the setup page, where the user may still have it open, how it went.
     *
     * @param failure why the result means that nothing was saved, or {@code null} when it was
     * @param done what to tell the user when it was
     */
    static <T> T follow(SetupHost setup, SetupHost.Change change, ConnectionProfile profile, Run<T> run,
            Function<T, String> failure, Function<T, String> done)
            throws SQLException, ConnectionUnavailableException, SqlRejectedException {
        boolean ok = false;
        String message = "It stopped with an internal error. Details are in the server's log.";
        try {
            T result = run.run();
            String why = failure.apply(result);
            ok = why == null;
            message = ok ? done.apply(result) : why;
            return result;
        } catch (SQLException e) {
            message = ErrorMessages.isTimeout(e, profile) ? "It ran past its time limit and was stopped."
                    : ErrorMessages.describe(e, profile);
            throw e;
        } catch (ConnectionUnavailableException | SqlRejectedException e) {
            message = e.getMessage();
            throw e;
        } finally {
            setup.changeRan(change, ok, message);
        }
    }

    private static Outcome windowFirst(SetupHost setup, Editor editor, Consumer<String> progress,
            SetupHost.Change change, Duration tooFast) {
        Outcome o = askInWindow(setup, change, progress);
        return o.status() == ChangeStatus.UNAVAILABLE ? askInEditor(editor, change, tooFast) : o;
    }

    private static Outcome editorFirst(SetupHost setup, Editor editor, Consumer<String> progress,
            SetupHost.Change change, Duration tooFast, Duration quiet) {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletionService<Outcome> done = new ExecutorCompletionService<>(threads);
            Future<Outcome> inEditor = done.submit(() -> askInEditor(editor, change, tooFast));
            try {
                Future<Outcome> first = done.poll(quiet.toNanos(), TimeUnit.NANOSECONDS);
                Outcome o = first == null ? null : first.get();
                if (o != null && o.answer()) {
                    return o;
                }
                if (o == null) {
                    LOG.info("The editor has not answered in {} seconds; asking in the setup page as well.",
                            quiet.toSeconds());
                }
                Future<Outcome> inWindow = done.submit(() -> askInWindow(setup, change, progress));
                Outcome next = done.take().get();
                if (o == null && !next.answer()) {
                    // The editor is still silent and the page could not ask (or is busy): one of them is left.
                    Outcome last = done.take().get();
                    return last.answer() ? last : next;
                }
                return next;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Outcome(ChangeStatus.EXPIRED, null);
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            } finally {
                // Whoever was not first stops asking; the page withdraws its question when interrupted.
                threads.shutdownNow();
            }
        }
    }

    private static Outcome askInWindow(SetupHost setup, SetupHost.Change change, Consumer<String> progress) {
        try {
            SetupHost.Approval a = setup.confirmChange(change, progress);
            return new Outcome(a.status(), a.note());
        } catch (SetupHost.UnavailableException e) {
            return new Outcome(ChangeStatus.UNAVAILABLE, null);
        }
    }

    private static Outcome askInEditor(Editor editor, SetupHost.Change change, Duration tooFast) {
        McpSchema.ElicitResult r;
        long asked = System.nanoTime();
        try {
            r = editor.ask(editorMessage(change), NOTE_SCHEMA, SetupHost.CHANGE_WAIT);
        } catch (TimeoutException e) {
            return new Outcome(ChangeStatus.EXPIRED, null);
        }
        if (r == null) {
            return new Outcome(ChangeStatus.UNAVAILABLE, null);
        }
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - asked);
        if (tookMillis < tooFast.toMillis()) {
            LOG.info("The editor answered '{}' after {} ms, sooner than a person could: the answer does not count.",
                    r.action(), tookMillis);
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

    /**
     * The question in the editor's dialog. It leads with what the user decides and what it does, and every
     * part ends a sentence, because some editors (Cursor) run the whole text together into one paragraph.
     * The closing line names both spellings of the buttons: Accept and Decline in most editors, Submit and
     * Cancel in Cursor.
     */
    static String editorMessage(SetupHost.Change change) {
        StringBuilder sb = new StringBuilder();
        if (change.longRead()) {
            sb.append("Let your agent's query on connection '").append(change.connection()).append("' run again, for up to ")
                    .append(change.runSeconds()).append(" seconds? ").append(change.warning());
        } else {
            sb.append("Run this ").append(change.statementType()).append(" on connection '").append(change.connection())
                    .append("'?");
            String effect = effect(change);
            if (effect != null) {
                sb.append(' ').append(effect);
            }
            if (change.warning() != null) {
                sb.append(' ').append(change.warning());
            }
        }
        sb.append("\n\n").append(change.sql().strip());
        if (shows(change)) {
            sb.append("\n\n").append(change.previewText().strip());
        }
        return sb.append(change.longRead() ? "\n\nAccept (or Submit) to run it again; Decline (or Cancel) leaves it stopped."
                : "\n\nAccept (or Submit) to run it; Decline (or Cancel) changes nothing.").toString();
    }

    /** What a trial run found, in words: "A trial run, rolled back, added 2 rows." */
    private static String effect(SetupHost.Change change) {
        long n = change.affectedRows();
        if (n < 0) {
            return null;
        }
        String verb = switch (kind(change)) {
            case "insert" -> "added";
            case "delete" -> "deleted";
            default -> "changed";
        };
        return "A trial run, rolled back, " + verb + " " + n + (n == 1 ? " row." : " rows.");
    }

    /**
     * Whether the preview text is worth a place in the dialog: rows are, and so is any text for DDL and slow
     * reads; a note on why no rows can be shown only explains the server and is left out.
     */
    private static boolean shows(SetupHost.Change change) {
        return change.previewText() != null && !change.previewText().isBlank()
                && (change.preview() == null || !"other".equals(kind(change)));
    }

    private static String kind(SetupHost.Change change) {
        return change.preview() == null ? "" : String.valueOf(change.preview().get("kind"));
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
            case DISMISSED -> "The user closed the question without approving it, so nothing was changed. Ask them "
                    + "how to go on before trying again.";
            case BUSY -> "Another change is waiting for the user's approval. Wait for its answer, then send this one.";
            case UNAVAILABLE -> "Connection '" + connection + "' needs the user's approval for every change, and there is no "
                    + "way to ask them here: no browser could be opened, and the editor did not put the question to "
                    + "them (it cannot show one, or it answered by itself). "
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
            case UNAVAILABLE -> "there was no way to ask the user here.";
            case APPROVED, DISMISSED -> "the question was closed without an answer.";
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
