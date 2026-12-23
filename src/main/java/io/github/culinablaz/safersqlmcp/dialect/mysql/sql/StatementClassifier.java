package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.DescribeStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.RenameTableStatement;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.view.AlterView;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.execute.Execute;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.truncate.Truncate;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.upsert.Upsert;
import net.sf.jsqlparser.statement.upsert.UpsertType;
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
 * Decides what a statement is, independent of any connection profile.
 *
 * <p>Two independent readings must agree before a statement is accepted:
 * <ol>
 *   <li>{@link SqlLexer} tokens, lexed the way MySQL lexes them, determine the statement type
 *       from its leading keywords and are scanned for forbidden keywords and functions.</li>
 *   <li>JSqlParser parses a copy with every comment removed and every string literal replaced by
 *       a placeholder, so it sees exactly the code MySQL will run. Its statement type must match,
 *       and its syntax tree supplies the table names for the data-reach checks.</li>
 * </ol>
 * Anything either reading cannot handle is rejected.
 */
public final class StatementClassifier {

    /** Engines that keep the rows an ALTER TABLE copies into them. */
    private static final Set<String> KEEPS_ROWS = Set.of("INNODB", "NDB", "NDBCLUSTER", "ROCKSDB", "MYISAM", "ARIA",
            "ARCHIVE", "CSV");
    /** Words in ALTER TABLE after which a table, column, index or constraint name follows. */
    private static final Set<String> BEFORE_NAME = Set.of("TABLE", "ADD", "COLUMN", "MODIFY", "CHANGE", "ALTER", "DROP",
            "AFTER", "EXISTS", "TO", "AS", "RENAME", "INDEX", "KEY", "CONSTRAINT", "CHECK", "PARTITION", "BY",
            "REFERENCES");

    /** Longest SQL text accepted in one call. */
    public static final int MAX_SQL_CHARS = 100_000;
    private static final int MAX_PAREN_DEPTH = 64;
    private static final long PARSE_TIMEOUT_MS = 5_000;

    /** Built-in and plugin functions with side effects beyond the statement: sleeping, locks, files, admin. */
    private static final Set<String> DENIED_FUNCTIONS = Set.of(
            "SLEEP", "BENCHMARK",
            "GET_LOCK", "RELEASE_LOCK", "RELEASE_ALL_LOCKS", "IS_FREE_LOCK", "IS_USED_LOCK",
            "LOAD_FILE",
            "MASTER_POS_WAIT", "SOURCE_POS_WAIT", "WAIT_FOR_EXECUTED_GTID_SET", "WAIT_UNTIL_SQL_THREAD_AFTER_GTIDS",
            "MASTER_GTID_WAIT", "WSREP_SYNC_WAIT_UPTO_GTID",
            "SERVICE_GET_READ_LOCKS", "SERVICE_GET_WRITE_LOCKS", "SERVICE_RELEASE_LOCKS",
            "FLUSH_REWRITE_RULES", "SYS_EXEC", "SYS_EVAL");
    /** MariaDB sequence functions that advance or reset a sequence; fine in writes, not in reads. */
    private static final Set<String> SEQUENCE_CHANGING_FUNCTIONS = Set.of("NEXTVAL", "SETVAL");
    private static final List<String> DENIED_FUNCTION_PREFIXES = List.of(
            "VERSION_TOKENS", "KEYRING_", "AUDIT_LOG_", "MYSQL_FIREWALL_", "SET_FIREWALL_",
            "GROUP_REPLICATION_", "ASYNCHRONOUS_CONNECTION_FAILOVER_", "MASKING_DICTIONARY", "GEN_DICTIONARY");

    private static final Set<String> EXPLAINABLE_STARTS = Set.of(
            "SELECT", "WITH", "TABLE", "VALUES", "INSERT", "REPLACE", "UPDATE", "DELETE");
    private static final Set<String> EXPLAIN_FORMATS = Set.of("TRADITIONAL", "JSON", "TREE");

    private static final String AMBIGUOUS_BACKSLASH = "A string literal uses a backslash in a way that reads "
            + "differently depending on the server's NO_BACKSLASH_ESCAPES mode (for example \\'). "
            + "Write a quote inside a string as '' instead of \\'.";

    private static final Pattern PARSER_NEAR = Pattern.compile("/ \"([^\"]{1,40})\"");

    private static final AtomicInteger PARSER_THREADS = new AtomicInteger();
    private static final ExecutorService PARSER_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sql-parser-" + PARSER_THREADS.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    /**
     * Classifies one statement.
     *
     * @throws SqlRejectedException when the statement is not allowed in any tool, or cannot be
     *     classified with confidence
     */
    public Classification classify(String sql) throws SqlRejectedException {
        List<Token> tokens = lex(sql);
        String executable = sql.substring(0, tokens.get(tokens.size() - 1).end());
        StatementKind kind = leadingKind(tokens);
        if (kind == StatementKind.EXPLAIN) {
            return classifyExplain(sql, executable, tokens);
        }
        checkTokens(tokens, kind);
        Set<String> identifiers = identifiers(tokens);
        Set<FunctionCall> calls = FunctionCalls.scan(tokens, kind);
        if (kind == StatementKind.SHOW) {
            return Classification.read(kind, executable, ShowAnalyzer.tables(tokens), identifiers, calls);
        }
        if (kind == StatementKind.DESCRIBE) {
            return Classification.read(kind, executable, describedTable(tokens), identifiers, calls);
        }
        return classifyWithParser(executable, tokens, kind, identifiers, calls);
    }

