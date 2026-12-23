package io.github.culinablaz.safersqlmcp.tools;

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

    @Test
    void aConfigThatDidNotLoadAtStartSaysThereAreNoConnectionsUntilOneLoads() {
        ServerNotices notices = new ServerNotices();
        notices.configNotLoadedAtStart();
        assertThat(notices.current()).containsExactly(ServerNotices.CONFIG_NOT_LOADED_AT_START);
        // Still broken after an edit: the same message, not the one about connections from before.
        notices.configLoaded(false);
        assertThat(notices.current()).containsExactly(ServerNotices.CONFIG_NOT_LOADED_AT_START);
        notices.configLoaded(true);
        assertThat(notices.current()).isEmpty();
    }

    @Test
    void connectionsWhosePasswordCouldNotBeReadAreNamedUntilTheyLoad() {
        ServerNotices notices = new ServerNotices();
        notices.notLoaded(java.util.List.of("staging", "prod"));
        assertThat(notices.current()).containsExactly(ServerNotices.PASSWORD_NOT_READ + "prod, staging.");
        notices.notLoaded(java.util.List.of());
        assertThat(notices.current()).isEmpty();
    }
}
