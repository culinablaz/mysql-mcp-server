package io.github.culinablaz.safersqlmcp.approval;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;


/**
 * How the agent finds the columns and tables that hold secrets or personal data, from their names,
 * types and comments only. The server has no built-in list of what to mask: every schema names things
 * differently, so the agent starts from common patterns, checks what each one catches here, and
 * proposes the result for the user to approve.
 */
public final class PrivacyReview {

    public static final String PROMPT = "review_privacy";

    /** Names that usually hold secrets: where the review starts, never applied without the user. */
    static final String STARTING_PATTERNS = "*password*, *passwd*, *secret*, *token*, *api_key*, *apikey*, "
            + "*auth_key*, *private_key*, *access_key*, *credential*, *salt*, *pin*, *otp*, *cvv*, "
            + "*card_number*";

    private PrivacyReview() {
    }

    /** The steps, for the agent. */
    public static String steps(String connection) {
        return "Privacy review of connection '" + connection + "'. Look only at names, types and comments; do not "
                + "read any rows.\n"
                + "1. list_connections: note what '" + connection + "' already blocks (rowsBlocked) and masks "
                + "(maskColumns).\n"
                + "2. search_objects connection=" + connection + " type=column detail=summary limit=1000 (per schema if "
                + "the result is truncated).\n"
                + "3. Start from names that usually hold secrets: " + STARTING_PATTERNS + ". For each, list the "
                + "columns it matches here. Keep it if it only catches secrets; narrow it if it catches harmless "
                + "columns (*pin* matches shipping_fee, *token* matches prompt_tokens, *otp* matches "
                + "footprint): use exact names or patterns like token, *_token; drop it if it matches nothing.\n"
                + "4. Then find what names miss:\n"
                + "   - tables that hold credentials for other systems (host, port, username, password, db_name or "
                + "url columns together): block their rows;\n"
                + "   - key-value tables (a key, name or type column next to a value or config column, such as "
                + "cfg_key + cfg_val): the value column can hold API keys under a harmless name. Block the rows, or "
                + "mask the value column if the keys are needed;\n"
                + "   - JSON, TEXT or BLOB columns named config, settings, credentials, payload or metadata that may "
                + "embed secrets;\n"
                + "   - personal data (email, phone, address, birth date, IBAN, IP address): ask whether to mask it, "
                + "since many tasks need it.\n"
                + "5. Show the user a table: table or column, why, suggested action (block rows or mask column), and "
                + "for each pattern the columns it matches. Ask which to apply.\n"
                + "6. Apply the chosen ones with propose_connection (name " + connection + ", denyTableData, "
                + "maskColumns). Each list replaces the current one, so include the entries from step 1. The user "
                + "approves it in the setup page. Without propose_connection, give the user the lists to paste into "
                + "the setup page.\n"
                + "7. If nothing needs protecting, or the user wants none of it, call propose_connection (name "
                + connection + ", privacyReviewed=true) so the review is not offered again.\n"
                + "Masks match column names in every table, never table.column. For credentials of other systems, "
                + "also suggest a database account without SELECT on those tables.";
    }

    /** The {@value #PROMPT} prompt: lets the user start a review from their editor. */
    public static McpServerFeatures.SyncPromptSpecification prompt() {
        McpSchema.Prompt prompt = McpSchema.Prompt.builder(PROMPT)
                .title("Review a connection for sensitive data")
                .description("Find columns and tables that hold secrets or personal data, from names and types only, "
                        + "and propose masks or blocked tables for you to approve.")
                .arguments(List.of(McpSchema.PromptArgument.builder("connection")
                        .description("Connection name").required(true).build()))
                .build();
        return new McpServerFeatures.SyncPromptSpecification(prompt, (exchange, request) -> {
            Map<String, Object> args = request.arguments() == null ? Map.of() : request.arguments();
            String connection = String.valueOf(args.getOrDefault("connection", "")).strip();
            if (connection.isEmpty()) {
                connection = "(ask the user which connection)";
            }
            return new McpSchema.GetPromptResult("Privacy review of " + connection, List.of(
                    new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(steps(connection)))),
                    null);
        });
    }
}
