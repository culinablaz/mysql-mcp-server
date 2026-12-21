package io.github.culinablaz.mysqlmcp.ui;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;

/**
 * Changes waiting for the user's approval in the setup page. There is at most one at a time: a
 * second one is refused while the first waits, so the user never has to guess which window
 * belongs to which statement.
 */
final class ChangeApprovals {

    private static final int REMEMBERED = 20;

    /**
     * How a change ended.
     *
     * @param status approved, rejected, expired, withdrawn or dismissed
     * @param note what the user wrote to the agent, or {@code null}
     */
    record Decision(ChangeStatus status, String note) {

        static Decision of(ChangeStatus status) {
            return new Decision(status, null);
        }
    }

    /**
     * One change.
     *
     * @param id random, so a page can only answer the change it was opened for
     * @param expires when the agent stops waiting
     */
    record Pending(String id, SetupHost.Change change, Instant expires, CompletableFuture<Decision> decision) {
    }

    private Pending current;
    /** How recent changes ended, so a page that was open for one can say what happened. */
    private final Map<String, ChangeStatus> ended = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ChangeStatus> eldest) {
            return size() > REMEMBERED;
        }
    };

    /** Adds {@code change}, or returns {@code null} while another one waits. */
    synchronized Pending add(SetupHost.Change change, Instant expires) {
        if (current != null) {
            return null;
        }
        byte[] id = new byte[12];
        new SecureRandom().nextBytes(id);
        current = new Pending(HexFormat.of().formatHex(id), change, expires, new CompletableFuture<>());
        return current;
    }

    /** The waiting change with this id, or {@code null}. */
    synchronized Pending waiting(String id) {
        return current != null && current.id().equals(id) ? current : null;
    }

    /** The waiting change, or {@code null}. */
    synchronized Pending waiting() {
        return current;
    }

    /** How the change {@code id} ended, or {@code null} if it is waiting or unknown. */
    synchronized ChangeStatus ended(String id) {
        return ended.get(id);
    }

    /** Ends the change {@code id}; returns whether it was still waiting. */
    synchronized boolean finish(String id, Decision decision) {
        if (current == null || !current.id().equals(id)) {
            return false;
        }
        Pending p = current;
        current = null;
        ended.put(p.id(), decision.status());
        p.decision().complete(decision);
        return true;
    }

    /** The client stopped waiting for the tool call {@code callKey}: end its change unanswered. */
    synchronized void withdraw(String callKey) {
        if (current != null && Objects.equals(current.change().callKey(), callKey)) {
            finish(current.id(), Decision.of(ChangeStatus.WITHDRAWN));
        }
    }
}
