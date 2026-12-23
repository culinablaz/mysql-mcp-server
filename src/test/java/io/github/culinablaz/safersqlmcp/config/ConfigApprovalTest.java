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
        assertThat(approval.read()).isNull();
    }

    @Test
    void eachConfigFileHasItsOwnConfirmedText() throws Exception {
        ConfigApproval other = new ConfigApproval(dir.resolve("staging.yaml"));
        approval.approve(TEXT);
        other.approve("");

        assertThat(new ConfigApproval(dir.resolve("config.yaml")).read()).as("another instance").isEqualTo(TEXT);
        assertThat(other.read()).as("no config yet").isEmpty();
    }

    /** Versions up to 0.8 kept the text as signed JSON; upgrading must not ask the user again. */
    @Test
    void theOldRecordStillCountsUntilTheNextConfirmation() throws Exception {
        Files.createDirectories(secrets);
        Path old = secrets.resolve("config.yaml.approved");
        Files.writeString(old, "{\"mac\":\"AAAA\",\"text\":\"connections: {}\\n\"}");
        assertThat(approval.read()).isEqualTo("connections: {}\n");

        approval.approve(TEXT);
        assertThat(approval.read()).isEqualTo(TEXT);
    }

    @Test
    void anOldRecordThatCannotBeReadConfirmsNothing() throws Exception {
        Files.createDirectories(secrets);
        for (String broken : new String[] {"", "not json {", "[]", "{\"text\": 1}"}) {
            Files.writeString(secrets.resolve("config.yaml.approved"), broken);
            assertThat(approval.read()).as(broken).isNotNull().doesNotContain("connections");
        }
    }

    @Test
    void theCopyIsForTheOwnerOnly() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        approval.approve(TEXT);

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secrets.resolve("config.yaml.confirmed"))))
                .isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(secrets))).isEqualTo("rwx------");
    }
}
