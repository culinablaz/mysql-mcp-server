package io.github.culinablaz.safersqlmcp.dialect.postgres.sql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.view.AlterView;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.execute.Execute;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.truncate.Truncate;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.util.TablesNamesFinder;

import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.FunctionCall;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import io.github.culinablaz.safersqlmcp.sql.token.FunctionCalls;
import io.github.culinablaz.safersqlmcp.sql.token.TableScan;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * Decides what a PostgreSQL statement is. Like the MySQL classifier, two readings must agree: {@link PostgresLexer}
 * tokens give the statement type and are scanned for refused words and functions, and JSqlParser parses a copy
 * with comments removed and strings replaced, whose type must match and whose tables, with the token scan's,
 * go to the data-reach checks. Anything either reading cannot handle is refused.
 *
 * <p>Accepted: SELECT (with WITH), TABLE, VALUES, SHOW and EXPLAIN as reads; INSERT, UPDATE, DELETE (with WITH
 * clauses that only read) and CALL as writes; CREATE, ALTER and DROP of tables, views and indexes, and TRUNCATE,
 * as DDL. Every read runs in a READ ONLY transaction, so the server itself refuses writes there; the deny-list
 * covers what any statement could still do beyond its own rows: sleeping, advisory locks, the server's files, large
 * objects, other sessions, settings, other servers ({@code dblink}) and functions that run SQL given as a string.
 *
 * <p>A write changes the one table it names: a second data-changing statement in a CTE, RETURNING (the result is
 * the row count) and CASCADE (which reaches objects the statement does not name) are refused.
 */
public final class PostgresClassifier {

    /** Longest SQL text accepted in one call. */
    public static final int MAX_SQL_CHARS = 100_000;
    private static final int MAX_PAREN_DEPTH = 64;
    private static final long PARSE_TIMEOUT_MS = 5_000;

    /** Functions with effects beyond the statement, or that run SQL passed as text. */
    static final Set<String> DENIED_FUNCTIONS = Set.of(
            "pg_sleep", "pg_sleep_for", "pg_sleep_until",
            "set_config", "setval", "pg_notify",
            "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf",
            "pg_stat_file", "pg_promote", "pg_switch_wal",
            "pg_create_restore_point", "pg_import_system_collations", "pg_drop_replication_slot",
            "pg_sync_replication_slots", "pg_snapshot", "pg_export_snapshot",
            "loread", "lowrite",
            // maintenance and server configuration
            "pg_nextoid", "pg_stop_making_pinned_objects", "pg_extension_config_dump", "gin_clean_pending_list",
            "pg_hba_file_rules", "pg_ident_file_mappings", "pg_show_all_file_settings",
            "query_to_xml", "query_to_xmlschema", "query_to_xml_and_xmlschema",
            "cursor_to_xml", "cursor_to_xmlschema",
            "ts_stat", "ts_rewrite", "crosstab", "crosstab2", "crosstab3", "crosstab4", "connectby",
            "xpath_table");
    /** Families of such functions, by name prefix. */
    static final List<String> DENIED_FUNCTION_PREFIXES = List.of(
            "pg_advisory_", "pg_try_advisory_", "pg_read_", "pg_ls_", "pg_file_", "pg_logdir_", "lo_", "dblink",
            "pg_create_", "pg_replication_", "pg_logical_", "pg_copy_", "pg_backup_", "pg_start_backup",
            "pg_stop_backup", "pg_wal_replay_", "pg_stat_reset", "pg_stat_statements_reset", "pg_reset_",
            "pg_log_", "pg_rotate_", "pg_restore_", "pg_clear_", "pg_buffercache_evict", "brin_summarize_", "brin_desummarize_",
            "binary_upgrade_",
            "table_to_xml", "schema_to_xml", "database_to_xml",
            "pgr_", "_pgr_"); // pgRouting runs the SQL it is given as text

    /** Functions that change a sequence: refused in reads, which must change nothing. */
    static final Set<String> SEQUENCE_FUNCTIONS = Set.of("nextval");

