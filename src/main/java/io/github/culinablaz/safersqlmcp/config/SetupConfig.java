package io.github.culinablaz.safersqlmcp.config;

/**
 * The {@code setup} section: how agents may take part in setting the server up, and where the user
 * answers.
 *
 * @param agentProposals whether the agent may propose connections (each one is approved by the
 *     user in the browser before it is saved). On unless the config turns it off.
 * @param approveIn where approvals are asked first, with the setup window as the fallback: {@link #AUTO},
 *     the default, a card in the chat (MCP Apps) in editors that keep it out of the agent's reach, else the window;
 *     {@link #WINDOW}, always the window; {@link #EDITOR}, the editor's own dialog (MCP elicitation).
 *     Only the window proves that a
 *     person answered, since an editor can answer its own dialog (hooks, autopilot modes), and editors
 *     show the question each in their own way. Going to a less strict one counts as widening
 *     in {@link ConfigGuard}.
 */
public record SetupConfig(boolean agentProposals, String approveIn) {

    /** The values of {@code approveIn}. */
    public static final String WINDOW = "window";
    public static final String EDITOR = "editor";
    public static final String AUTO = "auto";

    public static SetupConfig defaults() {
        return new SetupConfig(true, AUTO);
    }

    public boolean approveInEditor() {
        return approveIn.equals(EDITOR);
    }

    /** Whether the card in the chat asks first, in the editors that get it. */
    public boolean approveOnCard() {
        return approveIn.equals(AUTO);
    }

    /** How little an answer there proves: an editor can answer its own dialog, the card needs an agent kept away from it. */
    int looseness() {
        return approveIn.equals(EDITOR) ? 2 : approveIn.equals(AUTO) ? 1 : 0;
    }
}
