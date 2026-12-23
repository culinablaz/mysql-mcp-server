package io.github.culinablaz.safersqlmcp.sql;

import java.util.List;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * The one column an ALTER TABLE adds or drops, so the user can be asked in words. Only for a statement that does
 * nothing else: any other ALTER TABLE has none, and is described by its own text.
 *
 * @param drops whether the column is dropped; otherwise it is added
 * @param column the column's name, without quotes
 */
public record ColumnChange(boolean drops, String column) {

    /** Words after ADD or DROP that name something other than a column. */
    private static final Set<String> NOT_A_COLUMN = Set.of("INDEX", "KEY", "PRIMARY", "FOREIGN", "UNIQUE", "FULLTEXT",
            "SPATIAL", "VECTOR", "CONSTRAINT", "CHECK", "PARTITION", "PERIOD", "SYSTEM", "EXCLUDE", "EXPRESSION");

    /** Reads an ALTER TABLE from its tokens, or returns {@code null} when it does anything but add or drop one column. */
    public static ColumnChange read(List<Token> tokens) {
        int action = afterTableName(tokens);
        if (action < 0 || !(tokens.get(action).isWord("ADD") || tokens.get(action).isWord("DROP"))) {
            return null;
        }
        int depth = 0;
        for (Token t : tokens.subList(action, tokens.size())) {
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && (t.is(TokenType.COMMA) || t.isWord("PARTITION") || t.isWord("PARTITIONING"))) {
                return null; // another action follows
            }
        }
        boolean drops = tokens.get(action).isWord("DROP");
        int i = action + 1;
        boolean named = i < tokens.size() && tokens.get(i).isWord("COLUMN");
        if (named) {
            i++;
        }
        if (i < tokens.size() && tokens.get(i).isWord("IF")) {
            i += drops ? 2 : 3; // IF EXISTS, IF NOT EXISTS
        }
        if (i >= tokens.size()) {
            return null;
        }
        Token column = tokens.get(i);
        boolean name = column.is(TokenType.QUOTED_IDENT)
                || column.is(TokenType.WORD) && (named || !NOT_A_COLUMN.contains(column.upper()));
        // DROP takes nothing after the name; ADD takes the column's definition.
        boolean ends = i == tokens.size() - 1;
        return name && ends == drops ? new ColumnChange(drops, column.name()) : null;
    }

    /** Where the first action of {@code ALTER TABLE [IF EXISTS] [ONLY] name} starts, or -1. */
    private static int afterTableName(List<Token> tokens) {
        int i = 0;
        while (i < tokens.size() && !tokens.get(i).isWord("TABLE")) {
            i++;
        }
        i++;
        if (i < tokens.size() && tokens.get(i).isWord("IF")) {
            i += 2;
        }
        if (i < tokens.size() && tokens.get(i).isWord("ONLY")) {
            i++;
        }
        i++;
        while (i < tokens.size() && tokens.get(i).is(TokenType.DOT)) {
            i += 2;
        }
        return i < tokens.size() ? i : -1;
    }
}
