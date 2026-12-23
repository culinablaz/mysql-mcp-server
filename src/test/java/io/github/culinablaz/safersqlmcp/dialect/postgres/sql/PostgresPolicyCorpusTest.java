package io.github.culinablaz.safersqlmcp.dialect.postgres.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import io.github.culinablaz.safersqlmcp.sql.token.Token;
import io.github.culinablaz.safersqlmcp.sql.token.TokenType;

/**
 * What the PostgreSQL engine accepts and refuses, without a database: the bypasses seen in other PostgreSQL MCP
 * servers, PostgreSQL's own lexing (dollar quotes, nested comments, E'' strings), and ordinary reads that must
 * keep working. {@code PostgresReadIT} runs the accepted ones on real servers.
 */
class PostgresPolicyCorpusTest {

    private final PostgresEngine engine = new PostgresEngine();
    private final SqlPolicy readOnly = new SqlPolicy(engine, TestProfiles.builder("pg").type("postgres")
            .database("app").build(), "public");
    private final SqlPolicy writer = new SqlPolicy(engine, TestProfiles.builder("pg-writer").type("postgres")
            .database("app").access(AccessLevel.DDL).build(), "public");
    private final SqlPolicy dropper = new SqlPolicy(engine, TestProfiles.builder("pg-dropper").type("postgres")
            .database("app").access(AccessLevel.DDL).allowDrop(true).allowCall(true).build(), "public");
    private final SqlPolicy masked = new SqlPolicy(engine, TestProfiles.builder("pg-masked").type("postgres")
            .database("app").access(AccessLevel.DDL).maskColumns("password", "*token*").build(), "public");
    private final SqlPolicy limited = new SqlPolicy(engine, TestProfiles.builder("pg-limited").type("postgres")
            .database("app").schemas("public").denyTableData("secrets").build(), "public");

