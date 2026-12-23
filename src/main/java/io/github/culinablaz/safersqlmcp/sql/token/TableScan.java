package io.github.culinablaz.safersqlmcp.sql.token;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.TableRef;


/**
 * Finds table names from the tokens alone: the name after {@code FROM} (in a SELECT or DELETE),
 * after any {@code JOIN}, after a comma in a FROM list, and after {@code TABLE} where it starts a
 * query, at every parenthesis depth.
 *
 * <p>For a read this is the only source of table names, so a table it misses is one that {@code schemas} and
 * {@code denyTableData} do not see. When it is not clear whether a word ends a FROM list, the list goes on: a name
 * that is no table only makes the policy stricter. For writes and DDL the policy checks the union of these names
 * and JSqlParser's. {@code ServerOracleIT} and {@code PostgresOracleIT} compare the names with what the servers read.
 */
public final class TableScan {

    /**
     * What a database's syntax changes about where a table name stands.
     *
     * @param only {@code FROM ONLY t} reads {@code t}. In MySQL {@code only} is an ordinary name.
     * @param dual {@code FROM DUAL} names no table. In PostgreSQL it does.
     * @param straightJoin {@code STRAIGHT_JOIN} joins two tables, and {@code {OJ t ...}} wraps a join.
     * @param foldsCase unquoted names are lower case, whatever the statement says
     */
    public record Rules(boolean only, boolean dual, boolean straightJoin, boolean foldsCase) {
    }

    public static final Rules MYSQL = new Rules(false, true, true, false);
    public static final Rules POSTGRES = new Rules(true, false, false, true);

    /** Words that end a FROM list when {@code BY} follows; without it they are a hint's or an aggregate's. */
    private static final Set<String> ENDS_WITH_BY = Set.of("GROUP", "ORDER");
    /** Words that end a FROM list when another query follows. */
    private static final Set<String> SET_OPERATORS = Set.of("UNION", "INTERSECT", "EXCEPT");
    /** Words that also end the list of tables that a DELETE or UPDATE names. */
    private static final Set<String> CHANGE_LIST_END = Set.of("SET", "VALUES", "RETURNING", "WINDOW", "FOR", "INTO");
    /** Words before {@code TABLE} where it names the object of a DDL or admin statement, not a query. */
    private static final Set<String> NOT_QUERY_TABLE = Set.of("CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME",
            "TEMPORARY", "LOCK", "OPTIMIZE", "ANALYZE", "CHECK", "REPAIR", "CHECKSUM", "SHOW", "FLUSH", "CACHE",
            "EXCHANGE", "IMPORT", "DISCARD");
    /** Words that follow a table name without being its alias. */
    private static final Set<String> NOT_AN_ALIAS = Set.of("ON", "USING", "JOIN", "INNER", "LEFT", "RIGHT", "CROSS",
            "NATURAL", "FULL", "STRAIGHT_JOIN", "USE", "FORCE", "IGNORE", "PARTITION", "FETCH", "OFFSET", "TABLESAMPLE",
            "WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "WINDOW", "UNION", "INTERSECT", "EXCEPT", "FOR", "LOCK",
            "INTO", "PROCEDURE", "RETURNING", "SET", "VALUES");
    /** Words that start a query where a table name could also stand. */
    private static final Set<String> QUERY_START = Set.of("SELECT", "WITH", "VALUES", "TABLE");

    /**
     * @param tables names found in table positions, without those that stand for one of the statement's own CTEs
     * @param cteNames names defined by {@code WITH name AS (...)}, lower-cased
     * @param aliases the table behind each alias, lower-cased, for showing names to people; an alias that stands
     *     for two different tables is left out. No check may depend on it.
     */
    public record Result(Set<TableRef> tables, Set<String> cteNames, Map<String, TableRef> aliases) {
    }

    /** A CTE's name and the tokens between which that name means the CTE and not a table. */
    private record Cte(String name, int from, int to) {
    }

    private static final class Frame {
        boolean select;
        boolean fromList;
    }

    private final List<Token> tokens;
    private final Rules rules;
    private final Set<TableRef> tables = new LinkedHashSet<>();
    private final List<Cte> ctes = new ArrayList<>();
    private final Map<String, TableRef> aliases = new HashMap<>();
    private final Set<String> twice = new HashSet<>();

    private TableScan(List<Token> tokens, Rules rules) {
        this.tokens = tokens;
        this.rules = rules;
    }

    public static Result scan(List<Token> tokens, Rules rules) {
        return new TableScan(tokens, rules).run();
    }

