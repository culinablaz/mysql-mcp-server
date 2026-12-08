package io.github.culinablaz.mysqlmcp.tools;

import java.util.Map;
import java.util.function.Consumer;

/**
 * The setup page as the agent can reach it. The agent can open the page, or propose a connection
 * that the user reviews there; it never gets the page's link, and never sees a password.
 */
public interface SetupHost {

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
     * @param status {@code approved}, {@code rejected} or {@code pending} (no answer yet)
     * @param connection the name it was saved under, when approved
     * @param message what to tell the agent
     */
    record Answer(String status, String connection, String message) {
    }

    /** Opens the setup page in the user's browser and returns a message for the agent. */
    String open() throws UnavailableException;

    /** Whether the config lets the agent propose connections ({@code setup.agentProposals}). */
    boolean proposalsEnabled();

    /**
     * Shows {@code proposal} to the user and waits a while for the answer.
     *
     * @param progress receives short status lines while waiting
     */
    Answer propose(Proposal proposal, Consumer<String> progress) throws InvalidArgumentException, UnavailableException;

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
    };
}
