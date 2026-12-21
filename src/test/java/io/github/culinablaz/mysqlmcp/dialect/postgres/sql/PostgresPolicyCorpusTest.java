package io.github.culinablaz.mysqlmcp.dialect.postgres.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.sql.Classification;
import io.github.culinablaz.mysqlmcp.sql.SqlPolicy;
import io.github.culinablaz.mysqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.sql.StatementKind;
import io.github.culinablaz.mysqlmcp.sql.TableRef;
import io.github.culinablaz.mysqlmcp.sql.Tier;
import io.github.culinablaz.mysqlmcp.sql.token.Token;
import io.github.culinablaz.mysqlmcp.sql.token.TokenType;

/**
 * What the PostgreSQL engine accepts and refuses, without a database: the bypasses seen in other PostgreSQL MCP
 * servers, PostgreSQL's own lexing (dollar quotes, nested comments, E'' strings), and ordinary reads that must
 * keep working. {@code PostgresReadIT} runs the accepted ones on real servers.
 */
class PostgresPolicyCorpusTest {

    private final PostgresEngine engine = new PostgresEngine();
    private final SqlPolicy readOnly = new SqlPolicy(engine, TestProfiles.builder("pg").type("postgres")
            .database("app").build(), "public");
    private final SqlPolicy limited = new SqlPolicy(engine, TestProfiles.builder("pg-limited").type("postgres")
            .database("app").schemas("public").denyTableData("secrets").build(), "public");

