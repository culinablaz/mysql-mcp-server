package io.github.culinablaz.safersqlmcp.it;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.audit.AuditLog;
import io.github.culinablaz.safersqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.exec.QueryExecutor;
import io.github.culinablaz.safersqlmcp.tools.AbstractTool;
import io.github.culinablaz.safersqlmcp.tools.ToolContext;
import io.github.culinablaz.safersqlmcp.tools.Tools;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Calls tools in-process, the way the MCP server would. */
final class ToolHarness implements AutoCloseable {

    /** Whole numbers as Long, the way the tools hold them before they are written out. */
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_LONG_FOR_INTS).build();

    private final ConnectionRegistry registry;
    private final Map<String, AbstractTool> tools = new LinkedHashMap<>();

    ToolHarness(ProfileRuntime... runtimes) {
        this(SetupHost.NONE, runtimes);
    }

    /** With a stand-in for the setup page, which answers approvals. */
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

    /** The result's JSON, after the data notice when there is one. */
    static Map<String, Object> structured(CallToolResult result) {
        String text = text(result);
        if (isDataNotice(text)) {
            text = text.substring(AbstractTool.DATA_NOTICE.length() + 1);
        }
        return JSON.readValue(text, new TypeReference<Map<String, Object>>() {
        });
    }

    @SuppressWarnings("unchecked")
    static List<List<Object>> rows(CallToolResult result) {
        return (List<List<Object>>) structured(result).get("rows");
    }

    /** {@code name [access]} for each connection list_connections returns, one per line. */
    @SuppressWarnings("unchecked")
    static String accessList(CallToolResult result) {
        return ((List<Map<String, Object>>) structured(result).get("connections")).stream()
                .map(c -> c.get("name") + " [" + c.get("access") + "]").collect(java.util.stream.Collectors.joining("\n"));
    }

    static boolean isDataNotice(String text) {
        return text.startsWith(AbstractTool.DATA_NOTICE);
    }

    @Override
    public void close() {
        registry.close();
    }
}
