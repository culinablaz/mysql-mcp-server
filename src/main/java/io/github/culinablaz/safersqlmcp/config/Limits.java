package io.github.culinablaz.safersqlmcp.config;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-call limits. {@code defaults} in the config sets them for every connection, and a
 * connection profile may override any of them.
 *
 * @param maxRows hard cap on rows returned by one call; a call may ask for fewer
 * @param maxCellChars longer text values are cut and marked
 * @param maxResponseKb approximate cap on the size of one tool result
 * @param queryTimeoutSeconds how long a statement may run: the server's own limit for reads, the JDBC query
 *     timeout for writes
 * @param lockWaitTimeoutSeconds {@code innodb_lock_wait_timeout} and {@code lock_wait_timeout}
 * @param maxAffectedRows writes that change more rows than this are rolled back
 * @param maxApprovedQueryTimeoutSeconds when a read runs past {@code queryTimeoutSeconds}, the user may approve
 *     one more run with up to this many seconds; at or below {@code queryTimeoutSeconds} nobody is asked
 */
public record Limits(
        int maxRows,
        int maxCellChars,
        int maxResponseKb,
        int queryTimeoutSeconds,
        int lockWaitTimeoutSeconds,
        int maxAffectedRows,
        int maxApprovedQueryTimeoutSeconds) {

    public static final int DEFAULT_MAX_APPROVED_QUERY_TIMEOUT = 300;
    /** The highest {@code queryTimeoutSeconds} and {@code maxApprovedQueryTimeoutSeconds} the config accepts. */
    public static final int MAX_QUERY_TIMEOUT_SECONDS = 3_600;
    private static final int READ_BACKSTOP_SECONDS = 2;
    public static final Limits BUILT_IN = new Limits(200, 1000, 64, 15, 5, 1000);

    public Limits(int maxRows, int maxCellChars, int maxResponseKb, int queryTimeoutSeconds,
            int lockWaitTimeoutSeconds, int maxAffectedRows) {
        this(maxRows, maxCellChars, maxResponseKb, queryTimeoutSeconds, lockWaitTimeoutSeconds, maxAffectedRows,
                DEFAULT_MAX_APPROVED_QUERY_TIMEOUT);
    }

    /** Whether a read that ran past the time limit may be offered to the user for a longer run. */
    public boolean asksBeforeLongerRuns() {
        return maxApprovedQueryTimeoutSeconds > queryTimeoutSeconds;
    }

    /** These limits with the time limit raised to {@code seconds}, for one run the user approved. */
    public Limits withQueryTimeout(int seconds) {
        return new Limits(maxRows, maxCellChars, maxResponseKb, seconds, lockWaitTimeoutSeconds, maxAffectedRows,
                maxApprovedQueryTimeoutSeconds);
    }

    /**
     * The JDBC timeout for a read: later than the server's own limit of {@code queryTimeoutSeconds}, so that the
     * server ends the statement and this is only a backstop. Connector/J ends one with a KILL QUERY from a second
     * connection. With both at the same second that can arrive after the server has given up, and then it stops
     * whatever the connection runs next (error 1317). Writes keep the plain limit: MySQL's own covers only SELECT.
     */
    public int readBackstopSeconds() {
        return queryTimeoutSeconds + READ_BACKSTOP_SECONDS;
    }

    /** The longest a statement may run on this connection, approved or not. */
    public int longestQuerySeconds() {
        return Math.max(queryTimeoutSeconds, maxApprovedQueryTimeoutSeconds);
    }

    /** The limits by their config key ({@link ConfigKeys#LIMITS}), in that order. */
    public Map<String, Integer> asMap() {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("maxRows", maxRows);
        m.put("maxCellChars", maxCellChars);
        m.put("maxResponseKb", maxResponseKb);
        m.put("queryTimeoutSeconds", queryTimeoutSeconds);
        m.put("lockWaitTimeoutSeconds", lockWaitTimeoutSeconds);
        m.put("maxAffectedRows", maxAffectedRows);
        m.put("maxApprovedQueryTimeoutSeconds", maxApprovedQueryTimeoutSeconds);
        return Collections.unmodifiableMap(m);
    }

    public int maxResponseBytes() {
        return maxResponseKb * 1024;
    }
}
