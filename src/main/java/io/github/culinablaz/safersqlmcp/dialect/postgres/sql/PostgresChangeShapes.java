package io.github.culinablaz.safersqlmcp.dialect.postgres.sql;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.token.InsertValues;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * Cuts the {@link ChangeShape} of a PostgreSQL write from its tokens: for an UPDATE or DELETE of one table, its
 * WITH clause, table reference and WHERE. {@code UPDATE ... FROM}, {@code DELETE ... USING},
 * {@code INSERT ... ON CONFLICT ... DO UPDATE} and CALL get {@link ChangeShape.Kind#OTHER}.
 */
final class PostgresChangeShapes {

    private PostgresChangeShapes() {
    }

    static ChangeShape of(Classification c) {
        if (c.targets().size() != 1) {
            return ChangeShape.OTHER;
        }
        TableRef target = c.targets().iterator().next();
        List<Token> tokens;
        try {
            tokens = PostgresLexer.tokenize(c.sql());
        } catch (SqlRejectedException e) {
            return ChangeShape.OTHER;
        }
        String sql = c.sql();
        int verb = firstAtDepthZero(tokens, 0, Set.of("INSERT", "UPDATE", "DELETE"));
        if (verb < 0) {
            return ChangeShape.OTHER;
        }
        String prefix = sql.substring(0, tokens.get(verb).start()).strip();
        return switch (c.kind()) {
            case INSERT -> conflictUpdates(tokens, verb) ? ChangeShape.OTHER
                    : new ChangeShape(ChangeShape.Kind.INSERT, target, null, InsertValues.read(sql, tokens, verb));
            case UPDATE -> update(sql, tokens, verb, prefix, target);
            case DELETE -> delete(sql, tokens, verb, prefix, target);
            default -> ChangeShape.OTHER;
        };
    }

    /** {@code UPDATE [ONLY] t [[AS] a] SET ... [WHERE ...]}, without FROM. */
    private static ChangeShape update(String sql, List<Token> tokens, int verb, String prefix, TableRef target) {
        int from = verb + 1;
        int set = firstAtDepthZero(tokens, from, Set.of("SET"));
        if (set <= from || hasComma(tokens, from, set) || firstAtDepthZero(tokens, set + 1, Set.of("FROM")) >= 0) {
            return ChangeShape.OTHER;
        }
        int where = firstAtDepthZero(tokens, set + 1, Set.of("WHERE"));
        return new ChangeShape(ChangeShape.Kind.UPDATE, target, select(sql, tokens, prefix, from, set, where));
    }

    /** The columns an UPDATE sets, {@code (a, b) = ...} included, as PostgreSQL folds them. */
    static Set<String> setColumns(Classification c) {
        List<Token> tokens;
        try {
            tokens = PostgresLexer.tokenize(c.sql());
        } catch (SqlRejectedException e) {
            return Set.of();
        }
        int verb = firstAtDepthZero(tokens, 0, Set.of("UPDATE"));
        int set = verb < 0 ? -1 : firstAtDepthZero(tokens, verb + 1, Set.of("SET"));
        if (set < 0) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        int depth = 0;
        boolean target = true;
        for (int i = set + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.is(TokenType.COMMA)) {
                target = true;
            } else if (depth == 0 && t.isOperator("=")) {
                target = false;
            } else if (depth == 0 && (t.isWord("FROM") && !tokens.get(i - 1).isWord("DISTINCT") || t.isWord("WHERE"))
                    && !tokens.get(i - 1).is(TokenType.DOT)) {
                break;
            } else if (target && (t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.WORD))) {
                out.add(t.is(TokenType.QUOTED_IDENT) ? t.name() : t.text().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** {@code DELETE FROM [ONLY] t [[AS] a] [WHERE ...]}, without USING. */
    private static ChangeShape delete(String sql, List<Token> tokens, int verb, String prefix, TableRef target) {
        if (verb + 1 >= tokens.size() || !tokens.get(verb + 1).isWord("FROM")) {
            return ChangeShape.OTHER;
        }
        int from = verb + 2;
        if (firstAtDepthZero(tokens, from, Set.of("USING")) >= 0) {
            return ChangeShape.OTHER;
        }
        int where = firstAtDepthZero(tokens, from, Set.of("WHERE"));
        int tableEnd = where >= 0 ? where : tokens.size();
        if (tableEnd <= from || hasComma(tokens, from, tableEnd)) {
            return ChangeShape.OTHER;
        }
        return new ChangeShape(ChangeShape.Kind.DELETE, target, select(sql, tokens, prefix, from, tableEnd, where));
    }

    /** {@code [WITH ...] SELECT * FROM <table reference> [WHERE ...]}. */
    private static String select(String sql, List<Token> tokens, String prefix, int tableStart, int tableEnd,
            int where) {
        StringBuilder s = new StringBuilder();
        if (!prefix.isEmpty()) {
            s.append(prefix).append(' ');
        }
        s.append("SELECT * FROM ").append(sql, tokens.get(tableStart).start(), tokens.get(tableEnd - 1).end());
        if (where >= 0) {
            s.append(' ').append(sql, tokens.get(where).start(), tokens.get(tokens.size() - 1).end());
        }
        return s.toString();
    }

    /** {@code ON CONFLICT ... DO UPDATE}: it changes rows that are there already. */
    private static boolean conflictUpdates(List<Token> tokens, int from) {
        for (int i = from + 1; i < tokens.size(); i++) {
            if (tokens.get(i).isWord("UPDATE") && tokens.get(i - 1).isWord("DO")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasComma(List<Token> tokens, int from, int to) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.is(TokenType.COMMA)) {
                return true;
            }
        }
        return false;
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
            } else if (i >= from && depth == 0 && t.is(TokenType.WORD) && words.contains(t.upper())
                    && !(i > 0 && tokens.get(i - 1).is(TokenType.DOT))) {
                return i;
            }
        }
        return -1;
    }
}
