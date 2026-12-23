package io.github.culinablaz.safersqlmcp.config;

import java.nio.file.Path;

/**
 * Audit log settings.
 *
 * @param enabled whether to write the audit log at all
 * @param file JSON-lines file, one line per tool call
 * @param logSql whether to include the SQL text in each line
 */
public record AuditConfig(boolean enabled, Path file, boolean logSql) {

    public static AuditConfig defaults() {
        return new AuditConfig(true, Paths.defaultAuditFile(), true);
    }
}
