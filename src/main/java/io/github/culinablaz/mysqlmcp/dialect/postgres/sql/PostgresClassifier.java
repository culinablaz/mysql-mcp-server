package io.github.culinablaz.mysqlmcp.dialect.postgres.sql;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.util.TablesNamesFinder;

import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.FunctionCall;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.StatementKind;
import io.github.culinablaz.mysqlmcp.sql.TableRef;
import io.github.culinablaz.mysqlmcp.sql.token.FunctionCalls;
import io.github.culinablaz.mysqlmcp.sql.token.TableScan;
import io.github.culinablaz.mysqlmcp.sql.token.Token;
import io.github.culinablaz.mysqlmcp.sql.token.TokenType;

/**
 * Decides what a PostgreSQL statement is. Like the MySQL classifier, two readings must agree: {@link PostgresLexer}
 * tokens give the statement type and are scanned for refused words and functions, and JSqlParser parses a copy
 * with comments removed and strings replaced, whose type must match and whose tables, with the token scan's,
 * go to the data-reach checks. Anything either reading cannot handle is refused.
 *
 * <p>Only reads are accepted for now: SELECT (with WITH), TABLE, VALUES, SHOW and EXPLAIN of those. Every read
 * runs in a READ ONLY transaction, so the server itself refuses writes; the deny-list covers what such a
 * transaction still allows: sleeping, advisory locks, the server's files, large objects, other sessions,
 * settings, other servers ({@code dblink}) and functions that run SQL given as a string.
 */
public final class PostgresClassifier {

    /** Longest SQL text accepted in one call. */
    public static final int MAX_SQL_CHARS = 100_000;
    private static final int MAX_PAREN_DEPTH = 64;
    private static final long PARSE_TIMEOUT_MS = 5_000;

    /** Functions with effects beyond the statement, or that run SQL passed as text. */
    static final Set<String> DENIED_FUNCTIONS = Set.of(
            "pg_sleep", "pg_sleep_for", "pg_sleep_until",
            "set_config", "nextval", "setval", "pg_notify",
            "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf", "pg_rotate_logfile",
            "pg_log_backend_memory_contexts", "pg_stat_file", "pg_promote", "pg_switch_wal",
            "pg_create_restore_point", "pg_import_system_collations", "pg_drop_replication_slot",
            "pg_sync_replication_slots", "pg_snapshot", "pg_export_snapshot",
            "loread", "lowrite",
            "query_to_xml", "query_to_xmlschema", "query_to_xml_and_xmlschema",
            "cursor_to_xml", "cursor_to_xmlschema",
            "ts_stat", "ts_rewrite", "crosstab", "crosstab2", "crosstab3", "crosstab4", "connectby");
    /** Families of such functions, by name prefix. */
    static final List<String> DENIED_FUNCTION_PREFIXES = List.of(
            "pg_advisory_", "pg_try_advisory_", "pg_read_", "pg_ls_", "pg_file_", "pg_logdir_", "lo_", "dblink",
            "pg_create_", "pg_replication_", "pg_logical_", "pg_copy_", "pg_backup_", "pg_start_backup",
            "pg_stop_backup", "pg_wal_replay_", "pg_stat_reset", "pg_stat_statements_reset", "pg_reset_",
            "table_to_xml", "schema_to_xml", "database_to_xml");

