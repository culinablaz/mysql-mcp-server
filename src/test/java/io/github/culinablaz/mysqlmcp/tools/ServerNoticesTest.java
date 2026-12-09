package io.github.culinablaz.mysqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerNoticesTest {

    @TempDir
    Path dir;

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
    void aJarReplacedOnDiskIsReportedWithoutItsPath() throws Exception {
        Path jar = Files.writeString(dir.resolve("mysql-mcp-server.jar"), "old");
        Files.setLastModifiedTime(jar, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        ServerNotices notices = new ServerNotices(jar);
        assertThat(notices.current()).isEmpty();

        Files.writeString(jar, "new");
        assertThat(notices.current()).as("same size, new time").containsExactly(ServerNotices.JAR_REPLACED);
        assertThat(String.join(" ", notices.current())).doesNotContain(dir.toString());

        Files.delete(jar);
        assertThat(notices.current()).as("gone for a moment while it is copied").isEmpty();
    }

    @Test
    void outsideAJarThereIsNothingToWatch() {
        assertThat(ServerNotices.forRunningJar().current()).isEmpty();
        assertThat(new ServerNotices(dir.resolve("missing.jar")).current()).isEmpty();
    }
}