    // ---------------------------------------------------------------- lexing

    private static List<Token> lex(String sql) throws SqlRejectedException {
        if (sql == null || sql.isBlank()) {
            throw new SqlRejectedException("The SQL is empty.");
        }
        if (sql.length() > MAX_SQL_CHARS) {
            throw new SqlRejectedException("The SQL is longer than " + MAX_SQL_CHARS + " characters.");
        }
        List<Token> tokens = SqlLexer.tokenize(sql, true);
        List<Token> withoutBackslashEscapes;
        try {
            withoutBackslashEscapes = SqlLexer.tokenize(sql, false);
        } catch (SqlRejectedException e) {
            withoutBackslashEscapes = null;
        }
        if (withoutBackslashEscapes == null || !sameBoundaries(tokens, withoutBackslashEscapes)) {
            throw new SqlRejectedException(AMBIGUOUS_BACKSLASH);
        }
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

    private static boolean sameBoundaries(List<Token> a, List<Token> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            Token x = a.get(i);
            Token y = b.get(i);
            if (x.type() != y.type() || x.start() != y.start() || x.end() != y.end()) {
                return false;
            }
        }
        return true;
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
        return switch (first.upper()) {
            case "SELECT" -> StatementKind.SELECT;
            case "WITH" -> withMainKind(tokens);
            case "TABLE" -> StatementKind.TABLE;
            case "VALUES" -> StatementKind.VALUES;
            case "SHOW" -> StatementKind.SHOW;
            case "DESCRIBE", "DESC", "EXPLAIN" -> describeOrExplain(tokens);
            case "ANALYZE" -> {
                // MariaDB's ANALYZE <statement> is its EXPLAIN ANALYZE. ANALYZE TABLE (statistics
                // maintenance, not the TABLE statement) stays refused.
                if (!wordAt(tokens, 1).equals("TABLE") && describeOrExplain(tokens) == StatementKind.EXPLAIN) {
                    yield StatementKind.EXPLAIN;
                }
                throw unsupported("ANALYZE");
            }
            case "INSERT" -> StatementKind.INSERT;
            case "REPLACE" -> StatementKind.REPLACE;
            case "UPDATE" -> StatementKind.UPDATE;
            case "DELETE" -> StatementKind.DELETE;
            case "CALL" -> StatementKind.CALL;
            case "CREATE" -> createKind(tokens);
            case "ALTER" -> alterKind(tokens);
            case "DROP" -> dropKind(tokens);
            case "TRUNCATE" -> StatementKind.TRUNCATE;
            case "RENAME" -> {
                if (wordAt(tokens, 1).equals("TABLE")) {
                    yield StatementKind.RENAME_TABLE;
                }
                throw new SqlRejectedException("RENAME " + wordAt(tokens, 1) + " is not supported: execute_ddl "
                        + "renames tables only.");
            }
            default -> throw unsupported(first.upper());
        };
    }

