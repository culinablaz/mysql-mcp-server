package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.Locale;


/**
 * One lexical token.
 *
 * @param type token kind
 * @param text the exact source text of the token
 * @param start offset of the first character in the statement
 * @param end offset after the last character
 * @param spaceBefore whether whitespace or a comment separates it from the previous token
 */
public record Token(TokenType type, String text, int start, int end, boolean spaceBefore) {

    /** True for an unquoted word equal to {@code word}, ignoring case. */
    public boolean isWord(String word) {
        return type == TokenType.WORD && text.equalsIgnoreCase(word);
    }

    public boolean is(TokenType t) {
        return type == t;
    }

    public boolean isOperator(String op) {
        return type == TokenType.OPERATOR && text.equals(op);
    }

    public String upper() {
        return text.toUpperCase(Locale.ROOT);
    }

    /** True for string-like literals whose content is data. */
    public boolean isLiteralText() {
        return type == TokenType.STRING || type == TokenType.DQ_STRING || type == TokenType.HEX_BIT_LITERAL;
    }
}
