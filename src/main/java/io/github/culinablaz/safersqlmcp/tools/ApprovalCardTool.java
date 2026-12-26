package io.github.culinablaz.safersqlmcp.tools;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import io.github.culinablaz.safersqlmcp.approval.ApprovalCard;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;

/**
 * {@code approval_card}: how the {@link ApprovalCard} in the chat fetches its question and sends the user's
 * answer. It is marked for the card only, and works only in {@link io.github.culinablaz.safersqlmcp.approval.CardEditors},
 * which keep it from the agent: an agent that can call it can approve its own changes.
 */
public final class ApprovalCardTool extends AbstractTool {

    /** How long one {@code show} waits for the question; the card asks again until its call has a result. */
    private static final Duration PATIENCE = Duration.ofSeconds(5);

    public ApprovalCardTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(ApprovalCard.TOOL, Schemas.object(Schemas.props(
                        "op", Schemas.enumOf("What the card does", "show", "approve", "reject"),
                        "connection", Schemas.string("For show"),
                        "sql", Schemas.string("For show"),
                        "id", Schemas.string("For approve and reject"),
                        "note", Schemas.string("The user's message")),
                        "op"))
                .title("Approval card")
                .description("Only for the approval card in the chat, never for the agent.")
                .annotations(DESTRUCTIVE)
                .meta(Map.of("ui", Map.of("visibility", List.of("app"))))
                .build();
    }

    /** The {@code _meta} of a tool whose calls the card can ask about, or {@code null} while it is off. */
    static Map<String, Object> cardFor(ToolContext context) {
        return context.setup().card() == null ? null
                : Map.of("ui", Map.of("resourceUri", ApprovalCard.URI, "visibility", List.of("model")));
    }

    @Override
    protected CallToolResult execute(Invocation call) throws InvalidArgumentException {
        ApprovalCard card = context.setup().card();
        if (card == null || !call.showsCards()) {
            return error("The approval card is not in use here.");
        }
        String op = call.requiredString("op");
        call.statementType = "card: " + op;
        if (op.equals("show")) {
            call.connectionName = call.requiredString("connection");
            try {
                Map<String, Object> question = card.show(call.connectionName, call.requiredString("sql"), PATIENCE);
                return success(question == null ? Map.of("waiting", false) : question);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return success(Map.of("waiting", false));
            }
        }
        if (!op.equals("approve") && !op.equals("reject")) {
            throw new InvalidArgumentException("'op' must be show, approve or reject.");
        }
        String note = call.optionalString("note");
        ApprovalCard.Receipt receipt = card.answer(call.requiredString("id"), op.equals("approve"),
                note == null || note.isBlank() ? null : note.strip().substring(0, Math.min(500, note.strip().length())));
        return switch (receipt) {
            case TAKEN -> success(Map.of("taken", true));
            case GONE -> error("This question is over, so the answer was not used.");
            case TOO_SOON -> error("That was sooner than anyone could read the question. Answer again.");
        };
    }
}