    private static SqlRejectedException unsupported(String keyword) {
        String reason = switch (keyword) {
            case "SET" -> "SET is not allowed: it changes the session (time limits, read-only mode, even the "
                    + "account's password).";
            case "USE" -> "USE is not allowed: qualify table names with their schema instead, as in db.table.";
            case "START", "BEGIN", "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE", "XA" ->
                    "Transaction control is not allowed: every call runs in its own transaction.";
            case "LOCK", "UNLOCK" -> "LOCK TABLES and UNLOCK TABLES are not allowed.";
            case "GRANT", "REVOKE" -> keyword + " is not allowed: privileges are managed outside this server.";
            case "LOAD" -> "LOAD DATA and LOAD XML are not allowed.";
            case "HANDLER", "PREPARE", "EXECUTE", "DEALLOCATE", "DO", "KILL", "FLUSH", "RESET", "PURGE",
                    "SHUTDOWN", "RESTART", "INSTALL", "UNINSTALL", "CLONE", "IMPORT", "BINLOG", "CACHE",
                    "CHANGE", "STOP", "ANALYZE", "OPTIMIZE", "REPAIR", "CHECK", "CHECKSUM", "SIGNAL",
                    "RESIGNAL", "GET", "HELP" -> keyword + " statements are not allowed.";
            default -> keyword + " statements are not supported.";
        };
        return new SqlRejectedException(reason + " Accepted: SELECT, WITH, TABLE, VALUES, SHOW, DESCRIBE and "
                + "EXPLAIN in run_query; INSERT, UPDATE, DELETE and REPLACE in execute_write; CREATE, ALTER, DROP, "
                + "TRUNCATE and RENAME of tables, views and indexes in execute_ddl.");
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
                    case "UPDATE":
                        return StatementKind.UPDATE;
                    case "DELETE":
                        return StatementKind.DELETE;
                    case "TABLE":
                        return StatementKind.TABLE;
                    case "VALUES":
                        return StatementKind.VALUES;
                    case "INSERT", "REPLACE":
                        throw new SqlRejectedException("WITH can only be followed by SELECT, UPDATE or DELETE.");
                    default:
                        break;
                }
            }
            prev = t;
        }
        throw new SqlRejectedException("Could not find the statement that follows the WITH clause.");
    }

    private static StatementKind describeOrExplain(List<Token> tokens) throws SqlRejectedException {
        int i = 1;
        boolean sawOption = false;
        while (i < tokens.size()) {
            Token t = tokens.get(i);
            if (t.isWord("ANALYZE") || t.isWord("EXTENDED") || t.isWord("PARTITIONS")) {
                i++;
                sawOption = true;
            } else if (t.isWord("FORMAT") && i + 2 < tokens.size() && tokens.get(i + 1).isOperator("=")) {
                i += 3;
                sawOption = true;
            } else {
                break;
            }
        }
        if (i >= tokens.size()) {
            throw new SqlRejectedException("EXPLAIN needs a statement, and DESCRIBE needs a table name.");
        }
        Token next = tokens.get(i);
        if (next.is(TokenType.LPAREN) || (next.is(TokenType.WORD) && EXPLAINABLE_STARTS.contains(next.upper()))) {
            return StatementKind.EXPLAIN;
        }
        if (next.isWord("FOR")) {
            throw new SqlRejectedException("EXPLAIN FOR CONNECTION is not allowed.");
        }
        if (next.isWord("INTO")) {
            throw new SqlRejectedException("EXPLAIN ... INTO is not allowed: the plan comes back in the tool response.");
        }
        if (sawOption) {
            throw new SqlRejectedException("Could not find the statement after the EXPLAIN options.");
        }
        return StatementKind.DESCRIBE;
    }

    private static StatementKind createKind(List<Token> tokens) throws SqlRejectedException {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (!t.is(TokenType.WORD)) {
                continue;
            }
            switch (t.upper()) {
                case "TABLE":
                    return StatementKind.CREATE_TABLE;
                case "VIEW":
                    return StatementKind.CREATE_VIEW;
                case "INDEX":
                    return StatementKind.CREATE_INDEX;
                case "TEMPORARY":
                    throw temporaryTables();
                case "DEFINER":
                    throw definer();
                case "OR", "REPLACE", "ALGORITHM", "UNDEFINED", "MERGE", "TEMPTABLE", "SQL", "SECURITY",
                        "INVOKER", "UNIQUE", "FULLTEXT", "SPATIAL", "ONLINE", "OFFLINE":
                    continue;
                default:
                    throw new SqlRejectedException("CREATE " + t.upper() + " is not supported: execute_ddl creates "
                            + "tables, views and indexes only.");
            }
        }
        throw new SqlRejectedException("Incomplete CREATE statement.");
    }

    private static StatementKind alterKind(List<Token> tokens) throws SqlRejectedException {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (!t.is(TokenType.WORD)) {
                continue;
            }
            switch (t.upper()) {
                case "TABLE":
                    return StatementKind.ALTER_TABLE;
                case "VIEW":
                    return StatementKind.ALTER_VIEW;
                case "DEFINER":
                    throw definer();
                case "ONLINE", "OFFLINE", "IGNORE", "ALGORITHM", "UNDEFINED", "MERGE", "TEMPTABLE", "SQL",
                        "SECURITY", "INVOKER":
                    continue;
                default:
                    throw new SqlRejectedException("ALTER " + t.upper() + " is not supported: execute_ddl alters "
                            + "tables and views only.");
            }
        }
        throw new SqlRejectedException("Incomplete ALTER statement.");
    }

    private static StatementKind dropKind(List<Token> tokens) throws SqlRejectedException {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            switch (t.is(TokenType.WORD) ? t.upper() : "") {
                case "TABLE":
                    return StatementKind.DROP_TABLE;
                case "VIEW":
                    return StatementKind.DROP_VIEW;
                case "INDEX":
                    return StatementKind.DROP_INDEX;
                case "TEMPORARY":
                    throw temporaryTables();
                case "ONLINE", "OFFLINE":
                    continue;
                default:
                    throw new SqlRejectedException("DROP " + t.upper() + " is not supported: execute_ddl drops "
                            + "tables, views and indexes only.");
            }
        }
        throw new SqlRejectedException("Incomplete DROP statement.");
    }

    private static SqlRejectedException temporaryTables() {
        return new SqlRejectedException("Temporary tables are not allowed: they would outlive the call on a pooled "
                + "connection. Use a CTE (WITH) or a derived table instead.");
    }

    private static SqlRejectedException definer() {
        return new SqlRejectedException("DEFINER clauses are not allowed. Remove the DEFINER clause.");
    }

    private static String wordAt(List<Token> tokens, int i) {
        return i < tokens.size() && tokens.get(i).is(TokenType.WORD) ? tokens.get(i).upper() : "";
    }

    // ---------------------------------------------------------------- token rules

    /** Rules that do not need a syntax tree. They run on MySQL's view of the tokens, so comments cannot hide anything. */
    private static void checkTokens(List<Token> tokens, StatementKind kind) throws SqlRejectedException {
        boolean read = kind.tier() == Tier.READ;
        boolean ddl = kind.tier() == Tier.DDL;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.isOperator(":=")) {
                throw new SqlRejectedException("Assignments with := are not allowed: they change session state. "
                        + "Use a CTE or a window function instead.");
            }
            // MySQL resolves `SLEEP`(1), and "SLEEP"(1) under ANSI_QUOTES, to the built-in function,
            // so quoted names are checked too.
            boolean callsFunction = i + 1 < tokens.size() && tokens.get(i + 1).is(TokenType.LPAREN);
            if (callsFunction && (t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DQ_STRING))) {
                String name = (t.is(TokenType.DQ_STRING)
                        ? t.text().substring(1, t.text().length() - 1).replace("\"\"", "\"")
                        : Names.unquote(t)).toUpperCase(Locale.ROOT);
                if (isDeniedFunction(name)) {
                    throw new SqlRejectedException(name + "() is not allowed: it sleeps, takes locks that outlive the "
                            + "statement, reads server files or changes server state.");
                }
                if (read && SEQUENCE_CHANGING_FUNCTIONS.contains(name)) {
                    throw new SqlRejectedException(name + "() changes a sequence, so it is not allowed in reads.");
                }
            }
            if (!t.is(TokenType.WORD)) {
                continue;
            }
            String word = t.upper();
            if (i > 0 && tokens.get(i - 1).is(TokenType.DOT)) {
                // After a dot MySQL reads any word as an identifier (t.into is a column), never a keyword.
                continue;
            }
            switch (word) {
                case "OUTFILE", "DUMPFILE" -> throw new SqlRejectedException("INTO OUTFILE and INTO DUMPFILE are not "
                        + "allowed: results come back in the tool response.");
                case "DEFINER" -> throw definer();
                default -> {
                }
            }
            if (word.equals("INTO") && nextWordIn(tokens, i, "OUTFILE", "DUMPFILE")) {
                throw new SqlRejectedException("INTO OUTFILE and INTO DUMPFILE are not allowed: results come back in "
                        + "the tool response.");
            }
            if (read) {
                if (word.equals("INTO")) {
                    throw new SqlRejectedException("SELECT ... INTO is not allowed in reads: results come back in "
                            + "the tool response.");
                }
                if (word.equals("FOR") && nextWordIn(tokens, i, "UPDATE", "SHARE")) {
                    throw new SqlRejectedException("Locking reads (FOR UPDATE, FOR SHARE) are not allowed in read "
                            + "queries.");
                }
                if (word.equals("LOCK") && nextWordIn(tokens, i, "IN")) {
                    throw new SqlRejectedException("Locking reads (LOCK IN SHARE MODE) are not allowed in read "
                            + "queries.");
                }
                if (word.equals("NEXT") && nextWordIn(tokens, i, "VALUE")) {
                    throw new SqlRejectedException("NEXT VALUE FOR changes a sequence, so it is not allowed in reads.");
                }
            }
            if (ddl) {
                switch (word) {
                    case "TEMPORARY" -> throw temporaryTables();
                    case "CONNECTION" -> throw new SqlRejectedException("CONNECTION table options are not allowed: "
                            + "FEDERATED tables connect to other servers.");
                    case "DIRECTORY" -> throw new SqlRejectedException("DATA DIRECTORY and INDEX DIRECTORY options "
                            + "are not allowed.");
                    default -> {
                    }
                }
            }
        }
    }

    static boolean isDeniedFunction(String upperName) {
        if (DENIED_FUNCTIONS.contains(upperName)) {
            return true;
        }
        for (String prefix : DENIED_FUNCTION_PREFIXES) {
            if (upperName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean nextWordIn(List<Token> tokens, int i, String... words) {
        if (i + 1 >= tokens.size()) {
            return false;
        }
        Token next = tokens.get(i + 1);
        for (String w : words) {
            if (next.isWord(w)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> identifiers(List<Token> tokens) {
        Set<String> out = new LinkedHashSet<>();
        for (Token t : tokens) {
            switch (t.type()) {
                case WORD -> out.add(t.text().toLowerCase(Locale.ROOT));
                case QUOTED_IDENT -> out.add(Names.unquote(t).toLowerCase(Locale.ROOT));
                case DQ_STRING -> {
                    String body = t.text().substring(1, t.text().length() - 1).replace("\"\"", "\"");
                    out.add(body.toLowerCase(Locale.ROOT));
                }
                default -> {
                }
            }
        }
        return out;
    }

    /**
     * {@code {DESCRIBE|DESC|EXPLAIN} [db.]tbl [col | 'wild']}: read from the tokens, since JSqlParser
     * reads neither {@code EXPLAIN tbl} nor the column filter. Any other shape is rejected.
     */
    private static Set<TableRef> describedTable(List<Token> tokens) throws SqlRejectedException {
        int i = 1;
        String schema = null;
        String table = nameAt(tokens, i);
        if (table != null && i + 2 < tokens.size() && tokens.get(i + 1).is(TokenType.DOT)
                && nameAt(tokens, i + 2) != null) {
            schema = table;
            table = nameAt(tokens, i + 2);
            i += 3;
        } else {
            i++;
        }
        if (table == null) {
            throw new SqlRejectedException("DESCRIBE needs a table name.");
        }
        if (i < tokens.size() && (nameAt(tokens, i) != null || tokens.get(i).is(TokenType.STRING))) {
            i++;
        }
        if (i != tokens.size()) {
            throw new SqlRejectedException("Could not read this DESCRIBE statement. Write DESCRIBE table [column].");
        }
        return Set.of(new TableRef(schema, table));
    }

    private static String nameAt(List<Token> tokens, int i) {
        if (i >= tokens.size()) {
            return null;
        }
        Token t = tokens.get(i);
        return t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) ? Names.unquote(t) : null;
    }

    // ---------------------------------------------------------------- EXPLAIN

    private Classification classifyExplain(String sql, String executable, List<Token> tokens)
            throws SqlRejectedException {
        int i = 1;
        boolean analyze = tokens.get(0).isWord("ANALYZE");
        while (true) {
            Token t = tokens.get(i);
            if (t.isWord("ANALYZE")) {
                analyze = true;
                i++;
            } else if (t.isWord("EXTENDED") || t.isWord("PARTITIONS")) {
                i++;
            } else if (t.isWord("FORMAT")) {
                Token value = tokens.get(i + 2);
                if (!value.is(TokenType.WORD) || !EXPLAIN_FORMATS.contains(value.upper())) {
                    throw new SqlRejectedException("EXPLAIN FORMAT must be TRADITIONAL, JSON or TREE.");
                }
                i += 3;
            } else {
                break;
            }
        }
        Token innerFirst = tokens.get(i);
        String innerSql = sql.substring(innerFirst.start(), tokens.get(tokens.size() - 1).end());
        Classification inner = classify(innerSql);
        if (!inner.kind().isQuery()) {
            throw new SqlRejectedException("run_query can EXPLAIN SELECT, TABLE and VALUES statements. To see the plan "
                    + "of " + inner.label() + ", use explain_query.");
        }
        return Classification.explain(inner, executable, analyze);
    }

    // ---------------------------------------------------------------- JSqlParser

    private Classification classifyWithParser(String executable, List<Token> tokens, StatementKind kind,
            Set<String> identifiers, Set<FunctionCall> calls) throws SqlRejectedException {
        Statement statement = parseQuotingNames(tokens);
        StatementKind parsedKind = astKind(statement);
        if (parsedKind == null) {
            throw new SqlRejectedException("The " + kind.label() + " statement could not be classified, so it was "
                    + "rejected to be safe.");
        }
        if (parsedKind != kind) {
            throw new SqlRejectedException("The statement reads as " + kind.label() + " from its keywords but parses as "
                    + parsedKind.label() + ", so it was rejected to be safe.");
        }
        Set<TableRef> parsed = tables(statement, kind, tokens);
        Set<TableRef> targets = targets(statement, kind, tokens, parsed);
        TableScan.Result scan = TableScan.scan(tokens);
        Set<TableRef> tables = union(parsed, scan);
        boolean dropsData = kind.isDrop()
                || (kind == StatementKind.ALTER_TABLE && (alterDropsSomething(tokens) || alterLosesRows(tokens)))
                || ((kind == StatementKind.CREATE_TABLE || kind == StatementKind.CREATE_INDEX) && isOrReplace(tokens));
        return new Classification(kind, executable, tables, targets, identifiers, dropsData, null, false,
                scan.cteNames(), calls);
    }

    /**
     * The text JSqlParser sees: comments gone, strings replaced by {@code 's'}, and a space wherever
     * two tokens would otherwise form a comment opener such as {@code --}. {@code ServerOracleIT} checks on
     * the real servers that this text is the same statement to them as the original.
     */
    public static String placeholderSql(List<Token> tokens) {
        return placeholderSql(tokens, Set.of(), null);
    }

    /**
     * Like {@link #placeholderSql(List)}, with the words at {@code quoted} in backticks; when
     * {@code starts} is given, it receives each token's offset in the result.
     */
    private static String placeholderSql(List<Token> tokens, Set<Integer> quoted, int[] starts) {
        StringBuilder sb = new StringBuilder();
        char last = ' ';
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            String text = switch (t.type()) {
                case STRING, DQ_STRING, HEX_BIT_LITERAL -> "'s'";
                case USER_VAR -> t.text().length() > 1 && "'\"`".indexOf(t.text().charAt(1)) >= 0 ? "@v" : t.text();
                default -> quoted.contains(i) ? "`" + t.text() + "`" : t.text();
            };
            if (sb.length() > 0 && (t.spaceBefore() || mustSeparate(last, text.charAt(0)))) {
                sb.append(' ');
            }
            if (starts != null) {
                starts[i] = sb.length();
            }
            sb.append(text);
            last = text.charAt(text.length() - 1);
        }
        return sb.toString();
    }

    /**
     * Words JSqlParser reserves that MySQL reads as ordinary names ({@code number}, {@code final},
     * {@code settings}, ...). When the parser cannot read a statement that uses one, they are put in
     * backticks and it is parsed once more. Only the parser's copy changes: the lexer's checks, the
     * table scan and the column masks still read the statement as MySQL will.
     */
    private static final Set<String> NOT_MYSQL_KEYWORDS = Set.of(
            "ABSENT", "CONNECT_BY_ROOT", "CSV", "EXCLUDES", "EXTEND", "FBV", "FINAL", "ILIKE", "INCLUDES", "MINUS",
            "NOCYCLE", "OUTPUT", "PIVOT", "PREFERRING", "PREWHERE", "PRIOR", "SAMPLE", "SCRIPT", "SEMI",
            "SETTINGS", "STATEMENT", "UNPIVOT", "VERIFY", "XMLSERIALIZE");

    private static Statement parseQuotingNames(List<Token> tokens) throws SqlRejectedException {
        try {
            return parse(placeholderSql(tokens));
        } catch (SqlRejectedException e) {
            Set<Integer> quoted = new HashSet<>();
            for (int i = 0; i < tokens.size(); i++) {
                if (readsAsName(tokens, i)) {
                    quoted.add(i);
                }
            }
            if (quoted.isEmpty()) {
                throw e;
            }
            try {
                return parse(placeholderSql(tokens, quoted, null));
            } catch (SqlRejectedException again) {
                throw e;
            }
        }
    }

    /**
     * Whether MySQL reads the word at {@code i} as a name although JSqlParser takes it as a keyword:
     * a word that is no MySQL keyword, or a MySQL non-reserved keyword outside the places where it
     * is syntax ({@code CURRENT ROW}, {@code UNBOUNDED PRECEDING}, {@code IS UNKNOWN},
     * {@code CAST(x AS NCHAR)}, {@code READ ONLY}...).
     */
    private static boolean readsAsName(List<Token> tokens, int i) {
        Token t = tokens.get(i);
        if (!t.is(TokenType.WORD)) {
            return false;
        }
        String word = t.upper();
        if (NOT_MYSQL_KEYWORDS.contains(word)) {
            return true;
        }
        Token prev = i > 0 ? tokens.get(i - 1) : null;
        Token next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
        boolean afterDot = prev != null && prev.is(TokenType.DOT);
        if (afterDot) {
            return Set.of("NUMBER", "FULL", "CURRENT", "ERRORS", "IMPORT", "ONLY", "UNBOUNDED", "UNKNOWN", "BOOL",
                    "ENUM", "NCHAR", "NVARCHAR").contains(word);
        }
        return switch (word) {
            case "NUMBER", "ERRORS", "IMPORT" -> true;
            case "FULL" -> next == null || !(next.isWord("JOIN") || next.isWord("OUTER"));
            case "CURRENT" -> next == null || !next.isWord("ROW");
            case "UNBOUNDED" -> next == null || !(next.isWord("PRECEDING") || next.isWord("FOLLOWING"));
            case "UNKNOWN" -> prev == null || !(prev.isWord("IS") || prev.isWord("NOT"));
            case "ONLY" -> prev == null || !prev.isWord("READ");
            case "BOOL", "ENUM", "NCHAR", "NVARCHAR" -> prev == null || !(prev.isWord("AS") || prev.isWord("NATIONAL"))
                    && !(next != null && next.is(TokenType.LPAREN));
            default -> false;
        };
    }

    private static boolean mustSeparate(char a, char b) {
        return (a == '-' && b == '-') || (a == '/' && (b == '*' || b == '/')) || (a == '*' && b == '/');
    }

    private static Statement parse(String sql) throws SqlRejectedException {
        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(sql, PARSER_EXECUTOR,
                    parser -> parser.withTimeOut(PARSE_TIMEOUT_MS).withUnsupportedStatements(false));
        } catch (JSQLParserException e) {
            throw new SqlRejectedException("The SQL parser could not read this statement" + near(e) + ". If it is "
                    + "valid MySQL, rewrite it with more common syntax, and put names that are also keywords in "
                    + "backticks (`name`).", e);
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

    private static String near(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null) {
                Matcher m = PARSER_NEAR.matcher(message);
                if (m.find()) {
                    return " (near \"" + m.group(1) + "\")";
                }
            }
        }
        return "";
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
        if (st instanceof Upsert upsert) {
            UpsertType type = upsert.getUpsertType();
            return type == UpsertType.REPLACE || type == UpsertType.REPLACE_SET ? StatementKind.REPLACE : null;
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
        if (st instanceof DescribeStatement) {
            return StatementKind.DESCRIBE;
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
        if (st instanceof RenameTableStatement) {
            return StatementKind.RENAME_TABLE;
        }
        return null;
    }

    /** All tables and views the statement names, or {@code null} when they cannot be determined. */
    private static Set<TableRef> tables(Statement st, StatementKind kind, List<Token> tokens) {
        if (kind == StatementKind.VALUES) {
            return Set.of();
        }
        if (kind == StatementKind.DROP_INDEX) {
            TableRef table = tableAfterOn(tokens);
            return table == null ? null : Set.of(table);
        }
        Set<String> names;
        try {
            names = new TablesNamesFinder<Void>().getTables(st);
        } catch (RuntimeException e) {
            return null;
        }
        return toRefs(names);
    }

    /**
     * JSqlParser's tables plus the ones {@link TableScan} finds in the tokens, so a place either
     * one misses is still checked. Unqualified names of the statement's own CTEs are left out;
     * the policy checks CTE names against {@code denyTables} separately.
     */
    private static Set<TableRef> union(Set<TableRef> parsed, TableScan.Result scan) {
        if (parsed == null) {
            return null;
        }
        Set<TableRef> all = new LinkedHashSet<>(parsed);
        for (TableRef ref : scan.tables()) {
            if (ref.schema() == null && scan.cteNames().contains(ref.name().toLowerCase(Locale.ROOT))) {
                continue;
            }
            all.add(ref);
        }
        return all;
    }

    private static Set<TableRef> toRefs(Collection<String> names) {
        Set<TableRef> refs = new LinkedHashSet<>();
        for (String name : names) {
            TableRef ref = Names.parse(name);
            if (ref == null) {
                return null;
            }
            refs.add(ref);
        }
        return refs;
    }

    /** Tables whose rows or definition the statement changes. */
    private static Set<TableRef> targets(Statement st, StatementKind kind, List<Token> tokens, Set<TableRef> all) {
        Set<TableRef> out = new LinkedHashSet<>();
        switch (kind) {
            case INSERT -> add(out, ((Insert) st).getTable());
            case REPLACE -> add(out, ((Upsert) st).getTable());
            case UPDATE -> {
                Update update = (Update) st;
                List<Table> named = new ArrayList<>();
                boolean known = collect(update.getTable(), named) & collectJoins(update.getStartJoins(), named)
                        & collectJoins(update.getJoins(), named);
                named.forEach(t -> add(out, t));
                if (!known) {
                    addAll(out, all);
                }
            }
            case DELETE -> {
                Delete delete = (Delete) st;
                if (isMultiTableDelete(delete, tokens)) {
                    deleteTargets(out, delete, all);
                } else {
                    add(out, delete.getTable());
                }
            }
            case CREATE_TABLE -> add(out, ((CreateTable) st).getTable());
            case CREATE_VIEW -> add(out, ((CreateView) st).getView());
            case CREATE_INDEX -> add(out, ((CreateIndex) st).getTable());
            case DROP_INDEX -> {
                TableRef table = tableAfterOn(tokens);
                if (table != null) {
                    out.add(table);
                }
            }
            default -> {
                if (kind.tier() == Tier.DDL && all != null) {
                    out.addAll(all);
                }
            }
        }
        return out;
    }

    /** {@code DELETE a FROM ...} and {@code DELETE FROM a USING ...}, where {@code a} may be an alias. */
    private static boolean isMultiTableDelete(Delete delete, List<Token> tokens) {
        return (delete.getTables() != null && !delete.getTables().isEmpty())
                || (delete.getUsingFromItemList() != null && !delete.getUsingFromItemList().isEmpty())
                || (delete.getJoins() != null && !delete.getJoins().isEmpty())
                || deletesUsing(tokens);
    }

    /** {@code DELETE FROM a USING ...}, not a {@code JOIN ... USING (col)} or a subquery's. */
    private static boolean deletesUsing(List<Token> tokens) {
        int depth = 0;
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            } else if (depth == 0 && t.isWord("USING") && !tokens.get(i + 1).is(TokenType.LPAREN)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The tables a multi-table DELETE deletes from. It names them by alias when they have one
     * ({@code DELETE u FROM mysql.user u}), so each name is looked up in the FROM list. A name that is not
     * found there, or a FROM list with something in it this does not know, makes every table a target:
     * the checks on targets then see too many tables, never too few.
     */
    private static void deleteTargets(Set<TableRef> out, Delete delete, Set<TableRef> all) {
        List<Table> from = new ArrayList<>();
        boolean known = delete.getTables() != null && !delete.getTables().isEmpty()
                && (delete.getUsingFromItemList() == null || delete.getUsingFromItemList().isEmpty())
                && collect(delete.getTable(), from) && collectJoins(delete.getJoins(), from);
        for (Table target : known ? delete.getTables() : List.<Table>of()) {
            TableRef name = Names.parse(target.getFullyQualifiedName());
            boolean found = false;
            for (Table t : from) {
                TableRef table = Names.parse(t.getFullyQualifiedName());
                if (name != null && table != null && names(name, table, t.getAlias())) {
                    out.add(table);
                    found = true;
                }
            }
            known &= found;
        }
        if (!known) {
            addAll(out, all);
            add(out, delete.getTable());
        }
    }

    private static boolean names(TableRef name, TableRef table, Alias alias) {
        if (alias != null) {
            TableRef a = Names.parse(alias.getName().strip());
            return a == null || a.name().equalsIgnoreCase(name.name());
        }
        return table.name().equalsIgnoreCase(name.name());
    }

    private static void addAll(Set<TableRef> out, Set<TableRef> all) {
        if (all != null) {
            out.addAll(all);
        }
    }

    /** Adds the tables of a FROM item that a write could change; false when it holds something unknown. */
    private static boolean collect(FromItem item, List<Table> out) {
        if (item == null || item instanceof Select) {
            return true; // a derived table cannot be changed
        }
        if (item instanceof Table table) {
            out.add(table);
            return true;
        }
        if (item instanceof ParenthesedFromItem group) {
            return collect(group.getFromItem(), out) & collectJoins(group.getJoins(), out);
        }
        return false;
    }

    private static boolean collectJoins(List<Join> joins, List<Table> out) {
        boolean known = true;
        for (Join join : joins == null ? List.<Join>of() : joins) {
            known &= collect(join.getFromItem(), out);
        }
        return known;
    }

    private static void add(Set<TableRef> out, Table table) {
        if (table != null) {
            TableRef ref = Names.parse(table.getFullyQualifiedName());
            if (ref != null) {
                out.add(ref);
            }
        }
    }

    /** For {@code DROP INDEX i ON t}: the table after ON. */
    private static TableRef tableAfterOn(List<Token> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).isWord("ON")) {
                StringBuilder name = new StringBuilder();
                for (int j = i + 1; j < tokens.size(); j++) {
                    Token t = tokens.get(j);
                    if (t.is(TokenType.WORD) || t.is(TokenType.QUOTED_IDENT) || t.is(TokenType.DOT)) {
                        if (t.is(TokenType.WORD) && !name.isEmpty() && !tokens.get(j - 1).is(TokenType.DOT)) {
                            break;
                        }
                        name.append(t.text());
                    } else {
                        break;
                    }
                }
                return Names.parse(name.toString());
            }
        }
        return null;
    }

    /** {@code CREATE OR REPLACE ...}: on MariaDB this drops an existing table or index first. */
    private static boolean isOrReplace(List<Token> tokens) {
        return tokens.size() > 2 && tokens.get(1).isWord("OR") && tokens.get(2).isWord("REPLACE");
    }

    /**
     * {@code ALTER TABLE t ENGINE = x} copies the rows into another engine. BLACKHOLE throws them away, MEMORY
     * loses them when the server restarts, and others keep them elsewhere, so only the engines known to keep
     * them count as harmless. A column may be called {@code engine}; what stands before it tells them apart.
     */
    private static boolean alterLosesRows(List<Token> tokens) {
        int depth = 0;
        for (int i = 1; i + 1 < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is(TokenType.LPAREN)) {
                depth++;
            } else if (t.is(TokenType.RPAREN)) {
                depth--;
            }
            if (depth != 0 || !t.isWord("ENGINE") || tokens.get(i - 1).is(TokenType.DOT)) {
                continue;
            }
            boolean equals = tokens.get(i + 1).isOperator("=");
            Token before = tokens.get(i - 1);
            boolean name = (before.is(TokenType.WORD) && BEFORE_NAME.contains(before.upper()))
                    || tokens.get(i - 2 < 0 ? 0 : i - 2).isWord("CHANGE")
                    || (i > 2 && tokens.get(i - 2).isWord("COLUMN") && tokens.get(i - 3).isWord("CHANGE"));
            int value = equals ? i + 2 : i + 1;
            if ((name && !equals) || value >= tokens.size()) {
                continue;
            }
            String engine = tokens.get(value).text().replaceAll("[`'\"]", "").toUpperCase(Locale.ROOT);
            if (!KEEPS_ROWS.contains(engine)) {
                return true;
            }
        }
        return false;
    }

    private static boolean alterDropsSomething(List<Token> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if ((t.isWord("DROP") || t.isWord("TRUNCATE") || t.isWord("DISCARD"))
                    && !tokens.get(i - 1).is(TokenType.DOT)) {
                return true;
            }
        }
        return false;
    }
}
