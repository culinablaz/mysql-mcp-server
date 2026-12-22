package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.culinablaz.mysqlmcp.approval.TextDirection;


/**
 * A tokenizer that follows MySQL's own lexing rules for comments, quotes and escapes.
 *
 * <p>The statement policy cannot rely on JSqlParser to find comment and string boundaries,
 * because the two disagree with MySQL in ways that matter: JSqlParser skips versioned comments
 * ({@code /*! ... *}{@code /}) that MySQL executes, and it treats {@code --x} as a comment where
 * MySQL sees two minus signs. This lexer decides what is code and what is data the way MySQL
 * does, and rejects the constructs that would let a statement look different to the policy than
 * to the server.
 *
 * <p>Backslash escapes in strings depend on the server's {@code NO_BACKSLASH_ESCAPES} mode,
 * which is why {@link StatementClassifier} lexes every statement twice and requires the results
 * to agree.
 */
public final class SqlLexer {

    private static final String[] MULTI_CHAR_OPERATORS = {
        "<=>", "->>", "<=", ">=", "<>", "!=", "<<", ">>", "&&", "||", ":=", "->"
    };
    private static final String SINGLE_CHAR_OPERATORS = "=<>!~^&|+-*/%:";

    private final String sql;
    private final boolean backslashEscapes;
    private final int length;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private boolean gap = true;

    private SqlLexer(String sql, boolean backslashEscapes) {
        this.sql = sql;
        this.backslashEscapes = backslashEscapes;
        this.length = sql.length();
    }

    /**
     * Splits {@code sql} into tokens.
     *
     * @param backslashEscapes whether a backslash escapes the next character inside string
     *     literals (MySQL's default; off under {@code NO_BACKSLASH_ESCAPES})
     * @throws SqlRejectedException for versioned comments, optimizer hints that do more than steer
     *     the plan, unterminated quotes or comments, text direction characters outside strings, NUL or stray control characters, and unpaired
     *     surrogates
     */
    public static List<Token> tokenize(String sql, boolean backslashEscapes) throws SqlRejectedException {
        checkCharacters(sql);
        List<Token> tokens = new SqlLexer(sql, backslashEscapes).run();
        checkTextDirection(sql, tokens);
        return tokens;
    }

