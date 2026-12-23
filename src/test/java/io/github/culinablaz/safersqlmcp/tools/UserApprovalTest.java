package io.github.culinablaz.safersqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ElicitResult.Action;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Where a change asks for approval: the editor first, and the setup window whenever the editor gives
 * no answer a person could have given. The editors here are the kinds met in practice: one that shows
 * the question, one that cannot, one that answers by itself at once, and one that shows nothing.
 */
@Timeout(20)
class UserApprovalTest {

    private static final Duration TOO_FAST = Duration.ofMillis(300);
    private static final Duration QUIET = Duration.ofMillis(900);
    private static final SetupHost.Change CHANGE = new SetupHost.Change("c", "UPDATE", "UPDATE t SET a = 1", 3, null,
            null, null, "call-1");

    /** A setup window that answers {@code status} after {@code afterMillis}, or cannot open ({@code null}). */
    private static final class Window implements SetupHost {
        private final boolean editorFirst;
        private final ChangeStatus status;
        private final long afterMillis;
        final AtomicInteger opened = new AtomicInteger();
        final AtomicBoolean withdrawn = new AtomicBoolean();
        final List<String> told = new ArrayList<>();
        boolean callWithdrawn;

        Window(boolean editorFirst, ChangeStatus status, long afterMillis) {
            this.editorFirst = editorFirst;
            this.status = status;
            this.afterMillis = afterMillis;
        }

        @Override
        public boolean approvesInEditor() {
            return editorFirst;
        }

        @Override
        public Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException {
            if (status == null) {
                throw new UnavailableException("no browser");
            }
            opened.incrementAndGet();
            try {
                Thread.sleep(afterMillis);
            } catch (InterruptedException e) {
                withdrawn.set(true);
                return new Approval(ChangeStatus.EXPIRED, null);
            }
            return new Approval(status, "from the window");
        }

        @Override
        public void changeRan(Change change, boolean ok, String message) {
            told.add(ok + ": " + message);
        }

        @Override
        public boolean withdrawn(String callKey) {
            return callWithdrawn;
        }

        @Override
        public String open() {
            return "";
        }

        @Override
        public boolean proposalsEnabled() {
            return false;
        }

        @Override
        public Answer propose(Proposal proposal, Consumer<String> progress) {
            throw new UnsupportedOperationException();
        }
    }

    /** An editor that answers {@code action} after {@code afterMillis}. */
    private static UserApproval.Editor answers(Action action, long afterMillis) {
        return (message, schema, wait) -> {
            try {
                Thread.sleep(afterMillis);
            } catch (InterruptedException e) {
                throw new TimeoutException("interrupted");
            }
            return new McpSchema.ElicitResult(action, action == Action.ACCEPT ? Map.of("note", "from the editor") : null);
        };
    }

    private static final UserApproval.Editor CANNOT_ASK = (message, schema, wait) -> null;

    private static UserApproval.Outcome ask(Window window, UserApproval.Editor editor) {
        return UserApproval.ask(window, editor, line -> { }, CHANGE, TOO_FAST, QUIET);
    }

    @Test
    void anEditorThatShowsTheQuestionAnswersItAndNoWindowOpens() {
        Window window = new Window(true, ChangeStatus.APPROVED, 0);

        UserApproval.Outcome accepted = ask(window, answers(Action.ACCEPT, 400));
        assertThat(accepted.status()).isEqualTo(ChangeStatus.APPROVED);
        assertThat(accepted.note()).isEqualTo("from the editor");
        assertThat(ask(window, answers(Action.DECLINE, 400)).status()).isEqualTo(ChangeStatus.REJECTED);
        assertThat(ask(window, answers(Action.CANCEL, 400)).status()).isEqualTo(ChangeStatus.DISMISSED);
        assertThat(window.opened).hasValue(0);
    }

    @Test
    void anEditorThatCannotAskLeavesItToTheWindow() {
        Window window = new Window(true, ChangeStatus.APPROVED, 0);

        UserApproval.Outcome o = ask(window, CANNOT_ASK);

        assertThat(o.status()).isEqualTo(ChangeStatus.APPROVED);
        assertThat(o.note()).isEqualTo("from the window");
    }

