package io.github.culinablaz.safersqlmcp.approval;

import java.util.Set;

/**
 * The editors that get the {@link ApprovalCard}. Being able to draw it is not enough: the card's answer comes in
 * through a tool, so an editor that offers that tool to its agent lets the agent approve its own changes. An editor
 * is listed here once it was tried with this server and both held: its agent neither sees nor can call a tool marked
 * for the card only, and the card can. Every other editor, known to fail or not tried, asks in the setup window.
 *
 * <p>The name is what the client says about itself. The agent has no say in it, since the editor sends it before the
 * agent runs. A program that starts its own copy of this server can claim any name, but such a program can run
 * commands as the user, which no question put to the user stops.
 */
public final class CardEditors {

    /**
     * VS Code, which hides the tool from chat and from the agents it serves over its MCP gateway, and refuses the card a
     * tool that is not listed. Read in the source of 1.117 and tried in 1.151, both as code-server.
     */
    private static final Set<String> VS_CODE = Set.of("Visual Studio Code", "Visual Studio Code - Insiders",
            "code-server");
    private static final int VS_CODE_MINOR = 117;

    private CardEditors() {
    }

    /** Whether the client with this name and version, which {@code drawsViews} (MCP Apps), gets the card. */
    public static boolean include(String name, String version, boolean drawsViews) {
        if (!drawsViews || name == null || version == null || !VS_CODE.contains(name)) {
            return false;
        }
        String[] parts = version.split("[.-]");
        try {
            int major = Integer.parseInt(parts[0]);
            return major > 1 || (major == 1 && parts.length > 1 && Integer.parseInt(parts[1]) >= VS_CODE_MINOR);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