    /** Characters that reorder the text around them belong in data; anywhere else they only disguise the SQL. */
    private static void checkTextDirection(String sql, List<Token> tokens) throws SqlRejectedException {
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

    private static void checkCharacters(String sql) throws SqlRejectedException {
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == 0) {
                throw new SqlRejectedException("The SQL contains a NUL character.");
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= sql.length() || !Character.isLowSurrogate(sql.charAt(i + 1))) {
                    throw new SqlRejectedException("The SQL contains an invalid Unicode character (unpaired surrogate).");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new SqlRejectedException("The SQL contains an invalid Unicode character (unpaired surrogate).");
            }
        }
    }

    private List<Token> run() throws SqlRejectedException {
        while (pos < length) {
            char c = sql.charAt(pos);
            if (isWhitespace(c)) {
                pos++;
                gap = true;
                continue;
            }
            if (c == '#') {
                skipToLineEnd();
                continue;
            }
            if (c == '-' && charAt(pos + 1) == '-' && dashDashStartsComment(pos + 2)) {
                skipToLineEnd();
                continue;
            }
            if (c == '/' && charAt(pos + 1) == '*') {
                skipBlockComment();
                continue;
            }
            if (isControl(c)) {
                throw new SqlRejectedException(String.format(
                        "The SQL contains control character U+%04X outside a string literal.", (int) c));
            }

            int start = pos;
            TokenType type;
            if (c == '\'') {
                pos = scanQuoted(pos, '\'', backslashEscapes, "string literal");
                type = TokenType.STRING;
            } else if (c == '"') {
                pos = scanQuoted(pos, '"', backslashEscapes, "double-quoted string");
                type = TokenType.DQ_STRING;
            } else if (c == '`') {
                pos = scanQuoted(pos, '`', false, "quoted identifier");
                type = TokenType.QUOTED_IDENT;
            } else if ((c == 'N' || c == 'n') && charAt(pos + 1) == '\'') {
                pos = scanQuoted(pos + 1, '\'', backslashEscapes, "string literal");
                type = TokenType.STRING;
            } else if ((c == 'X' || c == 'x' || c == 'B' || c == 'b') && charAt(pos + 1) == '\'') {
                pos = scanUntilQuote(pos + 1);
                type = TokenType.HEX_BIT_LITERAL;
            } else if (c == '@') {
                type = scanVariable();
            } else if (isDigit(c) || (c == '.' && isDigit(charAt(pos + 1)) && !followsIdentifier())) {
                type = scanNumberOrWord();
            } else if (isIdentChar(c)) {
                pos = scanIdentifierChars(pos);
                type = TokenType.WORD;
            } else if (c == '(') {
                pos++;
                type = TokenType.LPAREN;
            } else if (c == ')') {
                pos++;
                type = TokenType.RPAREN;
            } else if (c == ',') {
                pos++;
                type = TokenType.COMMA;
            } else if (c == '.') {
                pos++;
                type = TokenType.DOT;
            } else if (c == ';') {
                pos++;
                type = TokenType.SEMICOLON;
            } else {
                String op = matchOperator();
                if (op != null) {
                    pos += op.length();
                    type = TokenType.OPERATOR;
                } else {
                    pos++;
                    type = TokenType.OTHER;
                }
            }
            tokens.add(new Token(type, sql.substring(start, pos), start, pos, gap));
            gap = false;
        }
        return tokens;
    }

    private void skipToLineEnd() {
        int nl = sql.indexOf('\n', pos);
        pos = nl < 0 ? length : nl + 1;
        gap = true;
    }

    private void skipBlockComment() throws SqlRejectedException {
        char third = charAt(pos + 2);
        if (third == '!') {
            throw new SqlRejectedException("Versioned comments (/*! ... */) are not allowed: MySQL runs the SQL "
                    + "inside them. Remove the comment.");
        }
        if (third == '+') {
            int close = sql.indexOf("*/", pos + 3);
            if (close < 0) {
                throw new SqlRejectedException("The SQL has an unterminated /*+ comment.");
            }
            checkOptimizerHints(sql.substring(pos + 3, close));
        }
        if ((third == 'M' || third == 'm') && charAt(pos + 3) == '!') {
            throw new SqlRejectedException("Executable comments (/*M! ... */) are not allowed. Remove the comment.");
        }
        int end = sql.indexOf("*/", pos + 2);
        if (end < 0) {
            throw new SqlRejectedException("The SQL has an unterminated /* comment.");
        }
        pos = end + 2;
        gap = true;
    }

    /**
     * Optimizer hints that only steer the plan: join order, join methods, index choice, subquery
     * strategies. Hints that change limits or session state ({@code MAX_EXECUTION_TIME},
     * {@code SET_VAR}, {@code RESOURCE_GROUP}) are not on the list. MariaDB before 12 reads
     * {@code /*+ ... *}{@code /} as a plain comment.
     */
    private static final Set<String> PLAN_HINTS = Set.of(
            "JOIN_FIXED_ORDER", "JOIN_ORDER", "JOIN_PREFIX", "JOIN_SUFFIX", "BKA", "NO_BKA", "BNL", "NO_BNL",
            "HASH_JOIN", "NO_HASH_JOIN", "MRR", "NO_MRR", "NO_ICP", "NO_RANGE_OPTIMIZATION", "SKIP_SCAN",
            "NO_SKIP_SCAN", "INDEX", "NO_INDEX", "GROUP_INDEX", "NO_GROUP_INDEX", "JOIN_INDEX", "NO_JOIN_INDEX",
            "ORDER_INDEX", "NO_ORDER_INDEX", "INDEX_MERGE", "NO_INDEX_MERGE", "MERGE", "NO_MERGE", "SEMIJOIN",
            "NO_SEMIJOIN", "SUBQUERY", "DERIVED_CONDITION_PUSHDOWN", "NO_DERIVED_CONDITION_PUSHDOWN", "QB_NAME");
    private static final Pattern HINT =
            Pattern.compile("\\s*([A-Za-z_]+)\\s*\\(([A-Za-z0-9_@$.,`\\s]*)\\)\\s*");

    /** Accepts a hint comment only when every hint in it is a plan hint with plain name arguments. */
    private static void checkOptimizerHints(String body) throws SqlRejectedException {
        Matcher m = HINT.matcher(body);
        int at = 0;
        while (at < body.length() && m.find(at) && m.start() == at) {
            String name = m.group(1).toUpperCase(Locale.ROOT);
            if (!PLAN_HINTS.contains(name)) {
                throw new SqlRejectedException("The optimizer hint " + name + " is not allowed: only hints that "
                        + "steer the plan (join order, join method, index choice) are, not ones that change time "
                        + "limits or session variables. Remove it.");
            }
            at = m.end();
        }
        if (at == 0 || at < body.length()) {
            throw new SqlRejectedException("This optimizer hint comment could not be read. Write hints as "
                    + "/*+ NAME(args) */ with plain names as arguments, or remove it.");
        }
    }

    /** MySQL only treats {@code --} as a comment when a space, control character or the end follows. */
    private boolean dashDashStartsComment(int at) {
        return at >= length || isWhitespace(sql.charAt(at)) || isControl(sql.charAt(at));
    }

    private int scanQuoted(int openAt, char quote, boolean backslash, String what) throws SqlRejectedException {
        int i = openAt + 1;
        while (i < length) {
            char ch = sql.charAt(i);
            if (backslash && ch == '\\') {
                i += 2;
                continue;
            }
            if (ch == quote) {
                if (i + 1 < length && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        throw new SqlRejectedException("The SQL has an unterminated " + what + ".");
    }

    /** Hex and bit literals have no escapes: they end at the next quote. */
    private int scanUntilQuote(int openAt) throws SqlRejectedException {
        int close = sql.indexOf('\'', openAt + 1);
        if (close < 0) {
            throw new SqlRejectedException("The SQL has an unterminated hex or bit literal.");
        }
        return close + 1;
    }

    private TokenType scanVariable() throws SqlRejectedException {
        char next = charAt(pos + 1);
        if (next == '@') {
            int i = pos + 2;
            while (i < length && (isIdentChar(sql.charAt(i)) || sql.charAt(i) == '.')) {
                i++;
            }
            pos = i;
            return TokenType.SYSTEM_VAR;
        }
        if (next == '\'' || next == '"') {
            pos = scanQuoted(pos + 1, next, backslashEscapes, "quoted variable name");
            return TokenType.USER_VAR;
        }
        if (next == '`') {
            pos = scanQuoted(pos + 1, '`', false, "quoted variable name");
            return TokenType.USER_VAR;
        }
        int i = pos + 1;
        while (i < length && (isIdentChar(sql.charAt(i)) || sql.charAt(i) == '.')) {
            i++;
        }
        if (i == pos + 1) {
            pos++;
            return TokenType.OTHER;
        }
        pos = i;
        return TokenType.USER_VAR;
    }

    /**
     * Numbers, and identifiers that start with digits ({@code 1abc} is a valid MySQL
     * identifier). Only the boundaries matter here: no keyword starts with a digit.
     */
    private TokenType scanNumberOrWord() {
        int i = pos;
        boolean plainDigits = true;
        char c = sql.charAt(i);
        char x = charAt(i + 1);
        if (c == '0' && (x == 'x' || x == 'X') && isHexDigit(charAt(i + 2))) {
            i += 2;
            while (i < length && isHexDigit(sql.charAt(i))) {
                i++;
            }
        } else if (c == '0' && (x == 'b' || x == 'B') && (charAt(i + 2) == '0' || charAt(i + 2) == '1')) {
            i += 2;
            while (i < length && (sql.charAt(i) == '0' || sql.charAt(i) == '1')) {
                i++;
            }
        } else {
            while (i < length && isDigit(sql.charAt(i))) {
                i++;
            }
            if (i < length && sql.charAt(i) == '.') {
                plainDigits = false;
                i++;
                while (i < length && isDigit(sql.charAt(i))) {
                    i++;
                }
            }
            if (i < length && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
                int k = i + 1;
                if (k < length && (sql.charAt(k) == '+' || sql.charAt(k) == '-')) {
                    k++;
                }
                if (k < length && isDigit(sql.charAt(k))) {
                    plainDigits = false;
                    i = k;
                    while (i < length && isDigit(sql.charAt(i))) {
                        i++;
                    }
                }
            }
        }
        if (plainDigits && i < length && isIdentChar(sql.charAt(i))) {
            pos = scanIdentifierChars(i);
            return TokenType.WORD;
        }
        pos = i;
        return TokenType.NUMBER;
    }

    private int scanIdentifierChars(int from) {
        int i = from;
        while (i < length && isIdentChar(sql.charAt(i))) {
            i++;
        }
        return i;
    }

    private boolean followsIdentifier() {
        if (gap || tokens.isEmpty()) {
            return false;
        }
        TokenType prev = tokens.get(tokens.size() - 1).type();
        return prev == TokenType.WORD || prev == TokenType.QUOTED_IDENT;
    }

    private String matchOperator() {
        for (String op : MULTI_CHAR_OPERATORS) {
            if (sql.startsWith(op, pos)) {
                return op;
            }
        }
        char c = sql.charAt(pos);
        return SINGLE_CHAR_OPERATORS.indexOf(c) >= 0 ? String.valueOf(c) : null;
    }

    private char charAt(int i) {
        return i < length ? sql.charAt(i) : '\0';
    }

    static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B;
    }

    static boolean isControl(char c) {
        return c < 0x20 || c == 0x7F;
    }

    static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** MySQL identifier characters: ASCII letters, digits, {@code _}, {@code $}, and anything from U+0080. */
    static boolean isIdentChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || isDigit(c) || c == '_' || c == '$' || c >= 0x80;
    }
}
