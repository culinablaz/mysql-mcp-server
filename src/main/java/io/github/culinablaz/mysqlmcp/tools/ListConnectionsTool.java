package io.github.culinablaz.mysqlmcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** {@code list_connections}: profile names and what they allow. Never host, user or password. */
public final class ListConnectionsTool extends AbstractTool {

    public static final String NAME = "list_connections";

    public ListConnectionsTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        Map<String, Object> connection = Schemas.output(Schemas.props(
                "name", Schemas.type("string"),
                "description", Schemas.type("string"),
                "access", Schemas.type("string"),
                "defaultSchema", Schemas.type("string"),
                "serverVersion", Schemas.type("string"),
                "status", Schemas.type("string"),
                "rowsBlocked", Schemas.arrayOf(Schemas.type("string")),
                "maskColumns", Schemas.arrayOf(Schemas.type("string")),
                "secretMasks", Schemas.type("boolean")), "name", "access", "status");
        Map<String, Object> output = Schemas.props("connections", Schemas.arrayOf(connection),
                "note", Schemas.type("string"));
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props()))
                .title("List connections")
                .description("List the database connections you can use and what each allows "
                        + "(read-only, read-write or ddl). Call this first.")
                .outputSchema(Schemas.output(output, "connections"))
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call) {
        List<Map<String, Object>> connections = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (ProfileRuntime runtime : context.registry().all()) {
            ConnectionProfile p = runtime.profile();
            String status = switch (runtime.grantState()) {
                case VERIFIED -> "ok";
                case BLOCKED -> "disabled";
                case UNCHECKED -> "not connected yet";
            };
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", p.name());
            c.put("description", p.description());
            // Say what is missing too: agents read the absence of "DROP allowed" as no restriction.
            String drop = p.access() != AccessLevel.DDL ? ""
                    : p.allowDrop() ? " (DROP/TRUNCATE allowed)" : " (no DROP, TRUNCATE or ALTER ... DROP)";
            c.put("access", p.access().configName() + drop);
            c.put("defaultSchema", p.database());
            c.put("serverVersion", runtime.serverVersion());
            c.put("status", status);
            // What is already blocked and masked, so a proposal can add to it (proposed lists replace these).
            c.put("rowsBlocked", p.denyTableData().isEmpty() ? null : p.denyTableData());
            List<String> masks = p.ownMaskColumns();
            c.put("maskColumns", masks.isEmpty() ? null : masks);
            c.put("secretMasks", p.maskSecrets());
            c.values().removeIf(v -> v == null);
            connections.add(c);
            text.append("- ").append(p.name()).append(" [").append(c.get("access")).append("]");
            if (p.database() != null) {
                text.append(" schema=").append(p.database());
            }
            if (runtime.serverVersion() != null) {
                text.append(" version=").append(runtime.serverVersion());
            }
            if (!"ok".equals(status)) {
                text.append(" (").append(status).append(')');
            }
            if (!p.description().isBlank()) {
                text.append(": ").append(p.description());
            }
            if (!p.denyTableData().isEmpty()) {
                text.append("; rows blocked: ").append(String.join(", ", p.denyTableData()));
            }
            List<String> masked = new ArrayList<>(p.maskSecrets() ? List.of("secret-looking names") : List.of());
            masked.addAll(masks);
            text.append("; masked: ").append(masked.isEmpty() ? "none" : String.join(", ", masked));
            text.append('\n');
        }
        if (connections.isEmpty()) {
            String note = context.setup() == SetupHost.NONE ? "No connections are configured."
                    : "No connections yet. Call open_setup so the user can add one.";
            text.append(note);
            return success(note, Map.of("connections", connections, "note", note));
        }
        return success(text.toString().strip(), Map.of("connections", connections));
    }
}