    /** Words that may not stand anywhere in a read: they write, lock, copy or create. */
    private static final Set<String> DENIED_IN_READS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE",
            "COPY", "INTO", "CALL", "LOCK", "NOTIFY");

    private static final Set<String> WRITE_STARTS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "CALL", "CREATE",
            "ALTER", "DROP", "TRUNCATE", "COMMENT", "GRANT", "REVOKE", "REINDEX", "CLUSTER", "VACUUM", "ANALYZE",
            "REFRESH", "COPY", "IMPORT", "SECURITY", "LOCK");

    private static final AtomicInteger PARSER_THREADS = new AtomicInteger();
    private static final ExecutorService PARSER_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pg-sql-parser-" + PARSER_THREADS.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    /**
     * Classifies one statement.
     *
     * @throws SqlRejectedException when it is not allowed, or cannot be classified with confidence
     */
    public Classification classify(String sql) throws SqlRejectedException {
        List<Token> tokens = lex(sql);
        String executable = sql.substring(0, tokens.get(tokens.size() - 1).end());
        StatementKind kind = leadingKind(tokens);
        if (kind == StatementKind.EXPLAIN) {
            return classifyExplain(sql, executable, tokens);
        }
        checkTokens(tokens);
        Set<String> identifiers = identifiers(tokens);
        Set<FunctionCall> calls = FunctionCalls.scan(tokens, kind);
        if (kind == StatementKind.SHOW) {
            if (tokens.size() != 2 || !tokens.get(1).is(TokenType.WORD)) {
                throw new SqlRejectedException("SHOW takes one setting name, as in SHOW work_mem, or ALL.");
            }
            return Classification.read(kind, executable, Set.of(), identifiers, calls);
        }
        Statement statement = parse(placeholderSql(tokens));
        StatementKind parsed = astKind(statement);
        if (parsed != kind) {
            throw new SqlRejectedException("The statement reads as " + kind.label() + " from its keywords but parses as "
                    + (parsed == null ? "something else" : parsed.label()) + ", so it was rejected to be safe.");
        }
        TableScan.Result scan = TableScan.scan(tokens);
        Set<TableRef> tables = tables(statement, kind, scan);
        return new Classification(kind, executable, tables, Set.of(), identifiers, false, null, false,
                scan.cteNames(), calls);
    }

    // ---------------------------------------------------------------- lexing

    private static List<Token> lex(String sql) throws SqlRejectedException {
        if (sql == null || sql.isBlank()) {
            throw new SqlRejectedException("The SQL is empty.");
        }
        if (sql.length() > MAX_SQL_CHARS) {
            throw new SqlRejectedException("The SQL is longer than " + MAX_SQL_CHARS + " characters.");
        }
        List<Token> tokens = PostgresLexer.tokenize(sql);
        int end = tokens.size();
        if (end > 0 && tokens.get(end - 1).is(TokenType.SEMICOLON)) {
            end--;
        }
        tokens = tokens.subList(0, end);
        if (tokens.isEmpty()) {
            throw new SqlRejectedException("The SQL contains no statement, only comments or a semicolon.");
        }
        int depth = 0;
        for (Token t : tokens) {
            if (t.is(TokenType.SEMICOLON)) {
                throw new SqlRejectedException("Send one statement per call: remove the ';' and run the statements "
                        + "separately.");
            }
            if (t.is(TokenType.LPAREN) && ++depth > MAX_PAREN_DEPTH) {
                throw new SqlRejectedException("The SQL is nested more than " + MAX_PAREN_DEPTH + " parentheses deep.");
            }
            if (t.is(TokenType.RPAREN) && --depth < 0) {
                throw new SqlRejectedException("The SQL has unbalanced parentheses.");
            }
        }
        if (depth != 0) {
            throw new SqlRejectedException("The SQL has unbalanced parentheses.");
        }
        return List.copyOf(tokens);
    }

    // ---------------------------------------------------------------- statement type from tokens

    private static StatementKind leadingKind(List<Token> tokens) throws SqlRejectedException {
        Token first = tokens.get(0);
        if (first.is(TokenType.LPAREN)) {
            return StatementKind.SELECT;
        }
        if (!first.is(TokenType.WORD)) {
            throw new SqlRejectedException("The statement must start with a keyword such as SELECT.");
        }
        String word = first.upper();
        return switch (word) {
            case "SELECT" -> StatementKind.SELECT;
            case "WITH" -> withMainKind(tokens);
            case "TABLE" -> StatementKind.TABLE;
            case "VALUES" -> StatementKind.VALUES;
            case "SHOW" -> StatementKind.SHOW;
            case "EXPLAIN" -> StatementKind.EXPLAIN;
            default -> throw refused(word);
        };
    }

    static SqlRejectedException refused(String keyword) {
        String reason;
        if (WRITE_STARTS.contains(keyword)) {
            reason = keyword + " statements are not available: PostgreSQL connections only run reads for now.";
        } else {
            reason = switch (keyword) {
                case "SET", "RESET" -> keyword + " is not allowed: it changes the session (time limits, read-only "
                        + "mode, search_path).";
                case "BEGIN", "START", "COMMIT", "END", "ROLLBACK", "ABORT", "SAVEPOINT", "RELEASE", "PREPARE" ->
                        "Transaction control is not allowed: every call runs in its own transaction.";
                case "DO", "EXECUTE", "DEALLOCATE", "LISTEN", "UNLISTEN", "NOTIFY", "DISCARD", "LOAD", "CHECKPOINT",
                        "DECLARE", "FETCH", "MOVE", "CLOSE" -> keyword + " statements are not allowed.";
                default -> keyword + " statements are not supported.";
            };
        }
        return new SqlRejectedException(reason + " Accepted in run_query: SELECT, WITH ... SELECT, TABLE, VALUES, SHOW "
                + "and EXPLAIN.");
    }

    /** The statement after a WITH clause: the first statement keyword outside parentheses. */
    private static StatementKind withMainKind(List<Token> tokens) throws SqlRejectedException {
        int depth = 0;
        Token prev = tokens.get(0);
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                if (depth == 0 && prev.is(TokenType.RPAREN)) {
                    return StatementKind.SELECT;
                }
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.is(TokenType.WORD) && !prev.is(TokenType.DOT)) {
                switch (t.upper()) {
                    case "SELECT":
                        return StatementKind.SELECT;
                    case "TABLE":
                        return StatementKind.TABLE;
                    case "VALUES":
                        return StatementKind.VALUES;
                    case "INSERT", "UPDATE", "DELETE", "MERGE":
                        throw refused(t.upper());
                    default:
                        break;
                }
            }
            prev = t;
        }
        throw new SqlRejectedException("Could not find the statement that follows the WITH clause.");
    }

    /** Refused words and functions anywhere in a read, inside subqueries and CTEs too. */
    private static void checkTokens(List<Token> tokens) throws SqlRejectedException {
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.WORD)) {
                String word = t.upper();
                if (DENIED_IN_READS.contains(word)) {
                    throw new SqlRejectedException(word.equals("INTO")
                            ? "SELECT ... INTO creates a table, and INTO is not allowed in a read."
                            : word + " is not allowed in a read: PostgreSQL connections only run reads for now.");
                }
                if (word.equals("FOR") && i + 1 < tokens.size() && (tokens.get(i + 1).isWord("SHARE")
                        || tokens.get(i + 1).isWord("NO") || tokens.get(i + 1).isWord("KEY"))) {
                    throw new SqlRejectedException("Row locks (FOR UPDATE, FOR SHARE) are not allowed in a read.");
                }
            }
            if ((t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT)) && i + 1 < tokens.size()
                    && tokens.get(i + 1).is(TokenType.LPAREN) && isDenied(t.name().toLowerCase(Locale.ROOT))) {
                throw new SqlRejectedException("The function " + t.name() + "() is not allowed: it acts outside the "
                        + "statement (sleeping, locks, files, sessions, settings, sequences, other servers) or runs SQL "
                        + "given as text.");
            }
        }
    }

    static boolean isDenied(String function) {
        if (DENIED_FUNCTIONS.contains(function)) {
            return true;
        }
        for (String prefix : DENIED_FUNCTION_PREFIXES) {
            if (function.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> identifiers(List<Token> tokens) {
        Set<String> out = new LinkedHashSet<>();
        for (Token t : tokens) {
            if (t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT)) {
                out.add(t.name().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- EXPLAIN

    /**
     * {@code EXPLAIN [ANALYZE] [VERBOSE] statement} or {@code EXPLAIN (option [value], ...) statement}, where the
     * statement is a query. ANALYZE runs it, inside the same read-only transaction.
     */
    private Classification classifyExplain(String sql, String executable, List<Token> tokens)
            throws SqlRejectedException {
        int i = 1;
        boolean analyze = false;
        if (i < tokens.size() && tokens.get(i).is(TokenType.LPAREN)) {
            int close = i + 1;
            while (close < tokens.size() && !tokens.get(close).is(TokenType.RPAREN)) {
                close++;
            }
            if (close >= tokens.size()) {
                throw new SqlRejectedException("The EXPLAIN options are not closed with ')'.");
            }
            for (int j = i + 1; j < close; j++) {
                Token option = tokens.get(j);
                if (option.isWord("ANALYZE")) {
                    Token value = j + 1 < close ? tokens.get(j + 1) : null;
                    analyze = value == null || value.is(TokenType.COMMA) || !(value.isWord("FALSE")
                            || value.isWord("OFF") || (value.is(TokenType.NUMBER) && value.text().equals("0")));
                }
            }
            i = close + 1;
        } else {
            while (i < tokens.size() && (tokens.get(i).isWord("ANALYZE") || tokens.get(i).isWord("ANALYSE")
                    || tokens.get(i).isWord("VERBOSE"))) {
                analyze |= !tokens.get(i).isWord("VERBOSE");
                i++;
            }
        }
        if (i >= tokens.size()) {
            throw new SqlRejectedException("EXPLAIN needs a statement.");
        }
        String innerSql = sql.substring(tokens.get(i).start(), tokens.get(tokens.size() - 1).end());
        Classification inner = classify(innerSql);
        if (!inner.kind().isQuery()) {
            throw new SqlRejectedException("run_query can EXPLAIN SELECT, TABLE and VALUES statements.");
        }
        return Classification.explain(inner, executable, analyze);
    }

    // ---------------------------------------------------------------- JSqlParser

    /**
     * The text JSqlParser sees: comments gone, every string replaced by {@code 's'}, and a space wherever two tokens
     * would otherwise form a comment opener such as {@code --}.
     */
    static String placeholderSql(List<Token> tokens) {
        StringBuilder sb = new StringBuilder();
        char last = ' ';
        for (Token t : tokens) {
            String text = t.isLiteralText() ? "'s'" : t.text();
            if (sb.length() > 0 && (t.spaceBefore() || mustSeparate(last, text.charAt(0)))) {
                sb.append(' ');
            }
            sb.append(text);
            last = text.charAt(text.length() - 1);
        }
        return sb.toString();
    }

    private static boolean mustSeparate(char a, char b) {
        return (a == '-' && b == '-') || (a == '/' && b == '*') || (a == '*' && b == '/');
    }

    private static Statement parse(String sql) throws SqlRejectedException {
        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(sql, PARSER_EXECUTOR,
                    parser -> parser.withTimeOut(PARSE_TIMEOUT_MS).withUnsupportedStatements(false));
        } catch (JSQLParserException e) {
            throw new SqlRejectedException("The SQL parser could not read this statement. If it is valid PostgreSQL, "
                    + "rewrite it with more common syntax, and put names that are also keywords in double quotes.", e);
        } catch (StackOverflowError | RuntimeException e) {
            throw new SqlRejectedException("The SQL parser could not read this statement.");
        }
        if (statements == null || statements.size() != 1) {
            throw new SqlRejectedException("Send exactly one statement per call.");
        }
        Statement statement = statements.get(0);
        if (statement == null || statement instanceof UnsupportedStatement) {
            throw new SqlRejectedException("The SQL parser does not support this statement.");
        }
        return statement;
    }

    private static StatementKind astKind(Statement st) {
        if (st instanceof Values) {
            return StatementKind.VALUES;
        }
        if (st instanceof TableStatement) {
            return StatementKind.TABLE;
        }
        if (st instanceof Select) {
            return StatementKind.SELECT;
        }
        return null;
    }

    /**
     * JSqlParser's tables plus the ones {@link TableScan} finds in the tokens. A name the parser gives that does not
     * read as one or two parts makes the tables unknown, which the policy treats as any table.
     */
    private static Set<TableRef> tables(Statement st, StatementKind kind, TableScan.Result scan) {
        if (kind == StatementKind.VALUES) {
            return Set.of();
        }
        Set<String> names;
        try {
            names = new TablesNamesFinder<Void>().getTables(st);
        } catch (RuntimeException e) {
            return null;
        }
        Set<TableRef> out = new LinkedHashSet<>();
        for (String name : names) {
            TableRef ref = parseName(name);
            if (ref == null) {
                return null;
            }
            out.add(ref);
        }
        for (TableRef ref : scan.tables()) {
            if (ref.schema() == null && scan.cteNames().contains(ref.name().toLowerCase(Locale.ROOT))) {
                continue;
            }
            out.add(ref);
        }
        return out;
    }

    /**
     * {@code t}, {@code s.t}, {@code "My Table"} or {@code s."T"} as a table reference; unquoted parts fold to lower
     * case, as PostgreSQL folds them. {@code null} for anything else.
     */
    static TableRef parseName(String text) {
        List<Token> tokens;
        try {
            tokens = PostgresLexer.tokenize(text);
        } catch (SqlRejectedException e) {
            return null;
        }
        if (tokens.size() == 1 && isName(tokens.get(0))) {
            return new TableRef(null, fold(tokens.get(0)));
        }
        if (tokens.size() == 3 && isName(tokens.get(0)) && tokens.get(1).is(TokenType.DOT) && isName(tokens.get(2))) {
            return new TableRef(fold(tokens.get(0)), fold(tokens.get(2)));
        }
        return null;
    }

    private static boolean isName(Token t) {
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT);
    }

    private static String fold(Token t) {
        return t.is(TokenType.QUOTED_IDENT) ? t.name() : t.text().toLowerCase(Locale.ROOT);
    }
}
