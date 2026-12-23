package io.github.culinablaz.safersqlmcp.sql.token;

import java.util.List;

import io.github.culinablaz.safersqlmcp.approval.TextDirection;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;

/** Refuses invisible characters that would make a statement read as another one. */
public final class HiddenCharacters {

    private HiddenCharacters() {
    }

    /**
     * Characters that reorder the text around them belong in data; anywhere else they only disguise the SQL.
     *
     * @param tokens the tokens of {@code sql}, without its comments
     */
    public static void check(String sql, List<Token> tokens) throws SqlRejectedException {
        int from = 0;
        for (int i = 0; i <= tokens.size(); i++) {
            Token t = i < tokens.size() ? tokens.get(i) : null;
            if (t != null && !t.is(TokenType.STRING) && !t.is(TokenType.DQ_STRING)) {
                continue;
            }
            for (int j = from; j < (t == null ? sql.length() : t.start()); j++) {
                if (TextDirection.isControl(sql.charAt(j))) {
                    throw new SqlRejectedException(String.format("The SQL contains the invisible character U+%04X, which "
                            + "changes the direction of text, outside a string literal. Remove it.", (int) sql.charAt(j)));
                }
            }
            from = t == null ? from : t.end();
        }
    }
}
