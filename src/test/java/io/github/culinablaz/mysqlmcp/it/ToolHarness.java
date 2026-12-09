package io.github.culinablaz.mysqlmcp.it;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.audit.AuditLog;
import io.github.culinablaz.mysqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.exec.QueryExecutor;
import io.github.culinablaz.mysqlmcp.exec.TextTable;
import io.github.culinablaz.mysqlmcp.tools.AbstractTool;
import io.github.culinablaz.mysqlmcp.tools.SetupHost;
import io.github.culinablaz.mysqlmcp.tools.ToolContext;
import io.github.culinablaz.mysqlmcp.tools.Tools;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** Calls tools in-process, the way the MCP server would. */
final class ToolHarness implements AutoCloseable {

    private final ConnectionRegistry registry;
    private final Map<String, AbstractTool> tools = new LinkedHashMap<>();

    ToolHarness(ProfileRuntime... runtimes) {
        this(SetupHost.NONE, runtimes);
    }

    /** With a stand-in for the setup page, which answers proposals and approvals. */
    ToolHarness(SetupHost setup, ProfileRuntime... runtimes) {
        this.registry = new ConnectionRegistry(List.of(runtimes));
        for (AbstractTool tool : Tools.create(new ToolContext(registry, new QueryExecutor(), AuditLog.disabled(),
                setup))) {
            tools.put(tool.definition().name(), tool);
        }
    }

    CallToolResult call(String tool, Object... keyValues) {
        Map<String, Object> args = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            args.put((String) keyValues[i], keyValues[i + 1]);
        }
        AbstractTool t = tools.get(tool);
        if (t == null) {
            throw new IllegalArgumentException("tool not registered: " + tool);
        }
        return t.call(null, McpSchema.CallToolRequest.builder(tool).arguments(args).build());
    }

    /** The tool's required arguments, as tools/list shows them. */
    @SuppressWarnings("unchecked")
    List<String> required(String tool) {
        Object required = tools.get(tool).definition().inputSchema().get("required");
        return required == null ? List.of() : (List<String>) required;
    }

    boolean has(String tool) {
        return tools.containsKey(tool);
    }

    static String text(CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> structured(CallToolResult result) {
        return (Map<String, Object>) result.structuredContent();
    }

    @SuppressWarnings("unchecked")
    static List<List<Object>> rows(CallToolResult result) {
        return (List<List<Object>>) structured(result).get("rows");
    }

    static boolean isDataNotice(String text) {
        return text.startsWith(TextTable.DATA_NOTICE);
    }

    @Override
    public void close() {
        registry.close();
    }
}
