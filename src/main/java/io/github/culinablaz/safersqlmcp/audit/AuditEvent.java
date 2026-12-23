package io.github.culinablaz.safersqlmcp.audit;

import java.time.Instant;

/**
 * One tool call, as written to the audit log.
 *
 * @param time when the call finished
 * @param client MCP client name and version from the initialize handshake, if known
 * @param tool tool name
 * @param connection profile name, if the call named one
 * @param statementType classified statement type, such as {@code SELECT} or {@code DELETE}
 * @param sql the SQL text, or {@code null} when SQL logging is off or the tool takes no SQL
 * @param rows rows returned, for reads
 * @param affectedRows rows changed, for writes
 * @param durationMs total time spent on the call
 * @param outcome {@code ok}, {@code rejected} (by the policy) or {@code error}
 * @param error short error text when the outcome is not {@code ok}
 */
public record AuditEvent(Instant time, String client, String tool, String connection, String statementType,
        String sql, Long rows, Long affectedRows, long durationMs, String outcome, String error) {
}
