package io.github.culinablaz.safersqlmcp.config;

/**
 * The {@code setup} section: how agents may take part in setting the server up, and where the user
 * answers.
 *
 * @param agentProposals whether the agent may propose connections (each one is approved by the
 *     user in the browser before it is saved). On unless the config turns it off.
 * @param approveIn where approvals are asked first, with the setup window as the fallback: {@link #EDITOR},
 *     the editor's own dialog (MCP elicitation), or {@link #CHAT}, a card in the chat (MCP Apps, a prototype).
 *     The default, {@code approveIn: window}, asks in the setup window first: only it proves that a
 *     person answered, since an editor can answer its own dialog (hooks, autopilot modes), and editors
 *     show the question each in their own way. Going from the window to either counts as widening
 *     in {@link ConfigGuard}.
 */
public record SetupConfig(boolean agentProposals, String approveIn) {

    /** The values of {@code approveIn}. */
    public static final String WINDOW = "window";
    public static final String EDITOR = "editor";
    public static final String CHAT = "chat";

    public static SetupConfig defaults() {
        return new SetupConfig(true, WINDOW);
    }

    public boolean approveInEditor() {
        return approveIn.equals(EDITOR);
    }

    public boolean approveInChat() {
        return approveIn.equals(CHAT);
    }
}
