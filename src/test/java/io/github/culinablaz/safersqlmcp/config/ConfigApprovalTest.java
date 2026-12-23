package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigApprovalTest {

    private static final String TEXT = "connections:\n  app:\n    host: db.internal\n    user: reader\n";

    @TempDir
    Path dir;

    private ConfigApproval approval;
    private Path secrets;

    @BeforeEach
    void setUp() {
        approval = new ConfigApproval(dir.resolve("config.yaml"));
        secrets = dir.resolve("secrets");
    }

    @Test
    void nothingIsConfirmedAtFirst() {
        assertThat(approval.read().state()).isEqualTo(ConfigApproval.State.NONE);
        assertThat(approval.isApproved(TEXT)).isFalse();
        assertThat(approval.stamp()).isEmpty();
    }

    @Test
    void aConfirmedTextReadsBack() throws Exception {
        approval.approve(TEXT);

        assertThat(approval.read()).isEqualTo(new ConfigApproval.Record(ConfigApproval.State.VALID, TEXT));
        assertThat(approval.isApproved(TEXT)).isTrue();
        assertThat(approval.isApproved(TEXT + "    access: ddl\n")).isFalse();
        assertThat(new ConfigApproval(dir.resolve("config.yaml")).isApproved(TEXT)).as("another instance").isTrue();
    }

    @Test
    void theStampChangesWithEachConfirmation() throws Exception {
        approval.approve(TEXT);
        String first = approval.stamp();

        approval.approve(TEXT + "# more\n");

        assertThat(approval.stamp()).isNotEqualTo(first);
    }

    @Test
    void aRecordEditedByHandDoesNotCheckOut() throws Exception {
        approval.approve(TEXT);
        Path record = approval.recordFile();
        Files.writeString(record, Files.readString(record).replace("reader", "root"));

        assertThat(approval.read().state()).isEqualTo(ConfigApproval.State.DAMAGED);
        assertThat(approval.isApproved(TEXT.replace("reader", "root"))).isFalse();
    }

    @Test
    void aRecordCopiedUnderANewKeyDoesNotCheckOut() throws Exception {
        approval.approve(TEXT);
        Files.delete(secrets.resolve(ConfigApproval.KEY_FILE));

        assertThat(approval.read().state()).isEqualTo(ConfigApproval.State.DAMAGED);

        // A new confirmation makes a new key, and the record checks out again.
        approval.approve(TEXT);
        assertThat(approval.read().state()).isEqualTo(ConfigApproval.State.VALID);
    }

    @Test
    void eachConfigFileHasItsOwnRecord() throws Exception {
        ConfigApproval other = new ConfigApproval(dir.resolve("staging.yaml"));
        approval.approve(TEXT);
        other.approve("connections: {}\n");

        assertThat(approval.isApproved(TEXT)).isTrue();
        assertThat(other.isApproved("connections: {}\n")).isTrue();
        assertThat(approval.recordFile().getFileName()).hasToString("config.yaml.approved");

        // One config's record copied over another's does not check out there.
        Files.copy(approval.recordFile(), other.recordFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThat(other.read().state()).isEqualTo(ConfigApproval.State.DAMAGED);
    }

    @Test
    void aRecordThatIsNotJsonDoesNotCheckOut() throws Exception {
        approval.approve(TEXT);
        Files.writeString(approval.recordFile(), "{\"text\": \"x\"}");

        assertThat(approval.read().state()).isEqualTo(ConfigApproval.State.DAMAGED);
    }

    @Test
    void theRecordAndKeyAreForTheOwnerOnly() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        approval.approve(TEXT);

        for (Path file : new Path[] {secrets.resolve(ConfigApproval.KEY_FILE), approval.recordFile()}) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                    .as(file.toString()).isEqualTo("rw-------");
        }
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secrets))).isEqualTo("rwx------");
    }
}
