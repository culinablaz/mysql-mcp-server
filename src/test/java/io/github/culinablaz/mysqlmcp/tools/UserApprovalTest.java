package io.github.culinablaz.mysqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.ElicitResult.Action;
import java.time.Duration;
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
    }
}