    /** Words that may not stand anywhere in a read: they write, lock, copy or create. */
    private static final Set<String> DENIED_IN_READS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE",
            "COPY", "INTO", "CALL", "LOCK", "NOTIFY");
    /** Statements that change rows: only the statement's own verb may be one of them. */
    private static final Set<String> DML_WORDS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE", "COPY",
            "CALL");
    /** Words never accepted in a write or DDL statement. */
    private static final Set<String> DENIED_IN_CHANGES = Set.of("LOCK", "NOTIFY", "LISTEN");

    private static final String ACCEPTED = " Accepted: SELECT, WITH, TABLE, VALUES, SHOW and EXPLAIN in run_query; "
            + "INSERT, UPDATE, DELETE and CALL in execute_write; CREATE, ALTER and DROP of tables, views and indexes, "
            + "and TRUNCATE, in execute_ddl.";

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
        Lead lead = leadingKind(tokens);
        StatementKind kind = lead.kind();
        if (kind == StatementKind.EXPLAIN) {
            return classifyExplain(sql, executable, tokens);
        }
        if (kind.tier() == Tier.READ) {
            checkReadTokens(tokens);
        } else {
            checkChangeTokens(tokens, lead);
            requireWhere(tokens, lead);
        }
        Set<String> identifiers = identifiers(tokens);
        Set<FunctionCall> calls = FunctionCalls.scan(tokens, kind);
        if (kind == StatementKind.SHOW) {
            checkShow(tokens);
            return Classification.read(kind, executable, Set.of(), identifiers, calls);
        }
        Statement statement = parseQuotingNames(tokens, kind);
        StatementKind parsed = astKind(statement);
        if (kind == StatementKind.ALTER_VIEW && parsed == StatementKind.ALTER_TABLE) {
            parsed = kind; // the parser's copy says ALTER TABLE, which PostgreSQL accepts for views too
        }
        if (parsed != kind) {
            throw new SqlRejectedException("The statement reads as " + kind.label() + " from its keywords but parses as "
                    + (parsed == null ? "something else" : parsed.label()) + ", so it was rejected to be safe.");
        }
        TableScan.Result scan = TableScan.scan(tokens);
        Set<TableRef> tables = tables(statement, kind, tokens, scan);
        Set<TableRef> targets = targets(statement, kind, tokens, tables);
        boolean dropsData = kind.isDrop() || (kind == StatementKind.ALTER_TABLE && alterDropsSomething(tokens));
        return new Classification(kind, executable, tables, targets, identifiers, dropsData, null, false,
                scan.cteNames(), calls);
    }

    /** The settings PostgreSQL also shows under a name of several words. */
    private static final Set<String> SHOW_PHRASES = Set.of("TIME ZONE", "TRANSACTION ISOLATION LEVEL",
            "SESSION AUTHORIZATION");

    /** {@code SHOW name}, where an extension's or the user's own setting has a dotted name ({@code SHOW app.tenant}). */
    private static void checkShow(List<Token> tokens) throws SqlRejectedException {
        boolean name = tokens.size() % 2 == 0;
        for (int i = 1; name && i < tokens.size(); i++) {
            Token t = tokens.get(i);
            name = i % 2 == 0 ? t.is(TokenType.DOT) : t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT);
        }
        if (!name && !SHOW_PHRASES.contains(tokens.stream().skip(1).map(t -> t.is(TokenType.WORD) ? t.upper() : "?")
                .collect(Collectors.joining(" ")))) {
            throw new SqlRejectedException("SHOW takes one setting name, as in SHOW work_mem, or ALL.");
        }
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

    /** The statement type and the index of its own verb (after any WITH clause). */
    private record Lead(StatementKind kind, int verb) {
    }

    private static Lead leadingKind(List<Token> tokens) throws SqlRejectedException {
        Token first = tokens.get(0);
        if (first.is(TokenType.LPAREN)) {
            return new Lead(StatementKind.SELECT, 0);
        }
        if (!first.is(TokenType.WORD)) {
            throw new SqlRejectedException("The statement must start with a keyword such as SELECT.");
        }
        String word = first.upper();
        StatementKind kind = switch (word) {
            case "SELECT" -> StatementKind.SELECT;
            case "WITH" -> null;
            case "TABLE" -> StatementKind.TABLE;
            case "VALUES" -> StatementKind.VALUES;
            case "SHOW" -> StatementKind.SHOW;
            case "EXPLAIN" -> StatementKind.EXPLAIN;
            case "INSERT" -> StatementKind.INSERT;
            case "UPDATE" -> StatementKind.UPDATE;
            case "DELETE" -> StatementKind.DELETE;
            case "CALL" -> StatementKind.CALL;
            case "TRUNCATE" -> StatementKind.TRUNCATE;
            case "CREATE" -> createKind(tokens);
            case "ALTER" -> alterKind(tokens);
            case "DROP" -> dropKind(tokens);
            default -> throw refused(word);
        };
        return kind == null ? withMain(tokens) : new Lead(kind, 0);
    }

    static SqlRejectedException refused(String keyword) {
        String reason = switch (keyword) {
            case "SET", "RESET" -> keyword + " is not allowed: it changes the session (time limits, read-only "
                    + "mode, search_path).";
            case "BEGIN", "START", "COMMIT", "END", "ROLLBACK", "ABORT", "SAVEPOINT", "RELEASE", "PREPARE" ->
                    "Transaction control is not allowed: every call runs in its own transaction.";
            case "MERGE" -> "MERGE is not supported. Use INSERT ... ON CONFLICT, UPDATE or DELETE.";
            case "GRANT", "REVOKE" -> keyword + " is not allowed: privileges are managed outside this server.";
            case "COPY" -> "COPY is not allowed: results come back in the tool response, and rows go in with INSERT.";
            case "DO", "EXECUTE", "DEALLOCATE", "LISTEN", "UNLISTEN", "NOTIFY", "DISCARD", "LOAD", "CHECKPOINT",
                    "DECLARE", "FETCH", "MOVE", "CLOSE", "LOCK", "VACUUM", "ANALYZE", "CLUSTER", "REINDEX",
                    "REFRESH", "SECURITY", "IMPORT", "COMMENT", "REASSIGN" -> keyword + " statements are not allowed.";
            default -> keyword + " statements are not supported.";
        };
        return new SqlRejectedException(reason + ACCEPTED);
    }

    private static StatementKind createKind(List<Token> tokens) throws SqlRejectedException {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (!t.is(TokenType.WORD)) {
                break;
            }
            switch (t.upper()) {
                case "TABLE":
                    return StatementKind.CREATE_TABLE;
                case "VIEW":
                    return StatementKind.CREATE_VIEW;
                case "INDEX":
                    return StatementKind.CREATE_INDEX;
                case "TEMP", "TEMPORARY", "GLOBAL", "LOCAL":
                    throw temporaryTables();
                case "OR", "REPLACE", "UNIQUE", "UNLOGGED", "RECURSIVE":
                    continue;
                default:
                    throw new SqlRejectedException("CREATE " + t.upper() + " is not supported: execute_ddl creates "
                            + "tables, views and indexes only.");
            }
        }
        throw new SqlRejectedException("Incomplete CREATE statement.");
    }

    private static StatementKind alterKind(List<Token> tokens) throws SqlRejectedException {
        String what = wordAt(tokens, 1);
        return switch (what) {
            case "TABLE" -> {
                if (wordAt(tokens, 2).equals("ALL")) {
                    throw new SqlRejectedException("ALTER TABLE ALL IN TABLESPACE is not allowed: it changes tables the "
                            + "statement does not name.");
                }
                yield StatementKind.ALTER_TABLE;
            }
            case "VIEW" -> StatementKind.ALTER_VIEW;
            default -> throw new SqlRejectedException("ALTER " + what + " is not supported: execute_ddl alters tables "
                    + "and views only.");
        };
    }

    private static StatementKind dropKind(List<Token> tokens) throws SqlRejectedException {
        String what = wordAt(tokens, 1);
        return switch (what) {
            case "TABLE" -> StatementKind.DROP_TABLE;
            case "VIEW" -> StatementKind.DROP_VIEW;
            case "INDEX" -> StatementKind.DROP_INDEX;
            default -> throw new SqlRejectedException("DROP " + what + " is not supported: execute_ddl drops tables, "
                    + "views and indexes only.");
        };
    }

    private static SqlRejectedException temporaryTables() {
        return new SqlRejectedException("Temporary tables are not allowed: they would outlive the call on a pooled "
                + "connection. Use a CTE (WITH) or a derived table instead.");
    }

    private static String wordAt(List<Token> tokens, int i) {
        return i < tokens.size() && tokens.get(i).is(TokenType.WORD) ? tokens.get(i).upper() : "";
    }

    /** The statement after a WITH clause: the first statement keyword outside parentheses. */
    private static Lead withMain(List<Token> tokens) throws SqlRejectedException {
        int depth = 0;
        Token prev = tokens.get(0);
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                if (depth == 0 && prev.is(TokenType.RPAREN)) {
                    return new Lead(StatementKind.SELECT, i);
                }
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.is(TokenType.WORD) && !prev.is(TokenType.DOT)) {
                switch (t.upper()) {
                    case "SELECT":
                        return new Lead(StatementKind.SELECT, i);
                    case "TABLE":
                        return new Lead(StatementKind.TABLE, i);
                    case "VALUES":
                        return new Lead(StatementKind.VALUES, i);
                    case "INSERT":
                        return new Lead(StatementKind.INSERT, i);
                    case "UPDATE":
                        return new Lead(StatementKind.UPDATE, i);
                    case "DELETE":
                        return new Lead(StatementKind.DELETE, i);
                    case "MERGE":
                        throw refused("MERGE");
                    default:
                        break;
                }
            }
            prev = t;
        }
        throw new SqlRejectedException("Could not find the statement that follows the WITH clause.");
    }

    /** Refused words and functions anywhere in a read, inside subqueries and CTEs too. */
    private static void checkReadTokens(List<Token> tokens) throws SqlRejectedException {
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.WORD) && !(i > 0 && tokens.get(i - 1).is(TokenType.DOT))) {
                String word = t.upper();
                if (DENIED_IN_READS.contains(word)) {
                    throw new SqlRejectedException(word.equals("INTO")
                            ? "SELECT ... INTO creates a table, and INTO is not allowed in a read."
                            : word + " is not allowed in a read. Use execute_write for changes.");
                }
                if (word.equals("FOR") && i + 1 < tokens.size() && (tokens.get(i + 1).isWord("SHARE")
                        || tokens.get(i + 1).isWord("NO") || tokens.get(i + 1).isWord("KEY"))) {
                    throw new SqlRejectedException("Row locks (FOR UPDATE, FOR SHARE) are not allowed in a read.");
                }
            }
            checkFunction(tokens, i, true);
        }
    }

    private static void checkFunction(List<Token> tokens, int i, boolean read) throws SqlRejectedException {
        Token t = tokens.get(i);
        if ((t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT)) && i + 1 < tokens.size()
                && tokens.get(i + 1).is(TokenType.LPAREN)) {
            String name = t.name().toLowerCase(Locale.ROOT);
            if (isDenied(name) || (read && SEQUENCE_FUNCTIONS.contains(name))) {
                throw new SqlRejectedException("The function " + t.name() + "() is not allowed" + (read ? " in a read" : "")
                        + ": it acts outside the statement (sleeping, locks, files, sessions, settings, sequences, other "
                        + "servers) or runs SQL given as text.");
            }
        }
    }

    /**
     * Rules for writes and DDL. A write changes the table its own verb names, so no other data-changing word may
     * stand anywhere in it; DDL may not reach objects it does not name, change ownership or switch off triggers and
     * row security.
     */
    private static void checkChangeTokens(List<Token> tokens, Lead lead) throws SqlRejectedException {
        StatementKind kind = lead.kind();
        boolean alter = kind == StatementKind.ALTER_TABLE || kind == StatementKind.ALTER_VIEW;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            }
            checkFunction(tokens, i, false);
            if (!t.is(TokenType.WORD) || (i > 0 && tokens.get(i - 1).is(TokenType.DOT))) {
                continue;
            }
            String word = t.upper();
            String before = i > 0 && tokens.get(i - 1).is(TokenType.WORD) ? tokens.get(i - 1).upper() : "";
            if (DML_WORDS.contains(word) && i != lead.verb()) {
                boolean conflictUpdate = word.equals("UPDATE") && before.equals("DO");
                boolean rowLock = word.equals("UPDATE") && (before.equals("FOR") || before.equals("KEY"));
                boolean foreignKeyAction = (word.equals("UPDATE") || word.equals("DELETE")) && before.equals("ON")
                        && kind.tier() == Tier.DDL;
                if (!conflictUpdate && !rowLock && !foreignKeyAction) {
                    throw new SqlRejectedException(word + " may not stand inside another statement: send each change "
                            + "as its own call. A WITH clause in a write may only read.");
                }
            }
            if (word.equals("INTO") && !(kind == StatementKind.INSERT && i == lead.verb() + 1)) {
                throw new SqlRejectedException("SELECT ... INTO creates a table and is not allowed. Use CREATE TABLE "
                        + "... AS in execute_ddl.");
            }
            if (word.equals("RETURNING")) {
                throw new SqlRejectedException("RETURNING is not supported: execute_write returns the number of rows "
                        + "changed. Read the rows with run_query.");
            }
            if (word.equals("CASCADE") && !before.equals("DELETE") && !before.equals("UPDATE")) {
                throw new SqlRejectedException("CASCADE is not allowed: it changes or drops objects the statement does "
                        + "not name. Change those objects first, then run this statement.");
            }
            if (DENIED_IN_CHANGES.contains(word)) {
                throw new SqlRejectedException(word + " is not allowed.");
            }
            if (kind.tier() == Tier.DDL && (word.equals("TEMP") || word.equals("TEMPORARY"))) {
                throw temporaryTables();
            }
            String after = i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.WORD) ? tokens.get(i + 1).upper() : "";
            boolean deniedInAlter = switch (word) {
                case "OWNER" -> after.equals("TO");
                case "SCHEMA" -> before.equals("SET");
                case "ENABLE", "DISABLE", "FORCE" -> true;
                default -> false;
            };
            if (alter && depth == 0 && deniedInAlter) {
                throw new SqlRejectedException("ALTER ... " + (word.equals("SCHEMA") ? "SET SCHEMA" : word)
                        + " is not allowed: it changes who may read or change the object, switches off its triggers "
                        + "or row security, or moves it to another schema.");
            }
        }
    }

    /**
     * An UPDATE or DELETE needs a WHERE of its own, as MySQL's {@code sql_safe_updates} asks there: one without it is
     * more often a mistake than a wish, and on a small table the affected-row limit would not stop it.
     */
    private static void requireWhere(List<Token> tokens, Lead lead) throws SqlRejectedException {
        if (lead.kind() != StatementKind.UPDATE && lead.kind() != StatementKind.DELETE) {
            return;
        }
        int depth = 0;
        for (int i = lead.verb(); i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.isWord("WHERE") && !tokens.get(i - 1).is(TokenType.DOT)) {
                return;
            }
        }
        throw new SqlRejectedException("This " + lead.kind().label() + " has no WHERE clause, so it would change every "
                + "row of the table. Add a WHERE that names the rows. If the user really wants every row changed, ask "
                + "them first, then write WHERE true.");
    }

    /** Whether a function is refused by its name (lower case), in every statement. */
    public static boolean isDenied(String function) {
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
        if (inner.kind().isDml() && analyze) {
            throw new SqlRejectedException("EXPLAIN ANALYZE runs the statement, so it explains only SELECT, TABLE and "
                    + "VALUES. Use EXPLAIN without ANALYZE for a write.");
        }
        if (!inner.kind().isQuery() && !inner.kind().isDml()) {
            throw new SqlRejectedException("EXPLAIN explains SELECT, TABLE, VALUES, INSERT, UPDATE and DELETE "
                    + "statements.");
        }
        return Classification.explain(inner, executable, analyze);
    }

    // ---------------------------------------------------------------- JSqlParser

    /**
     * The text JSqlParser sees: comments gone, every string replaced by {@code 's'}, and a space wherever two tokens
     * would otherwise form a comment opener such as {@code --}.
     */
    public static String placeholderSql(List<Token> tokens) {
        return placeholderSql(tokens, Map.of());
    }

    /** Like {@link #placeholderSql(List)}, with the tokens in {@code rewritten} replaced (by nothing, if empty). */
    private static String placeholderSql(List<Token> tokens, Map<Integer, String> rewritten) {
        StringBuilder sb = new StringBuilder();
        char last = ' ';
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            String text = rewritten.containsKey(i) ? rewritten.get(i) : t.isLiteralText() ? "'s'" : t.text();
            if (text.isEmpty()) {
                continue;
            }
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

    /**
     * Words JSqlParser reserves that PostgreSQL reads as ordinary names. When the parser cannot read a statement that
     * uses one, they go to the parser in double quotes (lower case, as PostgreSQL folds them) and it is parsed once
     * more. Only the parser's copy changes: the lexer's checks and the table scan still read the statement as
     * PostgreSQL will.
     */
    private static final Set<String> NOT_POSTGRES_KEYWORDS = Set.of("ABSENT", "CONNECT_BY_ROOT", "CSV", "EXCLUDES",
            "EXTEND", "FBV", "FINAL", "INCLUDES", "MINUS", "NOCYCLE", "OUTPUT", "PIVOT", "PREFERRING", "PREWHERE",
            "PASSWORD", "PRIOR", "RETURNS", "SAMPLE", "SCRIPT", "SEMI", "SETTINGS", "STATEMENT", "UNPIVOT", "VERIFY");

    /**
     * Parses the parser's copy of the statement. PostgreSQL syntax JSqlParser does not know, and that does not change
     * which tables the statement names, is left out of the copy: {@code ONLY} before a table (no inheritance children),
     * {@code CONCURRENTLY}, {@code RESTART IDENTITY}, {@code CONTINUE IDENTITY} and a constraint's {@code NOT VALID}; and {@code ALTER VIEW} goes as
     * {@code ALTER TABLE}.
     */
    private static Statement parseQuotingNames(List<Token> tokens, StatementKind kind) throws SqlRejectedException {
        Map<Integer, String> rewritten = new HashMap<>();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            if (!t.is(TokenType.WORD) || (prev != null && prev.is(TokenType.DOT))) {
                continue;
            }
            boolean tableFollows = prev != null && prev.is(TokenType.WORD) && Set.of("UPDATE", "FROM", "JOIN",
                    "TRUNCATE", "TABLE", "ON", "EXISTS").contains(prev.upper());
            if ((t.isWord("ONLY") && tableFollows) || t.isWord("CONCURRENTLY")) {
                rewritten.put(i, "");
            } else if (kind == StatementKind.TRUNCATE && (t.isWord("RESTART") || t.isWord("CONTINUE"))
                    && i + 1 < tokens.size() && tokens.get(i + 1).isWord("IDENTITY")) {
                rewritten.put(i, "");
                rewritten.put(i + 1, "");
            } else if (kind == StatementKind.ALTER_TABLE && t.isWord("VALID") && prev != null && prev.isWord("NOT")) {
                rewritten.put(i - 1, ""); // ADD CONSTRAINT ... NOT VALID: checked for new rows only
                rewritten.put(i, "");
            } else if (kind == StatementKind.ALTER_VIEW && i == 1) {
                rewritten.put(i, "TABLE");
            }
        }
        try {
            return parse(placeholderSql(tokens, rewritten));
        } catch (SqlRejectedException e) {
            boolean quoted = false;
            for (int i = 0; i < tokens.size(); i++) {
                if (readsAsName(tokens, i) && !rewritten.containsKey(i)) {
                    rewritten.put(i, "\"" + tokens.get(i).text().toLowerCase(Locale.ROOT) + "\"");
                    quoted = true;
                }
            }
            if (!quoted) {
                throw e;
            }
            try {
                return parse(placeholderSql(tokens, rewritten));
            } catch (SqlRejectedException again) {
                throw e;
            }
        }
    }

    private static boolean readsAsName(List<Token> tokens, int i) {
        Token t = tokens.get(i);
        if (!t.is(TokenType.WORD)) {
            return false;
        }
        if (NOT_POSTGRES_KEYWORDS.contains(t.upper())) {
            return true;
        }
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        return t.isWord("CURRENT") && (next == null || !(next.isWord("ROW") || next.isWord("OF")))
                && (prev == null || !prev.isWord("WHERE"));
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
        if (st instanceof Insert) {
            return StatementKind.INSERT;
        }
        if (st instanceof Update) {
            return StatementKind.UPDATE;
        }
        if (st instanceof Delete) {
            return StatementKind.DELETE;
        }
        if (st instanceof Execute execute) {
            return execute.getExecType() == Execute.ExecType.CALL ? StatementKind.CALL : null;
        }
        if (st instanceof CreateTable) {
            return StatementKind.CREATE_TABLE;
        }
        if (st instanceof CreateView) {
            return StatementKind.CREATE_VIEW;
        }
        if (st instanceof CreateIndex) {
            return StatementKind.CREATE_INDEX;
        }
        if (st instanceof Alter) {
            return StatementKind.ALTER_TABLE;
        }
        if (st instanceof AlterView) {
            return StatementKind.ALTER_VIEW;
        }
        if (st instanceof Drop drop) {
            String type = drop.getType() == null ? "" : drop.getType().toUpperCase(Locale.ROOT);
            return switch (type) {
                case "TABLE" -> StatementKind.DROP_TABLE;
                case "VIEW" -> StatementKind.DROP_VIEW;
                case "INDEX" -> StatementKind.DROP_INDEX;
                default -> null;
            };
        }
        if (st instanceof Truncate) {
            return StatementKind.TRUNCATE;
        }
        return null;
    }

    /**
     * JSqlParser's tables plus the ones {@link TableScan} finds in the tokens. A name the parser gives that does not
     * read as one or two parts makes the tables unknown, which the policy treats as any table.
     */
    private static Set<TableRef> tables(Statement st, StatementKind kind, List<Token> tokens, TableScan.Result scan) {
        if (kind == StatementKind.VALUES) {
            return Set.of();
        }
        if (kind == StatementKind.DROP_INDEX) {
            return droppedIndexes(tokens);
        }
        if (kind == StatementKind.TRUNCATE) {
            return truncatedTables(tokens);
        }
        Set<String> names;
        try {
            names = new TablesNamesFinder<Void>().getTables(st);
        } catch (RuntimeException e) {
            return null;
        }
        if (kind == StatementKind.CREATE_INDEX) {
            names = new LinkedHashSet<>(names);
            names.add(((CreateIndex) st).getTable().getFullyQualifiedName());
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
            if (ref.schema() == null && (scan.cteNames().contains(ref.name().toLowerCase(Locale.ROOT))
                    || ref.name().equals("ONLY") || ref.name().equals("only"))) {
                continue; // a CTE, or FROM ONLY t (ONLY is reserved, so a table of that name is always quoted)
            }
            out.add(ref);
        }
        return out;
    }

    /** Tables whose rows or definition the statement changes. */
    private static Set<TableRef> targets(Statement st, StatementKind kind, List<Token> tokens, Set<TableRef> all) {
        Set<TableRef> out = new LinkedHashSet<>();
        switch (kind) {
            case INSERT -> add(out, ((Insert) st).getTable());
            case UPDATE -> add(out, ((Update) st).getTable());
            case DELETE -> add(out, ((Delete) st).getTable());
            case CREATE_TABLE -> add(out, ((CreateTable) st).getTable());
            case CREATE_VIEW -> add(out, ((CreateView) st).getView());
            case CREATE_INDEX -> add(out, ((CreateIndex) st).getTable());
            default -> {
                if (kind.tier() == Tier.DDL && all != null) {
                    out.addAll(all);
                }
            }
        }
        return out;
    }

    private static void add(Set<TableRef> out, Table table) {
        if (table != null) {
            TableRef ref = parseName(table.getFullyQualifiedName());
            if (ref != null) {
                out.add(ref);
            }
        }
    }

    /**
     * {@code DROP INDEX [CONCURRENTLY] [IF EXISTS] name [, ...]}: the indexes, which live in their table's schema, as
     * the names the policy checks. {@code null} when a name cannot be read.
     */
    private static Set<TableRef> droppedIndexes(List<Token> tokens) {
        int i = 2;
        if (tokens.size() > i && tokens.get(i).isWord("CONCURRENTLY")) {
            i++;
        }
        if (tokens.size() > i + 1 && tokens.get(i).isWord("IF") && tokens.get(i + 1).isWord("EXISTS")) {
            i += 2;
        }
        return nameList(tokens, i, Set.of("RESTRICT"));
    }

    /** {@code TRUNCATE [TABLE] [ONLY] name [*] [, ...] [RESTART | CONTINUE IDENTITY]}: every table it empties. */
    private static Set<TableRef> truncatedTables(List<Token> tokens) {
        int i = 1;
        if (tokens.size() > i && tokens.get(i).isWord("TABLE")) {
            i++;
        }
        return nameList(tokens, i, Set.of("RESTART", "CONTINUE", "RESTRICT"));
    }

    /**
     * A comma-separated list of names from {@code i} up to one of {@code ends} (which must then end the statement
     * after at most one more word) or the end, each optionally after ONLY and before {@code *}. {@code null} when a
     * name cannot be read.
     */
    private static Set<TableRef> nameList(List<Token> tokens, int i, Set<String> ends) {
        Set<TableRef> out = new LinkedHashSet<>();
        List<Token> name = new ArrayList<>();
        for (; i <= tokens.size(); i++) {
            Token t = i < tokens.size() ? tokens.get(i) : null;
            boolean end = t != null && t.is(TokenType.WORD) && ends.contains(t.upper());
            if (t == null || t.is(TokenType.COMMA) || end) {
                if (!name.isEmpty() && name.get(0).isWord("ONLY")) {
                    name.remove(0);
                }
                if (!name.isEmpty() && name.get(name.size() - 1).isOperator("*")) {
                    name.remove(name.size() - 1);
                }
                TableRef ref = name.size() == 1 && isName(name.get(0)) ? new TableRef(null, fold(name.get(0)))
                        : name.size() == 3 && isName(name.get(0)) && name.get(1).is(TokenType.DOT) && isName(name.get(2))
                                ? new TableRef(fold(name.get(0)), fold(name.get(2))) : null;
                if (ref == null) {
                    return null;
                }
                out.add(ref);
                name.clear();
                if (end) {
                    return i + 2 >= tokens.size() ? out : null;
                }
            } else {
                name.add(t);
            }
        }
        return out;
    }

    private static boolean alterDropsSomething(List<Token> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if ((t.isWord("DROP") || t.isWord("DETACH")) && !tokens.get(i - 1).is(TokenType.DOT)) {
                return true;
            }
        }
        return false;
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
