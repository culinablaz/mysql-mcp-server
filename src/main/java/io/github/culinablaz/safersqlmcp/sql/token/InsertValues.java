package io.github.culinablaz.safersqlmcp.sql.token;

import java.util.ArrayList;
import java.util.List;

import io.github.culinablaz.safersqlmcp.sql.ChangeShape;

/**
 * Reads the rows of an {@code INSERT ... VALUES} from its tokens, so that the new rows can be found again by a key
 * the statement itself gives. Only plain literals are kept: they are cut from the statement's own text.
 */
public final class InsertValues {

    private InsertValues() {
    }

    /**
     * @param sql the statement
     * @param tokens its tokens
     * @param verb where INSERT stands in them
     * @return the rows, or {@code null} when the statement has no VALUES list of its own
     */
    public static ChangeShape.Values read(String sql, List<Token> tokens, int verb) {
        int values = -1;
        int depth = 0;
        for (int i = verb + 1; i < tokens.size() && values < 0; i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && (t.isWord("SELECT") || t.isWord("SET") || t.isWord("WITH") || t.isWord("TABLE"))) {
                return null;
            } else if (depth == 0 && (t.isWord("VALUES") || t.isWord("VALUE"))
                    && (tokens.get(i - 1).is(TokenType.RPAREN) || i + 1 < tokens.size()
                            && tokens.get(i + 1).is(TokenType.LPAREN))) {
                values = i;
            }
        }
        if (values < 0) {
            return null;
        }
        List<String> columns = new ArrayList<>();
        int open = verb + 1;
        while (open < values && !tokens.get(open).is(TokenType.LPAREN)) {
            open++;
        }
        for (int i = open + 1; i < values && !tokens.get(i).is(TokenType.RPAREN); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT)) {
                columns.add(t.name());
            } else if (!t.is(TokenType.COMMA)) {
                return null;
            }
        }
        List<List<String>> rows = new ArrayList<>();
        int i = values + 1;
        while (i < tokens.size() && tokens.get(i).is(TokenType.LPAREN)) {
            List<String> row = new ArrayList<>();
            i = readRow(sql, tokens, i, row);
            rows.add(row);
            if (i < tokens.size() && tokens.get(i).is(TokenType.COMMA)) {
                i++;
            } else {
                break;
            }
        }
        return rows.isEmpty() ? null : new ChangeShape.Values(columns, rows);
    }

    /** Reads one {@code (a, b, ...)} at {@code open} into {@code row}; returns the index after it. */
    private static int readRow(String sql, List<Token> tokens, int open, List<String> row) {
        int depth = 1;
        int start = open + 1;
        for (int i = open + 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            }
            if (depth == 0 || depth == 1 && t.is(TokenType.COMMA)) {
                row.add(literal(sql, tokens, start, i));
                start = i + 1;
            }
            if (depth == 0) {
                return i + 1;
            }
        }
        return tokens.size();
    }

    /** The text of a value that is a single literal, with a sign if it has one; otherwise {@code null}. */
    private static String literal(String sql, List<Token> tokens, int from, int to) {
        if (to <= from) {
            return null;
        }
        Token last = tokens.get(to - 1);
        boolean plain = to - from == 1 && (last.is(TokenType.NUMBER) || last.is(TokenType.STRING) || last.is(TokenType.DQ_STRING));
        boolean signed = to - from == 2 && last.is(TokenType.NUMBER) && tokens.get(from).isOperator("-");
        return plain || signed ? sql.substring(tokens.get(from).start(), last.end()) : null;
    }
}
