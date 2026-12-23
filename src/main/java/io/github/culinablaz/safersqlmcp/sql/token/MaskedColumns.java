package io.github.culinablaz.safersqlmcp.sql.token;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.GlobPattern;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.Tier;


/**
 * Keeps masked column values out of reach. Results show a masked column as {@code ***}, which
 * only covers values that come back under the column's own name. Everything else that could carry
 * or test a value is refused, from the tokens alone:
 *
 * <ul>
 *   <li>naming a masked column anywhere ({@code WHERE token LIKE 'a%'}, {@code LEFT(password, 3)},
 *       {@code ORDER BY}, joins, aliases), except as the column a write sets;</li>
 *   <li>{@code *} anywhere but the select list of the outermost SELECT (or inside {@code EXISTS}):
 *       a subquery, CTE, set operation, INSERT ... SELECT or view could rename the columns;</li>
 *   <li>{@code TABLE t} inside another statement, for the same reason;</li>
 *   <li>{@code ORDER BY 3} and {@code GROUP BY 3} next to {@code *}, which sort by a column
 *       without naming it, and {@code NATURAL JOIN}, which joins on columns without naming them.</li>
 * </ul>
 *
 * <p>Names in table positions (after FROM, JOIN, UPDATE, INTO and the like), table aliases, CTE
 * names, qualifiers before a dot and function names are not column reads. Anything else whose name
 * matches a mask is treated as one, so the check errs towards refusing. Like the rest of the data
 * reach rules it is best effort: a view or stored routine can read columns the statement does not
 * name, and a column that holds a secret under another name is only covered if a pattern says so.
 *
 * <p>The tokens come from the driver's own lexer, and its {@link Rules} say what of its syntax can carry a column
 * without naming it.
 */
public final class MaskedColumns {

    /**
     * What a database's syntax adds to the checks.
     *
     * @param reserved reserved words, upper case: never column names unless quoted, so a broad pattern cannot match
     *     the SQL itself. A word that may name a column unquoted must not be here.
     * @param wholeRows a table name or alias on its own is the whole row as one value ({@code to_json(t)}), as is
     *     {@code t.*} anywhere but as a select item of its own; and a table reference may rename the columns
     *     ({@code FROM t AS x(a, b)}). PostgreSQL.
     * @param renameWithoutColumn {@code ALTER TABLE t RENAME a TO b} renames a column, with no COLUMN word.
     *     PostgreSQL.
     */
    public record Rules(Set<String> reserved, boolean wholeRows, boolean renameWithoutColumn) {
    }

    /** MySQL's and MariaDB's reserved words that the checks rely on. */
    public static final Set<String> MYSQL_RESERVED = Set.of(
            "ADD", "ALL", "ALTER", "ANALYZE", "AND", "AS", "ASC", "BETWEEN", "BIGINT", "BINARY", "BLOB", "BOTH", "BY",
            "CALL", "CASCADE", "CASE", "CHANGE", "CHAR", "CHARACTER", "CHECK", "COLLATE", "COLUMN", "CONSTRAINT",
            "CONVERT", "CREATE", "CROSS", "CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER",
            "DATABASE", "DATABASES", "DECIMAL", "DEFAULT", "DELAYED", "DELETE", "DESC", "DESCRIBE", "DISTINCT",
            "DISTINCTROW", "DIV", "DOUBLE", "DROP", "DUAL", "ELSE", "EXCEPT", "EXISTS", "EXPLAIN", "FALSE", "FLOAT",
            "FOR", "FORCE", "FOREIGN", "FROM", "FULLTEXT", "GENERATED", "GROUP", "HAVING", "HIGH_PRIORITY", "IF",
            "IGNORE", "IN", "INDEX", "INNER", "INSERT", "INT", "INTEGER", "INTERSECT", "INTERVAL", "INTO", "IS",
            "JOIN", "KEY", "KEYS", "LATERAL", "LEADING", "LEFT", "LIKE", "LIMIT", "LINEAR", "LOCK", "LONG",
            "LOW_PRIORITY", "MATCH", "MAXVALUE", "MOD", "NATURAL", "NOT", "NULL", "NUMERIC", "OF", "ON", "OPTIMIZE",
            "OR", "ORDER", "OUTER", "OVER", "PARTITION", "PRIMARY", "PROCEDURE", "RANGE", "READ", "REAL", "RECURSIVE",
            "REFERENCES", "REGEXP", "RENAME", "REPLACE", "RESTRICT", "RIGHT", "RLIKE", "ROW", "ROWS", "SCHEMA",
            "SELECT", "SET", "SHOW", "SMALLINT", "SPATIAL", "SQL_BIG_RESULT", "SQL_CALC_FOUND_ROWS",
            "SQL_SMALL_RESULT", "STORED", "STRAIGHT_JOIN", "TABLE", "THEN", "TINYINT", "TO", "TRAILING", "TRUE",
            "UNION", "UNIQUE", "UNSIGNED", "UPDATE", "USE", "USING", "VALUES", "VARBINARY", "VARCHAR", "VIRTUAL",
            "WHEN", "WHERE", "WINDOW", "WITH", "XOR", "ZEROFILL");

