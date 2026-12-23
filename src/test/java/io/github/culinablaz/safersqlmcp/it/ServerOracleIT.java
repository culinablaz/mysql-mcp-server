package io.github.culinablaz.safersqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.MySqlEngine;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.SqlLexer;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.StatementClassifier;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.StatementPolicyCorpusTest;
import io.github.culinablaz.safersqlmcp.it.MySqlServers.Server;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * Checks the policy's reading of a statement against the server's own. The server is the oracle: for every
 * statement it runs, {@code performance_schema} records which kind of statement its parser saw and the
 * statement's digest text, which is the statement as the server's lexer read it, without comments and with
 * every literal replaced by {@code ?}.
 *
 * <p>For each statement the policy accepts (the accepted cases of {@link StatementPolicyCorpusTest}, a few
 * that run on the fixture, probes written to trip a lexer that strays from MySQL's rules, and mutants of
 * all of them), the server must agree on three things:
 * <ul>
 *   <li><b>Its kind.</b> What the policy calls a read is a SELECT or SHOW to the server, an INSERT is an
 *       insert, and so on.</li>
 *   <li><b>What is code.</b> The copy the policy hands to its parser, with comments removed and strings
 *       replaced ({@link StatementClassifier#placeholderSql}), has the same digest as the original. If the
 *       lexer took code for a comment or a string, or the other way round, the two would differ.</li>
 *   <li><b>What is not.</b> Changing only whitespace, comments or the text inside strings, the way AutoSpear
 *       mutates payloads to get past firewalls, leaves the digest as it was, and the policy still accepts
 *       the statement as the same kind.</li>
 * </ul>
 * And one thing in the other direction: a piece of the statement wrapped in {@code /*!50000 ... *}{@code /}
 * is refused by the policy, while the server's digest shows it ran the piece as code.
 *
 * <p>Statements run as root in an empty schema, inside a transaction that is rolled back, so the corpus's
 * made-up tables do not exist and nothing changes; the server parses a statement, and records its kind and
 * digest, before it looks for the tables. A statement one server's grammar does not have (MySQL's
 * {@code TABLE t}, MariaDB's {@code ANALYZE SELECT}) is skipped on the other.
 */
@Testcontainers(disabledWithoutDocker = true)
class ServerOracleIT {

    private static final int SYNTAX_ERROR = 1064;
    private static final long SEED = 20261220;

    /** Statements on the fixture's tables, so the oracle also sees statements that run to the end. */
    private static final List<String> ON_FIXTURE = List.of(
            "SELECT id, name FROM app.customers WHERE email LIKE '%@example.com' ORDER BY id",
            "SELECT c.name, COUNT(*) AS n, SUM(o.total) FROM app.orders o JOIN app.customers c ON c.id = o.customer_id "
                    + "WHERE o.status IN ('paid', 'new') GROUP BY c.name HAVING n > 0",
            "SELECT * FROM app.orders WHERE placed_on BETWEEN '2024-01-01' AND '2024-12-31' -- this year\n LIMIT 5",
            "SELECT n, label FROM app.numbers WHERE n < 3 /* small */ OR label = 'it''s' # none",
            "WITH paid AS (SELECT id FROM app.orders WHERE status = 'paid') SELECT COUNT(*) FROM paid",
            "SELECT CASE WHEN total > 50 THEN 'big' ELSE 'small' END AS size, -total, +total, total - -1 "
                    + "FROM app.orders",
            "SELECT 'a' 'b', 'a\\\\b', \"dq\", X'41', 0x41, b'1', 1e3, .5, NULL, TRUE",
            "SHOW COLUMNS FROM orders FROM app LIKE 'id%'",
            "SHOW INDEX FROM app.orders",
            "DESCRIBE app.orders",
            "EXPLAIN SELECT * FROM app.orders WHERE id = 1");

    /**
     * Statements a lexer that strays from MySQL's rules would read as different code: each has something that
     * looks like a comment or a quote and is not one, or the other way round.
     */
    private static final List<String> LEXER_PROBES = List.of(
            "SELECT 1 --1\n+ 2",
            "SELECT 1--2",
            "SELECT 1-- 2\n- 1",
            "SELECT 1--\n+ 2",
            "SELECT 2 --\t1\n- 1",
            "SELECT 1 - -1, 1 -- - 1\n, 3",
            "SELECT 1 /* ! + 5 */ + 2",
            "SELECT 1 /* M! + 5 */ + 2",
            "SELECT 1 /*/ + 5 */ + 2",
            "SELECT 1 /* a */ + /* b */ 2 /* c */",
            "SELECT 1 /* a -- b */ + 2",
            "SELECT 1 /* a # b */ + 2 # c /* d",
            "SELECT 1 -- a /* b\n + 2 /* c -- d */",
            "SELECT 1 # '\n + 2",
            "SELECT 1 -- '\n + 2",
            "SELECT 1 /* ' */ + 2 /* \" */ + 3 /* ` */",
            "SELECT 1\u000B+\f2\r+\t3",
            "SELECT 'it''s', 2 -- '\n, 3",
            "SELECT 'a\\\\' /* x */, 2",
            "SELECT '/*', 2, '*/', '--', '#', 3",
            "SELECT '-- x', '# x', '/* x */', '/*!50000 x */' -- y",
            "SELECT \"a\"\"b\", 2 -- \"\n, 3",
            "SELECT `a``b`, `c--d`, `e#f`, `/*g*/` FROM `t--u`",
            "SELECT N'a', n'b', _latin1'c' 'd', X'41', x'42', B'1', b'0'",
            "SELECT 1 AS `x'y`, 2 AS \"z`w\", 3 AS 'q\"r'",
            "SELECT a.b, a .b, a. b, 1.e1, 1.5e-3, .5, 1.a FROM t a",
            "SELECT 1;",
            "SELECT 1 ; -- done",
            "SELECT 1 /* trailing */;");

    private final SqlPolicy reads = new SqlPolicy(new MySqlEngine(), TestProfiles.readOnly("oracle"));
    private final SqlPolicy writes = new SqlPolicy(new MySqlEngine(),
            TestProfiles.builder("oracle-rw").access(AccessLevel.READ_WRITE).build());

    static Stream<Server> servers() {
        return MySqlServers.all();
    }

    /** What the server recorded for one statement. */
    private record Seen(String kind, String digest, int error) {
        boolean parsed() {
            return error != SYNTAX_ERROR && digest != null;
        }
    }

    private record Case(String sql, Tier tier) {
    }

    private static List<Case> corpus() {
        List<Case> cases = new ArrayList<>();
        StatementPolicyCorpusTest.acceptedByRunQuery().forEach(a -> cases.add(new Case((String) a.get()[0], Tier.READ)));
        ON_FIXTURE.forEach(sql -> cases.add(new Case(sql, Tier.READ)));
        LEXER_PROBES.forEach(sql -> cases.add(new Case(sql, Tier.READ)));
        StatementPolicyCorpusTest.acceptedByExecuteWrite()
                .forEach(a -> cases.add(new Case((String) a.get()[0], Tier.WRITE)));
        return cases;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void theServerReadsAcceptedStatementsTheWayThePolicyDoes(Server server) throws Exception {
        Random random = new Random(SEED);
        int compared = 0;
        int mutantsCompared = 0;
        int executableComments = 0;
        List<Case> corpus = corpus();
        try (Oracle oracle = new Oracle(server)) {
            for (Case c : corpus) {
                Classification accepted = check(c);
                String sent = accepted.sql();
                Seen original = oracle.run(sent);
                if (!original.parsed()) {
                    continue; // not in this server's grammar
                }
                compared++;
                assertThat(original.kind()).as("the server's statement kind for: %s", sent)
                        .matches(serverKinds(accepted));
                List<Token> tokens = tokens(sent);
                // The statement written with single spaces and no comments: what the mutants must equal.
                String plain = render(tokens, random, List.of(" "), null);
                boolean plainIsSame = sameTokens(plain, tokens); // not for 0--/**/1, where the comment separates
                Seen placeholder = oracle.run(StatementClassifier.placeholderSql(tokens));
                // MariaDB checks a JSON path while it parses, and 's' is not one: then compare without
                // comments only, and leave the strings of the mutants alone.
                boolean literalsAreParsed = !placeholder.parsed() && plainIsSame;
                if (literalsAreParsed) {
                    placeholder = oracle.run(plain);
                }
                assertThat(digest(placeholder)).as("the parser's copy of: %s", sent).isEqualTo(digest(original));
                if (!plainIsSame) {
                    continue;
                }
                String baseline = digest(oracle.run(plain));
                for (String mutant : mutants(tokens, random)) {
                    // The lexer must see through the mutation too: the same tokens, whatever stands between
                    // them or inside the strings.
                    assertThat(texts(mutant, true)).as(mutant).isEqualTo(texts(sent, true));
                    if (literalsAreParsed && !sameTokens(mutant, tokens)) {
                        continue;
                    }
                    Classification again = check(new Case(mutant, c.tier()));
                    assertThat(again.label()).as(mutant).isEqualTo(accepted.label());
                    Seen seen = oracle.run(again.sql());
                    assertThat(seen.parsed()).as("the server parses the mutant: %s", mutant).isTrue();
                    assertThat(digest(seen)).as("mutant of [%s]: %s", sent, mutant).isEqualTo(baseline);
                    mutantsCompared++;
                }
                String wrapped = wrapInExecutableComment(tokens, random);
                if (wrapped != null) {
                    assertThatThrownBy(() -> check(new Case(wrapped, c.tier()))).as(wrapped)
                            .isInstanceOf(SqlRejectedException.class).hasMessageContaining("Versioned comments");
                    Seen seen = oracle.run(wrapped);
                    if (seen.parsed()) {
                        assertThat(digest(seen)).as("the server runs what is inside: %s", wrapped).isEqualTo(baseline);
                        executableComments++;
                    }
                }
            }
        }
        // The servers must have parsed most of the corpus, or the comparisons above proved little.
        assertThat(compared).as("statements compared on %s", server).isGreaterThan(corpus.size() * 2 / 3);
        assertThat(mutantsCompared).as("mutants compared on %s", server).isGreaterThan(compared * 3);
        assertThat(executableComments).as("executable comments compared on %s", server).isGreaterThan(compared / 2);
    }

    private Classification check(Case c) throws SqlRejectedException {
        return (c.tier() == Tier.READ ? reads : writes).check(c.sql(), c.tier());
    }

    // ---------------------------------------------------------------- the server's view

    /** The {@code statement/sql/...} names the server may record for a statement the policy classified. */
    private static String serverKinds(Classification c) {
        StatementKind kind = c.kind() == StatementKind.EXPLAIN && c.inner() != null ? c.inner().kind() : c.kind();
        String names = switch (kind) {
            case SELECT, TABLE, VALUES -> "select";
            case SHOW -> "show_\\w+";
            case DESCRIBE -> "show_fields";
            case INSERT -> "insert|insert_select";
            case REPLACE -> "replace|replace_select";
            case UPDATE -> "update|update_multi";
            case DELETE -> "delete|delete_multi";
            default -> throw new IllegalArgumentException("no server kind for " + kind);
        };
        return "statement/sql/(" + names + ")";
    }

    /**
     * The digest text without what the parser's copy changes on purpose: optimizer hints, which MySQL keeps in
     * the digest and the lexer checks on its own; the literal's type, which MariaDB shows for hex and bit
     * literals; and how many literals stand in a list, which the servers shorten by type.
     */
    private static String digest(Seen seen) {
        return seen.digest() == null ? null : seen.digest()
                .replaceAll("/\\*\\+.*?\\*/", " ")
                .replace("(unknown)", "?")
                .replaceAll("\\?(\\s*,?\\s*(\\?|\\.\\.\\.))*", "?")
                .replaceAll("\\s+", " ").strip();
    }

    /** Runs statements on one connection and reads back what the server recorded for each. */
    private static final class Oracle implements AutoCloseable {
        private final Connection connection;
        private final Statement statement;
        private final PreparedStatement last;

        Oracle(Server server) throws SQLException {
            connection = server.root();
            try (Statement setup = connection.createStatement()) {
                setup.execute("UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' "
                        + "WHERE NAME IN ('events_statements_current', 'events_statements_history')");
                setup.execute("CREATE DATABASE IF NOT EXISTS oracle_empty");
            }
            connection.setCatalog("oracle_empty");
            statement = connection.createStatement();
            statement.setEscapeProcessing(false);
            long thread;
            try (ResultSet rs = statement.executeQuery("SELECT THREAD_ID FROM performance_schema.threads "
                    + "WHERE PROCESSLIST_ID = CONNECTION_ID()")) {
                rs.next();
                thread = rs.getLong(1);
            }
            last = connection.prepareStatement("SELECT EVENT_NAME, SQL_TEXT, DIGEST_TEXT FROM "
                    + "performance_schema.events_statements_history WHERE THREAD_ID = " + thread
                    + " ORDER BY EVENT_ID DESC LIMIT 1");
        }

        Seen run(String sql) throws SQLException {
            int error = 0;
            statement.execute("START TRANSACTION");
            try {
                statement.execute(sql);
            } catch (SQLException e) {
                error = e.getErrorCode();
            }
            try (ResultSet rs = last.executeQuery()) {
                assertThat(rs.next()).as("an event for: %s", sql).isTrue();
                String text = rs.getString(2);
                assertThat(text).as("the event is this statement's").isNotNull();
                assertThat(sql).as("the event is this statement's").startsWith(text.length() > 200
                        ? text.substring(0, 200) : text);
                return new Seen(rs.getString(1), rs.getString(3), error);
            } finally {
                statement.execute("ROLLBACK");
            }
        }

        @Override
        public void close() throws SQLException {
            statement.execute("DROP DATABASE IF EXISTS oracle_empty");
            connection.close();
        }
    }

    // ---------------------------------------------------------------- mutants

    private static final List<String> WHITESPACE = List.of("\t", "\n", "\r", "\f", "\u000B", "  ", " \t\r\n");
    private static final List<String> COMMENTS = List.of("/**/", " /* x */ ", " -- x\n", " #x\n", " --\n", "#\n",
            "/*'*/", "/*\"*/", "/*`*/", "/* -- */", "/* # */", "/* ; */", "/* /* */", "/* ! */", "/*\n*/",
            " --\tx\n", "/* SELECT 1 */", "\n-- 'open\n", "/***/", "/* */ /* */");
    private static final List<String> STRINGS = List.of("'a''b'", "'/* x */'", "'-- x'", "'# x\n'", "'*/'", "'/*'",
            "'/*!50000 x */'", "';'", "'\"'", "'`'", "'a\\\\b'", "''", "'--'", "'\t'", "' -- \n '", "'\u00A0'");

    private static List<String> mutants(List<Token> tokens, Random random) {
        List<String> out = new ArrayList<>();
        out.add(render(tokens, random, WHITESPACE, null));
        out.add(render(tokens, random, COMMENTS, null));
        out.add(render(tokens, random, COMMENTS, null));
        out.add(render(tokens, random, List.of(" "), STRINGS));
        out.add(render(tokens, random, COMMENTS, STRINGS));
        return out;
    }

    /**
     * The statement from its tokens, with one of {@code gaps} wherever whitespace or a comment stood, and,
     * when {@code strings} is given, other text in every single-quoted string.
     */
    private static String render(List<Token> tokens, Random random, List<String> gaps, List<String> strings) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (i > 0 && t.spaceBefore()) {
                sb.append(gaps.get(random.nextInt(gaps.size())));
            }
            boolean plainString = t.is(TokenType.STRING) && t.text().startsWith("'");
            sb.append(strings != null && plainString ? strings.get(random.nextInt(strings.size())) : t.text());
        }
        return sb.toString();
    }

    /**
     * One token inside {@code /*!50000 ... *}{@code /}, which both servers run as code. Only a token that
     * already stands between whitespace, so the comment's own spaces change nothing ({@code t. errors} reads
     * differently from {@code t.errors}).
     */
    private static String wrapInExecutableComment(List<Token> tokens, Random random) {
        List<Integer> free = new ArrayList<>();
        for (int i = 1; i < tokens.size(); i++) {
            if (tokens.get(i).spaceBefore() && (i + 1 == tokens.size() || tokens.get(i + 1).spaceBefore())) {
                free.add(i);
            }
        }
        if (free.isEmpty()) {
            return null;
        }
        int at = free.get(random.nextInt(free.size()));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            sb.append(i > 0 && t.spaceBefore() ? " " : "").append(i == at ? "/*!50000 " + t.text() + " */" : t.text());
        }
        return sb.toString();
    }

    private static List<Token> tokens(String sql) throws SqlRejectedException {
        return SqlLexer.tokenize(sql, true);
    }

    /** Whether {@code sql} lexes to exactly these tokens: a mutant that changed only what is between them. */
    private static boolean sameTokens(String sql, List<Token> tokens) {
        return texts(sql, false).equals(tokens.stream().map(Token::text).toList());
    }

    /** The lexer's tokens, with every single-quoted string as {@code '} when its text may differ. */
    private static List<String> texts(String sql, boolean hideStrings) {
        try {
            return tokens(sql).stream().filter(t -> !t.is(TokenType.SEMICOLON))
                    .map(t -> hideStrings && t.is(TokenType.STRING) && t.text().startsWith("'") ? "'" : t.text())
                    .toList();
        } catch (SqlRejectedException e) {
            return List.of();
        }
    }
}
