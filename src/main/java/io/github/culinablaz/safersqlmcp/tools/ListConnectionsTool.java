package io.github.culinablaz.safersqlmcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema;

import io.github.culinablaz.safersqlmcp.approval.PrivacyReview;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;

/** {@code list_connections}: profile names and what they allow. Never host, user or password. */
public final class ListConnectionsTool extends AbstractTool {

    public static final String NAME = "list_connections";

    public ListConnectionsTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props()))
                .title("List connections")
                .description("List the MySQL, MariaDB and PostgreSQL connections you can use and what each allows "
                        + "(read-only, read-write or ddl). Call this first.")
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call) {
        List<Map<String, Object>> connections = new ArrayList<>();
        List<String> unprotected = new ArrayList<>();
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
            if (!p.type().equals(Dialects.DEFAULT_TYPE)) {
                c.put("type", p.type());
            }
            // Say what is missing too: agents read the absence of "DROP allowed" as no restriction.
            String drop = p.access() != AccessLevel.DDL ? ""
                    : p.allowDrop() ? " (DROP/TRUNCATE allowed)" : " (no DROP, TRUNCATE or ALTER ... DROP)";
            c.put("access", p.access().configName() + drop);
            c.put("defaultSchema", runtime.policy().defaultSchema());
            c.put("serverVersion", runtime.serverVersion());
            c.put("status", status);
            // Writes that change more rows roll back; saying so up front lets the agent plan batches.
            c.put("queryTimeoutSeconds", p.limits().queryTimeoutSeconds());
            c.put("maxAffectedRows", p.access() == AccessLevel.READ_ONLY ? null : p.limits().maxAffectedRows());
            // What is already blocked and masked, so a privacy review can add to it.
            c.put("rowsBlocked", p.denyTableData().isEmpty() ? null : p.denyTableData());
            List<String> masks = p.maskColumns();
            c.put("maskColumns", masks.isEmpty() ? null : masks);
            if (masks.isEmpty() && p.denyTableData().isEmpty() && !p.privacyReviewed()) {
                unprotected.add(p.name());
            }
            c.values().removeIf(v -> v == null);
            connections.add(c);
        }
        List<String> notes = new ArrayList<>(context.notices().current());
        if (connections.isEmpty() && notes.isEmpty()) {
            notes.add(0, context.setup() == SetupHost.NONE ? "No connections are configured."
                    : "No connections yet. Call open_setup so the user can add one.");
        } else if (!unprotected.isEmpty()) {
            // Nothing is masked until the user approves the agent's privacy review, so make sure it is offered.
            notes.add("Nothing is masked or blocked on " + String.join(", ", unprotected) + ". Offer a privacy review "
                    + "(prompt " + PrivacyReview.PROMPT + ": names and types only, no rows) before reading tables that "
                    + "may hold secrets. If the user declines, or the review finds nothing to protect, "
                    + (context.setup().proposalsEnabled() ? "call propose_connection with privacyReviewed=true"
                            : "tell them to switch on \"Privacy review done\" for the connection in the setup page")
                    + ": this note then stops.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connections", connections);
        if (!notes.isEmpty()) {
            out.put("note", String.join(" ", notes));
        }
        return success(out);
    }
}
