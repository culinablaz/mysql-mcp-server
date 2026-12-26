package io.github.culinablaz.safersqlmcp.tools;

import java.util.ArrayList;
import java.util.List;

import io.github.culinablaz.safersqlmcp.approval.SetupHost;

/**
 * Chooses the tools to register. The database tools are always there, whatever the connections:
 * many clients read the tool list once per session and ignore {@code tools/list_changed} (Cursor
 * keeps its first list until it quits), so a tool or a connection name that appeared only once a
 * connection allowed it would stay out of reach until the user restarted the editor. Instead the
 * {@code connection} argument is a plain name, checked when the tool is called against the
 * connections the server has then, and each connection's {@code access} decides there what runs
 * ({@code SqlPolicy}). {@code open_setup} is there when the server can open the setup page, and
 * {@code propose_connection} also when the config allows proposals.
 */
public final class Tools {

    private Tools() {
    }

    public static List<AbstractTool> create(ToolContext context) {
        List<AbstractTool> tools = new ArrayList<>();
        tools.add(new ListConnectionsTool(context));
        tools.add(new SearchObjectsTool(context));
        tools.add(new DescribeTableTool(context));
        tools.add(new RunQueryTool(context));
        tools.add(new ExplainQueryTool(context));
        tools.add(new ExecuteWriteTool(context));
        tools.add(new ExecuteDdlTool(context));
        if (context.setup() != SetupHost.NONE) {
            tools.add(new OpenSetupTool(context));
            if (context.setup().proposalsEnabled()) {
                tools.add(new ProposeConnectionTool(context));
            }
        }
        if (context.setup().card() != null) {
            tools.add(new ApprovalCardTool(context));
        }
        return tools;
    }
}
