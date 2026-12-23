package io.github.culinablaz.safersqlmcp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import io.github.culinablaz.safersqlmcp.config.AuditConfig;

class AuditLogTest {

    @TempDir
    Path dir;

    private static AuditEvent event(String sql) {
        return new AuditEvent(Instant.parse("2026-12-19T10:00:00Z"), "client 1", "run_query", "shop", "SELECT", sql, 1L,
                null, 5, "ok", null);
    }

    @Test
    void writesOneJsonLinePerCallAndLeavesTheSqlOutWhenAsked() throws Exception {
        Path file = dir.resolve("state").resolve("audit.jsonl");
        try (AuditLog log = AuditLog.open(new AuditConfig(true, file, true))) {
            log.record(event("SELECT 1"));
            log.record(event("SELECT 2"));
        }
        assertThat(Files.readAllLines(file)).hasSize(2).allMatch(l -> l.startsWith("{\"time\":\"2026-12-19T10:00:00Z\""))
                .first().asString().contains("\"sql\":\"SELECT 1\"", "\"tool\":\"run_query\"", "\"outcome\":\"ok\"");

        Path quiet = dir.resolve("quiet.jsonl");
        try (AuditLog log = AuditLog.open(new AuditConfig(true, quiet, false))) {
            log.record(event("SELECT secret"));
        }
        assertThat(Files.readString(quiet)).doesNotContain("secret");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theFileAndTheRotatedOnesAreReadableByTheOwnerOnly() throws Exception {
        Path file = dir.resolve("audit.jsonl");
        try (AuditLog log = AuditLog.open(new AuditConfig(true, file, true), 200)) {
            for (int i = 0; i < 6; i++) {
                log.record(event("SELECT " + i));
            }
        }
        assertThat(file.resolveSibling("audit.jsonl.1")).exists();
        for (Path f : new Path[] {file, file.resolveSibling("audit.jsonl.1")}) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(f))).isEqualTo("rw-------");
        }
    }

    @Test
    void aFullFileIsMovedAsideAndOnlyAFewOldOnesAreKept() throws Exception {
        Path file = dir.resolve("audit.jsonl");
        // Each line is about 170 bytes, so every second line finds the file full.
        try (AuditLog log = AuditLog.open(new AuditConfig(true, file, true), 200)) {
            for (int i = 0; i < 20; i++) {
                log.record(event("SELECT " + i));
            }
        }
        assertThat(Files.readString(file)).contains("SELECT 19");
        assertThat(Files.readString(file.resolveSibling("audit.jsonl.1"))).contains("SELECT 17");
        assertThat(file.resolveSibling("audit.jsonl." + AuditLog.KEPT_FILES)).exists();
        assertThat(file.resolveSibling("audit.jsonl." + (AuditLog.KEPT_FILES + 1))).doesNotExist();
        // The oldest lines are gone; nothing in between is lost.
        StringBuilder kept = new StringBuilder();
        for (int i = AuditLog.KEPT_FILES; i >= 1; i--) {
            kept.append(Files.readString(file.resolveSibling("audit.jsonl." + i)));
        }
        kept.append(Files.readString(file));
        assertThat(kept.toString()).doesNotContain("SELECT 0\"");
        assertThat(kept.toString().lines().count()).isEqualTo(8);
    }

    @Test
    void twoServersOnOneFileBothKeepWritingAfterARotation() throws Exception {
        Path file = dir.resolve("audit.jsonl");
        try (AuditLog a = AuditLog.open(new AuditConfig(true, file, true), 200);
                AuditLog b = AuditLog.open(new AuditConfig(true, file, true), 200)) {
            a.record(event("SELECT a1"));
            a.record(event("SELECT a2"));
            a.record(event("SELECT a3")); // rotates
            b.record(event("SELECT b1"));
        }
        assertThat(Files.readString(file)).contains("SELECT a3", "SELECT b1");
    }

    @Test
    void aDisabledLogWritesNothing() throws Exception {
        Path file = dir.resolve("audit.jsonl");
        try (AuditLog log = AuditLog.open(new AuditConfig(false, file, true))) {
            log.record(event("SELECT 1"));
        }
        assertThat(file).doesNotExist();
    }
}
