package io.github.culinablaz.mysqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import org.junit.jupiter.api.Test;

/** What the user and the agent are told about a read that ran past the time limit. */
class LongReadTest {

    @Test
    void thePlanIsDescribedInWords() {
        assertThat(RunQueryTool.planFact("page_views", "ALL", null, 19_400_000L))
                .isEqualTo("page_views: reads every row, no index used, about 19,400,000 rows");
        assertThat(RunQueryTool.planFact("p", "index", "idx_pv_customer", "20000000"))
                .isEqualTo("p: reads the whole index idx_pv_customer, about 20,000,000 rows");
        assertThat(RunQueryTool.planFact("p", "ref", "idx_pv_customer", 40_000L))
                .isEqualTo("p: uses index idx_pv_customer, about 40,000 rows");
        assertThat(RunQueryTool.planFact(null, null, null, null)).isNull();
    }

    @Test
    void theAgentIsToldNotToSplitTheQuery() {
        String rejected = UserApproval.longReadRefusal(new UserApproval.Outcome(ChangeStatus.REJECTED, "too busy today"));
        assertThat(rejected).contains("chose not to let it run longer", "too busy today", "Do not split it",
                "Ask the user");
        assertThat(UserApproval.longReadRefusal(new UserApproval.Outcome(ChangeStatus.EXPIRED, null))).contains("did not answer");
        assertThat(UserApproval.longReadRefusal(new UserApproval.Outcome(ChangeStatus.BUSY, null))).contains("another question");
    }

    @Test
    void aLongReadIsNotAChange() {
        SetupHost.Change change = new SetupHost.Change("c", "UPDATE", "UPDATE t SET a = 1", 3, null, null, null, null);
        assertThat(change.longRead()).isFalse();
        assertThat(new SetupHost.Change("c", "SELECT", "SELECT 1", -1, null, null, "stopped", null, 300).longRead())
                .isTrue();
    }
}
