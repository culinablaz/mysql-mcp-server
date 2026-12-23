package io.github.culinablaz.safersqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;

/** What the user and the agent are told about a read that ran past the time limit. */
class LongReadTest {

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
        assertThat(new SetupHost.Change("c", "SELECT", "SELECT 1", -1, null, null, "stopped", null, 300, ChangeDetails.NONE).longRead())
                .isTrue();
    }
}
