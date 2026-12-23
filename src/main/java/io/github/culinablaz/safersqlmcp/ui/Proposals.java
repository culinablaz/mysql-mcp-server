package io.github.culinablaz.safersqlmcp.ui;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Connections the agent proposed, waiting for the user's answer in the setup page. There is at
 * most one: a new proposal replaces the one before, so an agent that retries does not pile up
 * tabs of stale requests.
 */
final class Proposals {

    static final Duration LIFETIME = Duration.ofMinutes(15);

    /**
     * The user's answer.
     *
     * @param status how it ended
     * @param connection the name it was saved under, when approved
     * @param access the saved access level, when approved
     * @param problem why the running server could not load it, or {@code null}
     */
    record Decision(Status status, String connection, String access, String problem) {

        /** How a proposal ended. */
        enum Status {
            APPROVED, REJECTED,
            /** A newer proposal took its place. */
            REPLACED,
            /** Nobody answered in time, or the page closed. */
            EXPIRED
        }

        static Decision of(Status status) {
            return new Decision(status, null, null, null);
        }
    }

    /**
     * One proposal.
     *
     * @param id random, so a page can only answer the proposal it was opened for
     * @param name the connection name
     * @param edit whether it changes an existing connection
     * @param connection the connection as it would be saved, in the shape the page edits (no password)
     * @param reason the agent's explanation, untrusted
     * @param changes what differs from the saved connection, each with a {@code flag}
     * @param addressChanged whether host, port or user change, so a saved password must be typed again
     * @param needsConfirmation whether the user must tick a box for flagged changes before saving
     */
    record Pending(String id, String name, boolean edit, Map<String, Object> connection, String reason,
            List<Map<String, Object>> changes, boolean addressChanged, boolean needsConfirmation, Instant created,
            CompletableFuture<Decision> decision) {

        Instant expires() {
            return created.plus(LIFETIME);
        }
    }

    private Pending current;

    synchronized Pending add(String name, boolean edit, Map<String, Object> connection, String reason,
            List<Map<String, Object>> changes, boolean addressChanged, boolean needsConfirmation) {
        if (current != null) {
            current.decision().complete(Decision.of(Decision.Status.REPLACED));
        }
        byte[] id = new byte[12];
        new SecureRandom().nextBytes(id);
        current = new Pending(HexFormat.of().formatHex(id), name, edit, connection, reason, List.copyOf(changes),
                addressChanged, needsConfirmation, Instant.now(), new CompletableFuture<>());
        return current;
    }

    /** The open proposal, or {@code null}. */
    synchronized Pending current() {
        if (current != null && Instant.now().isAfter(current.expires())) {
            current.decision().complete(Decision.of(Decision.Status.EXPIRED));
            current = null;
        }
        return current;
    }

    /** Closes the proposal {@code id} with {@code decision}; returns whether it was open. */
    synchronized boolean finish(String id, Decision decision) {
        Pending p = current();
        if (p == null || !p.id().equals(id)) {
            return false;
        }
        current = null;
        p.decision().complete(decision);
        return true;
    }
}
