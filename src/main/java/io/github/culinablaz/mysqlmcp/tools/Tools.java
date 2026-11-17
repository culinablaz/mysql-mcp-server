package io.github.culinablaz.mysqlmcp.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;

/**
 * Chooses the tools to register. The read tier is always there; {@code execute_write} and
 * {@code execute_ddl} only appear when at least one connection allows them, and their
 * {@code connection} argument only lists those connections.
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
        tools.add(new SearchObjectsTool(context, all));
        tools.add(new DescribeTableTool(context, all));
        tools.add(new RunQueryTool(context, all));
        tools.add(new ExplainQueryTool(context, all));
        if (!writers.isEmpty()) {
            tools.add(new ExecuteWriteTool(context, writers));
        }
        if (!ddl.isEmpty()) {
            tools.add(new ExecuteDdlTool(context, ddl));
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
