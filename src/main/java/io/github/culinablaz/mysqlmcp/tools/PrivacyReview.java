package io.github.culinablaz.mysqlmcp.tools;

import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * How the agent looks for columns and tables that hold secrets or personal data, from their names,
 * types and comments only. The built-in masks catch the usual names; this catches what they miss
 * (key-value tables, other systems' settings, secrets under harmless names), and the result comes
 * back as a proposal the user approves.
 */
public final class PrivacyReview {

    public static final String PROMPT = "review_privacy";

    private PrivacyReview() {
    }

    /** The steps, for the agent. */
    public static String steps(String connection) {
        return "Privacy review of connection '" + connection + "'. Look only at names, types and comments; do not "
                + "read any rows.\n"
                + "1. list_connections: note what '" + connection + "' already blocks (rowsBlocked) and masks "
                + "(maskColumns; secretMasks means names like password, token, api_key, secret and pin are masked "
                + "already).\n"
                + "2. search_objects connection=" + connection + " type=column detail=full limit=1000 (per schema if "
                + "the result is truncated). Columns marked masked are covered.\n"
                + "3. Find what the defaults miss:\n"
                + "   - secrets under other names: auth_key, client_secret, signing or private keys, OTP or 2FA "
                + "seeds, recovery codes, card numbers, CVV;\n"
                + "   - tables that hold credentials for other systems (host, port, username, password, db_name or "
                + "url columns together): block their rows;\n"
                + "   - key-value tables (a key, name or type column next to a value or config column, such as "
                + "cfg_key + cfg_val): the value column can hold API keys under a harmless name. Block the rows, or "
                + "mask the value column if the keys are needed;\n"
                + "   - JSON, TEXT or BLOB columns named config, settings, credentials, payload or metadata that may "
                + "embed secrets;\n"
                + "   - personal data (email, phone, address, birth date, IBAN, IP address): ask whether to mask it, "
                + "since many tasks need it.\n"
                + "4. For each mask pattern, list the columns it matches in this schema. Wide patterns catch "
                + "harmless columns (*pin* matches shipping_fee, *token* matches prompt_tokens): use exact names or "
                + "narrow patterns (pin, *_pin).\n"
                + "5. Show the user a table: table or column, why, suggested action (block rows or mask column). Ask "
                + "which to apply.\n"
                + "6. Apply the chosen ones with propose_connection (name " + connection + ", denyTableData, "
                + "maskColumns). Each list replaces the current one, so include the entries from step 1. The user "
                + "approves it in the setup page. Without propose_connection, give the user the lists to paste into "
                + "the setup page.\n"
                + "Masks work by column name only. For credentials of other systems, also suggest a database account "
                + "without SELECT on those tables.";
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
