package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.mysqlmcp.sql.FunctionCall;
import io.github.culinablaz.mysqlmcp.sql.StatementKind;

/**
 * Finds the names a MySQL statement may call as functions: any name directly before {@code (}, read
 * from the tokens. Built-in functions, type names ({@code DECIMAL(10,2)}) and keywords ({@code IN (})
 * are all reported. Names in the places where a table and its column list stand
 * ({@code INSERT INTO app.t (a, b)}, {@code CREATE TABLE app.t (...)}) are left out.
 */
final class FunctionCalls {

    private FunctionCalls() {
    }

    /**
     * Words after which a name and {@code (} are a table, view or CTE and its column list, in any
     * statement. No expression can follow them, so none can hide a call.
     */
    private static final Set<String> TABLE_BEFORE = Set.of("TABLE", "VIEW", "REFERENCES", "EXISTS", "WITH",
            "RECURSIVE");
    /** What may stand between the start of an INSERT or REPLACE and its table. */
    private static final Set<String> INSERT_HEAD = Set.of("INSERT", "REPLACE", "INTO", "IGNORE", "LOW_PRIORITY",
            "DELAYED", "HIGH_PRIORITY");

    static Set<FunctionCall> scan(List<Token> tokens, StatementKind kind) {
        Set<FunctionCall> calls = new LinkedHashSet<>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!isName(tokens.get(i)) || !tokens.get(i + 1).is(TokenType.LPAREN)) {
                continue;
            }
            int first = i;
            while (first >= 2 && tokens.get(first - 1).is(TokenType.DOT) && isName(tokens.get(first - 2))) {
                first -= 2;
            }
            if (first > 0 && tokens.get(first - 1).is(TokenType.WORD)) {
                String before = tokens.get(first - 1).upper();
                if (TABLE_BEFORE.contains(before) || (before.equals("ON") && kind == StatementKind.CREATE_INDEX)) {
                    continue;
                }
            }
            if ((kind == StatementKind.INSERT || kind == StatementKind.REPLACE) && insertHead(tokens, first)) {
                continue; // INSERT [IGNORE] [INTO] app.t (a, b): the target, wherever SELECT modifiers may not stand
            }
            boolean qualified = i > 0 && tokens.get(i - 1).is(TokenType.DOT);
            String schema = !qualified ? null : first < i ? unquote(tokens.get(i - 2)) : "";
            calls.add(new FunctionCall(schema == null ? null : schema.toLowerCase(Locale.ROOT),
                    unquote(tokens.get(i)).toLowerCase(Locale.ROOT)));
        }
        return calls;
    }

    /** Whether everything before {@code first} is the head of an INSERT or REPLACE statement. */
    private static boolean insertHead(List<Token> tokens, int first) {
        for (int i = 0; i < first; i++) {
            Token t = tokens.get(i);
            if (!t.is(TokenType.WORD) || !INSERT_HEAD.contains(t.upper())) {
                return false;
            }
        }
        return first > 0;
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DQ_STRING);
    }

    private static String unquote(Token t) {
        if (t.is(TokenType.DQ_STRING)) {
            return t.text().substring(1, t.text().length() - 1).replace("\"\"", "\"");
        }
        return Names.unquote(t);
    }
}
