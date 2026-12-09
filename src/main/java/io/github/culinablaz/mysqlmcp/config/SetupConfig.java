package io.github.culinablaz.mysqlmcp.config;

/**
 * The {@code setup} section: how agents may take part in setting the server up.
 *
 * @param agentProposals whether the agent may propose connections (each one is approved by the
 *     user in the browser before it is saved). On unless the config turns it off.
 */
public record SetupConfig(boolean agentProposals) {

    public static SetupConfig defaults() {
        return new SetupConfig(true);
    }
}
