package io.github.culinablaz.safersqlmcp.tools;

import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.ConfigKeys;
import io.github.culinablaz.safersqlmcp.config.SslMode;
import static io.github.culinablaz.safersqlmcp.config.ConfigKeys.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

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

    /** One property per setting in {@link ConfigKeys#PROPOSABLE}; {@code ProposeConnectionToolTest} checks they match. */
    static final Map<String, Map<String, Object>> FIELDS = fields();

    private static Map<String, Map<String, Object>> fields() {
        Map<String, Map<String, Object>> f = new LinkedHashMap<>();
        f.put(DESCRIPTION, Schemas.string(null));
        f.put(TYPE, Schemas.enumOf(null, Dialects.typeNames()));
        f.put(HOST, Schemas.string(null));
        f.put(PORT, Schemas.integer(null, 1, 65535));
        f.put(TUNNEL, Schemas.string("Instead of host/port: a kubectl/oc port-forward, ssh -N -L, cloud-sql-proxy "
                + "or aws ssm start-session command with {port} for the local port, e.g. kubectl --kubeconfig "
                + "~/.kube/staging.yaml -n db port-forward statefulset/mysql {port}:3306"));
        f.put(USER, Schemas.string(null));
        f.put(DATABASE, Schemas.string("Default schema (postgres: the database to connect to)"));
        f.put(ACCESS, Schemas.enumOf(null, Arrays.stream(AccessLevel.values()).map(AccessLevel::configName).toList()));
        f.put(SCHEMAS, Schemas.arrayOf(Schemas.type("string")));
        f.put(DENY_TABLE_DATA, Schemas.arrayOf(Schemas.type("string")));
        f.put(MASK_COLUMNS, Schemas.arrayOf(Schemas.type("string")));
        f.put(SSL_MODE, Schemas.enumOf(null, Arrays.stream(SslMode.values()).map(Enum::name).toList()));
        f.put(ALLOW_PUBLIC_KEY_RETRIEVAL, Schemas.bool(null));
        f.put(PRIVACY_REVIEWED, Schemas.bool("The user answered the privacy review offer: stop offering it"));
        return Collections.unmodifiableMap(f);
    }

    @Override
    public McpSchema.Tool definition() {
        Map<String, Object> reason = new LinkedHashMap<>(Schemas.string("Why, in a sentence or two. Shown to the user."));
        reason.put("maxLength", MAX_REASON);
        Map<String, Object> props = Schemas.props(
                "name", Schemas.string("Connection name. An existing name proposes changes to that connection."),
                "reason", reason);
        props.putAll(FIELDS);
        return McpSchema.Tool.builder(NAME, Schemas.object(props, "name", "reason"))
                .title("Propose a connection")
                .description("Propose a new connection, or changes to one, for the user to review in their browser. "
                        + "They enter the password and approve or reject; you never see it. Waits a few minutes for "
                        + "the answer. Omitted fields keep their current value. denyTableData: tables whose rows are "
                        + "blocked; maskColumns: column-name patterns (no table part) shown as ***. Lists replace "
                        + "the current ones.")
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
        for (Map.Entry<String, Map<String, Object>> f : FIELDS.entrySet()) {
            String key = f.getKey();
            if (!call.has(key)) {
                continue;
            }
            Map<String, Object> schema = f.getValue();
            Object value = switch (String.valueOf(schema.get("type"))) {
                case "integer" -> call.optionalInt(key, 0, (Integer) schema.get("minimum"), (Integer) schema.get("maximum"));
                case "boolean" -> call.optionalBool(key, false);
                case "array" -> call.stringList(key);
                default -> call.optionalString(key);
            };
            if (value != null) {
                fields.put(key, value);
            }
        }
        SetupHost.Answer answer;
        try {
            answer = context.setup().propose(new SetupHost.Proposal(name, reason, fields), call::progress);
        } catch (SetupHost.UnavailableException e) {
            return error(e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", answer.status().wireName());
        if (answer.connection() != null) {
            out.put("connection", answer.connection());
        }
        out.put("message", answer.message());
        return success(out);
    }
}
