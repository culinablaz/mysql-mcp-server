package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;


/**
 * Where the rows of a write are, so the user can be shown what it would change before it runs.
 *
 * <p>For a single-table UPDATE or DELETE, {@link #rowsSql} selects the rows the statement would
 * touch. It is cut from the statement's own text (its WITH clause, table reference, WHERE, ORDER BY
 * and LIMIT), not rebuilt from a parse tree, so the condition is exactly the one the server runs.
 * Multi-table forms, REPLACE, {@code INSERT ... ON DUPLICATE KEY UPDATE} and CALL get
 * {@link Kind#OTHER}: their rows are not shown, only how many change.
 *
 * @param kind what the statement does to rows
 * @param target the one table it changes, or {@code null} for {@link Kind#OTHER}
 * @param rowsSql for UPDATE and DELETE, a SELECT of the rows it would touch; otherwise {@code null}
 */
public record ChangeShape(Kind kind, TableRef target, String rowsSql) {

    /** What a write does to rows, as far as a preview can show it. */
    public enum Kind { UPDATE, DELETE, INSERT, OTHER }

    private static final ChangeShape OTHER = new ChangeShape(Kind.OTHER, null, null);
    private static final Set<String> UPDATE_MODIFIERS = Set.of("LOW_PRIORITY", "IGNORE");
    private static final Set<String> DELETE_MODIFIERS = Set.of("LOW_PRIORITY", "QUICK", "IGNORE");
    private static final Set<String> TAIL_START = Set.of("WHERE", "ORDER", "LIMIT");
    private static final Set<String> MULTI_TABLE = Set.of("JOIN", "STRAIGHT_JOIN", "USING");

    /** Works out the shape of a classified INSERT, REPLACE, UPDATE, DELETE or CALL. */
    public static ChangeShape of(Classification c) {
        if (c.targets().size() != 1) {
            return OTHER;
        }
        TableRef target = c.targets().iterator().next();
        List<Token> tokens;
        try {
            tokens = SqlLexer.tokenize(c.sql(), true);
        } catch (SqlRejectedException e) {
            return OTHER;
        }
        String sql = c.sql();
        int verb = firstAtDepthZero(tokens, 0, Set.of("INSERT", "REPLACE", "UPDATE", "DELETE"));
        if (verb < 0) {
            return OTHER;
        }
        String prefix = sql.substring(0, tokens.get(verb).start()).strip();
        return switch (c.kind()) {
            case INSERT -> hasDuplicateKeyClause(tokens, verb) ? OTHER : new ChangeShape(Kind.INSERT, target, null);
            case UPDATE -> update(sql, tokens, verb, prefix, target);
            case DELETE -> delete(sql, tokens, verb, prefix, target);
            default -> OTHER;
        };
    }

    /**
     * Whether an UPDATE or DELETE has its own WHERE clause (outside parentheses) with a subquery in
     * it, as in {@code WHERE id IN (SELECT ...)}. {@code sql_safe_updates} refuses those even when
     * the key is compared, though they cannot be the forgotten-WHERE mistake it is there to catch.
     */
    public static boolean whereHasSubquery(Classification c) {
        if (c.kind() != StatementKind.UPDATE && c.kind() != StatementKind.DELETE) {
            return false;
        }
        List<Token> tokens;
        try {
            tokens = SqlLexer.tokenize(c.sql(), true);
        } catch (SqlRejectedException e) {
            return false;
        }
        int verb = firstAtDepthZero(tokens, 0, Set.of("UPDATE", "DELETE"));
        int where = verb < 0 ? -1 : firstAtDepthZero(tokens, verb + 1, Set.of("WHERE"));
        if (where <= verb) {
            return false;
        }
        for (int i = where + 1; i < tokens.size(); i++) {
            if (tokens.get(i).isWord("SELECT") && tokens.get(i - 1).is(TokenType.LPAREN)) {
                return true;
            }
        }
        return false;
    }