    static Stream<String> accepted() {
        return Stream.of(
                "SELECT 1",
                "select * from orders where id = 5;",
                "SELECT o.id, c.name FROM public.orders o JOIN customers c ON c.id = o.customer_id",
                "WITH recent AS (SELECT * FROM orders WHERE created_at > now() - interval '1 day') SELECT count(*) FROM recent",
                "WITH RECURSIVE t(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT sum(n) FROM t",
                "SELECT id::text, price::numeric(10,2) FROM orders",
                "SELECT DISTINCT ON (customer_id) customer_id, id FROM orders ORDER BY customer_id, id DESC",
                "SELECT * FROM orders WHERE note ILIKE '%rush%' LIMIT 10 OFFSET 5",
                "SELECT $$it's a dollar string; DROP TABLE x$$ AS s",
                "SELECT $tag$ -- not a comment $tag$ AS s",
                "SELECT E'line\\nbreak \\' quote' AS s",
                "SELECT 'C:\\path' AS s",
                "SELECT 1 /* outer /* nested */ still a comment */",
                "SELECT \"Mixed Case\" FROM \"My Table\"",
                "SELECT count(*) FILTER (WHERE status = 'paid') FROM orders",
                "SELECT row_number() OVER (PARTITION BY customer_id ORDER BY id) FROM orders",
                "SELECT * FROM generate_series(1, 3) AS g(n)",
                "SELECT * FROM orders o WHERE EXISTS (SELECT 1 FROM customers c WHERE c.id = o.customer_id)",
                "TABLE orders",
                "VALUES (1, 'a'), (2, 'b')",
                "SHOW work_mem",
                "SHOW ALL",
                "EXPLAIN SELECT * FROM orders",
                "EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders",
                "EXPLAIN ANALYZE SELECT * FROM orders WHERE id = 1",
                "SELECT current_setting('work_mem')",
                "SELECT relname FROM pg_class WHERE relkind = 'r'",
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'");
    }

    @ParameterizedTest
    @MethodSource("accepted")
    void ordinaryReadsAreAccepted(String sql) throws Exception {
        Classification c = readOnly.check(sql, Tier.READ);
        assertThat(c.kind().tier()).isEqualTo(Tier.READ);
    }

    static Stream<Arguments> rejected() {
        return Stream.of(
                // more than one statement, however hidden
                Arguments.of("SELECT 1; DROP TABLE t", "one statement per call"),
                Arguments.of("COMMIT; DROP SCHEMA public CASCADE", "one statement per call"),
                Arguments.of("COMMIT", "Transaction control"),
                Arguments.of("SELECT 1 /* nested /* */ ; DROP TABLE t */; DROP TABLE t", "one statement per call"),
                Arguments.of("SELECT $a$ $b$ ; $a$; DROP TABLE t", "one statement per call"),
                Arguments.of("SELECT E'\\''; DROP TABLE t; --'", "one statement per call"),
                // writes and DDL
                Arguments.of("DROP TABLE t", "only run reads"),
                Arguments.of("INSERT INTO t VALUES (1)", "only run reads"),
                Arguments.of("WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x", "not allowed in a read"),
                Arguments.of("WITH x AS (SELECT 1) UPDATE t SET a = 1", "only run reads"),
                Arguments.of("SELECT * INTO new_table FROM t", "INTO"),
                Arguments.of("SELECT * FROM t FOR UPDATE", "not allowed in a read"),
                Arguments.of("SELECT * FROM t FOR SHARE", "Row locks"),
                Arguments.of("SELECT * FROM t FOR KEY SHARE", "Row locks"),
                Arguments.of("COPY t TO PROGRAM 'id'", "only run reads"),
                Arguments.of("CALL p()", "only run reads"),
                Arguments.of("MERGE INTO t USING u ON t.id = u.id WHEN MATCHED THEN DELETE", "only run reads"),
                // session and server control
                Arguments.of("SET default_transaction_read_only = off", "SET is not allowed"),
                Arguments.of("RESET ALL", "RESET is not allowed"),
                Arguments.of("BEGIN", "Transaction control"),
                Arguments.of("DO $$ BEGIN PERFORM 1; END $$", "DO statements are not allowed"),
                Arguments.of("PREPARE p AS SELECT 1", "Transaction control"),
                Arguments.of("EXECUTE p", "EXECUTE statements are not allowed"),
                Arguments.of("LISTEN ch", "LISTEN statements are not allowed"),
                // functions with effects outside the statement
                Arguments.of("SELECT pg_sleep(60)", "pg_sleep() is not allowed"),
                Arguments.of("SELECT pg_catalog.pg_sleep(60)", "pg_sleep() is not allowed"),
                Arguments.of("SELECT \"pg_sleep\"(60)", "pg_sleep() is not allowed"),
                Arguments.of("SELECT PG_SLEEP (60)", "PG_SLEEP() is not allowed"),
                Arguments.of("SELECT pg_sleep/**/(60)", "pg_sleep() is not allowed"),
                Arguments.of("SELECT * FROM pg_sleep(1)", "pg_sleep() is not allowed"),
                Arguments.of("SELECT set_config('default_transaction_read_only', 'off', false)", "set_config()"),
                Arguments.of("SELECT pg_read_file('/etc/passwd')", "pg_read_file()"),
                Arguments.of("SELECT pg_read_binary_file('/etc/passwd')", "pg_read_binary_file()"),
                Arguments.of("SELECT pg_ls_dir('.')", "pg_ls_dir()"),
                Arguments.of("SELECT lo_import('/etc/passwd')", "lo_import()"),
                Arguments.of("SELECT lo_export(1, '/tmp/x')", "lo_export()"),
                Arguments.of("SELECT * FROM dblink('host=x', 'DELETE FROM t') AS r(a int)", "dblink()"),
                Arguments.of("SELECT dblink_exec('DELETE FROM t')", "dblink_exec()"),
                Arguments.of("SELECT pg_advisory_lock(1)", "pg_advisory_lock()"),
                Arguments.of("SELECT pg_try_advisory_xact_lock(1)", "pg_try_advisory_xact_lock()"),
                Arguments.of("SELECT pg_terminate_backend(123)", "pg_terminate_backend()"),
                Arguments.of("SELECT pg_cancel_backend(123)", "pg_cancel_backend()"),
                Arguments.of("SELECT nextval('s')", "nextval()"),
                Arguments.of("SELECT setval('s', 1)", "setval()"),
                Arguments.of("SELECT pg_notify('ch', 'x')", "pg_notify()"),
                Arguments.of("SELECT query_to_xml('SELECT * FROM secrets', true, true, '')", "query_to_xml()"),
                Arguments.of("SELECT table_to_xml('secrets', true, true, '')", "table_to_xml()"),
                Arguments.of("SELECT * FROM ts_stat('SELECT v FROM secrets')", "ts_stat()"),
                Arguments.of("SELECT pg_reload_conf()", "pg_reload_conf()"),
                Arguments.of("EXPLAIN ANALYZE SELECT pg_sleep(10)", "pg_sleep() is not allowed"),
                // lexer: refuse what is unclear
                Arguments.of("SELECT U&'\\0041'", "Unicode escapes"),
                Arguments.of("SELECT * FROM t WHERE id = $1", "Parameters such as $1"),
                Arguments.of("SELECT 'unterminated", "never closed"),
                Arguments.of("SELECT 1 /* open /* nested */", "never closed"),
                Arguments.of("SELECT $x$ unterminated", "never closed"),
                Arguments.of("SELECT \"\" FROM t", "empty quoted name"),
                Arguments.of("SELECT FROM WHERE", "parser could not read"),
                Arguments.of("EXPLAIN INSERT INTO t VALUES (1)", "only run reads"));
    }

    @ParameterizedTest
    @MethodSource("rejected")
    void dangerousOrUnclearStatementsAreRejected(String sql, String reason) {
        assertThatThrownBy(() -> readOnly.check(sql, Tier.READ)).as(sql)
                .isInstanceOf(SqlRejectedException.class).hasMessageContaining(reason);
    }

    @Test
    void aDollarQuoteOrNestedCommentHidesNothingFromTheLexer() throws Exception {
        List<Token> tokens = PostgresLexer.tokenize("SELECT $q$ ; $$ $q$, 1 /* a /* b */ ; */ -- ;\n FROM t");
        assertThat(tokens).extracting(Token::type).containsExactly(TokenType.WORD, TokenType.STRING, TokenType.COMMA,
                TokenType.NUMBER, TokenType.WORD, TokenType.WORD);
    }

    @Test
    void anOperatorEndsWhereACommentStarts() throws Exception {
        List<Token> tokens = PostgresLexer.tokenize("SELECT 1 +-- comment\n 2 */* c */ 3");
        assertThat(tokens).extracting(Token::text).containsExactly("SELECT", "1", "+", "2", "*", "3");
    }

    @Test
    void namesFoldToLowerCaseUnlessQuoted() throws Exception {
        Classification c = readOnly.check("SELECT * FROM App.Orders JOIN \"Sales\".\"Big Table\" ON true", Tier.READ);
        assertThat(c.tables()).contains(new TableRef("app", "orders"), new TableRef("Sales", "Big Table"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM secrets",
            "SELECT * FROM public.SECRETS",
            "SELECT (SELECT max(v) FROM secrets)",
            "WITH s AS (SELECT * FROM secrets) SELECT * FROM s",
            "SELECT * FROM other.t",
            "SELECT * FROM pg_stats",
            "SELECT * FROM pg_catalog.pg_statistic",
            "SELECT query FROM pg_stat_activity",
            "SELECT * FROM pg_largeobject",
            "SELECT last_value FROM pg_sequences"})
    void limitedReachRefusesTablesAndValueCopies(String sql) {
        assertThatThrownBy(() -> limited.check(sql, Tier.READ)).as(sql).isInstanceOf(SqlRejectedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM orders",
            "SELECT relname FROM pg_class",
            "SELECT column_name FROM information_schema.columns WHERE table_name = 'secrets'"})
    void limitedReachStillReadsOtherTablesAndStructure(String sql) throws Exception {
        assertThat(limited.check(sql, Tier.READ).kind()).isEqualTo(StatementKind.SELECT);
    }

    @Test
    void explainAnalyzeIsMarked() throws Exception {
        assertThat(readOnly.check("EXPLAIN (ANALYZE) SELECT 1", Tier.READ).analyze()).isTrue();
        assertThat(readOnly.check("EXPLAIN (ANALYZE false, COSTS) SELECT 1", Tier.READ).analyze()).isFalse();
        assertThat(readOnly.check("EXPLAIN VERBOSE SELECT 1", Tier.READ).analyze()).isFalse();
    }
}
