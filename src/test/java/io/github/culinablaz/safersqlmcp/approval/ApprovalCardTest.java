package io.github.culinablaz.safersqlmcp.approval;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The question in the chat card: who may answer it, and when it is over. */
@Timeout(20)
class ApprovalCardTest {

    private static final String SQL = "UPDATE t SET a = 1";
    private static final SetupHost.Change CHANGE = new SetupHost.Change("c", "UPDATE", SQL, 3, null, null, null, "call-1");
    private static final Duration LONG = Duration.ofSeconds(10);
    private static final Duration SHORT = Duration.ofMillis(100);

    private final ApprovalCard card = new ApprovalCard();

    private CompletableFuture<SetupHost.Approval> ask(Duration appear, Duration wait) {
        return CompletableFuture.supplyAsync(() -> card.ask(CHANGE, appear, wait), r -> Thread.ofVirtual().start(r));
    }

    private String shownId() throws InterruptedException {
        Map<String, Object> question = card.show("c", " " + SQL + "\n", LONG);
        assertThat(question).containsEntry("sql", SQL).containsEntry("affectedRows", 3L);
        return (String) question.get("id");
    }

    @Test
    void theAnswerCountsOnceAndOnlyAfterAPersonCouldHaveReadTheQuestion() throws Exception {
        CompletableFuture<SetupHost.Approval> asked = ask(LONG, LONG);
        String id = shownId();

        assertThat(card.answer(id, true, null)).isEqualTo(ApprovalCard.Receipt.TOO_SOON);
        assertThat(card.answer("0", true, null)).isEqualTo(ApprovalCard.Receipt.GONE);
        assertThat(asked).isNotDone();
        Thread.sleep(ApprovalCard.TOO_FAST.toMillis() + 50);
        assertThat(card.answer(id, true, "ok")).isEqualTo(ApprovalCard.Receipt.TAKEN);
        assertThat(asked.get(5, TimeUnit.SECONDS)).isEqualTo(new SetupHost.Approval(ChangeStatus.APPROVED, "ok"));
        assertThat(card.answer(id, true, null)).isEqualTo(ApprovalCard.Receipt.GONE);
    }

    @Test
    void aCardThatNeverAppearsLeavesTheQuestionToTheWindowAndCannotAnswerItLate() throws Exception {
        assertThat(ask(SHORT, LONG).get(5, TimeUnit.SECONDS)).isNull();
        assertThat(card.show("c", SQL, SHORT)).isNull();
    }

    @Test
    void aCardNobodyAnswersExpires() throws Exception {
        CompletableFuture<SetupHost.Approval> asked = ask(SHORT.multipliedBy(5), SHORT.multipliedBy(5));
        shownId();
        assertThat(asked.get(5, TimeUnit.SECONDS).status()).isEqualTo(ChangeStatus.EXPIRED);
    }

    @Test
    void onlyTheCardOfThisStatementGetsTheQuestion() throws Exception {
        CompletableFuture<SetupHost.Approval> asked = ask(LONG, LONG);
        assertThat(card.show("other", SQL, SHORT)).isNull();
        assertThat(card.show("c", "DELETE FROM t", SHORT)).isNull();
        shownId();
        assertThat(card.ask(CHANGE, LONG, LONG).status()).as("one at a time").isEqualTo(ChangeStatus.BUSY);
        card.withdraw("call-2");
        assertThat(asked).isNotDone();
        card.withdraw("call-1");
        assertThat(asked.get(5, TimeUnit.SECONDS).status()).isEqualTo(ChangeStatus.WITHDRAWN);
    }
}