    private Result run() {
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).isWord("WITH") && !follows(i, TokenType.DOT)) {
                readCtes(i);
            }
        }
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
                int skipped = beforeTable(i);
                if (skipped > 0) {
                    i += skipped - 1;
                    tablePosition = true;
                    continue;
                }
                boolean keyword = t.is(TokenType.WORD) && QUERY_START.contains(t.upper());
                if (isName(t) && !keyword && !(i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.LPAREN))) {
                    int last = readName(i);
                    addAlias(i, last);
                    i = last;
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
                    if (follows(i, TokenType.DOT)) {
                        continue; // t.set, t.from: a column, whatever its name
                    }
                    switch (t.upper()) {
                        case "SELECT" -> {
                            frame.select = true;
                            frame.fromList = false;
                        }
                        case "FROM" -> {
                            if (FromWords.isClause(tokens, i)
                                    && (frame.select || (deleteStatement && frames.size() == 1))) {
                                frame.fromList = true;
                                tablePosition = true;
                            }
                        }
                        case "JOIN" -> {
                            if (frame.fromList || !frame.select) { // not SELECT 1 join FROM t, a name in PostgreSQL
                                frame.fromList = true;
                                tablePosition = true;
                            }
                        }
                        case "STRAIGHT_JOIN" -> {
                            // SELECT STRAIGHT_JOIN a, b FROM ...: a modifier, before any FROM
                            if (rules.straightJoin() && (frame.fromList || !frame.select)) {
                                frame.fromList = true;
                                tablePosition = true;
                            }
                        }
                        case "TABLE" -> tablePosition = startsQueryTable(i, frame.select);
                        case "AS" -> {
                            // The word after AS is a name even if it is a keyword elsewhere: SELECT 1 AS from
                            // FROM t. Not in CREATE VIEW v AS SELECT, which has no SELECT before it.
                            if ((frame.select || frame.fromList) && i + 1 < tokens.size() && isName(tokens.get(i + 1))) {
                                i++;
                            }
                        }
                        default -> {
                            if (frame.fromList && endsFromList(i, frames.size() == 1 && !frame.select)) {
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
        aliases.keySet().removeAll(twice);
        Set<String> cteNames = new LinkedHashSet<>();
        ctes.forEach(cte -> cteNames.add(cte.name().toLowerCase(Locale.ROOT)));
        return new Result(tables, cteNames, aliases);
    }

    /**
     * Whether the word at {@code i} ends the FROM list it stands in. Only words that no database takes as a plain
     * name count on their own: {@code FROM a JOIN b ON window = 1, c} goes on in MariaDB, {@code FROM a set, c} in
     * PostgreSQL, and so does {@code FROM a USE INDEX FOR ORDER BY (i), c}.
     */
    private boolean endsFromList(int i, boolean change) {
        String word = tokens.get(i).upper();
        if (word.equals("WHERE") || word.equals("HAVING") || word.equals("LIMIT")) {
            return true;
        }
        if (ENDS_WITH_BY.contains(word)) {
            return wordAt(i + 1).equals("BY") && !wordAt(i - 1).equals("FOR");
        }
        if (SET_OPERATORS.contains(word)) {
            return (i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.LPAREN))
                    || QUERY_START.contains(wordAt(i + 1)) || Set.of("ALL", "DISTINCT").contains(wordAt(i + 1));
        }
        if (word.equals("WINDOW") && wordAt(i + 2).equals("AS")) {
            return i + 3 < tokens.size() && tokens.get(i + 3).is(TokenType.LPAREN);
        }
        if (word.equals("DUPLICATE")) {
            return wordAt(i - 1).equals("ON") && wordAt(i + 1).equals("KEY"); // INSERT ... SELECT ... ON DUPLICATE KEY
        }
        return change && CHANGE_LIST_END.contains(word);
    }

    /** How many tokens at {@code i} stand between FROM, JOIN or a comma and the table itself. */
    private int beforeTable(int i) {
        Token t = tokens.get(i);
        boolean nameFollows = i + 1 < tokens.size() && isName(tokens.get(i + 1));
        boolean groupFollows = i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.LPAREN);
        if ((rules.only() && t.isWord("ONLY")) || (rules.straightJoin() && t.is(TokenType.DOT))) {
            return 1; // FROM ONLY t; FROM .t, which MariaDB reads as t
        }
        if (t.isWord("LATERAL") && (groupFollows || (rules.only() && nameFollows))) {
            return 1;
        }
        if (rules.only() && t.isWord("ROWS") && wordAt(i + 1).equals("FROM")) {
            return 2; // ROWS FROM (f(1), g(2))
        }
        if (rules.straightJoin() && t.text().equals("{") && nameFollows) {
            return 2; // { OJ a LEFT JOIN b ON ... }
        }
        return 0;
    }

    /** Reads {@code name}, {@code schema.name} or {@code database.schema.name} at {@code i}; returns its last index. */
    private int readName(int i) {
        int last = i;
        while (last + 2 < tokens.size() && tokens.get(last + 1).is(TokenType.DOT) && isName(tokens.get(last + 2))) {
            last += 2;
        }
        Token first = tokens.get(i);
        if (last > i) {
            tables.add(ref(i, last));
        } else if (!(rules.dual() && first.isWord("DUAL")) && !isCte(name(first), i)) {
            tables.add(ref(i, last));
        }
        return last;
    }

    private TableRef ref(int first, int last) {
        return new TableRef(last > first ? name(tokens.get(last - 2)) : null, name(tokens.get(last)));
    }

    private boolean isCte(String name, int at) {
        for (Cte cte : ctes) {
            if (cte.name().equals(name) && at > cte.from() && at < cte.to()) {
                return true;
            }
        }
        return false;
    }

    /** Notes the alias after the table name that spans {@code first} to {@code last}: {@code t AS a}, {@code t a}. */
    private void addAlias(int first, int last) {
        int i = last + 1;
        boolean as = i < tokens.size() && tokens.get(i).isWord("AS");
        if (as) {
            i++;
        }
        if (i >= tokens.size() || !isName(tokens.get(i))) {
            return;
        }
        Token alias = tokens.get(i);
        if (!as && alias.is(TokenType.WORD) && NOT_AN_ALIAS.contains(alias.upper())) {
            return;
        }
        TableRef table = ref(first, last);
        String key = name(alias).toLowerCase(Locale.ROOT);
        TableRef before = aliases.put(key, table);
        if (before != null && !before.equals(table)) {
            twice.add(key);
        }
    }

    /** {@code TABLE t} as a query: at the start, after {@code (}, a set operator, AS, or INSERT's target. */
    private boolean startsQueryTable(int i, boolean select) {
        String before = wordAt(i - 1);
        if (select) {
            // SELECT 1 UNION ALL TABLE t, but not SELECT 1 table FROM t, a name in PostgreSQL
            return SET_OPERATORS.contains(before) || before.equals("ALL") || before.equals("DISTINCT");
        }
        return !NOT_QUERY_TABLE.contains(before);
    }

    // ---------------------------------------------------------------- WITH

    /**
     * Reads {@code WITH [RECURSIVE] name [(columns)] AS [[NOT] MATERIALIZED] (query), ...} at {@code with}. The name
     * means the CTE after its query, up to the end of the parentheses the WITH stands in, and with RECURSIVE inside
     * its query too. Anywhere else it is a table of that name.
     */
    private void readCtes(int with) {
        int end = closing(with);
        boolean recursive = wordAt(with + 1).equals("RECURSIVE") && cteQuery(with + 1) < 0;
        int i = recursive ? with + 2 : with + 1;
        while (i < end) {
            int open = cteQuery(i);
            if (open < 0) {
                return; // WITH ROLLUP, WITH ORDINALITY, WITH TIME ZONE
            }
            int close = closing(open + 1);
            ctes.add(new Cte(name(tokens.get(i)), recursive ? open : close, end));
            i = nextCte(close + 1, end);
        }
    }

    /** The index of the parenthesis that opens the query of the CTE whose name is at {@code i}, or -1. */
    private int cteQuery(int i) {
        if (i >= tokens.size() || !isName(tokens.get(i))) {
            return -1;
        }
        int j = i + 1;
        if (j < tokens.size() && tokens.get(j).is(TokenType.LPAREN)) {
            j = closing(j + 1) + 1;
        }
        if (!wordAt(j).equals("AS")) {
            return -1;
        }
        j++;
        if (wordAt(j).equals("NOT") && wordAt(j + 1).equals("MATERIALIZED")) {
            j += 2;
        } else if (wordAt(j).equals("MATERIALIZED")) {
            j++;
        }
        return j < tokens.size() && tokens.get(j).is(TokenType.LPAREN) ? j : -1;
    }

    /** The name after the comma that follows a CTE, past any SEARCH or CYCLE clause; {@code end} if there is none. */
    private int nextCte(int i, int end) {
        boolean clause = Set.of("SEARCH", "CYCLE").contains(wordAt(i));
        for (; i < end; i++) {
            if (tokens.get(i).is(TokenType.COMMA) && cteQuery(i + 1) >= 0) {
                return i + 1;
            }
            if (!clause) {
                return end;
            }
        }
        return end;
    }

    /** The index of the parenthesis that closes the group {@code i} stands in, or the end of the statement. */
    private int closing(int i) {
        int depth = 0;
        for (int j = i; j < tokens.size(); j++) {
            if (tokens.get(j).is(TokenType.LPAREN)) {
                depth++;
            } else if (tokens.get(j).is(TokenType.RPAREN) && depth-- == 0) {
                return j;
            }
        }
        return tokens.size();
    }

    // ---------------------------------------------------------------- helpers

    private boolean follows(int i, TokenType type) {
        return i > 0 && tokens.get(i - 1).is(type);
    }

    private String wordAt(int i) {
        return i >= 0 && i < tokens.size() && tokens.get(i).is(TokenType.WORD) ? tokens.get(i).upper() : "";
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DQ_STRING);
    }

    private String name(Token t) {
        return rules.foldsCase() && t.is(TokenType.WORD) ? t.text().toLowerCase(Locale.ROOT) : t.name();
    }
}