    /** Words after which a name is a table (or view or index) name, besides FROM and JOIN. */
    private static final Set<String> TABLE_BEFORE = Set.of("UPDATE", "INTO", "TABLE", "TRUNCATE",
            "REFERENCES", "VIEW", "INDEX");
    /** Modifiers that may stand between UPDATE, INSERT, REPLACE or DELETE and the table. */
    private static final Set<String> WRITE_MODIFIERS = Set.of("LOW_PRIORITY", "DELAYED", "HIGH_PRIORITY", "IGNORE",
            "QUICK");
    /** Words that end a FROM list at the same depth. */
    private static final Set<String> FROM_LIST_END = Set.of("WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "WINDOW",
            "UNION", "INTERSECT", "EXCEPT", "FOR", "LOCK", "INTO", "RETURNING", "SET", "VALUES", "SELECT");
    /** Words that cannot be the alias of a table that a query reads, unless AS stands before them. */
    private static final Set<String> NOT_QUERY_ALIAS = Set.of("WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "WINDOW",
            "UNION", "INTERSECT", "EXCEPT", "FOR", "INTO", "RETURNING", "SELECT", "ON", "USING", "JOIN", "INNER",
            "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "OUTER", "WITH", "TABLESAMPLE", "FETCH", "OFFSET");
    /** Words that cannot be the alias of a table that a statement changes, unless AS stands before them. */
    private static final Set<String> NOT_ALIAS = Set.of("WHERE", "GROUP", "HAVING", "ORDER", "LIMIT", "WINDOW",
            "UNION", "INTERSECT", "EXCEPT", "FOR", "LOCK", "INTO", "RETURNING", "SET", "VALUES", "SELECT", "ON",
            "USING", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "STRAIGHT_JOIN", "OUTER", "PARTITION",
            "USE", "FORCE", "IGNORE", "AS", "WITH", "TABLESAMPLE", "FETCH", "OFFSET", "ALTER", "ADD", "DROP",
            "RENAME", "OWNER", "ATTACH", "DETACH", "ENABLE", "DISABLE", "VALIDATE", "CLUSTER", "INHERIT", "NO",
            "REPLICA", "RESTART", "CONTINUE", "RESTRICT", "CASCADE", "DO", "CONFLICT", "OVERRIDING", "DEFAULT");
    /** Words that start a query where a table name could also stand. */
    private static final Set<String> QUERY_START = Set.of("SELECT", "WITH", "VALUES", "TABLE");
    /** Select modifiers that may stand before a {@code *} select item. */
    private static final Set<String> SELECT_MODIFIERS = Set.of("SELECT", "ALL", "DISTINCT", "DISTINCTROW",
            "HIGH_PRIORITY", "STRAIGHT_JOIN", "SQL_SMALL_RESULT", "SQL_BIG_RESULT", "SQL_BUFFER_RESULT", "SQL_CACHE",
            "SQL_NO_CACHE", "SQL_CALC_FOUND_ROWS");
    /** Words before TABLE where it names the object of a DDL or admin statement rather than a query. */
    private static final Set<String> NOT_QUERY_TABLE = Set.of("CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME",
            "TEMPORARY", "LOCK", "OPTIMIZE", "ANALYZE", "CHECK", "REPAIR", "CHECKSUM", "SHOW", "FLUSH", "CACHE",
            "EXCHANGE", "IMPORT", "DISCARD", "WITH");
    /** DDL kinds whose column names are definitions, as long as no expression could read a value. */
    private static final Set<StatementKind> DEFINING_DDL = Set.of(StatementKind.CREATE_TABLE, StatementKind.ALTER_TABLE,
            StatementKind.CREATE_INDEX, StatementKind.DROP_TABLE, StatementKind.DROP_VIEW, StatementKind.DROP_INDEX,
            StatementKind.TRUNCATE, StatementKind.RENAME_TABLE);
    /** Words that bring an expression into DDL: a query, a check, a generated column or an expression default. */
    private static final Set<String> DDL_EXPRESSIONS = Set.of("SELECT", "CHECK", "AS", "GENERATED", "TABLE", "WITH",
            "VALUES");

    /** Kinds whose verb the changed table may follow directly. */
    private static final Set<StatementKind> CHANGE_VERBS = Set.of(StatementKind.INSERT, StatementKind.REPLACE,
            StatementKind.DELETE);

    /** Words after USING in an ALTER TABLE that name an index method or index, not an expression. */
    private static final Set<String> INDEX_METHODS = Set.of("BTREE", "HASH", "RTREE", "GIN", "GIST", "BRIN", "SPGIST",
            "INDEX");

    /**
     * PostgreSQL also runs a function written as a column: {@code t.to_jsonb} is {@code to_jsonb(t)}, the whole row.
     * These are the built-in functions that turn a row into text or JSON, or collect rows.
     */
    private static final Set<String> ROW_FUNCTIONS = Set.of("to_json", "to_jsonb", "row_to_json", "json_agg",
            "json_agg_strict", "jsonb_agg", "jsonb_agg_strict", "array_agg", "any_value", "record_out", "record_send",
            "quote_literal", "quote_nullable", "concat", "json_build_array", "jsonb_build_array", "hstore");
    /** Functions that can return a row and are also usual column names: allowed as columns of a CTE. */
    private static final Set<String> ROW_AGGREGATES = Set.of("min", "max");

    private MaskedColumns() {
    }

    /**
     * Refuses {@code c} if it could reveal a masked column's values.
     *
     * @param tokens the statement's tokens, from the driver's lexer, without comments
     */
    public static void check(Classification c, List<Token> tokens, Rules rules, List<GlobPattern> masks,
            String connection) throws SqlRejectedException {
        StatementKind kind = c.kind();
        if (kind == StatementKind.SHOW || kind == StatementKind.DESCRIBE) {
            return; // definitions only
        }
        new Scan(tokens, kind, rules, masks, connection).run();
    }

    private static final class Scan {
        private final List<Token> tokens;
        private final StatementKind kind;
        private final Rules rules;
        private final Set<String> reserved;
        private final List<GlobPattern> masks;
        private final String connection;
        private final int[] depth;
        /** Tokens that are not column reads: table names, aliases, CTE names, the columns a write sets. */
        private final Set<Integer> excused = new HashSet<>();
        /** The names that stand for a table's rows in this statement: its tables' names and aliases, lower case. */
        private final Set<String> rowNames = new HashSet<>();
        /** Those of {@link #rowNames} that name a table, not a derived table (whose columns are all named in it). */
        private final Set<String> tableNames = new HashSet<>();
        /** The same, without the names of this statement's CTEs. */
        private final Set<String> storedTableNames = new HashSet<>();
        private final Set<Integer> fromClauses = new HashSet<>();

        Scan(List<Token> tokens, StatementKind kind, Rules rules, List<GlobPattern> masks, String connection) {
            this.tokens = tokens;
            this.kind = kind;
            this.rules = rules;
            this.reserved = rules.reserved();
            this.masks = masks;
            this.connection = connection;
            this.depth = new int[tokens.size()];
            int d = 0;
            for (int i = 0; i < tokens.size(); i++) {
                if (tokens.get(i).is(TokenType.RPAREN)) {
                    d = Math.max(0, d - 1);
                }
                depth[i] = d;
                if (tokens.get(i).is(TokenType.LPAREN)) {
                    d++;
                }
            }
        }

        void run() throws SqlRejectedException {
            checkShape();
            checkRenames();
            if (DEFINING_DDL.contains(kind) && noDdlExpressions()) {
                return; // ADD COLUMN api_key ..., CREATE INDEX ... (token): definitions, not reads
            }
            markTables();
            markIndexHints();
            markCteNames();
            markWriteTargets();
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (excused.contains(i) || !isName(t)) {
                    continue;
                }
                if (t.is(TokenType.WORD) && reserved.contains(t.upper())) {
                    continue;
                }
                if (next(i, TokenType.DOT) || next(i, TokenType.LPAREN)) {
                    continue; // a qualifier (schema, table or alias) or a function name
                }
                String name = unquote(t);
                if (rules.wholeRows() && callsRowFunction(i)) {
                    throw new SqlRejectedException("`" + unquote(tokens.get(i - 2)) + "." + name + "` can be the whole "
                            + "row of a table, masked columns included, and connection '" + connection + "' masks "
                            + "columns. Name the columns you need instead.");
                }
                if (rules.wholeRows() && !isLabelOrMember(i) && rowNames.contains(name.toLowerCase(Locale.ROOT))) {
                    throw new SqlRejectedException("`" + name + "` here is the whole row of a table, masked columns "
                            + "included, and connection '" + connection + "' masks columns. Name the columns you need "
                            + "instead (if `" + name + "` is a column, qualify it with its table).");
                }
                if (masked(name)) {
                    String hint = t.is(TokenType.DQ_STRING) ? " If you meant the text \"" + name + "\", use single "
                            + "quotes." : "";
                    throw new SqlRejectedException("Column `" + name + "` is masked on connection '" + connection
                            + "': its values show as *** and a statement may not use it (in WHERE, ORDER BY, joins or "
                            + "functions it would reveal them). Leave it out; SELECT * still lists it, masked." + hint
                            + " " + SqlPolicy.ONLY_THE_USER);
                }
            }
        }

        /** {@code t.to_jsonb}, which PostgreSQL runs as {@code to_jsonb(t)} when {@code t} has no such column. */
        private boolean callsRowFunction(int i) {
            if (i < 2 || !tokens.get(i - 1).is(TokenType.DOT) || !isName(tokens.get(i - 2))) {
                return false;
            }
            String table = unquote(tokens.get(i - 2)).toLowerCase(Locale.ROOT);
            String function = unquote(tokens.get(i)).toLowerCase(Locale.ROOT);
            return (tableNames.contains(table) && ROW_FUNCTIONS.contains(function))
                    || (storedTableNames.contains(table) && ROW_AGGREGATES.contains(function));
        }

        /**
         * Whether the name at {@code i} cannot be a whole row where it stands, though a table has the same name: the
         * column in {@code s.total}, a name given with AS, or one given right after a closing parenthesis
         * ({@code sum(qty) s}).
         */
        private boolean isLabelOrMember(int i) {
            if (i == 0) {
                return false;
            }
            Token prev = tokens.get(i - 1);
            if (prev.is(TokenType.DOT) || prev.isWord("AS")) {
                return true;
            }
            if (!prev.is(TokenType.RPAREN)) {
                return false;
            }
            int open = opening(i - 1);
            // DISTINCT ON (a) t and x OPERATOR(pg_catalog.||) t: an expression follows, not a name for one.
            return !(open >= 1 && (tokens.get(open - 1).isWord("ON") || tokens.get(open - 1).isWord("OPERATOR")));
        }

        // ------------------------------------------------------------ *, TABLE, NATURAL, ORDER BY 3

        private void checkShape() throws SqlRejectedException {
            boolean setOperation = false;
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (depth[i] == 0 && (t.isWord("UNION") || t.isWord("INTERSECT") || t.isWord("EXCEPT"))) {
                    setOperation = true;
                }
            }
            boolean star = kind == StatementKind.TABLE; // TABLE t ORDER BY 3 sorts like SELECT * does
            Deque<Boolean> existsGroups = new ArrayDeque<>();
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (t.is(TokenType.LPAREN)) {
                    existsGroups.push(i > 0 && tokens.get(i - 1).isWord("EXISTS"));
                    continue;
                }
                if (t.is(TokenType.RPAREN)) {
                    existsGroups.poll();
                    continue;
                }
                if (t.isWord("NATURAL")) {
                    throw new SqlRejectedException("NATURAL JOIN is not allowed on connection '" + connection
                            + "', because it can join on masked columns without naming them. Join with ON instead.");
                }
                if (t.isWord("TABLE") && i > 0 && isQueryTable(i)) {
                    throw new SqlRejectedException("TABLE inside another statement is not allowed on connection '"
                            + connection + "', because it can carry masked columns under other names. Select the "
                            + "columns you need instead.");
                }
                if (isStarItem(i)) {
                    boolean outermost = depth[i] == 0 && kind == StatementKind.SELECT && !setOperation;
                    boolean inExists = Boolean.TRUE.equals(existsGroups.peek());
                    if (!outermost && !inExists) {
                        throw new SqlRejectedException("* is only allowed in the select list of the outermost SELECT "
                                + "on connection '" + connection + "', because masked columns could be renamed inside "
                                + "a subquery, CTE, UNION or write. List the columns you need.");
                    }
                    if (rules.wholeRows() && !standsAlone(i)) {
                        throw new SqlRejectedException("* must be a select item of its own on connection '"
                                + connection + "': in an expression it is the whole row, masked columns included. "
                                + "List the columns you need.");
                    }
                    star = true;
                }
            }
            if (kind == StatementKind.TABLE && setOperation) {
                throw new SqlRejectedException("TABLE with UNION, INTERSECT or EXCEPT is not allowed on connection '"
                        + connection + "', because masked columns could appear under other names.");
            }
            if (star) {
                checkPositional();
            }
        }

        private boolean isStarItem(int i) {
            Token t = tokens.get(i);
            if (!t.isOperator("*") || i == 0) {
                return false;
            }
            return tokens.get(i - 1).is(TokenType.DOT) || startsItem(i);
        }

        /** Whether a select item can start at {@code i}: after SELECT, a comma, or {@code DISTINCT ON (...)}. */
        private boolean startsItem(int i) {
            Token prev = tokens.get(i - 1);
            if (prev.is(TokenType.RPAREN)) {
                int open = opening(i - 1);
                return open >= 2 && tokens.get(open - 1).isWord("ON") && tokens.get(open - 2).isWord("DISTINCT");
            }
            return prev.is(TokenType.COMMA) || (prev.is(TokenType.WORD) && SELECT_MODIFIERS.contains(prev.upper()));
        }

        /** {@code *} or {@code t.*} as a whole select item: after SELECT or a comma, before a comma, FROM or the end. */
        private boolean standsAlone(int star) {
            int first = star;
            while (first >= 2 && tokens.get(first - 1).is(TokenType.DOT) && isName(tokens.get(first - 2))) {
                first -= 2;
            }
            boolean starts = first > 0 && startsItem(first);
            Token after = star + 1 < tokens.size() ? tokens.get(star + 1) : null;
            boolean ends = after == null || after.is(TokenType.COMMA) || after.is(TokenType.RPAREN)
                    || after.isWord("FROM");
            return starts && ends;
        }

        private boolean isQueryTable(int i) {
            Token prev = tokens.get(i - 1);
            return !(prev.is(TokenType.WORD) && NOT_QUERY_TABLE.contains(prev.upper()));
        }

        /** {@code ORDER BY 2}, {@code ORDER BY (2)} or {@code GROUP BY 1, 3}: sorting by a column without naming it. */
        private void checkPositional() throws SqlRejectedException {
            for (int i = 1; i < tokens.size(); i++) {
                if (!tokens.get(i).is(TokenType.NUMBER)) {
                    continue;
                }
                int first = i;
                int last = i;
                while (first > 1) {
                    if (tokens.get(first - 1).is(TokenType.LPAREN) && next(last, TokenType.RPAREN)) {
                        last++;
                    } else if (!tokens.get(first - 1).isOperator("+") && !tokens.get(first - 1).isOperator("-")) {
                        break;
                    }
                    first--; // both servers read (2) as 2, and some +2 and - -2
                }
                Token prev = tokens.get(first - 1);
                boolean afterBy = prev.isWord("BY");
                if (!afterBy && prev.is(TokenType.COMMA)) {
                    // A comma inside an ORDER BY or GROUP BY list at the same depth.
                    for (int j = first - 2; j >= 0 && depth[j] >= depth[first]; j--) {
                        if (depth[j] == depth[first] && tokens.get(j).is(TokenType.WORD)) {
                            String w = tokens.get(j).upper();
                            if (w.equals("BY")) {
                                afterBy = true;
                                break;
                            }
                            if (FROM_LIST_END.contains(w) || w.equals("FROM") || w.equals("ON")) {
                                break;
                            }
                        }
                    }
                }
                Token after = last + 1 < tokens.size() ? tokens.get(last + 1) : null;
                // Any word may follow: ASC, NULLS LAST, LIMIT. An operator makes it an expression.
                boolean alone = after == null || after.is(TokenType.COMMA) || after.is(TokenType.RPAREN)
                        || after.is(TokenType.WORD);
                if (afterBy && alone) {
                    throw new SqlRejectedException("ORDER BY or GROUP BY a column number is not allowed with * on "
                            + "connection '" + connection + "', because it could sort by a masked column. Name the "
                            + "column instead.");
                }
            }
        }

        /**
         * {@code ALTER TABLE ... RENAME COLUMN token TO t} and {@code CHANGE token t ...}: under its new name
         * the column would no longer be masked, and the next SELECT would show it.
         */
        private void checkRenames() throws SqlRejectedException {
            if (kind != StatementKind.ALTER_TABLE && kind != StatementKind.ALTER_VIEW) {
                return;
            }
            for (int i = 1; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (depth[i] != 0 || tokens.get(i - 1).is(TokenType.DOT) || !(t.isWord("RENAME") || t.isWord("CHANGE"))) {
                    continue;
                }
                int j = i + 1;
                if (j < tokens.size() && tokens.get(j).isWord("COLUMN")) {
                    j++;
                } else if (t.isWord("RENAME") && !(rules.renameWithoutColumn() && j + 1 < tokens.size()
                        && isName(tokens.get(j)) && !tokens.get(j).isWord("TO") && !tokens.get(j).isWord("CONSTRAINT")
                        && tokens.get(j + 1).isWord("TO"))) {
                    continue; // RENAME TO, RENAME INDEX, RENAME KEY, RENAME CONSTRAINT
                }
                if (j + 1 < tokens.size() && tokens.get(j).isWord("IF") && tokens.get(j + 1).isWord("EXISTS")) {
                    j += 2;
                }
                int to = t.isWord("RENAME") ? j + 2 : j + 1;
                if (to >= tokens.size() || !isName(tokens.get(j)) || !isName(tokens.get(to))
                        || (t.isWord("RENAME") && !tokens.get(j + 1).isWord("TO"))) {
                    throw new SqlRejectedException("This " + t.upper() + " could not be read, and connection '"
                            + connection + "' masks columns, so a column's new name must be clear. Write RENAME "
                            + "COLUMN old TO new.");
                }
                String from = unquote(tokens.get(j));
                String renamed = unquote(tokens.get(to));
                if (masked(from) && !masked(renamed)) {
                    throw new SqlRejectedException("Column `" + from + "` is masked on connection '" + connection
                            + "', and as `" + renamed + "` it would not be: renaming it would show its values. "
                            + SqlPolicy.ONLY_THE_USER);
                }
            }
        }

        // ------------------------------------------------------------ names that are not column reads

        /** Table names (with their schema) and table aliases. */
        private void markTables() throws SqlRejectedException {
            boolean[] fromList = new boolean[tokens.size() + 1];
            findFromClauses();
            Deque<Integer> derived = new ArrayDeque<>();
            Set<String> ctes = TableScan.scan(tokens, TableScan.MYSQL).cteNames();
            // Parentheses that stand where a table does: a derived table, or a join in parentheses.
            Set<Integer> groups = new HashSet<>();
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                int d = depth[i];
                if (t.is(TokenType.LPAREN)) {
                    // What an earlier parenthesis at this depth held says nothing about this one.
                    fromList[d + 1] = groups.contains(i);
                } else if (t.is(TokenType.WORD) && !isLabel(i)) {
                    String w = t.upper();
                    if (fromClauses.contains(i) || isJoin(i, fromList[d]) || isUsingTables(i)) {
                        fromList[d] = true;
                    } else if (FROM_LIST_END.contains(w) && !(w.equals("SET") && kind != StatementKind.UPDATE)) {
                        fromList[d] = false;
                    }
                }
                if (!tablePosition(i, fromList, groups)) {
                    if (t.is(TokenType.RPAREN) && !derived.isEmpty() && derived.peek() == d) {
                        derived.pop();
                        markAlias(i + 1, joinsTables(opening(i)), true);
                    }
                    continue;
                }
                int j = i;
                while (j < tokens.size() && tokens.get(j).is(TokenType.WORD)
                        && (WRITE_MODIFIERS.contains(tokens.get(j).upper()) || tokens.get(j).isWord("INTO")
                                || tokens.get(j).isWord("LATERAL") || (rules.wholeRows() && tokens.get(j).isWord("ONLY")))) {
                    j++;
                }
                if (j < tokens.size() && tokens.get(j).is(TokenType.LPAREN)) {
                    if (groups.add(j)) {
                        derived.push(depth[j]); // a derived table: its alias follows the closing parenthesis
                        fromList[depth[j] + 1] = true;
                    }
                    continue;
                }
                if (j < tokens.size() && kind.isQuery() && next(j, TokenType.LPAREN)) {
                    continue; // a function's rows (generate_series(1, 3) g): its arguments are read like any other
                }
                if (j >= tokens.size() || !isName(tokens.get(j))) {
                    continue;
                }
                excused.add(j);
                while (next(j, TokenType.DOT) && j + 2 < tokens.size() && isName(tokens.get(j + 2))) {
                    j += 2;
                    excused.add(j);
                }
                // Under an alias a table's own name no longer stands for its rows.
                String table = unquote(tokens.get(j)).toLowerCase(Locale.ROOT);
                boolean star = rules.wholeRows() && j + 1 < tokens.size() && tokens.get(j + 1).isOperator("*");
                boolean target = tokens.get(i - 1).is(TokenType.WORD) && !tokens.get(i - 1).isWord("FROM")
                        && !isJoin(i - 1, fromList[d]);
                String alias = markAlias(star ? j + 2 : j + 1, true, !target);
                if (alias == null || kind.tier() == Tier.DDL) {
                    rowNames.add(table);
                }
                tableNames.add(alias == null ? table : alias);
                if (!ctes.contains(table)) {
                    storedTableNames.add(alias == null ? table : alias);
                }
            }
        }

        /**
         * Whether the parentheses that open at {@code open}, where a table stands, hold tables ({@code (a JOIN b ON
         * ...)}, {@code ONLY (t)}) and not a query, whose columns are all named in it.
         */
        private boolean joinsTables(int open) {
            int first = open + 1;
            while (first < tokens.size() && tokens.get(first).is(TokenType.LPAREN)) {
                first++;
            }
            if (first >= tokens.size() || !(tokens.get(first).is(TokenType.WORD)
                    && QUERY_START.contains(tokens.get(first).upper()))) {
                return true;
            }
            for (int i = first; first > open + 1 && i < tokens.size() && depth[i] > depth[open]; i++) {
                if (depth[i] < depth[first] && tokens.get(i).isWord("JOIN")) {
                    return true; // ((SELECT ...) a JOIN t ON ...)
                }
            }
            return false;
        }

        /**
         * The FROM words that start a list of tables: those of a SELECT, DELETE or UPDATE in the same parentheses. The
         * FROM in {@code TRIM('x' FROM token)}, {@code EXTRACT(YEAR FROM born)} or {@code IS DISTINCT FROM} is
         * part of an expression, and what follows it is read.
         */
        private void findFromClauses() {
            boolean[] query = new boolean[tokens.size() + 1];
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (t.is(TokenType.LPAREN)) {
                    query[depth[i] + 1] = false;
                } else if (isLabel(i)) {
                    continue; // u.from is a column
                } else if (t.isWord("SELECT") || t.isWord("DELETE") || t.isWord("UPDATE")) {
                    query[depth[i]] = true;
                } else if (t.isWord("FROM") && query[depth[i]] && !tokens.get(i - 1).isWord("DISTINCT")
                        && FromWords.isClause(tokens, i)) {
                    fromClauses.add(i);
                }
            }
        }

        /**
         * JOIN and STRAIGHT_JOIN between tables, not a column's name nor {@code SELECT STRAIGHT_JOIN ...}. Where JOIN
         * is not reserved it can name a select item without AS ({@code SELECT id join, token FROM users}), so it only
         * counts {@code inFromList}.
         */
        private boolean isJoin(int i, boolean inFromList) {
            Token t = tokens.get(i);
            if (i == 0 || isLabel(i)) {
                return false;
            }
            Token prev = tokens.get(i - 1);
            return (t.isWord("JOIN") && (inFromList || reserved.contains("JOIN")))
                    || (t.isWord("STRAIGHT_JOIN") && reserved.contains("STRAIGHT_JOIN")
                            && !(prev.is(TokenType.WORD) && SELECT_MODIFIERS.contains(prev.upper())));
        }

        /** The USING of {@code DELETE FROM a USING b}, not of a join or of {@code ORDER BY x USING <}. */
        private boolean isUsingTables(int i) {
            return kind == StatementKind.DELETE && tokens.get(i).isWord("USING") && i + 1 < tokens.size()
                    && isName(tokens.get(i + 1)) && !next(i, TokenType.LPAREN) && !tokens.get(i + 1).isWord("OPERATOR");
        }

        /** Whether the token at {@code i} starts a table reference. */
        private boolean tablePosition(int i, boolean[] fromList, Set<Integer> groups) {
            if (i == 0) {
                return false;
            }
            Token prev = tokens.get(i - 1);
            if (prev.is(TokenType.COMMA)) {
                return fromList[depth[i]];
            }
            if (prev.is(TokenType.LPAREN) && groups.contains(i - 1)) {
                Token t = tokens.get(i); // FROM (a JOIN b ...), not FROM (SELECT ...)
                return !(t.isWord("SELECT") || t.isWord("WITH") || t.isWord("VALUES") || t.isWord("TABLE"));
            }
            if (!prev.is(TokenType.WORD) || isLabel(i - 1)) {
                return false;
            }
            String w = prev.upper();
            if (w.equals("UPDATE") && i >= 2 && tokens.get(i - 2).isWord("DO")) {
                return false; // ON CONFLICT ... DO UPDATE SET: assignments, not a table
            }
            if (w.equals("FROM")) {
                return fromClauses.contains(i - 1);
            }
            if (w.equals("JOIN") || w.equals("STRAIGHT_JOIN")) {
                return isJoin(i - 1, fromList[depth[i]]);
            }
            if (TABLE_BEFORE.contains(w)) {
                // TRUNCATE(token, 1) is a function, and in a query only TABLE names a table this way.
                return (!kind.isQuery() || w.equals("TABLE"))
                        && (!tokens.get(i).is(TokenType.LPAREN) || w.equals("UPDATE"));
            }
            if (w.equals("USING")) {
                // DELETE ... USING t; not JOIN ... USING (col), nor ALTER COLUMN c TYPE int USING expr
                return kind == StatementKind.DELETE && !tokens.get(i).is(TokenType.LPAREN);
            }
            if (CHANGE_VERBS.contains(kind) && w.equals(kind.name()) && i - 1 == firstWordIndex(w)
                    && !tokens.get(i).is(TokenType.LPAREN)) {
                return true; // INSERT t VALUES ..., with or without modifiers; not REPLACE(token, 'a', 'b')
            }
            if (w.equals("ON") && (kind == StatementKind.CREATE_INDEX || kind == StatementKind.DROP_INDEX)) {
                return true; // CREATE INDEX i ON t
            }
            return false;
        }

        private int firstWordIndex(String word) {
            for (int i = 0; i < tokens.size(); i++) {
                if (tokens.get(i).isWord(word)) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * {@code [AS] alias} after a table reference. With {@link Rules#wholeRows}, a base table's alias may not rename
         * its columns ({@code t AS x(a, b)}): {@code b} could be a masked column under a new name.
         *
         * @param read the table is one the statement reads, in a FROM list, and not the one it changes
         * @return the alias in lower case, or {@code null} when there is none
         */
        private String markAlias(int i, boolean baseTable, boolean read) throws SqlRejectedException {
            boolean as = i < tokens.size() && tokens.get(i).isWord("AS") && kind.tier() != Tier.DDL;
            if (i < tokens.size() && tokens.get(i).isWord("AS")) {
                i++;
            }
            Set<String> notAlias = read ? NOT_QUERY_ALIAS : NOT_ALIAS;
            if (i < tokens.size() && isName(tokens.get(i)) && !next(i, TokenType.DOT)
                    && (as || !(tokens.get(i).is(TokenType.WORD) && (notAlias.contains(tokens.get(i).upper())
                            || reserved.contains(tokens.get(i).upper()))))) {
                if (next(i, TokenType.LPAREN)) {
                    if (rules.wholeRows() && baseTable) {
                        throw new SqlRejectedException("A table alias with a column list (t AS x(a, b)) renames the "
                                + "table's columns, and connection '" + connection + "' masks columns. Use the "
                                + "column names, with AS for each one you rename.");
                    }
                    return null;
                }
                excused.add(i);
                String alias = unquote(tokens.get(i)).toLowerCase(Locale.ROOT);
                rowNames.add(alias);
                return alias;
            }
            return null;
        }

        /** Index names in {@code USE INDEX (...)}, {@code FORCE KEY FOR JOIN (...)} and the like. */
        private void markIndexHints() {
            for (int i = 0; i + 1 < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (!(t.isWord("USE") || t.isWord("FORCE") || t.isWord("IGNORE"))
                        || !(tokens.get(i + 1).isWord("INDEX") || tokens.get(i + 1).isWord("KEY"))) {
                    continue;
                }
                int open = i + 2;
                while (open < tokens.size() && tokens.get(open).is(TokenType.WORD) && open < i + 6) {
                    open++; // FOR JOIN, FOR ORDER BY, FOR GROUP BY
                }
                if (open >= tokens.size() || !tokens.get(open).is(TokenType.LPAREN)) {
                    continue;
                }
                int inner = depth[open] + 1;
                for (int j = open + 1; j < tokens.size() && depth[j] >= inner; j++) {
                    if (isName(tokens.get(j))) {
                        excused.add(j);
                    }
                }
            }
        }

        /** {@code WITH name AS (}, {@code , name AS (} and {@code name (cols) AS (}. */
        private void markCteNames() {
            for (int i = 0; i < tokens.size(); i++) {
                if (!tokens.get(i).isWord("AS") || !next(i, TokenType.LPAREN)) {
                    continue;
                }
                int j = i - 1;
                if (j >= 0 && tokens.get(j).is(TokenType.RPAREN)) {
                    j = opening(j) - 1;
                }
                if (j >= 0 && isName(tokens.get(j))) {
                    Token before = j > 0 ? tokens.get(j - 1) : null;
                    if (before != null && (before.isWord("WITH") || before.isWord("RECURSIVE")
                            || before.is(TokenType.COMMA))) {
                        excused.add(j);
                    }
                }
            }
        }

        /**
         * The columns a write sets: INSERT's column list, and the left side of each assignment after
         * UPDATE ... SET, INSERT ... SET and ON DUPLICATE KEY UPDATE. Setting a value does not reveal one.
         */
        private void markWriteTargets() {
            if (kind != StatementKind.UPDATE && kind != StatementKind.INSERT && kind != StatementKind.REPLACE) {
                return;
            }
            int top = statementStart();
            if (kind != StatementKind.UPDATE) {
                markInsertColumns(top);
            }
            for (int i = top; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (depth[i] != depth[top]) {
                    continue;
                }
                boolean assignments = t.isWord("SET")
                        || (t.isWord("UPDATE") && i >= 3 && tokens.get(i - 1).isWord("KEY")
                                && tokens.get(i - 2).isWord("DUPLICATE") && tokens.get(i - 3).isWord("ON"));
                if (assignments) {
                    markAssignments(i + 1);
                }
            }
        }

        /** The index of the statement's own INSERT, REPLACE or UPDATE word, after any WITH clause. */
        private int statementStart() {
            String word = kind == StatementKind.UPDATE ? "UPDATE" : kind == StatementKind.INSERT ? "INSERT" : "REPLACE";
            for (int i = 0; i < tokens.size(); i++) {
                if (depth[i] == 0 && tokens.get(i).isWord(word)) {
                    return i;
                }
            }
            return 0;
        }

        private void markInsertColumns(int start) {
            int i = start + 1;
            while (i < tokens.size() && (tokens.get(i).is(TokenType.WORD)
                    && (WRITE_MODIFIERS.contains(tokens.get(i).upper()) || tokens.get(i).isWord("INTO")))) {
                i++;
            }
            if (i < tokens.size() && isName(tokens.get(i))) {
                i++;
                if (i + 1 < tokens.size() && tokens.get(i).is(TokenType.DOT)) {
                    i += 2;
                }
            }
            if (i < tokens.size() && tokens.get(i).isWord("PARTITION")) {
                i = skipGroup(i + 1);
            }
            if (i >= tokens.size() || !tokens.get(i).is(TokenType.LPAREN)) {
                return;
            }
            int inner = depth[i] + 1;
            for (int j = i + 1; j < tokens.size() && depth[j] >= inner; j++) {
                if (depth[j] != inner) {
                    continue;
                }
                Token t = tokens.get(j);
                if (t.is(TokenType.WORD) && (t.isWord("SELECT") || t.isWord("WITH") || t.isWord("VALUES")
                        || t.isWord("TABLE"))) {
                    return; // INSERT INTO t (SELECT ...): a query, not a column list
                }
                boolean listItem = tokens.get(j - 1).is(TokenType.LPAREN) || tokens.get(j - 1).is(TokenType.COMMA)
                        || tokens.get(j - 1).is(TokenType.DOT);
                Token after = j + 1 < tokens.size() ? tokens.get(j + 1) : null;
                boolean ends = after != null && (after.is(TokenType.COMMA) || after.is(TokenType.RPAREN)
                        || after.is(TokenType.DOT));
                if (isName(t) && listItem && ends) {
                    excused.add(j);
                }
            }
        }

        /** {@code col = expr, t.col = expr, ...}: marks each left side. */
        private void markAssignments(int i) {
            int d = i < tokens.size() ? depth[i] : 0;
            boolean expectTarget = true;
            for (; i < tokens.size(); i++) {
                if (depth[i] < d) {
                    return;
                }
                if (depth[i] > d) {
                    continue;
                }
                Token t = tokens.get(i);
                if (t.is(TokenType.WORD) && (t.isWord("WHERE") || t.isWord("ORDER") || t.isWord("LIMIT")
                        || t.isWord("ON") || t.isWord("RETURNING") || t.isWord("SELECT") || t.isWord("VALUES"))) {
                    return;
                }
                if (t.is(TokenType.COMMA)) {
                    expectTarget = true;
                    continue;
                }
                if (expectTarget && isName(t)) {
                    int last = i;
                    if (next(i, TokenType.DOT) && i + 2 < tokens.size() && isName(tokens.get(i + 2))) {
                        last = i + 2;
                    }
                    if (last + 1 < tokens.size() && tokens.get(last + 1).isOperator("=")) {
                        excused.add(last);
                        i = last + 1;
                    }
                }
                expectTarget = false;
            }
        }

        private int skipGroup(int i) {
            if (i >= tokens.size() || !tokens.get(i).is(TokenType.LPAREN)) {
                return i;
            }
            int d = depth[i];
            for (int j = i + 1; j < tokens.size(); j++) {
                if (tokens.get(j).is(TokenType.RPAREN) && depth[j] == d) {
                    return j + 1;
                }
            }
            return tokens.size();
        }

        private boolean noDdlExpressions() {
            for (int i = 0; i < tokens.size(); i++) {
                Token t = tokens.get(i);
                if (t.is(TokenType.WORD) && DDL_EXPRESSIONS.contains(t.upper())) {
                    if (t.isWord("TABLE") && i > 0 && !isQueryTable(i)) {
                        continue; // CREATE TABLE, ALTER TABLE
                    }
                    return false;
                }
                if (t.isWord("DEFAULT") && next(i, TokenType.LPAREN)) {
                    return false; // an expression default can read other columns
                }
                if (t.isWord("USING") && kind == StatementKind.ALTER_TABLE && !(i + 1 < tokens.size()
                        && tokens.get(i + 1).is(TokenType.WORD) && INDEX_METHODS.contains(tokens.get(i + 1).upper()))) {
                    return false; // ALTER COLUMN c TYPE int USING c::int: a failed conversion quotes the value
                }
            }
            return true;
        }

        // ------------------------------------------------------------ helpers

        private boolean masked(String name) {
            for (GlobPattern p : masks) {
                if (p.matches(name)) {
                    return true;
                }
            }
            return false;
        }

        /** The index of the parenthesis that the one at {@code close} closes, or -1. */
        private int opening(int close) {
            int open = close;
            while (open >= 0 && !(tokens.get(open).is(TokenType.LPAREN) && depth[open] == depth[close])) {
                open--;
            }
            return open;
        }

        /**
         * Whether the word at {@code i} is a name although it is a keyword elsewhere: after a dot, or after AS
         * ({@code SELECT id AS from, token FROM users}), except the query of {@code CREATE VIEW v AS SELECT}.
         */
        private boolean isLabel(int i) {
            return i > 0 && (tokens.get(i - 1).is(TokenType.DOT) || (tokens.get(i - 1).isWord("AS")
                    && !(kind.tier() == Tier.DDL && QUERY_START.contains(tokens.get(i).upper()))));
        }

        private boolean next(int i, TokenType type) {
            return i + 1 < tokens.size() && tokens.get(i + 1).is(type);
        }
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DQ_STRING);
    }

    private static String unquote(Token t) {
        if (t.is(TokenType.DQ_STRING)) {
            return t.text().substring(1, t.text().length() - 1).replace("\"\"", "\"");
        }
        return t.name();
    }
}
