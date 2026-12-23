package io.github.culinablaz.safersqlmcp.dialect.postgres.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.token.HiddenCharacters;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * Splits a statement into tokens the way PostgreSQL does, with {@code standard_conforming_strings} on (the
 * session reset sets it, and statements cannot change it):
 * <ul>
 *   <li>{@code -- ...} to the end of the line, and {@code /* ... *}{@code /} comments, which nest;</li>
 *   <li>{@code 'text'} with {@code ''} for a quote and no backslash escapes; {@code E'text'} with backslash
 *       escapes; {@code N'text'} and {@code U&'text'}; {@code B'101'} and {@code X'0F'};</li>
 *   <li>{@code $$text$$} and {@code $tag$text$tag$} dollar quoting;</li>
 *   <li>{@code "name"} with {@code ""} for a quote, as a {@link TokenType#QUOTED_IDENT};</li>
 *   <li>operators as PostgreSQL reads them: a run of operator characters that ends where a comment starts, and
 *       {@code ::} casts.</li>
 * </ul>
 * Anything it is unsure of is refused: Unicode escapes in names ({@code U&"name"}), {@code $1} parameters, an unterminated quote
 * or comment, and characters PostgreSQL does not accept outside a string.
 */
public final class PostgresLexer {

    private static final String OPERATOR_CHARS = "+-*/<>=~!@#%^&|`?";

    private final String sql;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private boolean space;

    private PostgresLexer(String sql) {
        this.sql = sql;
    }

    /** The statement's tokens, without comments and whitespace. */
    public static List<Token> tokenize(String sql) throws SqlRejectedException {
        PostgresLexer lexer = new PostgresLexer(sql);
        lexer.run();
        HiddenCharacters.check(sql, lexer.tokens);
        return List.copyOf(lexer.tokens);
    }

    private void run() throws SqlRejectedException {
        int n = sql.length();
        while (pos < n) {
            char c = sql.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
                space = true;
            } else if (c == '-' && peek(1) == '-') {
                skipLineComment();
            } else if (c == '/' && peek(1) == '*') {
                skipBlockComment();
            } else if (c == '\'') {
                quoted(pos, pos, '\'', false, TokenType.STRING);
            } else if ((c == 'E' || c == 'e') && peek(1) == '\'') {
                quoted(pos, pos + 1, '\'', true, TokenType.STRING);
            } else if ((c == 'N' || c == 'n') && peek(1) == '\'') {
                quoted(pos, pos + 1, '\'', false, TokenType.STRING);
            } else if ((c == 'B' || c == 'b' || c == 'X' || c == 'x') && peek(1) == '\'') {
                quoted(pos, pos + 1, '\'', false, TokenType.HEX_BIT_LITERAL);
            } else if ((c == 'U' || c == 'u') && peek(1) == '&' && peek(2) == '\'') {
                quoted(pos, pos + 2, '\'', false, TokenType.STRING);
            } else if ((c == 'U' || c == 'u') && peek(1) == '&' && peek(2) == '"') {
                throw new SqlRejectedException("Unicode escapes in names (U&\"...\") are not supported: write the "
                        + "characters themselves.");
            } else if (c == '"') {
                quotedName();
            } else if (c == '$') {
                dollar();
            } else if (isWordStart(c)) {
                word();
            } else if (Character.isDigit(c) || (c == '.' && Character.isDigit(peek(1)) && !afterName())) {
                number();
            } else if (c == '(') {
                add(TokenType.LPAREN, pos, pos + 1);
            } else if (c == ')') {
                add(TokenType.RPAREN, pos, pos + 1);
            } else if (c == ',') {
                add(TokenType.COMMA, pos, pos + 1);
            } else if (c == '.') {
                add(TokenType.DOT, pos, pos + 1);
            } else if (c == ';') {
                add(TokenType.SEMICOLON, pos, pos + 1);
            } else if (c == '[' || c == ']') {
                add(TokenType.OTHER, pos, pos + 1);
            } else if (c == ':') {
                add(TokenType.OPERATOR, pos, peek(1) == ':' ? pos + 2 : pos + 1);
            } else if (OPERATOR_CHARS.indexOf(c) >= 0) {
                operator();
            } else {
                throw new SqlRejectedException("The SQL contains the character '" + c + "' outside a string, which "
                        + "PostgreSQL does not accept there.");
            }
        }
    }

    private char peek(int ahead) {
        int i = pos + ahead;
        return i < sql.length() ? sql.charAt(i) : '\0';
    }

    private void add(TokenType type, int start, int end) {
        tokens.add(new Token(type, sql.substring(start, end), start, end, space));
        space = false;
        pos = end;
    }

    private boolean afterName() {
        if (tokens.isEmpty() || space) {
            return false;
        }
        Token last = tokens.get(tokens.size() - 1);
        return last.is(TokenType.WORD) || last.is(TokenType.QUOTED_IDENT) || last.is(TokenType.RPAREN);
    }

    private void skipLineComment() {
        int end = sql.indexOf('\n', pos);
        pos = end < 0 ? sql.length() : end + 1;
        space = true;
    }

    private void skipBlockComment() throws SqlRejectedException {
        int depth = 0;
        int i = pos;
        while (i < sql.length()) {
            if (sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (sql.startsWith("*/", i)) {
                depth--;
                i += 2;
                if (depth == 0) {
                    pos = i;
                    space = true;
                    return;
                }
            } else {
                i++;
            }
        }
        throw new SqlRejectedException("The SQL has a /* comment that is never closed.");
    }

    /** A {@code '...'} string from {@code quoteAt}; the token starts at {@code start} (the prefix letter). */
    private void quoted(int start, int quoteAt, char quote, boolean backslashEscapes, TokenType type)
            throws SqlRejectedException {
        int i = quoteAt + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (backslashEscapes && c == '\\') {
                i += 2;
            } else if (c == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i += 2;
                } else {
                    add(type, start, i + 1);
                    return;
                }
            } else {
                i++;
            }
        }
        throw new SqlRejectedException("The SQL has a string that is never closed.");
    }

    private void quotedName() throws SqlRejectedException {
        int start = pos;
        int i = pos + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == '"') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '"') {
                    i += 2;
                } else {
                    if (i == start + 1) {
                        throw new SqlRejectedException("The SQL has an empty quoted name (\"\").");
                    }
                    add(TokenType.QUOTED_IDENT, start, i + 1);
                    return;
                }
            } else {
                i++;
            }
        }
        throw new SqlRejectedException("The SQL has a quoted name that is never closed.");
    }

    /** {@code $tag$ ... $tag$}, or a refused {@code $1} parameter. */
    private void dollar() throws SqlRejectedException {
        int i = pos + 1;
        if (i < sql.length() && Character.isDigit(sql.charAt(i))) {
            throw new SqlRejectedException("Parameters such as $1 are not supported: write the values into the "
                    + "statement.");
        }
        while (i < sql.length() && isTagPart(sql.charAt(i))) {
            i++;
        }
        if (i >= sql.length() || sql.charAt(i) != '$') {
            throw new SqlRejectedException("The SQL has a '$' that does not start a dollar-quoted string.");
        }
        String tag = sql.substring(pos, i + 1);
        int close = sql.indexOf(tag, i + 1);
        if (close < 0) {
            throw new SqlRejectedException("The SQL has a dollar-quoted string (" + tag + ") that is never closed.");
        }
        add(TokenType.STRING, pos, close + tag.length());
    }

    private void word() {
        int i = pos + 1;
        while (i < sql.length() && isWordPart(sql.charAt(i))) {
            i++;
        }
        add(TokenType.WORD, pos, i);
    }

    private void number() {
        int i = pos;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_') {
                i++;
            } else if (c == '.' && !(i + 1 < sql.length() && sql.charAt(i + 1) == '.')) {
                i++;
            } else if ((c == '+' || c == '-') && i > pos && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E')
                    && !sql.substring(pos, i).toLowerCase(Locale.ROOT).startsWith("0x")) {
                i++;
            } else {
                break;
            }
        }
        add(TokenType.NUMBER, pos, i);
    }

    /** A run of operator characters, ended before {@code --} or {@code /*}, which start comments. */
    private void operator() {
        int i = pos;
        while (i < sql.length() && OPERATOR_CHARS.indexOf(sql.charAt(i)) >= 0) {
            if (i > pos && (sql.startsWith("--", i) || sql.startsWith("/*", i))) {
                break;
            }
            i++;
        }
        add(TokenType.OPERATOR, pos, i);
    }

    private static boolean isTagPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c >= 0x80;
    }

    private static boolean isWordStart(char c) {
        return Character.isLetter(c) || c == '_' || c >= 0x80;
    }

    private static boolean isWordPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c >= 0x80;
    }
}
