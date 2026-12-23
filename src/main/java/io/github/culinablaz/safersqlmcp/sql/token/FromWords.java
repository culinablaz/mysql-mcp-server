package io.github.culinablaz.safersqlmcp.sql.token;

import java.util.List;
import java.util.Set;

/**
 * Tells a {@code FROM} clause from the other places SQL writes the word: {@code EXTRACT(year FROM d)},
 * {@code TRIM(LEADING 'x' FROM s)}, {@code SUBSTRING(s FROM 2)}, {@code OVERLAY(s PLACING 'x' FROM 1)} and
 * {@code a IS [NOT] DISTINCT FROM b}. What follows those is an expression, not a table.
 */
final class FromWords {

    /** Built-in functions whose arguments may hold FROM. Their names are keywords there, never quoted. */
    private static final Set<String> FUNCTIONS = Set.of("EXTRACT", "TRIM", "SUBSTRING", "SUBSTR", "MID", "OVERLAY");

    private FromWords() {
    }

    /** Whether the token at {@code i} is a FROM that starts a list of tables. */
    static boolean isClause(List<Token> tokens, int i) {
        return tokens.get(i).isWord("FROM") && !afterIsDistinct(tokens, i) && !inFunction(tokens, i);
    }

    private static boolean afterIsDistinct(List<Token> tokens, int i) {
        if (i < 2 || !tokens.get(i - 1).isWord("DISTINCT")) {
            return false;
        }
        int is = tokens.get(i - 2).isWord("NOT") ? i - 3 : i - 2;
        return is > 0 && tokens.get(is).isWord("IS") && !tokens.get(is - 1).is(TokenType.DOT);
    }

    /** Whether the parenthesis around {@code i} is such a function's, with no query of its own before {@code i}. */
    private static boolean inFunction(List<Token> tokens, int i) {
        int depth = 0;
        for (int j = i - 1; j > 0; j--) {
            Token t = tokens.get(j);
            if (t.is(TokenType.RPAREN)) {
                depth++;
            } else if (t.is(TokenType.LPAREN) && depth-- == 0) {
                Token name = tokens.get(j - 1);
                return name.is(TokenType.WORD) && FUNCTIONS.contains(name.upper())
                        && !(j > 1 && tokens.get(j - 2).is(TokenType.DOT));
            } else if (depth == 0 && t.isWord("SELECT")) {
                return false;
            }
        }
        return false;
    }
}
