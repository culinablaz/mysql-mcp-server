package io.github.culinablaz.safersqlmcp.approval;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;


/**
 * The setup page as the agent can reach it. The agent can open the page, or propose a connection
 * that the user reviews there; it never gets the page's link, and never sees a password.
 */
public interface SetupHost {

    /** How long a change waits for the user's approval; editors wait far longer for a tool call by default. */
    Duration CHANGE_WAIT = Duration.ofMinutes(5);

    /** The setup page cannot be shown, for example because there is no browser. */
    final class UnavailableException extends Exception {
        public UnavailableException(String message) {
            super(message);
        }
    }

    /**
     * A connection the agent asks for.
     *
     * @param name the connection name; an existing name proposes changes to that connection
     * @param reason the agent's explanation, shown to the user as untrusted text
     * @param fields the proposed settings (no password); absent keys keep their current value
     */
    record Proposal(String name, String reason, Map<String, Object> fields) {
    }

    /**
     * The user's answer.
     *
     * @param status the answer, or {@code PENDING} when there is none yet
     * @param connection the name it was saved under, when approved
     * @param message what to tell the agent
     */
    record Answer(Status status, String connection, String message) {

        /** Where a proposal stands, as the agent hears it. */
        public enum Status {
            APPROVED, REJECTED, PENDING;

            /** The spelling in tool results. */
            public String wireName() {
                return name().toLowerCase(Locale.ROOT);
            }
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
     * @param runSeconds for a read that ran past the time limit: how long the approved run may take;
     *     0 for a change
     * @param details what the page needs to put it into words
     */
    record Change(String connection, String statementType, String sql, long affectedRows, Map<String, Object> preview,
            String previewText, String warning, String callKey, int runSeconds, ChangeDetails details) {

        /** Shows characters that reorder the text around them as {@code [U+202E]}, so nothing reads as what it is not. */
        public Change {
            sql = TextDirection.visible(sql);
            previewText = TextDirection.visible(previewText);
        }

        public Change(String connection, String statementType, String sql, long affectedRows, Map<String, Object> preview,
                String previewText, String warning, String callKey) {
            this(connection, statementType, sql, affectedRows, preview, previewText, warning, callKey, 0,
                    ChangeDetails.NONE);
        }

        public Change with(ChangeDetails more) {
            return new Change(connection, statementType, sql, affectedRows, preview, previewText, warning, callKey,
                    runSeconds, more);
        }

        /** Whether this asks to run a long read rather than a change. */
        public boolean longRead() {
            return runSeconds > 0;
        }
    }

    /**
     * The user's answer to a {@link Change}.
     *
     * @param status approved, rejected, expired, dismissed or busy
     * @param note what the user wrote to the agent, or {@code null}
     */
    record Approval(ChangeStatus status, String note) {
    }

    /** Opens the setup page in the user's browser and returns a message for the agent. */
    String open() throws UnavailableException;

    /** Whether the config lets the agent propose connections ({@code setup.agentProposals}). */
    boolean proposalsEnabled();

    /**
     * Whether changes are asked in the editor's own dialog first, with this page as the fallback
     * ({@code setup.approveIn: editor}); otherwise this page comes first, which is the default.
     */
    default boolean approvesInEditor() {
        return false;
    }

    /** The card in the chat that asks first ({@code setup.approveIn: auto}) in the {@link CardEditors}, or {@code null} when it does not. */
    default ApprovalCard card() {
        return null;
    }

    /**
     * Shows {@code proposal} to the user and waits a while for the answer.
     *
     * @param progress receives short status lines while waiting
     */
    Answer propose(Proposal proposal, Consumer<String> progress) throws InvalidArgumentException, UnavailableException;

    /**
     * Shows {@code change} to the user in the setup page and waits for the answer. Throws when the
     * page cannot be shown, so the caller can ask another way or refuse.
     *
     * @param progress receives short status lines while waiting
     */
    Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException;

    /**
     * Tells the page how the approved {@code change} ended, for the user who still has it open. Nothing happens when
     * it was not approved there.
     *
     * @param ok whether it ran and was saved
     * @param message what happened, for the user; without connection details, like every message the agent gets
     */
    default void changeRan(Change change, boolean ok, String message) {
    }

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
        public boolean proposalsEnabled() {
            return false;
        }

        @Override
        public Answer propose(Proposal proposal, Consumer<String> progress) throws UnavailableException {
            throw new UnavailableException("The setup page is not available here.");
        }

        @Override
        public Approval confirmChange(Change change, Consumer<String> progress) throws UnavailableException {
            throw new UnavailableException("The setup page is not available here.");
        }
    };
}
