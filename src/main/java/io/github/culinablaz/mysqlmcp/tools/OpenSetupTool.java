package io.github.culinablaz.mysqlmcp.tools;

import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code open_setup}: opens the setup page in the user's browser, where they add or change
 * connections and type passwords. The agent gets neither the link nor anything typed there.
 */
public final class OpenSetupTool extends AbstractTool {

    public static final String NAME = "open_setup";

    private static final McpSchema.ToolAnnotations ANNOTATIONS = McpSchema.ToolAnnotations.builder()
            .readOnlyHint(true).destructiveHint(false).idempotentHint(false).openWorldHint(false).build();

    public OpenSetupTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props()))
                .title("Open setup page")
                .description("Open the setup page in the user's browser so they can add or change connections and "
                        + "passwords. You never see what they type; saved changes apply without a restart."
                        + (context.setup().proposalsEnabled()
                                ? " To fill in a connection the user described, use " + ProposeConnectionTool.NAME
                                        + " instead." : ""))
                .outputSchema(Schemas.output(Schemas.props("opened", Schemas.type("boolean"),
                        "message", Schemas.type("string")), "opened", "message"))
                .annotations(ANNOTATIONS)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call) {
        try {
            String message = context.setup().open() + (context.setup().proposalsEnabled()
                    ? " To fill in a connection for them, call " + ProposeConnectionTool.NAME + "."
                    : " You cannot fill in the form: if the user gave you the details, tell them what to enter.");
            return success(message, Map.of("opened", true, "message", message));
        } catch (SetupHost.UnavailableException e) {
            return error(e.getMessage());
        }
    }
}
