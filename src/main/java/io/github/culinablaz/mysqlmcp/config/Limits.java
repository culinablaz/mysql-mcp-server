package io.github.culinablaz.mysqlmcp.config;

/**
 * Per-call limits. {@code defaults} in the config sets them for every connection, and a
 * connection profile may override any of them.
 *
 * @param maxRows hard cap on rows returned by one call; a call may ask for fewer
 * @param maxCellChars longer text values are cut and marked
 * @param maxResponseKb approximate cap on the size of one tool result
 * @param queryTimeoutSeconds JDBC query timeout and {@code max_execution_time} for SELECTs
 * @param lockWaitTimeoutSeconds {@code innodb_lock_wait_timeout} and {@code lock_wait_timeout}
 * @param maxAffectedRows writes that change more rows than this are rolled back
 */
public record Limits(
        int maxRows,
        int maxCellChars,
        int maxResponseKb,
        int queryTimeoutSeconds,
        int lockWaitTimeoutSeconds,
        int maxAffectedRows) {

    public static final Limits BUILT_IN = new Limits(200, 1000, 64, 15, 5, 1000);

    public int maxResponseBytes() {
        return maxResponseKb * 1024;
    }
}