    @Test
    void anAnswerSoonerThanAPersonCouldGiveDoesNotCountAndTheWindowAsks() {
        for (Action unseen : Action.values()) {
            Window window = new Window(true, ChangeStatus.REJECTED, 0);

            UserApproval.Outcome o = ask(window, answers(unseen, 0));

            assertThat(o.status()).as("the editor said %s at once", unseen).isEqualTo(ChangeStatus.REJECTED);
            assertThat(o.note()).isEqualTo("from the window");
            assertThat(window.opened).hasValue(1);
        }
    }

    @Test
    void anAcceptNobodySawNeverRunsTheChangeWhenThereIsNoWindowEither() {
        UserApproval.Outcome o = ask(new Window(true, null, 0), answers(Action.ACCEPT, 0));

        assertThat(o.status()).isEqualTo(ChangeStatus.UNAVAILABLE);
        assertThat(UserApproval.refusal(o, "c")).contains("Nothing was changed", "answered by itself");
        assertThat(ask(new Window(false, null, 0), answers(Action.ACCEPT, 0)).status())
                .as("the same with the window first").isEqualTo(ChangeStatus.UNAVAILABLE);
    }

    @Test
    void anEditorThatShowsNothingGetsTheWindowAsWellAfterAWhile() throws Exception {
        Window window = new Window(true, ChangeStatus.APPROVED, 200);
        CountDownLatch stopped = new CountDownLatch(1);
        UserApproval.Editor silent = (message, schema, wait) -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                stopped.countDown();
            }
            throw new TimeoutException("interrupted");
        };

        UserApproval.Outcome o = ask(window, silent);

        assertThat(o.status()).isEqualTo(ChangeStatus.APPROVED);
        assertThat(o.note()).isEqualTo("from the window");
        assertThat(stopped.await(5, TimeUnit.SECONDS)).as("the editor is no longer waited for").isTrue();
    }

    @Test
    void aSlowAnswerInTheEditorStillCountsAndTakesTheQuestionOutOfTheWindow() {
        Window window = new Window(true, ChangeStatus.REJECTED, 60_000);

        UserApproval.Outcome o = ask(window, answers(Action.ACCEPT, QUIET.toMillis() + 500));

        assertThat(o.status()).isEqualTo(ChangeStatus.APPROVED);
        assertThat(o.note()).isEqualTo("from the editor");
        assertThat(window.opened).hasValue(1);
        assertThat(window.withdrawn).as("the window's question is withdrawn").isTrue();
    }

    @Test
    void aSilentEditorAndNoWindowKeepWaitingForTheEditor() {
        UserApproval.Outcome o = ask(new Window(true, null, 0), answers(Action.DECLINE, QUIET.toMillis() + 400));

        assertThat(o.status()).isEqualTo(ChangeStatus.REJECTED);
    }

    @Test
    void withTheWindowFirstTheEditorIsOnlyAskedWhenNoWindowOpens() {
        Window opens = new Window(false, ChangeStatus.APPROVED, 0);
        assertThat(ask(opens, answers(Action.DECLINE, 400)).note()).isEqualTo("from the window");

        UserApproval.Outcome o = ask(new Window(false, null, 0), answers(Action.DECLINE, 400));
        assertThat(o.status()).isEqualTo(ChangeStatus.REJECTED);
    }

    @Test
    void anAnswerAfterTheAgentStoppedWaitingDoesNotRunTheChange() {
        Window window = new Window(true, ChangeStatus.APPROVED, 0);
        window.callWithdrawn = true;

        assertThat(ask(window, answers(Action.ACCEPT, 400)).status()).isEqualTo(ChangeStatus.EXPIRED);
        assertThat(window.told).containsExactly("false: The agent had stopped waiting, so it was not run.");
    }

    /** The page stays open after an approval, so it always hears how the change ended, also when it fails. */
    @Test
    void thePageHearsHowAnApprovedChangeEnded() throws Exception {
        Window window = new Window(false, ChangeStatus.APPROVED, 0);
        ConnectionProfile profile = TestProfiles.builder("c").host("db.internal", 3306).build();

        assertThat(UserApproval.follow(window, CHANGE, profile, () -> 3, n -> null, n -> n + " rows")).isEqualTo(3);
        assertThat(UserApproval.follow(window, CHANGE, profile, () -> 4, n -> "it changed", n -> null)).isEqualTo(4);
        assertThatThrownBy(() -> UserApproval.follow(window, CHANGE, profile, () -> {
            throw new SQLException("Cannot delete or update a parent row at db.internal", "23000", 1451);
        }, n -> null, n -> null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> UserApproval.follow(window, CHANGE, profile, () -> {
            throw new SQLTimeoutException("timeout");
        }, n -> null, n -> null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> UserApproval.follow(window, CHANGE, profile, () -> {
            throw new IllegalStateException("bug");
        }, n -> null, n -> null)).isInstanceOf(IllegalStateException.class);

        assertThat(window.told).hasSize(5).startsWith("true: 3 rows", "false: it changed");
        assertThat(window.told.get(2)).startsWith("false: Error 1451").doesNotContain("db.internal");
        assertThat(window.told.get(3)).isEqualTo("false: It ran past its time limit and was stopped.");
        assertThat(window.told.get(4)).startsWith("false: It stopped with an internal error.").doesNotContain("bug");
    }

    /** Cursor runs the dialog's text together into one paragraph, so every part must still read in a line. */
    @Test
    void theEditorsQuestionLeadsWithTheDecisionAndReadsWhenRunTogether() {
        Map<String, Object> rows = Map.of("kind", "update");
        String update = UserApproval.editorMessage(new SetupHost.Change("shop", "UPDATE", "UPDATE t SET a = 1 ", 2, rows,
                "Rows it would change:\nid = 1, a = 0 → 1.\nid = 2, a = 5 → 1.", null, null));
        assertThat(update).isEqualTo("""
                Run this UPDATE on connection 'shop'? A trial run, rolled back, changed 2 rows.

                UPDATE t SET a = 1

                Rows it would change:
                id = 1, a = 0 → 1.
                id = 2, a = 5 → 1.

                Accept (or Submit) to run it; Decline (or Cancel) changes nothing.""");
        assertThat(update.replaceAll("\\s+", " ")).startsWith("Run this UPDATE on connection 'shop'? A trial run, "
                + "rolled back, changed 2 rows. UPDATE t SET a = 1 Rows it would change: id = 1, a = 0 → 1. id = 2");
    }

    @Test
    void aNoteOnWhyNoRowsCanBeShownStaysOutOfTheEditorsQuestion() {
        String insert = UserApproval.editorMessage(new SetupHost.Change("shop", "INSERT", "INSERT INTO t VALUES (1)", 1,
                Map.of("kind", "other"), "The table has no AUTO_INCREMENT column to find the new rows by.", null, null));
        assertThat(insert).startsWith("Run this INSERT on connection 'shop'? A trial run, rolled back, changed 1 row.")
                .doesNotContain("AUTO_INCREMENT");
        Map<String, Object> added = Map.of("kind", "insert");
        assertThat(UserApproval.editorMessage(new SetupHost.Change("shop", "INSERT", "INSERT INTO t (v) VALUES (1)", 1,
                added, "Rows it would add:\nid = 7, v = 1.", null, null)))
                .startsWith("Run this INSERT on connection 'shop'? A trial run, rolled back, added 1 row.")
                .contains("id = 7, v = 1.");
    }

    /** U+202E in a string would show the rest of the statement backwards. */
    @Test
    void textDirectionCharactersAreWrittenOut() {
        SetupHost.Change change = new SetupHost.Change("shop", "UPDATE", "UPDATE t SET a = '\u202Ecba'", 1, null,
                "a = \u2066x.", null, null);
        assertThat(change.sql()).isEqualTo("UPDATE t SET a = '[U+202E]cba'");
        assertThat(change.previewText()).isEqualTo("a = [U+2066]x.");
    }

    @Test
    void ddlAndSlowReadsSayWhatIsAtStake() {
        String ddl = UserApproval.editorMessage(new SetupHost.Change("shop", "DROP TABLE", "DROP TABLE t", -1, null,
                "Tables: shop.t (about 40 rows).", "It deletes data and cannot be undone.", null));
        assertThat(ddl).startsWith("Run this DROP TABLE on connection 'shop'? It deletes data and cannot be undone.")
                .contains("Tables: shop.t (about 40 rows).");
        String slow = UserApproval.editorMessage(new SetupHost.Change("shop", "SELECT", "SELECT * FROM t", -1, null, null,
                "It was stopped after the connection's 30-second limit.", null, 300, ChangeDetails.NONE));
        assertThat(slow).startsWith("Let your agent's query on connection 'shop' run again, for up to 300 seconds? It was "
                + "stopped after the connection's 30-second limit.").endsWith("Decline (or Cancel) leaves it stopped.");
    }
}
