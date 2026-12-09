package io.github.culinablaz.mysqlmcp.tools;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.config.SslMode;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code propose_connection}: the agent suggests a connection, the user reviews it in the browser,
 * types the password there and approves or rejects it. Registered unless the config sets
 * {@code setup.agentProposals: false}.
 */
public final class ProposeConnectionTool extends AbstractTool {

    public static final String NAME = "propose_connection";
    static final int MAX_REASON = 500;

    private static final McpSchema.ToolAnnotations ANNOTATIONS = McpSchema.ToolAnnotations.builder()
            .readOnlyHint(false).destructiveHint(false).idempotentHint(false).openWorldHint(false).build();

    public ProposeConnectionTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        Map<String, Object> reason = new LinkedHashMap<>(Schemas.string("Why, in a sentence or two. Shown to the user."));
        reason.put("maxLength", MAX_REASON);
        Map<String, Object> props = Schemas.props(
                "name", Schemas.string("Connection name. An existing name proposes changes to that connection."),
                "reason", reason,
                "description", Schemas.string(null),
                "host", Schemas.string(null),
                "port", Schemas.integer(null, 1, 65535),
                "tunnel", Schemas.string("Instead of host/port: a kubectl/oc port-forward, ssh -N -L, cloud-sql-proxy "
                        + "or aws ssm start-session command with {port} for the local port, e.g. kubectl --kubeconfig "
                        + "~/.kube/staging.yaml -n db port-forward statefulset/mysql {port}:3306"),
                "user", Schemas.string(null),
                "database", Schemas.string("Default schema"),
                "access", Schemas.enumOf(null, Arrays.stream(AccessLevel.values()).map(AccessLevel::configName).toList()),
                "schemas", Schemas.arrayOf(Schemas.type("string")),
                "denyTableData", Schemas.arrayOf(Schemas.type("string")),
                "maskColumns", Schemas.arrayOf(Schemas.type("string")),
                "sslMode", Schemas.enumOf(null, Arrays.stream(SslMode.values()).map(Enum::name).toList()),
                "allowPublicKeyRetrieval", Schemas.bool(null));
        return McpSchema.Tool.builder(NAME, Schemas.object(props, "name", "reason"))
                .title("Propose a connection")
                .description("Propose a new connection, or changes to one, for the user to review in their browser. "
                        + "They enter the password and approve or reject; you never see it. Waits a few minutes for "
                        + "the answer. Omitted fields keep their current value. denyTableData: tables whose rows are "
                        + "blocked; maskColumns: column-name patterns (no table part) shown as ***. Lists replace "
                        + "the current ones.")
                .outputSchema(Schemas.output(Schemas.props(
                        "status", Schemas.enumOf(null, "approved", "rejected", "pending"),
                        "connection", Schemas.type("string"),
                        "message", Schemas.type("string")), "status", "message"))
                .annotations(ANNOTATIONS)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call) throws InvalidArgumentException {
        String name = call.requiredString("name");
        String reason = call.requiredString("reason").strip();
        if (reason.length() > MAX_REASON) {
            throw new InvalidArgumentException("'reason' must be at most " + MAX_REASON + " characters.");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        for (String key : List.of("description", "host", "tunnel", "user", "database", "access", "sslMode")) {
            String value = call.optionalString(key);
            if (value != null) {
                fields.put(key, value);
            }
        }
        if (call.has("port")) {
            fields.put("port", call.optionalInt("port", 3306, 1, 65535));
        }
        if (call.has("allowPublicKeyRetrieval")) {
            fields.put("allowPublicKeyRetrieval", call.optionalBool("allowPublicKeyRetrieval", false));
        }
        for (String key : List.of("schemas", "denyTableData", "maskColumns")) {
            if (call.has(key)) {
                fields.put(key, call.stringList(key));
            }
        }
        SetupHost.Answer answer;
        try {
            answer = context.setup().propose(new SetupHost.Proposal(name, reason, fields), call::progress);
        } catch (SetupHost.UnavailableException e) {
            return error(e.getMessage());
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("status", answer.status());
        if (answer.connection() != null) {
            structured.put("connection", answer.connection());
        }
        // Some clients show the model only the structured result: the message must be in it.
        structured.put("message", answer.message());
        return success(answer.message(), structured);
    }
}
