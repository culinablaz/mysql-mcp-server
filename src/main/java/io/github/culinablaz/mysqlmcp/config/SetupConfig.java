package io.github.culinablaz.mysqlmcp.config;

/**
 * The {@code setup} section: how agents may take part in setting the server up, and where the user
 * answers.
 *
 * @param agentProposals whether the agent may propose connections (each one is approved by the
 *     user in the browser before it is saved). On unless the config turns it off.
 * @param approveInEditor whether approvals of changes and of longer runs are asked in the editor's own
 *     dialog (MCP elicitation) first, with the setup window as the fallback ({@code approveIn: editor}).
 *     Off by default: only the setup window proves that a person answered, since an editor can answer
 *     its own dialog (hooks, autopilot modes). Turning it on counts as widening in {@link ConfigGuard}.
 */
public record SetupConfig(boolean agentProposals, boolean approveInEditor) {

    /** The values of {@code approveIn}. */
    public static final String WINDOW = "window";
    public static final String EDITOR = "editor";

    public static SetupConfig defaults() {
        return new SetupConfig(true, false);
    }
}
