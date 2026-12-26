package io.github.culinablaz.safersqlmcp.approval;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The approval card: the question about a change as an MCP Apps view, drawn by the editor inside the chat
 * ({@code setup.approveIn: chat}, a prototype).
 *
 * <p>The card is the HTML of {@link #URI}, which {@code execute_write} and {@code execute_ddl} name in their
 * definition. While such a call waits, the card fetches its question ({@link #show}) and sends the answer
 * ({@link #answer}) through the tool {@link #TOOL}.
 *
 * <p>Those calls come from the editor, exactly like the agent's own. Nothing in them says who made them, so
 * <b>an answer proves that a person clicked only as far as {@link #TOOL} is out of the agent's reach</b>. The MCP
 * Apps specification has editors hide it ({@code visibility: ["app"]}), but some do not, so the server also leaves
 * it out of its tool list. An editor whose agent can call tools it was not offered still gets around that, and the
 * server cannot tell. A secret in the card would not help: whoever may call the tool, or read the HTML, gets it
 * too. The setup window has no such gap.
 */
public final class ApprovalCard {

    /** The capability a client declares when it draws MCP Apps views. */
    public static final String EXTENSION = "io.modelcontextprotocol/ui";
    public static final String MIME_TYPE = "text/html;profile=mcp-app";
    public static final String URI = "ui://safer-sql-mcp/approval.html";
    /** The tool only the card may call. */
    public static final String TOOL = "approval_card";

    /** An answer sooner than this after the card got its question was not given by a person who read it. */
    public static final Duration TOO_FAST = Duration.ofSeconds(1);

    /** How the card's answer was taken. */
    public enum Receipt {
        TAKEN,
        /** The question is over: answered, withdrawn, expired or asked elsewhere. */
        GONE,
        /** It came within {@link #TOO_FAST}. */
        TOO_SOON
    }

    private final class Pending {
        private final String id = randomId();
        private final SetupHost.Change change;
        private final CompletableFuture<Void> shown = new CompletableFuture<>();
        private final CompletableFuture<SetupHost.Approval> answer = new CompletableFuture<>();
        private final long deadline;
        private long shownAt;

        private Pending(SetupHost.Change change, Duration wait) {
            this.change = change;
            this.deadline = System.nanoTime() + wait.toNanos();
        }
    }

    private Pending current;

    /**
     * Offers {@code change} to the card and waits for the answer. Returns {@code null} when no card asks for it
     * within {@code appear}, so that the caller can ask in the window; the card can no longer answer it then.
     */
    public SetupHost.Approval ask(SetupHost.Change change, Duration appear, Duration wait) {
        Pending p;
        synchronized (this) {
            if (current != null) {
                return new SetupHost.Approval(ChangeStatus.BUSY, null);
            }
            p = current = new Pending(change, wait);
            notifyAll();
        }
        try {
            CompletableFuture.anyOf(p.shown, p.answer).get(appear.toNanos(), TimeUnit.NANOSECONDS);
            return p.answer.get(p.deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            // Under the lock, so that a card that turns up right now is either counted or told it is too late.
            synchronized (this) {
                current = null;
                if (p.answer.isDone()) {
                    return p.answer.join();
                }
                return p.shown.isDone() ? new SetupHost.Approval(ChangeStatus.EXPIRED, null) : null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SetupHost.Approval(ChangeStatus.EXPIRED, null);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } finally {
            synchronized (this) {
                if (current == p) {
                    current = null;
                }
            }
        }
    }

    /**
     * The question for the card of the call with this connection and statement, or {@code null} when none waits
     * within {@code patience}: a trial run takes a moment, and most calls never ask.
     */
    public synchronized Map<String, Object> show(String connection, String sql, Duration patience)
            throws InterruptedException {
        String shownSql = TextDirection.visible(sql.strip());
        long until = System.nanoTime() + patience.toNanos();
        while (current == null || !current.change.connection().equals(connection)
                || !current.change.sql().equals(shownSql)) {
            long millis = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
            if (millis <= 0) {
                return null;
            }
            wait(millis);
        }
        Pending p = current;
        if (p.shownAt == 0) {
            p.shownAt = System.nanoTime();
            p.shown.complete(null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.id);
        out.put("connection", p.change.connection());
        out.put("statementType", p.change.statementType());
        out.put("sql", p.change.sql());
        out.put("affectedRows", p.change.affectedRows());
        out.put("preview", p.change.preview());
        out.put("warning", p.change.warning());
        out.putAll(p.change.details().toMap());
        out.put("secondsLeft", Math.max(0, TimeUnit.NANOSECONDS.toSeconds(p.deadline - System.nanoTime())));
        return out;
    }

    /** Answers the change {@code id}. */
    public synchronized Receipt answer(String id, boolean approve, String note) {
        Pending p = current;
        if (p == null || !p.id.equals(id) || p.shownAt == 0) {
            return Receipt.GONE;
        }
        if (System.nanoTime() - p.shownAt < TOO_FAST.toNanos()) {
            return Receipt.TOO_SOON;
        }
        current = null;
        p.answer.complete(new SetupHost.Approval(approve ? ChangeStatus.APPROVED : ChangeStatus.REJECTED, note));
        return Receipt.TAKEN;
    }

    /** The client stopped waiting for the tool call {@code callKey}: its question ends unanswered. */
    public synchronized void withdraw(String callKey) {
        if (current != null && Objects.equals(current.change.callKey(), callKey)) {
            current.answer.complete(new SetupHost.Approval(ChangeStatus.WITHDRAWN, null));
            current = null;
        }
    }

    private static String randomId() {
        byte[] id = new byte[16];
        new SecureRandom().nextBytes(id);
        return HexFormat.of().formatHex(id);
    }
}
