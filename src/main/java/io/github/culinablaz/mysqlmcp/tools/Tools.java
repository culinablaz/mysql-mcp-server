package io.github.culinablaz.mysqlmcp.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;

/**
 * Chooses the tools to register. {@code list_connections} and {@code open_setup} are always there,
 * the rest of the read tier once there is a connection; {@code execute_write} and
 * {@code execute_ddl} only appear when at least one connection allows them, and their
 * {@code connection} argument only lists those connections. {@code propose_connection} appears
 * when the config allows it.
 */
public final class Tools {

    private Tools() {
    }

    public static List<AbstractTool> create(ToolContext context) {
        List<String> all = names(context, p -> true);
        List<String> writers = names(context, p -> p.access().allowsWrites());
        List<String> ddl = names(context, p -> p.access().allowsDdl());
        List<AbstractTool> tools = new ArrayList<>();
        tools.add(new ListConnectionsTool(context));
        if (!all.isEmpty()) {
            tools.add(new SearchObjectsTool(context, all));
            tools.add(new DescribeTableTool(context, all));
            tools.add(new RunQueryTool(context, all));
            tools.add(new ExplainQueryTool(context, all));
        }
        if (!writers.isEmpty()) {
            tools.add(new ExecuteWriteTool(context, writers));
        }
        if (!ddl.isEmpty()) {
            tools.add(new ExecuteDdlTool(context, ddl));
        }
        if (context.setup() != SetupHost.NONE) {
            tools.add(new OpenSetupTool(context));
            if (context.setup().proposalsEnabled()) {
                tools.add(new ProposeConnectionTool(context));
            }
        }
        return tools;
    }

    private static List<String> names(ToolContext context, Predicate<ConnectionProfile> filter) {
        return context.registry().all().stream()
                .map(ProfileRuntime::profile)
                .filter(filter)
                .map(ConnectionProfile::name)
                .toList();
    }
}
