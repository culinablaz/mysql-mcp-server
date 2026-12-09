package io.github.culinablaz.mysqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ServerNoticesTest {

    @Test
    void aConfigThatDidNotLoadIsReportedUntilOneLoads() {
        ServerNotices notices = new ServerNotices();
        assertThat(notices.current()).isEmpty();
        notices.configLoaded(false);
        assertThat(notices.current()).containsExactly(ServerNotices.CONFIG_NOT_LOADED);
        notices.configLoaded(true);
        assertThat(notices.current()).isEmpty();
    }

    @Test
    void aMissingFileAndWaitingChangesAreReportedUntilCleared() {
        ServerNotices notices = new ServerNotices();
        notices.configMissing(true);
        notices.changesWaiting(true);
        assertThat(notices.current()).containsExactlyInAnyOrder(ServerNotices.CONFIG_MISSING,
                ServerNotices.CHANGES_WAITING);

        notices.configMissing(false);
        notices.changesWaiting(false);
        assertThat(notices.current()).isEmpty();
    }
}