    static Stream<String> accepted() {
        return Stream.of(
                "SELECT 1",
                "SELECT o.id FROM orders o JOIN items i ON i.order_id = o.id WHERE i.price IS DISTINCT FROM o.total",
                "SELECT extract(epoch FROM o.shipped - o.ordered), trim(both ' ' FROM o.note) FROM orders o",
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
                "SHOW app.tenant",
                "SHOW app.\"odd name\".x",
                "SHOW TIME ZONE",
                "SHOW TRANSACTION ISOLATION LEVEL",
                "SELECT U&'d\\0061ta' AS s",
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
                Arguments.of("DROP TABLE t", "run_query only runs reads"),
                Arguments.of("INSERT INTO t VALUES (1)", "run_query only runs reads"),
                Arguments.of("WITH x AS (DELETE FROM t RETURNING *) SELECT * FROM x", "not allowed in a read"),
                Arguments.of("WITH x AS (SELECT 1) UPDATE t SET a = 1 WHERE id = 2", "run_query only runs reads"),
                Arguments.of("SELECT * INTO new_table FROM t", "INTO"),
                Arguments.of("SELECT * FROM t FOR UPDATE", "not allowed in a read"),
                Arguments.of("SELECT * FROM t FOR SHARE", "Row locks"),
                Arguments.of("SELECT * FROM t FOR KEY SHARE", "Row locks"),
                Arguments.of("COPY t TO PROGRAM 'id'", "COPY is not allowed"),
                Arguments.of("CALL p()", "run_query only runs reads"),
                Arguments.of("MERGE INTO t USING u ON t.id = u.id WHEN MATCHED THEN DELETE", "MERGE is not supported"),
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
                Arguments.of("SELECT pg_rotate_logfile()", "pg_rotate_logfile()"),
                Arguments.of("SELECT pg_log_standby_snapshot()", "pg_log_standby_snapshot()"),
                Arguments.of("SELECT pg_restore_relation_stats('relname', 't')", "pg_restore_relation_stats()"),
                Arguments.of("SELECT * FROM xpath_table('id', 'd', 't', '/a', 'true') AS x(a int)", "xpath_table()"),
                Arguments.of("SELECT * FROM pgr_dijkstra('SELECT 1', 1, 2)", "pgr_dijkstra()"),
                Arguments.of("EXPLAIN ANALYZE SELECT pg_sleep(10)", "pg_sleep() is not allowed"),
                // lexer: refuse what is unclear
                Arguments.of("SELECT 1 AS U&\"\\0041\"", "Unicode escapes"),
                Arguments.of("SELECT * FROM U&\"secr\\0065ts\"", "Unicode escapes"),
                Arguments.of("SELECT U&'open", "never closed"),
                Arguments.of("SHOW work_mem, 1", "SHOW takes one setting name"),
                Arguments.of("SHOW app.", "SHOW takes one setting name"),
                Arguments.of("SHOW time zone now", "SHOW takes one setting name"),
                Arguments.of("SELECT * FROM t WHERE id = $1", "Parameters such as $1"),
                Arguments.of("SELECT 'unterminated", "never closed"),
                Arguments.of("SELECT 1 /* open /* nested */", "never closed"),
                Arguments.of("SELECT $x$ unterminated", "never closed"),
                Arguments.of("SELECT \"\" FROM t", "empty quoted name"),
                Arguments.of("EXPLAIN ANALYZE INSERT INTO t VALUES (1)", "EXPLAIN ANALYZE runs the statement"));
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
            "SELECT id FROM orders WHERE a IS DISTINCT FROM (SELECT max(id) FROM secrets)",
            "SELECT a IS DISTINCT FROM b FROM secrets",
            "SELECT extract(year FROM (SELECT max(d) FROM secrets))",
            "SELECT * FROM ONLY secrets",
            "SELECT * FROM ONLY (secrets)",
            "SELECT * FROM orders JOIN ONLY secrets ON true",
            "SELECT * FROM orders, ONLY public.secrets s",
            "TABLE ONLY secrets",
            "EXPLAIN SELECT * FROM ONLY secrets",
            "SELECT * FROM app.public.secrets",
            "SELECT * FROM app.other.orders",
            "SELECT * FROM SECRETS",
            "VALUES ((SELECT max(v) FROM secrets))",
            "SELECT 1 UNION ALL TABLE secrets",
            // a word after AS or a dot is a name, and unreserved keywords are names anywhere
            "SELECT 1 AS from FROM secrets",
            "SELECT 1 AS where, id FROM secrets",
            "SELECT 1 join FROM secrets",
            "SELECT 1 table FROM secrets",
            "SELECT * FROM orders set, secrets",
            "SELECT * FROM orders AS values, secrets",
            "SELECT * FROM orders lock, secrets",
            "SELECT * FROM orders straight_join JOIN secrets ON true",
            "SELECT * FROM orders o JOIN items i ON o.where = i.select, secrets",
            "SELECT * FROM orders o JOIN items i ON set = 1, secrets",
            "SELECT * FROM ROWS FROM (generate_series(1, 2)) r, secrets",
            "SELECT * FROM generate_series(1, 2) WITH ORDINALITY AS set(a, b), secrets",
            // a CTE's name means the table where the CTE does not reach
            "WITH pg_stats AS (SELECT * FROM pg_stats) SELECT * FROM pg_stats",
            "WITH a AS (SELECT * FROM pg_stats), pg_stats AS (SELECT 1) SELECT * FROM a",
            "SELECT * FROM pg_stats WINDOW pg_stats AS (ORDER BY 1)",
            "WITH \"PG_STATS\" AS (SELECT 1) SELECT * FROM pg_stats",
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
            "SELECT o.id FROM orders o JOIN items i ON i.order_id = o.id AND i.price IS DISTINCT FROM o.total",
            "SELECT id FROM orders WHERE shipped IS NOT DISTINCT FROM ordered",
            "SELECT relname, n_live_tup, idx_scan FROM pg_stat_user_tables",
            "SELECT relname FROM pg_class",
            "SELECT * FROM ONLY orders",
            "SELECT * FROM PUBLIC.orders",
            "SELECT * FROM app.public.orders",
            "WITH c AS MATERIALIZED (SELECT id FROM orders), d AS NOT MATERIALIZED (SELECT id FROM c) SELECT * FROM d",
            "WITH RECURSIVE c(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 3) SEARCH DEPTH FIRST BY n SET o, "
                    + "d AS (SELECT 1) SELECT * FROM c, d",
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

    // ---------------------------------------------------------------- writes and DDL

    static Stream<Arguments> acceptedChanges() {
        return Stream.of(
                Arguments.of("INSERT INTO orders (customer_id, total) VALUES (1, 9.5)", StatementKind.INSERT),
                Arguments.of("insert into public.orders select * from staging", StatementKind.INSERT),
                Arguments.of("INSERT INTO orders (id, total) VALUES (1, 2) ON CONFLICT (id) DO UPDATE SET total = "
                        + "EXCLUDED.total", StatementKind.INSERT),
                Arguments.of("INSERT INTO orders (id) VALUES (1) ON CONFLICT DO NOTHING", StatementKind.INSERT),
                Arguments.of("INSERT INTO orders (id) VALUES (nextval('orders_id_seq'))", StatementKind.INSERT),
                Arguments.of("INSERT INTO orders DEFAULT VALUES", StatementKind.INSERT),
                Arguments.of("WITH s AS (SELECT id FROM staging) INSERT INTO orders (id) SELECT id FROM s",
                        StatementKind.INSERT),
                Arguments.of("UPDATE orders SET status = 'paid' WHERE id = 1", StatementKind.UPDATE),
                Arguments.of("UPDATE ONLY orders AS o SET total = o.total * 2 WHERE o.id IN (SELECT id FROM paid)",
                        StatementKind.UPDATE),
                Arguments.of("UPDATE orders o SET total = 0 FROM customers c WHERE c.id = o.customer_id",
                        StatementKind.UPDATE),
                Arguments.of("DELETE FROM orders WHERE id = 1", StatementKind.DELETE),
                Arguments.of("DELETE FROM orders o USING customers c WHERE c.id = o.customer_id", StatementKind.DELETE),
                Arguments.of("UPDATE orders SET note = 'x' WHERE id IN (SELECT id FROM orders FOR UPDATE)",
                        StatementKind.UPDATE),
                Arguments.of("CREATE TABLE t (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name text NOT NULL)",
                        StatementKind.CREATE_TABLE),
                Arguments.of("CREATE TABLE child (id int, parent_id int REFERENCES parent (id) ON DELETE CASCADE "
                        + "ON UPDATE SET NULL)", StatementKind.CREATE_TABLE),
                Arguments.of("CREATE UNLOGGED TABLE IF NOT EXISTS t (id int)", StatementKind.CREATE_TABLE),
                Arguments.of("CREATE TABLE t AS SELECT id, total FROM orders", StatementKind.CREATE_TABLE),
                Arguments.of("CREATE VIEW paid AS SELECT id FROM orders WHERE status = 'paid'", StatementKind.CREATE_VIEW),
                Arguments.of("CREATE OR REPLACE VIEW paid AS SELECT id, total FROM orders", StatementKind.CREATE_VIEW),
                Arguments.of("CREATE INDEX orders_status ON orders (status)", StatementKind.CREATE_INDEX),
                Arguments.of("CREATE UNIQUE INDEX IF NOT EXISTS orders_ref ON public.orders (lower(ref))",
                        StatementKind.CREATE_INDEX),
                Arguments.of("ALTER TABLE orders ADD COLUMN note text", StatementKind.ALTER_TABLE),
                Arguments.of("DELETE FROM orders WHERE true", StatementKind.DELETE),
                Arguments.of("ALTER TABLE orders ADD CONSTRAINT ck CHECK (total > 0) NOT VALID", StatementKind.ALTER_TABLE),
                Arguments.of("ALTER TABLE orders ADD COLUMN owner text", StatementKind.ALTER_TABLE),
                Arguments.of("ALTER TABLE orders RENAME COLUMN note TO remark", StatementKind.ALTER_TABLE),
                Arguments.of("ALTER TABLE orders ALTER COLUMN note SET DEFAULT 'none'", StatementKind.ALTER_TABLE));
    }

    @ParameterizedTest
    @MethodSource("acceptedChanges")
    void ordinaryChangesAreAccepted(String sql, StatementKind kind) throws Exception {
        Classification c = writer.check(sql, kind.tier());
        assertThat(c.kind()).as(sql).isEqualTo(kind);
        assertThat(c.targets()).as(sql).isNotEmpty();
    }

    static Stream<Arguments> rejectedChanges() {
        return Stream.of(
                Arguments.of("INSERT INTO orders VALUES (1) RETURNING *", "RETURNING is not supported"),
                Arguments.of("UPDATE orders SET total = 0 RETURNING id", "RETURNING is not supported"),
                Arguments.of("DELETE FROM orders", "no WHERE clause"),
                Arguments.of("UPDATE orders SET total = 0", "no WHERE clause"),
                Arguments.of("UPDATE orders SET total = (SELECT max(total) FROM orders WHERE id > 1)", "no WHERE clause"),
                Arguments.of("WITH p AS (SELECT id FROM paid WHERE id > 1) DELETE FROM orders", "no WHERE clause"),
                Arguments.of("DELETE FROM orders o USING customers c", "no WHERE clause"),
                Arguments.of("WITH d AS (DELETE FROM secrets RETURNING *) INSERT INTO orders SELECT * FROM d",
                        "may not stand inside another statement"),
                Arguments.of("WITH u AS (UPDATE secrets SET v = 1 RETURNING id) UPDATE orders SET total = 0 WHERE id = 1",
                        "may not stand inside another statement"),
                Arguments.of("INSERT INTO orders SELECT * INTO other FROM staging", "SELECT ... INTO"),
                Arguments.of("UPDATE orders SET total = (SELECT setval('s', 1)) WHERE id = 1", "setval()"),
                Arguments.of("DELETE FROM orders WHERE pg_sleep(10) IS NULL", "pg_sleep()"),
                Arguments.of("INSERT INTO orders SELECT * FROM dblink('x', 'SELECT 1') AS r(a int)", "dblink()"),
                Arguments.of("MERGE INTO orders USING staging s ON s.id = orders.id WHEN MATCHED THEN DELETE",
                        "MERGE is not supported"),
                Arguments.of("COPY orders FROM '/etc/passwd'", "COPY is not allowed"),
                Arguments.of("CREATE TEMP TABLE t (id int)", "Temporary tables"),
                Arguments.of("CREATE TEMPORARY VIEW v AS SELECT 1", "Temporary tables"),
                Arguments.of("CREATE MATERIALIZED VIEW v AS SELECT 1", "CREATE MATERIALIZED is not supported"),
                Arguments.of("CREATE FUNCTION f() RETURNS int AS 'SELECT 1' LANGUAGE sql", "CREATE FUNCTION"),
                Arguments.of("CREATE TRIGGER t AFTER INSERT ON orders EXECUTE FUNCTION f()", "CREATE TRIGGER"),
                Arguments.of("CREATE SCHEMA s", "CREATE SCHEMA"),
                Arguments.of("ALTER TABLE orders OWNER TO postgres", "OWNER is not allowed"),
                Arguments.of("ALTER TABLE orders DISABLE TRIGGER ALL", "DISABLE is not allowed"),
                Arguments.of("ALTER TABLE orders DISABLE ROW LEVEL SECURITY", "DISABLE is not allowed"),
                Arguments.of("ALTER TABLE orders NO FORCE ROW LEVEL SECURITY", "FORCE is not allowed"),
                Arguments.of("ALTER TABLE orders SET SCHEMA other", "SET SCHEMA is not allowed"),
                Arguments.of("ALTER TABLE ALL IN TABLESPACE a SET TABLESPACE b", "ALTER TABLE ALL"),
                Arguments.of("ALTER ROLE me SUPERUSER", "ALTER ROLE is not supported"),
                Arguments.of("DROP SCHEMA public", "DROP SCHEMA is not supported"),
                Arguments.of("DROP TABLE orders", "needs allowDrop"),
                Arguments.of("TRUNCATE orders", "needs allowDrop"),
                Arguments.of("ALTER TABLE orders DROP COLUMN note", "needs allowDrop"),
                Arguments.of("DROP INDEX orders_status", "needs allowDrop"),
                Arguments.of("CALL p()", "CALL is not enabled"),
                Arguments.of("GRANT SELECT ON orders TO PUBLIC", "GRANT is not allowed"),
                Arguments.of("UPDATE pg_catalog.pg_class SET relname = 'x' WHERE oid = 1", "system schema"),
                Arguments.of("CREATE INDEX i ON pg_catalog.pg_class (relname)", "system schema"));
    }

    @ParameterizedTest
    @MethodSource("rejectedChanges")
    void dangerousChangesAreRejected(String sql, String reason) {
        assertThatThrownBy(() -> {
            Classification c = writer.engine().classify(sql);
            writer.check(sql, c.kind().tier());
        }).as(sql).isInstanceOf(SqlRejectedException.class).hasMessageContaining(reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DROP TABLE orders CASCADE", "TRUNCATE orders CASCADE",
            "ALTER TABLE orders DROP COLUMN note CASCADE", "DROP VIEW paid CASCADE"})
    void cascadeIsRefusedEvenWithAllowDrop(String sql) {
        assertThatThrownBy(() -> dropper.check(sql, Tier.DDL)).as(sql).hasMessageContaining("CASCADE is not allowed");
    }

    @Test
    void dropsNameWhatTheyDrop() throws Exception {
        assertThat(dropper.check("DROP TABLE IF EXISTS a, s.b", Tier.DDL).targets())
                .containsExactly(new TableRef(null, "a"), new TableRef("s", "b"));
        assertThat(dropper.check("TRUNCATE ONLY a, b RESTART IDENTITY", Tier.DDL).targets())
                .contains(new TableRef(null, "a"), new TableRef(null, "b"));
        assertThat(dropper.check("DROP INDEX CONCURRENTLY IF EXISTS s.i1, i2", Tier.DDL).targets())
                .containsExactly(new TableRef("s", "i1"), new TableRef(null, "i2"));
        assertThat(dropper.check("CALL archive_orders(30)", Tier.WRITE).kind()).isEqualTo(StatementKind.CALL);
    }

    @Test
    void previewsCutTheRowsFromTheStatement() throws Exception {
        assertThat(shape("UPDATE ONLY orders AS o SET total = 0 WHERE o.id = 1").rowsSql())
                .isEqualTo("SELECT * FROM ONLY orders AS o WHERE o.id = 1");
        assertThat(shape("WITH p AS (SELECT id FROM paid) DELETE FROM orders WHERE id IN (SELECT id FROM p)").rowsSql())
                .isEqualTo("WITH p AS (SELECT id FROM paid) SELECT * FROM orders WHERE id IN (SELECT id FROM p)");
        assertThat(shape("DELETE FROM orders WHERE true").rowsSql()).isEqualTo("SELECT * FROM orders WHERE true");
        assertThat(shape("INSERT INTO orders (id) VALUES (1)").kind()).isEqualTo(ChangeShape.Kind.INSERT);
        assertThat(shape("UPDATE orders o SET total = 0 FROM customers c WHERE c.id = o.customer_id"))
                .isEqualTo(ChangeShape.OTHER);
        assertThat(shape("DELETE FROM orders o USING customers c WHERE c.id = o.customer_id"))
                .isEqualTo(ChangeShape.OTHER);
        assertThat(shape("INSERT INTO orders (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET total = 0"))
                .isEqualTo(ChangeShape.OTHER);
    }

    @Test
    void namesTheColumnAnAlterAddsOrDropsAndTheRowsOfAnInsert() throws Exception {
        assertThat(engine.columnChange(engine.classify("ALTER TABLE orders DROP COLUMN IF EXISTS \"Total\"")))
                .isEqualTo(new ColumnChange(true, "Total"));
        assertThat(engine.columnChange(engine.classify("ALTER TABLE orders ADD COLUMN IF NOT EXISTS note text")))
                .isEqualTo(new ColumnChange(false, "note"));
        assertThat(engine.columnChange(engine.classify("ALTER TABLE orders ALTER COLUMN total DROP DEFAULT"))).isNull();
        assertThat(engine.columnChange(engine.classify("ALTER TABLE orders ALTER COLUMN total DROP NOT NULL"))).isNull();
        assertThat(shape("INSERT INTO orders (id, note) VALUES (7, 'x'), (8, now())").values())
                .isEqualTo(new ChangeShape.Values(List.of("id", "note"),
                        List.of(List.of("7", "'x'"), java.util.Arrays.asList("8", null))));
    }

    private ChangeShape shape(String sql) throws SqlRejectedException {
        Classification c = writer.engine().classify(sql);
        return engine.changeShape(writer.check(sql, c.kind().tier()));
    }

    /** Text direction characters are data in a string, and only there. */
    @Test
    void textDirectionCharactersStayInStrings() throws Exception {
        for (String sql : List.of("SELECT 1 /* \u202Eetad */", "SELECT \"a\u2066\" FROM t", "SELECT 1 -- \u200F")) {
            assertThatThrownBy(() -> engine.classify(sql)).as(sql).isInstanceOf(SqlRejectedException.class)
                    .hasMessageContaining("invisible character");
        }
        assertThat(engine.classify("SELECT '\u200Fabc', $$\u200F$$").kind()).isEqualTo(StatementKind.SELECT);
    }

    @Test
    void namesTheColumnsAnUpdateSets() throws Exception {
        assertThat(engine.setColumns(engine.classify(
                "UPDATE t SET Id = 5, \"Name\" = CASE WHEN a = 1 THEN 'b' END WHERE q = 1")))
                .containsExactlyInAnyOrder("id", "Name");
        assertThat(engine.setColumns(engine.classify("UPDATE t SET (x, y) = (z, 2) WHERE q = 1")))
                .containsExactlyInAnyOrder("x", "y");
    }

    // ---------------------------------------------------------------- masked columns

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT password FROM users",
            "SELECT * FROM users WHERE password LIKE 'a%'",
            // a word after AS, or after a value, is a name even if it is a keyword elsewhere
            "SELECT id AS from, password FROM users",
            "SELECT id AS join, password FROM users",
            "SELECT id join, password FROM users",
            "SELECT id AS from, users FROM users",
            // unreserved keywords as a table's alias
            "SELECT set FROM users set",
            "SELECT to_json(owner) FROM users owner",
            "SELECT to_json(values) FROM users AS values",
            "SELECT to_json(partition) FROM orders, users partition",
            "SELECT to_json(straight_join) FROM users straight_join",
            "INSERT INTO notes (body) SELECT to_json(owner) FROM users owner",
            "UPDATE notes SET body = to_json(u) FROM users u WHERE u.id = notes.id",
            // the table written another way
            "SELECT to_json(users) FROM app.public.users",
            "SELECT users FROM ONLY (users)",
            "SELECT to_json(s) FROM users * AS s",
            // columns renamed by their place
            "SELECT c FROM ONLY (users) AS s(a, b, c)",
            "SELECT c FROM users * s(a, b, c)",
            "SELECT c FROM (users CROSS JOIN orders) s(a, b, c)",
            "SELECT c FROM ((SELECT 1) a CROSS JOIN users) s(z, a, b, c)",
            "SELECT c FROM (SELECT 1, * FROM users) s(z, a, b, c)",
            "SELECT c FROM (SELECT DISTINCT ON (id) * FROM users) s(a, b, c)",
            "WITH q(a, b, c) AS MATERIALIZED (SELECT * FROM users) SELECT c FROM q",
            "VALUES ((SELECT password FROM users LIMIT 1))",
            "VALUES ((SELECT to_json(users) FROM users LIMIT 1))",
            // other ways to write ORDER BY 3
            "SELECT * FROM users ORDER BY (3)",
            "SELECT * FROM users ORDER BY 3 NULLS LAST",
            "SELECT * FROM users ORDER BY 3 USING >",
            "SELECT 1, * FROM users ORDER BY 3",
            "SELECT to_jsonb(u) FROM users u",
            "SELECT trim(leading 'x' FROM password) FROM users",
            "SELECT extract(year FROM password) FROM users",
            "SELECT overlay(name PLACING 'x' FROM password) FROM users",
            "SELECT id FROM users WHERE name IS DISTINCT FROM password",
            "SELECT id FROM users WHERE name IS NOT DISTINCT FROM password",
            "SELECT s.id FROM (SELECT id FROM users) s, orders o WHERE coalesce(o.a, password) = 'x'",
            "SELECT u.to_jsonb FROM users u",
            "SELECT users.row_to_json FROM users",
            "SELECT DISTINCT ON (id) u FROM users u",
            "SELECT 'x' OPERATOR(pg_catalog.||) u FROM users u",
            "SELECT u FROM ONLY users u",
            "SELECT b FROM (users a CROSS JOIN users b)",
            "SELECT users FROM users FULL JOIN orders ON true",
            "SELECT to_jsonb(u) AS u FROM users u",
            "SELECT e FROM users AS e, LATERAL jsonb_each_text(to_jsonb(e)) x",
            "SELECT row_to_json(users) FROM users",
            "SELECT u FROM users u",
            "SELECT u::text FROM users u",
            "SELECT (u).password FROM users u",
            "SELECT u.*::text FROM users u",
            "SELECT 'x' || u.* FROM users u",
            "SELECT to_json(u.*) FROM users u",
            "SELECT c FROM users AS x(a, b, c)",
            "SELECT * FROM (SELECT * FROM users) s",
            "SELECT \"api_token\" FROM users",
            "INSERT INTO archive SELECT * FROM users",
            "UPDATE users SET name = password",
            "ALTER TABLE users RENAME password TO pw",
            "ALTER TABLE users RENAME COLUMN password TO pw",
            "ALTER VIEW v RENAME COLUMN password TO pw",
            "CREATE VIEW v AS SELECT * FROM users",
            "CREATE TABLE copy AS SELECT password FROM users",
            "SELECT * FROM users NATURAL JOIN other",
            "SELECT * FROM users ORDER BY 3",
            "ALTER TABLE users ALTER COLUMN password TYPE int USING password::int",
            "SELECT joined_at, password FROM users",
            "SELECT u.from, password FROM users u",
            "SELECT straight_join, password FROM users",
            "SELECT id, straight_join, password FROM users",
            "SELECT (SELECT 1 FROM orders LIMIT 1), COALESCE('a', password) FROM users",
            "TABLE users ORDER BY 3",
            "SELECT id FROM users WHERE TRIM('x' FROM password) LIKE 'a%'",
            "SELECT SUBSTRING(password FROM 1 FOR 3) FROM users",
            "SELECT id FROM users ORDER BY id USING <, password"})
    void maskedColumnsAreNeverRead(String sql) {
        assertThatThrownBy(() -> {
            Classification c = masked.engine().classify(sql);
            masked.check(sql, c.kind().tier());
        }).as(sql).isInstanceOf(SqlRejectedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM users",
            "SELECT u.* FROM users u",
            "SELECT 1 AS one, * FROM users",
            "SELECT DISTINCT ON (id) * FROM users ORDER BY id",
            "SELECT s.a FROM (SELECT id FROM users) AS s(a)",
            "SELECT s.a FROM ((SELECT id FROM users) UNION (SELECT id FROM orders)) AS s(a)",
            "SELECT id FROM users set WHERE set.id = 1",
            "SELECT extract(epoch FROM shipped - ordered), shipped FROM orders",
            "WITH g AS (SELECT shipped - ordered AS gap FROM orders) SELECT avg(gap), extract(epoch FROM gap) FROM g GROUP BY gap",
            "SELECT trim(leading 'P' FROM name), name FROM products",
            "SELECT id, name FROM users WHERE name IS DISTINCT FROM nick OR nick IS NULL",
            "SELECT customer_id, count(DISTINCT o.id) AS orders FROM orders o GROUP BY customer_id ORDER BY orders DESC",
            "SELECT s.s FROM (SELECT sum(qty) s FROM order_items) s",
            "SELECT count(*) AS orders FROM orders",
            "WITH s AS (SELECT max(total) AS max FROM orders) SELECT s.max FROM s",
            "SELECT e.key, e.value FROM products p CROSS JOIN LATERAL jsonb_each_text(p.attributes) e",
            "SELECT p.id, l.total FROM products p JOIN LATERAL (SELECT total FROM orders) l ON true",
            "SELECT u.*, o.id FROM users u JOIN orders o ON o.user_id = u.id",
            "SELECT id, name FROM users WHERE name = 'a'",
            "SELECT key, value FROM settings",
            "UPDATE users SET password = 'x' WHERE id = 1",
            "INSERT INTO users (name, password) VALUES ('a', 'b')",
            "ALTER TABLE users RENAME name TO full_name",
            "ALTER TABLE users ADD COLUMN reset_token text",
            "ALTER TABLE users ALTER COLUMN age TYPE bigint USING age::bigint",
            "INSERT INTO users (id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name"})
    void maskedColumnsCanBeWrittenAndListed(String sql) throws Exception {
        Classification c = masked.engine().classify(sql);
        masked.check(sql, c.kind().tier());
    }
}