    /** The columns an UPDATE sets, in lower case and without their table. */
    public static Set<String> setColumns(Classification c) {
        List<Token> tokens;
        try {
            tokens = SqlLexer.tokenize(c.sql(), true);
        } catch (SqlRejectedException e) {
            return Set.of();
        }
        int verb = firstAtDepthZero(tokens, 0, Set.of("UPDATE"));
        int set = verb < 0 ? -1 : firstAtDepthZero(tokens, verb + 1, Set.of("SET"));
        Set<String> out = new HashSet<>();
        int depth = 0;
        boolean target = true;
        for (int i = set + 1; set >= 0 && i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.is(TokenType.COMMA)) {
                target = true;
            } else if (depth == 0 && target && t.isOperator("=")) {
                out.add(TableRef.unquote(tokens.get(i - 1)).toLowerCase(Locale.ROOT));
                target = false;
            } else if (depth == 0 && t.is(TokenType.WORD) && TAIL_START.contains(t.upper())
                    && !tokens.get(i - 1).is(TokenType.DOT)) {
                break;
            }
        }
        return out;
    }

    private static ChangeShape update(String sql, List<Token> tokens, int verb, String prefix, TableRef target) {
        int from = skipWords(tokens, verb + 1, UPDATE_MODIFIERS);
        int set = firstAtDepthZero(tokens, from, Set.of("SET"));
        if (set <= from || isMultiTable(tokens, from, set)) {
            return OTHER;
        }
        int tail = firstAtDepthZero(tokens, set + 1, TAIL_START);
        return new ChangeShape(Kind.UPDATE, target, select(sql, tokens, prefix, from, set, tail));
    }

    private static ChangeShape delete(String sql, List<Token> tokens, int verb, String prefix, TableRef target) {
        int fromWord = skipWords(tokens, verb + 1, DELETE_MODIFIERS);
        if (fromWord >= tokens.size() || !tokens.get(fromWord).isWord("FROM")) {
            // DELETE t1, t2 FROM ...: the multi-table form.
            return OTHER;
        }
        int from = fromWord + 1;
        int tail = firstAtDepthZero(tokens, from, TAIL_START);
        int tableEnd = tail >= 0 ? tail : endOfStatement(tokens, from);
        if (tableEnd <= from || isMultiTable(tokens, from, tableEnd)) {
            return OTHER;
        }
        return new ChangeShape(Kind.DELETE, target, select(sql, tokens, prefix, from, tableEnd, tail));
    }

    /** {@code [WITH ...] SELECT * FROM <table reference> [WHERE ...] [ORDER BY ...] [LIMIT ...]}. */
    private static String select(String sql, List<Token> tokens, String prefix, int tableStart, int tableEnd,
            int tail) {
        StringBuilder s = new StringBuilder();
        if (!prefix.isEmpty()) {
            s.append(prefix).append(' ');
        }
        s.append("SELECT * FROM ").append(sql, tokens.get(tableStart).start(), tokens.get(tableEnd - 1).end());
        if (tail >= 0) {
            int end = endOfStatement(tokens, tail);
            s.append(' ').append(sql, tokens.get(tail).start(), tokens.get(end - 1).end());
        }
        return s.toString();
    }

    /** Index after the last token of the statement proper: before a MariaDB RETURNING clause. */
    private static int endOfStatement(List<Token> tokens, int from) {
        int returning = firstAtDepthZero(tokens, from, Set.of("RETURNING"));
        return returning >= 0 ? returning : tokens.size();
    }

    private static boolean isMultiTable(List<Token> tokens, int from, int to) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && (t.is(TokenType.COMMA)
                    || (t.is(TokenType.WORD) && MULTI_TABLE.contains(t.upper())))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDuplicateKeyClause(List<Token> tokens, int from) {
        for (int i = firstAtDepthZero(tokens, from, Set.of("ON")); i >= 0 && i + 1 < tokens.size();
                i = firstAtDepthZero(tokens, i + 1, Set.of("ON"))) {
            if (tokens.get(i + 1).isWord("DUPLICATE")) {
                return true;
            }
        }
        return false;
    }

    private static int skipWords(List<Token> tokens, int from, Set<String> words) {
        int i = from;
        while (i < tokens.size() && tokens.get(i).is(TokenType.WORD) && words.contains(tokens.get(i).upper())) {
            i++;
        }
        return i;
    }

    /** The first unquoted word in {@code words} outside parentheses, at or after {@code from}; -1 if none. */
    private static int firstAtDepthZero(List<Token> tokens, int from, Set<String> words) {
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (i >= from && depth == 0 && t.is(TokenType.WORD) && words.contains(t.upper())) {
                return i;
            }
        }
        return -1;
    }
}
