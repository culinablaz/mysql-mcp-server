package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;


/**
 * Finds table names from the tokens alone: the name after {@code FROM} (in a SELECT or DELETE),
 * after any {@code JOIN}, after a comma in a FROM list, and after {@code TABLE} where it starts a
 * query, at every parenthesis depth.
 *
 * <p>This is a second opinion next to JSqlParser's table finder, which skips some places (a
 * subquery in a window's {@code OVER (...)}, {@code VALUES ROW((SELECT ...))}, tables that share
 * a name with a CTE). The policy checks the union of both, so a gap in either one cannot hide a
 * table from {@code schemas} and {@code denyTables}. It may also report names that are not
 * tables, which only ever makes the policy stricter.
 */
public final class TableScan {

    /** Words that end a FROM list at the same depth. */
    private static final Set<String> FROM_LIST_END = Set.of("WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "WINDOW",
            "UNION", "INTERSECT", "EXCEPT", "FOR", "LOCK", "INTO", "PROCEDURE", "RETURNING", "SET", "VALUES");
    /** Words before {@code TABLE} where it names the object of a DDL or admin statement, not a query. */
    private static final Set<String> NOT_QUERY_TABLE = Set.of("CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME",
            "TEMPORARY", "LOCK", "OPTIMIZE", "ANALYZE", "CHECK", "REPAIR", "CHECKSUM", "SHOW", "FLUSH", "CACHE",
            "EXCHANGE", "IMPORT", "DISCARD");
    /** Words that start a query where a table name could also stand. */
    private static final Set<String> QUERY_START = Set.of("SELECT", "WITH", "VALUES", "TABLE");

    /**
     * @param tables names found in table positions
     * @param cteNames names defined by {@code WITH name AS (...)}, lower-cased
     */
    record Result(Set<TableRef> tables, Set<String> cteNames) {
    }

    private static final class Frame {
        boolean select;
        boolean fromList;
    }

    private TableScan() {
    }

    /**
     * The tables a view's definition reads, as {@code information_schema.VIEWS} prints it: names with their
     * schema, except the view's own CTEs. Empty when none can be found.
     */
    public static Set<TableRef> ofView(String definition) {
        try {
            Result r = scan(SqlLexer.tokenize(definition, true));
            Set<TableRef> out = new LinkedHashSet<>(r.tables());
            out.removeIf(t -> t.schema() == null && r.cteNames().contains(t.name().toLowerCase(Locale.ROOT)));
            return out;
        } catch (SqlRejectedException e) {
            return Set.of();
        }
    }

    static Result scan(List<Token> tokens) {
        Set<TableRef> tables = new LinkedHashSet<>();
        Set<String> ctes = new LinkedHashSet<>();
        Deque<Frame> frames = new ArrayDeque<>();
        frames.push(new Frame());
        boolean deleteStatement = !tokens.isEmpty() && tokens.get(0).isWord("DELETE");
        boolean tablePosition = false;

        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            Frame frame = frames.peek();

            if (tablePosition) {
                tablePosition = false;
                if (t.is(TokenType.LPAREN)) {
                    // A derived table, a subquery, or a parenthesised join list: its first token
                    // is a table position too, unless it turns out to be a query.
                    Frame inner = new Frame();
                    inner.fromList = true;
                    frames.push(inner);
                    tablePosition = true;
                    continue;
                }
                boolean keyword = t.is(TokenType.WORD) && QUERY_START.contains(t.upper());
                if (isName(t) && !keyword && !(i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.LPAREN))) {
                    i = readName(tokens, i, tables);
                    continue;
                }
                // A query (SELECT, TABLE ...) or a function such as JSON_TABLE(...) or LATERAL (...):
                // fall through and scan it.
            }

            switch (t.type()) {
                case LPAREN -> frames.push(new Frame());
                case RPAREN -> {
                    if (frames.size() > 1) {
                        frames.pop();
                    }
                }
                case COMMA -> tablePosition = frame.fromList;
                case WORD -> {
                    String w = t.upper();
                    switch (w) {
                        case "SELECT" -> {
                            frame.select = true;
                            frame.fromList = false;
                        }
                        case "FROM" -> {
                            if (frame.select || (deleteStatement && frames.size() == 1)) {
                                frame.fromList = true;
                                tablePosition = true;
                            }
                        }
                        case "JOIN", "STRAIGHT_JOIN" -> {
                            frame.fromList = true;
                            tablePosition = true;
                        }
                        case "TABLE" -> tablePosition = startsQueryTable(tokens, i);
                        case "AS" -> addCteName(tokens, i, ctes);
                        default -> {
                            if (FROM_LIST_END.contains(w)) {
                                frame.fromList = false;
                            }
                        }
                    }
                }
                default -> {
                    // Literals, operators and variables do not affect table positions.
                }
            }
        }
        return new Result(tables, ctes);
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DQ_STRING);
    }

    /** Reads {@code name} or {@code schema.name} at {@code i}; returns the index of its last token. */
    private static int readName(List<Token> tokens, int i, Set<TableRef> out) {
        Token first = tokens.get(i);
        if (i + 2 < tokens.size() && tokens.get(i + 1).is(TokenType.DOT) && isName(tokens.get(i + 2))) {
            out.add(new TableRef(unquote(first), unquote(tokens.get(i + 2))));
            return i + 2;
        }
        if (!first.isWord("DUAL") && !first.isWord("LATERAL")) {
            out.add(new TableRef(null, unquote(first)));
        }
        return i;
    }

    /** {@code TABLE t} as a query: at the start, after {@code (}, a set operator, AS, or INSERT's target. */
    private static boolean startsQueryTable(List<Token> tokens, int i) {
        if (i == 0) {
            return true;
        }
        Token prev = tokens.get(i - 1);
        return !(prev.is(TokenType.WORD) && NOT_QUERY_TABLE.contains(prev.upper()));
    }

    /** {@code WITH name AS (}, {@code , name AS (} and {@code name (cols) AS (}. */
    private static void addCteName(List<Token> tokens, int asIndex, Set<String> out) {
        if (asIndex + 1 >= tokens.size() || !tokens.get(asIndex + 1).is(TokenType.LPAREN)) {
            return;
        }
        int j = asIndex - 1;
        if (j >= 0 && tokens.get(j).is(TokenType.RPAREN)) {
            int depth = 0;
            for (; j >= 0; j--) {
                if (tokens.get(j).is(TokenType.RPAREN)) {
                    depth++;
                } else if (tokens.get(j).is(TokenType.LPAREN) && --depth == 0) {
                    break;
                }
            }
            j--;
        }
        if (j >= 0 && isName(tokens.get(j))) {
            out.add(unquote(tokens.get(j)).toLowerCase(Locale.ROOT));
        }
    }

    private static String unquote(Token t) {
        if (t.is(TokenType.DQ_STRING)) {
            String body = t.text().substring(1, t.text().length() - 1);
            return body.replace("\"\"", "\"");
        }
        return TableRef.unquote(t);
    }
}
