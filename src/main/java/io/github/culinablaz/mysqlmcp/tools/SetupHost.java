package io.github.culinablaz.mysqlmcp.tools;

import java.util.Map;
import java.util.function.Consumer;

/**
 * The setup page as the agent can reach it. The agent can open the page and ask the user to
 * approve a change there; it never gets the page's link, and never sees a password.
 */
public interface SetupHost {

    /** How long a change waits for the user's approval; editors wait far longer for a tool call by default. */
    java.time.Duration CHANGE_WAIT = java.time.Duration.ofMinutes(5);

    /** The setup page cannot be shown, for example because there is no browser. */
    final class UnavailableException extends Exception {
        public UnavailableException(String message) {
            super(message);
        }
    }

    /**
     * A change that waits for the user's approval.
     *
     * @param connection the connection name
     * @param statementType such as {@code UPDATE} or {@code ALTER TABLE}
     * @param sql the statement as the agent sent it (untrusted text)
     * @param affectedRows rows it changed in a trial run that was rolled back, or -1 when there was none (DDL)
     * @param preview what it would change, as {@code ChangePreview.toMap()}, or {@code null}
     * @param previewText the same as plain text, for a dialog in the editor
     * @param warning a line to stress, such as that it cannot be undone, or {@code null}
     * @param callKey the tool call's progress token, so the request can be withdrawn when the
     *     client stops waiting for the call; {@code null} when the client sent none
     */
    record Change(String connection, String statementType, String sql, long affectedRows, Map<String, Object> preview,
            String previewText, String warning, String callKey) {
    }

    /**
     * The user's answer to a {@link Change}.
     *
     * @param status {@code approved}, {@code rejected}, {@code expired} (no answer in time) or
     *     {@code busy} (another change is still waiting)
     * @param note what the user wrote to the agent, or {@code null}
     */
    record Approval(String status, String note) {
    }

    /** Opens the setup page in the user's browser and returns a message for the agent. */
    String open() throws UnavailableException;

    /**
     * Shows {@code change} to the user in the setup page and waits for the answer. Throws when the
     * page cannot be shown, so the caller can ask another way or refuse.
     *
     * @param progress receives short status lines while waiting
     */
    Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException;

    /** The client stopped waiting for the tool call {@code callKey}: its change must not run. */
    default void withdrawChange(String callKey) {
    }

    /** Whether the client stopped waiting for the tool call {@code callKey} ({@code null}: unknown, so no). */
    default boolean withdrawn(String callKey) {
        return false;
    }

    /** For servers without a setup page (tests, and the in-process tool harness). */
    SetupHost NONE = new SetupHost() {
        @Override
        public String open() throws UnavailableException {
            throw new UnavailableException("The setup page is not available here.");
        }

        @Override
        public Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException {
            throw new UnavailableException("The setup page is not available here.");
        }
    };
}
