package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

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
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import io.github.culinablaz.safersqlmcp.sql.token.Token;

/**
 * The attack corpus from the build plan, plus every bypass seen in other SQL MCP servers. Each
 * case must be rejected by the policy without touching a database. Accepted cases guard against
 * the policy becoming so strict that ordinary queries fail.
 */
public class StatementPolicyCorpusTest {

    private final StatementClassifier classifier = new StatementClassifier();
    private final MySqlEngine engine = new MySqlEngine();
    private final SqlPolicy readOnly = new SqlPolicy(engine, TestProfiles.readOnly("ro"));
    private final SqlPolicy readWrite = new SqlPolicy(engine,
            TestProfiles.builder("rw").access(AccessLevel.READ_WRITE).build());
    private final SqlPolicy ddl = new SqlPolicy(engine,
            TestProfiles.builder("ddl").access(AccessLevel.DDL).build());
    private final SqlPolicy ddlWithDrop = new SqlPolicy(engine,
            TestProfiles.builder("ddl-drop").access(AccessLevel.DDL).allowDrop(true).build());

    static Stream<Arguments> rejectedByRunQuery() {
        return Stream.of(
                // plan corpus
                Arguments.of("SELECT 1; DROP TABLE t", "one statement per call"),
                Arguments.of("DROP TABLE t", "run_query only runs reads"),
                Arguments.of("WITH x AS (SELECT 1) DELETE FROM t", "This is DELETE"),
                Arguments.of("SELECT 1 /*!50000 INTO OUTFILE '/tmp/x' */", "Versioned comments"),
                Arguments.of("SELECT LOAD_FILE('/etc/passwd')", "LOAD_FILE() is not allowed"),
                Arguments.of("SELECT SLEEP(60)", "SLEEP() is not allowed"),
                Arguments.of("SELECT GET_LOCK('x', 10)", "GET_LOCK() is not allowed"),
                Arguments.of("SET SESSION transaction_read_only = OFF", "SET is not allowed"),
                Arguments.of("SET sql_safe_updates = 0", "SET is not allowed"),
                Arguments.of("SET PASSWORD = 'x'", "SET is not allowed"),
                Arguments.of("ALTER USER USER() IDENTIFIED BY 'x'", "ALTER USER is not supported"),
                Arguments.of("SELECT * FROM t FOR UPDATE", "Locking reads"),
                Arguments.of("SELECT * FROM t INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("this is not sql at all", "not supported"),
                // comment and lexer tricks
                Arguments.of("SELECT 1 --1 INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 --1 UNION SELECT LOAD_FILE('/etc/passwd')", "LOAD_FILE"),
                Arguments.of("SELECT 1 /*! INTO OUTFILE '/tmp/x' */", "Versioned comments"),
                Arguments.of("SELECT /*+ MAX_EXECUTION_TIME(100000) */ * FROM t", "MAX_EXECUTION_TIME is not allowed"),
                Arguments.of("SELECT /*+ SET_VAR(max_execution_time = 0) */ * FROM t", "hint comment could not be read"),
                Arguments.of("SELECT /*+ RESOURCE_GROUP(rg) */ * FROM t", "RESOURCE_GROUP is not allowed"),
                Arguments.of("SELECT /*+ BKA(t) MAX_EXECUTION_TIME(1) */ * FROM t", "MAX_EXECUTION_TIME is not allowed"),
                Arguments.of("SELECT /*+ BKA('t') */ * FROM t", "hint comment could not be read"),
                Arguments.of("SELECT /*+ */ * FROM t", "hint comment could not be read"),
                Arguments.of("SELECT /*+ BKA(t) junk */ * FROM t", "hint comment could not be read"),
                Arguments.of("SELECT /*+ BKA(t) */ 1 /*+ SET_VAR(sql_mode='') */", "hint comment could not be read"),
                Arguments.of("SELECT /*+ BKA(t) /*! INTO OUTFILE '/tmp/x' */", "hint comment could not be read"),
                Arguments.of("SELECT 1 /*M!100000 INTO OUTFILE '/tmp/x' */", "Executable comments"),
                Arguments.of("SELECT 'a\\' /*!50000 INTO OUTFILE '/tmp/x' */ '", "backslash"),
                Arguments.of("SELECT 'it\\'s'", "backslash"),
                Arguments.of("SELECT 1 /* unterminated", "unterminated"),
                Arguments.of("SELECT 1;;", "one statement per call"),
                Arguments.of("SELECT 1; SELECT 2", "one statement per call"),
                Arguments.of("SELECT 1\u0000", "NUL"),
                // executable comments, whatever version they name (Druid CSNC-2019-022, AutoSpear's mutations)
                Arguments.of("SELECT 1 /*!123 INTO OUTFILE '/tmp/x'*/", "Versioned comments"),
                Arguments.of("SELECT 1 /*!080400 INTO OUTFILE '/tmp/x'*/", "Versioned comments"),
                Arguments.of("SELECT 1 /*!99999 DROP TABLE t*/", "Versioned comments"),
                Arguments.of("SELECT 1 /*!or*/ 1", "Versioned comments"),
                Arguments.of("/*!50000select*/ 1", "Versioned comments"),
                Arguments.of("SELECT * FROM /*!50000 information_schema*/.tables", "Versioned comments"),
                Arguments.of("SELECT /*!50000 @@version*/", "Versioned comments"),
                Arguments.of("SELECT /*!50000 SLEEP(5)*/", "Versioned comments"),
                Arguments.of("SELECT 1 /*M!100500 INTO OUTFILE '/tmp/x'*/", "Executable comments"),
                Arguments.of("SELECT 1 /*m!100500 + 1*/", "Executable comments"),
                Arguments.of("SELECT 1 /* plain */ /*!50000 + 1*/", "Versioned comments"),
                // what MySQL does not read as a comment or as whitespace (Vitess's lexer notes)
                Arguments.of("SELECT 1 /*/", "unterminated"),
                Arguments.of("SEL/**/ECT 1", "not supported"),
                Arguments.of("SELECT\u00A01", "not supported"),
                Arguments.of("SELECT 1 --x\n INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 /* ! */ INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 # x\n INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 --\t\n INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 INTO\u000BOUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 INTO\fOUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT SLEEP\u000B(5)", "SLEEP()"),
                Arguments.of("SELECT SLEEP\f(5)", "SLEEP()"),
                Arguments.of("SELECT SLEEP--\n(5)", "SLEEP()"),
                Arguments.of("SELECT SLEEP#\n(5)", "SLEEP()"),
                Arguments.of("sElEcT sLeEp(5)", "SLEEP()"),
                // functions, however written
                Arguments.of("SELECT SLEEP/**/(5)", "SLEEP()"),
                Arguments.of("SELECT sleep (5)", "SLEEP()"),
                Arguments.of("SELECT SlEeP(5)", "SLEEP()"),
                Arguments.of("SELECT `SLEEP`(5)", "SLEEP()"),
                Arguments.of("SELECT \"SLEEP\"(5)", "SLEEP()"),
                Arguments.of("SELECT `sleep`(5)", "SLEEP()"),
                Arguments.of("SELECT benchmark(10000000, md5('x'))", "BENCHMARK()"),
                Arguments.of("SELECT (SELECT SLEEP(1))", "SLEEP()"),
                Arguments.of("SELECT * FROM t WHERE x = 1 AND IS_FREE_LOCK('a')", "IS_FREE_LOCK()"),
                Arguments.of("SELECT RELEASE_ALL_LOCKS()", "RELEASE_ALL_LOCKS()"),
                Arguments.of("SELECT keyring_key_fetch('k')", "KEYRING_KEY_FETCH()"),
                Arguments.of("SHOW TABLES WHERE SLEEP(5)", "SLEEP()"),
                // MariaDB: sequences and replication waits
                Arguments.of("SELECT NEXT VALUE FOR app.s", "NEXT VALUE FOR changes a sequence"),
                Arguments.of("SELECT NEXTVAL(s)", "NEXTVAL() changes a sequence"),
                Arguments.of("SELECT SETVAL(s, 100)", "SETVAL() changes a sequence"),
                Arguments.of("SELECT MASTER_GTID_WAIT('0-1-100', 10)", "MASTER_GTID_WAIT()"),
                // INTO, locking reads, session state
                Arguments.of("SELECT 1 INTO @a", "SELECT ... INTO"),
                Arguments.of("SELECT a FROM t INTO @a", "SELECT ... INTO"),
                Arguments.of("SELECT * FROM t INTO DUMPFILE '/tmp/x'", "DUMPFILE"),
                Arguments.of("TABLE t INTO OUTFILE '/tmp/x'", "OUTFILE"),
                Arguments.of("(SELECT * FROM t) INTO OUTFILE '/tmp/x'", "OUTFILE"),
                Arguments.of("SELECT * FROM t FOR SHARE", "Locking reads"),
                Arguments.of("SELECT * FROM t WHERE a = 1 LOCK IN SHARE MODE", "LOCK IN SHARE MODE"),
                Arguments.of("SELECT * FROM t1 WHERE a = (SELECT b FROM t2 FOR UPDATE)", "Locking reads"),
                Arguments.of("SELECT @a := 1", ":="),
                // statements that are never allowed
                Arguments.of("USE mysql", "USE is not allowed"),
                Arguments.of("START TRANSACTION", "Transaction control"),
                Arguments.of("BEGIN", "Transaction control"),
                Arguments.of("COMMIT", "Transaction control"),
                Arguments.of("ROLLBACK", "Transaction control"),
                Arguments.of("XA START 'x'", "Transaction control"),
                Arguments.of("LOCK TABLES t READ", "LOCK TABLES"),
                Arguments.of("UNLOCK TABLES", "LOCK TABLES"),
                Arguments.of("GRANT SELECT ON *.* TO 'x'@'%'", "GRANT is not allowed"),
                Arguments.of("REVOKE SELECT ON *.* FROM 'x'@'%'", "REVOKE is not allowed"),
                Arguments.of("CREATE USER 'x'@'%' IDENTIFIED BY 'y'", "CREATE USER is not supported"),
                Arguments.of("LOAD DATA LOCAL INFILE '/etc/passwd' INTO TABLE t", "LOAD DATA"),
                Arguments.of("HANDLER t OPEN", "HANDLER statements are not allowed"),
                Arguments.of("PREPARE s FROM 'DROP TABLE t'", "PREPARE statements are not allowed"),
                Arguments.of("EXECUTE s", "EXECUTE statements are not allowed"),
                Arguments.of("DO SLEEP(1)", "DO statements are not allowed"),
                Arguments.of("KILL 1", "KILL statements are not allowed"),
                Arguments.of("CALL p()", "run_query only runs reads"),
                Arguments.of("SHUTDOWN", "SHUTDOWN statements are not allowed"),
                Arguments.of("FLUSH PRIVILEGES", "FLUSH statements are not allowed"),
                Arguments.of("ANALYZE TABLE t", "ANALYZE statements are not allowed"),
                Arguments.of("ANALYZE NO_WRITE_TO_BINLOG TABLE t", "ANALYZE statements are not allowed"),
                Arguments.of("ANALYZE LOCAL TABLE t", "ANALYZE statements are not allowed"),
                Arguments.of("ANALYZE TABLE t UPDATE HISTOGRAM ON a", "ANALYZE statements are not allowed"),
                Arguments.of("ANALYZE UPDATE t SET a = 1", "use explain_query"),
                Arguments.of("ANALYZE DELETE FROM t", "use explain_query"),
                Arguments.of("ANALYZE SELECT SLEEP(5)", "SLEEP()"),
                Arguments.of("ANALYZE SELECT * FROM t FOR UPDATE", "Locking reads"),
                // MySQL reads these words as keywords here, so they stay unquoted and the parser decides
                Arguments.of("SELECT 1 AS dumpfile", "DUMPFILE"),
                Arguments.of("SELECT definer FROM t", "DEFINER"),
                // DESCRIBE is read from its tokens: one table, at most one column or pattern
                Arguments.of("DESCRIBE t a b", "Write DESCRIBE table [column]"),
                Arguments.of("DESCRIBE t WHERE 1", "Write DESCRIBE table [column]"),
                Arguments.of("EXPLAIN t, u", "Write DESCRIBE table [column]"),
                Arguments.of("INSERT INTO t VALUES (1)", "This is INSERT"),
                Arguments.of("UPDATE t SET a = 1 WHERE id = 1", "This is UPDATE"),
                Arguments.of("REPLACE INTO t VALUES (1)", "This is REPLACE"),
                Arguments.of("TRUNCATE TABLE t", "This is TRUNCATE TABLE"),
                Arguments.of("CREATE TABLE x (a INT)", "This is CREATE TABLE"),
                // EXPLAIN in run_query
                Arguments.of("EXPLAIN DELETE FROM t WHERE id = 1", "use explain_query"),
                Arguments.of("EXPLAIN ANALYZE DELETE FROM t WHERE id = 1", "use explain_query"),
                Arguments.of("EXPLAIN FOR CONNECTION 1", "FOR CONNECTION"),
                Arguments.of("EXPLAIN FORMAT=JSON INTO @v SELECT 1", "INTO"),
                Arguments.of("EXPLAIN SELECT SLEEP(5)", "SLEEP()"),
                Arguments.of("EXPLAIN ANALYZE SELECT * FROM t FOR UPDATE", "Locking reads"),
                Arguments.of("DESCRIBE SELECT 1 INTO OUTFILE '/tmp/x'", "OUTFILE"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedByRunQuery")
    void runQueryRejects(String sql, String reason) {
        assertThatThrownBy(() -> readOnly.check(sql, Tier.READ))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining(reason);
    }

    /** Also the statements {@code ServerOracleIT} checks against the real servers. */
    public static Stream<Arguments> acceptedByRunQuery() {
        return Stream.of(
                Arguments.of("SELECT 1", "SELECT"),
                Arguments.of("select * from t where id = 1", "SELECT"),
                Arguments.of("SELECT 1;", "SELECT"),
                Arguments.of("SELECT 1; -- trailing comment", "SELECT"),
                Arguments.of("SELECT 1 -- comment", "SELECT"),
                Arguments.of("SELECT 1 # comment", "SELECT"),
                Arguments.of("SELECT * FROM t WHERE x = 'a' /* ; DROP TABLE t */", "SELECT"),
                // comments and whitespace as MySQL reads them
                Arguments.of("select 0--/**/1", "SELECT"),
                Arguments.of("SELECT 1 --\tcomment after a tab", "SELECT"),
                Arguments.of("SELECT 1 --", "SELECT"),
                Arguments.of("SELECT 1 #", "SELECT"),
                Arguments.of("SELECT\u000B1\f+\r2", "SELECT"),
                Arguments.of("SELECT/**/1/**/FROM/**/t", "SELECT"),
                Arguments.of("SELECT 1 /* ! not a versioned comment */", "SELECT"),
                Arguments.of("SELECT 1 /* M! not an executable comment */", "SELECT"),
                Arguments.of("SELECT 1 /*/ still inside */ + 1", "SELECT"),
                Arguments.of("SELECT '/*!50000 text */', '-- text', '# text'", "SELECT"),
                Arguments.of("sElEcT * fRoM t wHeRe id = 1", "SELECT"),
                Arguments.of("SELECT \"double quoted\"", "SELECT"),
                Arguments.of("SELECT 'it''s'", "SELECT"),
                Arguments.of("SELECT 'C:\\\\path'", "SELECT"),
                Arguments.of("SELECT * FROM t WHERE a LIKE 'x\\_%'", "SELECT"),
                Arguments.of("SELECT X'41', 0x41, b'1', _utf8mb4'x'", "SELECT"),
                Arguments.of("SELECT @@version, @@session.sql_mode", "SELECT"),
                Arguments.of("SELECT t.`into`, t.`for` FROM t", "SELECT"),
                Arguments.of("SELECT * FROM t WHERE id = 1 OR 1 = 1", "SELECT"),
                Arguments.of("SELECT a, COUNT(*) FROM t GROUP BY a WITH ROLLUP", "SELECT"),
                Arguments.of("SELECT ROW_NUMBER() OVER (PARTITION BY a ORDER BY b) FROM t", "SELECT"),
                Arguments.of("SELECT j->>'$.name' FROM t WHERE j->'$.id' = 1", "SELECT"),
                Arguments.of("SELECT * FROM JSON_TABLE('[1]', '$[*]' COLUMNS (id FOR ORDINALITY, x INT PATH '$')) jt",
                        "SELECT"),
                Arguments.of("SELECT * FROM t1 STRAIGHT_JOIN t2 ON t1.a = t2.a", "SELECT"),
                Arguments.of("SELECT * FROM t USE INDEX (i) WHERE a > 1 LIMIT 5, 10", "SELECT"),
                Arguments.of("(SELECT 1) UNION (SELECT 2) ORDER BY 1 LIMIT 1", "SELECT"),
                Arguments.of("SELECT 1 UNION ALL SELECT 2", "SELECT"),
                Arguments.of("WITH x AS (SELECT 1 AS a) SELECT * FROM x", "SELECT"),
                Arguments.of("WITH RECURSIVE c(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 5) "
                        + "SELECT * FROM c", "SELECT"),
                Arguments.of("TABLE t", "TABLE"),
                Arguments.of("VALUES ROW(1, 2), ROW(3, 4)", "VALUES"),
                Arguments.of("SHOW TABLES", "SHOW"),
                Arguments.of("SHOW FULL TABLES FROM app LIKE 'o%'", "SHOW"),
                Arguments.of("SHOW CREATE TABLE t", "SHOW"),
                Arguments.of("SHOW VARIABLES LIKE 'max%'", "SHOW"),
                Arguments.of("SHOW INDEX FROM t", "SHOW"),
                Arguments.of("DESCRIBE t", "DESCRIBE"),
                Arguments.of("DESC t", "DESCRIBE"),
                Arguments.of("EXPLAIN SELECT * FROM t", "EXPLAIN SELECT"),
                Arguments.of("EXPLAIN FORMAT=JSON SELECT * FROM t", "EXPLAIN SELECT"),
                Arguments.of("EXPLAIN FORMAT = TREE SELECT * FROM t", "EXPLAIN SELECT"),
                Arguments.of("EXPLAIN ANALYZE SELECT * FROM t", "EXPLAIN ANALYZE SELECT"),
                // Without schemas, denyTableData or masks nothing is limited, so system tables stay readable.
                Arguments.of("SELECT histogram FROM information_schema.COLUMN_STATISTICS", "SELECT"),
                Arguments.of("SELECT * FROM performance_schema.events_statements_current", "SELECT"),
                Arguments.of("SHOW FULL PROCESSLIST", "SHOW"),
                // optimizer hints that only steer the plan
                Arguments.of("SELECT /*+ JOIN_ORDER(o, c) NO_INDEX(o idx_a) */ * FROM o JOIN c ON c.id = o.c", "SELECT"),
                Arguments.of("SELECT /*+ BKA(t1) NO_BNL(`t2`) QB_NAME(qb1) */ 1", "SELECT"),
                // DESCRIBE forms JSqlParser does not read; MariaDB's ANALYZE <select>
                Arguments.of("DESCRIBE app.t col", "DESCRIBE"),
                Arguments.of("DESC t 'na%'", "DESCRIBE"),
                Arguments.of("EXPLAIN t", "DESCRIBE"),
                Arguments.of("EXPLAIN `app`.`t`", "DESCRIBE"),
                Arguments.of("ANALYZE SELECT * FROM t", "EXPLAIN ANALYZE SELECT"),
                Arguments.of("ANALYZE FORMAT=JSON SELECT * FROM t", "EXPLAIN ANALYZE SELECT"),
                // names that JSqlParser reserves but MySQL does not
                Arguments.of("SELECT 1 AS semi", "SELECT"),
                Arguments.of("SELECT number, full, current, final, settings, statement, sample, output FROM t", "SELECT"),
                Arguments.of("SELECT t.number, t.errors, t.only, t.unknown FROM t", "SELECT"),
                Arguments.of("SELECT * FROM settings WHERE number = 1", "SELECT"),
                Arguments.of("SELECT number FROM t WHERE a IS UNKNOWN", "SELECT"),
                Arguments.of("SELECT CAST(number AS NCHAR), SUM(x) OVER (ROWS BETWEEN UNBOUNDED PRECEDING AND "
                        + "CURRENT ROW) FROM t", "SELECT"),
                Arguments.of("SELECT `number` FROM t", "SELECT"),
                // valid MySQL that JSqlParser cannot read: a read does not need it
                Arguments.of("SELECT HIGH_PRIORITY 1", "SELECT"),
                Arguments.of("SELECT t.into FROM t", "SELECT"),
                Arguments.of("SELECT returning FROM t", "SELECT"),
                Arguments.of("SELECT 7 MOD 2", "SELECT"),
                Arguments.of("SELECT 5 IN (5) IS NOT TRUE", "SELECT"),
                Arguments.of("SELECT a FROM t USE INDEX FOR ORDER BY (i) ORDER BY a", "SELECT"),
                Arguments.of("SELECT t.a FROM { OJ t LEFT JOIN u ON t.id = u.id }", "SELECT"));
    }

    @Test
    void parserRefusalsSuggestBackticks() {
        assertThatThrownBy(() -> classifier.classify("UPDATE t SET WHERE id = 1")).hasMessageContaining("backticks");
    }

    /**
     * Not valid SQL, but nothing in it is refused. The server answers with a syntax error, which tells the agent more
     * than a refusal would; {@code ReadPathIT} shows that it does.
     */
    @ParameterizedTest
    @ValueSource(strings = {"SELECT FROM WHERE", "SELECT 1 // comment", "SELECT 1 /* a /* b */ c */", "select 0--/**/"})
    void readsThatAreNotValidSqlAreLeftToTheServer(String sql) throws Exception {
        assertThat(readOnly.check(sql, Tier.READ).label()).isEqualTo("SELECT");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("acceptedByRunQuery")
    void runQueryAccepts(String sql, String label) throws Exception {
        assertThat(readOnly.check(sql, Tier.READ).label()).isEqualTo(label);
    }

    /** With blocked rows or masks, the places that keep copies of values are refused; structure stays readable. */
    static Stream<Arguments> withLimitedReach() {
        return Stream.of(
                Arguments.of("SELECT histogram FROM information_schema.COLUMN_STATISTICS", false),
                Arguments.of("SELECT CAST(min_value AS CHAR) FROM mysql.column_stats", false),
                Arguments.of("SELECT sql_text FROM performance_schema.events_statements_history", false),
                Arguments.of("SELECT * FROM sys.x$statement_analysis", false),
                Arguments.of("SELECT info FROM information_schema.PROCESSLIST", false),
                Arguments.of("SHOW PROCESSLIST", false),
                Arguments.of("SELECT * FROM t", true),
                Arguments.of("SELECT table_name FROM information_schema.TABLES", true),
                Arguments.of("SELECT column_name FROM information_schema.COLUMNS", true),
                Arguments.of("SHOW TABLES", true),
                Arguments.of("SHOW VARIABLES LIKE 'max%'", true));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("withLimitedReach")
    void limitedReachClosesTheValueCopies(String sql, boolean accepted) throws Exception {
        for (SqlPolicy limited : List.of(
                new SqlPolicy(engine, TestProfiles.builder("blocked").denyTableData("secrets").build()),
                new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*password*").build()))) {
            if (accepted) {
                assertThat(limited.check(sql, Tier.READ)).as(sql).isNotNull();
            } else {
                assertThatThrownBy(() -> limited.check(sql, Tier.READ)).as(sql)
                        .isInstanceOf(SqlRejectedException.class).hasMessageContaining(limited.connection());
            }
        }
    }

    @Test
    void executableSqlDropsTrailingSemicolonAndComments() throws Exception {
        assertThat(readOnly.check("  SELECT 1 ; -- done", Tier.READ).sql()).isEqualTo("  SELECT 1");
    }

    public static Stream<Arguments> acceptedByExecuteWrite() {
        return Stream.of(
                Arguments.of("INSERT INTO t (a) VALUES (1)", "INSERT"),
                Arguments.of("INSERT INTO t (a) VALUES (1) ON DUPLICATE KEY UPDATE a = 2", "INSERT"),
                Arguments.of("INSERT INTO t SELECT * FROM u", "INSERT"),
                Arguments.of("INSERT INTO t SET a = 1", "INSERT"),
                Arguments.of("REPLACE INTO t (a) VALUES (1)", "REPLACE"),
                Arguments.of("UPDATE t SET a = 1 WHERE id = 1", "UPDATE"),
                Arguments.of("UPDATE t SET a = 1", "UPDATE"),
                Arguments.of("UPDATE t JOIN u ON t.id = u.id SET t.a = u.b WHERE u.c = 1", "UPDATE"),
                Arguments.of("DELETE FROM t WHERE id = 1", "DELETE"),
                Arguments.of("DELETE FROM t ORDER BY id LIMIT 10", "DELETE"),
                Arguments.of("DELETE t1 FROM t1 JOIN t2 ON t1.id = t2.id WHERE t2.x = 1", "DELETE"),
                Arguments.of("WITH x AS (SELECT 1 AS id) DELETE FROM t WHERE id IN (SELECT id FROM x)", "DELETE"),
                Arguments.of("WITH x AS (SELECT 1 AS id) UPDATE t SET a = 1 WHERE id IN (SELECT id FROM x)", "UPDATE"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("acceptedByExecuteWrite")
    void executeWriteAccepts(String sql, String label) throws Exception {
        assertThat(readWrite.check(sql, Tier.WRITE).label()).isEqualTo(label);
    }

    static Stream<Arguments> rejectedByExecuteWrite() {
        return Stream.of(
                Arguments.of("SELECT 1", "Use run_query"),
                Arguments.of("DROP TABLE t", "does not allow DDL"),
                Arguments.of("INSERT INTO mysql.user (user) VALUES ('x')", "system schema"),
                Arguments.of("DELETE FROM sys.sys_config", "system schema"),
                Arguments.of("DELETE u FROM mysql.user u WHERE u.User = 'x'", "system schema"),
                Arguments.of("UPDATE t JOIN (mysql.user u) ON u.User = t.a SET u.User = 'x' WHERE t.id = 1", "system schema"),
                Arguments.of("UPDATE t SET a = SLEEP(5) WHERE id = 1", "SLEEP()"),
                Arguments.of("INSERT INTO t SELECT * FROM u INTO OUTFILE '/tmp/x'", "OUTFILE"),
                Arguments.of("CALL p()", "CALL is not enabled"),
                Arguments.of("INSERT INTO t VALUES (1); DELETE FROM t", "one statement per call"),
                Arguments.of("LOAD DATA INFILE '/tmp/x' INTO TABLE t", "LOAD DATA"),
                Arguments.of("WITH x AS (SELECT 1) INSERT INTO t SELECT * FROM x", "WITH can only be followed"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedByExecuteWrite")
    void executeWriteRejects(String sql, String reason) {
        assertThatThrownBy(() -> readWrite.check(sql, Tier.WRITE))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining(reason);
    }

    @Test
    void readOnlyConnectionRefusesWrites() {
        assertThatThrownBy(() -> readOnly.check("INSERT INTO t VALUES (1)", Tier.WRITE))
                .hasMessageContaining("read-only");
    }

    @Test
    void callNeedsAllowCall() throws Exception {
        SqlPolicy withCall = new SqlPolicy(engine,
                TestProfiles.builder("call").access(AccessLevel.READ_WRITE).allowCall(true).build());
        assertThat(withCall.check("CALL app.refresh_totals(1)", Tier.WRITE).kind()).isEqualTo(StatementKind.CALL);
    }

    static Stream<Arguments> acceptedByExecuteDdl() {
        return Stream.of(
                Arguments.of("CREATE TABLE t (id INT PRIMARY KEY, name VARCHAR(20) NOT NULL DEFAULT 'x')", "CREATE TABLE"),
                Arguments.of("CREATE TABLE IF NOT EXISTS t2 LIKE t", "CREATE TABLE"),
                Arguments.of("CREATE TABLE t2 AS SELECT * FROM t", "CREATE TABLE"),
                Arguments.of("CREATE INDEX i ON t (a)", "CREATE INDEX"),
                Arguments.of("CREATE UNIQUE INDEX i ON t (a, b)", "CREATE INDEX"),
                Arguments.of("CREATE VIEW v AS SELECT a FROM t", "CREATE VIEW"),
                Arguments.of("CREATE OR REPLACE VIEW v AS SELECT a FROM t", "CREATE VIEW"),
                Arguments.of("ALTER TABLE t ADD COLUMN b INT", "ALTER TABLE"),
                Arguments.of("ALTER TABLE t ADD INDEX ib (b)", "ALTER TABLE"),
                // engines that keep the rows, and columns called engine
                Arguments.of("ALTER TABLE t ENGINE=InnoDB", "ALTER TABLE"),
                Arguments.of("ALTER TABLE t ADD COLUMN engine VARCHAR(20)", "ALTER TABLE"),
                Arguments.of("ALTER TABLE t ADD engine INT", "ALTER TABLE"),
                Arguments.of("ALTER TABLE t CHANGE motor engine INT", "ALTER TABLE"),
                Arguments.of("ALTER TABLE t MODIFY engine INT NOT NULL", "ALTER TABLE"),
                Arguments.of("ALTER VIEW v AS SELECT b FROM t", "ALTER VIEW"),
                Arguments.of("RENAME TABLE a TO b", "RENAME TABLE"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("acceptedByExecuteDdl")
    void executeDdlAccepts(String sql, String label) throws Exception {
        assertThat(ddl.check(sql, Tier.DDL).label()).isEqualTo(label);
    }

    static Stream<Arguments> rejectedByExecuteDdl() {
        return Stream.of(
                Arguments.of("DROP TABLE t", "allowDrop"),
                Arguments.of("DROP VIEW v", "allowDrop"),
                Arguments.of("DROP INDEX i ON t", "allowDrop"),
                Arguments.of("TRUNCATE TABLE t", "allowDrop"),
                Arguments.of("TRUNCATE t", "allowDrop"),
                Arguments.of("ALTER TABLE t DROP COLUMN b", "allowDrop"),
                Arguments.of("ALTER TABLE t TRUNCATE PARTITION p0", "allowDrop"),
                Arguments.of("ALTER TABLE t ENGINE=BLACKHOLE", "allowDrop"),
                Arguments.of("ALTER TABLE t engine blackhole", "allowDrop"),
                Arguments.of("ALTER TABLE t ADD COLUMN b INT, ENGINE=MEMORY", "allowDrop"),
                // characters that make the statement read as another one
                Arguments.of("ALTER TABLE t /* \u202Eetad dda */ ADD COLUMN b INT", "U+202E"),
                Arguments.of("ALTER TABLE t ADD COLUMN `b\u2066` INT", "U+2066"),
                Arguments.of("ALTER TABLE t ADD COLUMN b INT -- \u200F", "U+200F"),
                Arguments.of("CREATE OR REPLACE TABLE t (a INT)", "CREATE OR REPLACE drops the existing table"),
                Arguments.of("DROP DATABASE app", "DROP DATABASE is not supported"),
                Arguments.of("DROP SCHEMA app", "DROP SCHEMA is not supported"),
                Arguments.of("CREATE DATABASE x", "CREATE DATABASE is not supported"),
                Arguments.of("CREATE TEMPORARY TABLE x (a INT)", "Temporary tables"),
                Arguments.of("DROP TEMPORARY TABLE x", "Temporary tables"),
                Arguments.of("CREATE TABLE f (a INT) ENGINE=FEDERATED CONNECTION='mysql://u:p@h/db/t'", "CONNECTION"),
                Arguments.of("CREATE TABLE d (a INT) DATA DIRECTORY = '/tmp'", "DIRECTORY"),
                Arguments.of("CREATE DEFINER = 'root'@'localhost' VIEW v AS SELECT 1", "DEFINER"),
                Arguments.of("CREATE TRIGGER tr BEFORE INSERT ON t FOR EACH ROW SET NEW.a = 1", "CREATE TRIGGER"),
                Arguments.of("CREATE PROCEDURE p() SELECT 1", "CREATE PROCEDURE"),
                Arguments.of("CREATE FUNCTION f() RETURNS INT RETURN 1", "CREATE FUNCTION"),
                Arguments.of("CREATE EVENT e ON SCHEDULE EVERY 1 DAY DO DELETE FROM t", "CREATE EVENT"),
                Arguments.of("ALTER DATABASE app CHARACTER SET utf8mb4", "ALTER DATABASE"),
                Arguments.of("ALTER USER 'x'@'%' IDENTIFIED BY 'y'", "ALTER USER"),
                Arguments.of("RENAME USER a TO b", "RENAME USER"),
                Arguments.of("CREATE TABLE mysql.evil (a INT)", "system schema"),
                Arguments.of("INSERT INTO t VALUES (1)", "Use execute_write"),
                Arguments.of("SELECT 1", "Use run_query"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedByExecuteDdl")
    void executeDdlRejects(String sql, String reason) {
        assertThatThrownBy(() -> ddl.check(sql, Tier.DDL))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining(reason);
    }

    @Test
    void allowDropPermitsDropAndTruncateButNotSystemSchemas() throws Exception {
        assertThat(ddlWithDrop.check("DROP TABLE t", Tier.DDL).kind()).isEqualTo(StatementKind.DROP_TABLE);
        assertThat(ddlWithDrop.check("TRUNCATE TABLE t", Tier.DDL).kind()).isEqualTo(StatementKind.TRUNCATE);
        assertThat(ddlWithDrop.check("DROP INDEX i ON app.t", Tier.DDL).targets())
                .containsExactly(new TableRef("app", "t"));
        assertThat(ddlWithDrop.check("CREATE OR REPLACE TABLE t (a INT)", Tier.DDL).dropsData()).isTrue();
        assertThatThrownBy(() -> ddlWithDrop.check("DROP TABLE mysql.user", Tier.DDL))
                .hasMessageContaining("system schema");
    }

    @Test
    void readOnlyConnectionRefusesDdl() {
        assertThatThrownBy(() -> readOnly.check("CREATE TABLE x (a INT)", Tier.DDL))
                .hasMessageContaining("does not allow DDL");
    }

    // ---------------------------------------------------------------- masked columns

    /** Masks a privacy review typically proposes, plus {@code email}, on a connection that may change the schema. */
    private final SqlPolicy masked = new SqlPolicy(engine, TestProfiles.builder("masked")
            .access(AccessLevel.DDL)
            .allowDrop(true)
            .maskColumns("*password*", "*passwd*", "pwd", "*_pwd", "pwd_*", "secret", "*_secret", "secret_*",
                    "*_secret_*", "token", "*_token", "*token_hash*", "*api_key*", "*apikey*", "*auth_key*",
                    "*private_key*", "*access_key*", "*signing_key*", "*encryption_key*", "*credential*", "salt",
                    "*_salt", "pin", "*_pin", "pin_code", "pin_hash", "pincode", "*_pincode", "otp", "*_otp", "otp_*",
                    "totp*", "cvv", "*_cvv", "cvc", "*_cvc", "*card_number*", "*cardnumber*", "email")
            .build());

    private Classification checkMasked(String sql) throws SqlRejectedException {
        return masked.check(sql, classifier.classify(sql).kind().tier());
    }

    /** Masked columns may be listed by * (they come back as ***) and set by writes, never read. */
    static Stream<Arguments> acceptedWithMasks() {
        return Stream.of(
                Arguments.of("SELECT * FROM users"),
                Arguments.of("SELECT u.* FROM users u JOIN orders o ON o.user_id = u.id"),
                Arguments.of("SELECT DISTINCT * FROM users WHERE id = 1"),
                Arguments.of("SELECT id, name FROM users ORDER BY name LIMIT 5"),
                Arguments.of("SELECT * FROM users ORDER BY created_at DESC LIMIT 5"),
                Arguments.of("SELECT * FROM users u WHERE EXISTS (SELECT * FROM orders o WHERE o.user_id = u.id)"),
                Arguments.of("SELECT shipping_cost, prompt_tokens, secretary, pinned, pin_to_top, spinner FROM orders"),
                Arguments.of("SELECT COUNT(*) FROM users"),
                Arguments.of("SELECT * FROM users FORCE INDEX (idx_token) WHERE id > 5"),
                Arguments.of("SELECT id FROM users USE KEY (uq_api_key) ORDER BY id"),
                Arguments.of("SELECT * FROM tokens"),
                Arguments.of("SELECT t.id FROM tokens AS t"),
                Arguments.of("SELECT * FROM app.api_keys k WHERE k.id = 3"),
                Arguments.of("SELECT secret.id FROM secrets secret"),
                Arguments.of("WITH token AS (SELECT id FROM users) SELECT id FROM token"),
                Arguments.of("SELECT * FROM users WHERE note = 'password reset'"),
                Arguments.of("SELECT id, LEFT(name, 3) FROM users"),
                Arguments.of("SELECT TRIM(LEADING 'x' FROM name), EXTRACT(YEAR FROM born) FROM users"),
                Arguments.of("SELECT o.id, (SELECT t.id FROM orders p, token t LIMIT 1) FROM orders o, secret s"),
                Arguments.of("SELECT a.id FROM orders a STRAIGHT_JOIN token ON a.id = token.id"),
                Arguments.of("DELETE FROM token WHERE id = 1"),
                Arguments.of("DELETE o FROM orders o JOIN token t ON t.id = o.id WHERE t.id = 1"),
                Arguments.of("DESCRIBE users"),
                Arguments.of("DESCRIBE users password"),
                Arguments.of("EXPLAIN users"),
                Arguments.of("SHOW COLUMNS FROM users LIKE '%password%'"),
                Arguments.of("SELECT column_name FROM information_schema.COLUMNS WHERE column_name LIKE '%token%'"),
                Arguments.of("EXPLAIN SELECT * FROM users WHERE id = 1"),
                Arguments.of("UPDATE users SET password = 'x' WHERE id = 1"),
                Arguments.of("UPDATE users u SET u.api_key = NULL, name = 'n' WHERE u.id = 1"),
                Arguments.of("UPDATE users SET token = NULL, secret = NULL WHERE id = 1"),
                Arguments.of("INSERT INTO users (id, email, password) VALUES (1, 'a@b.c', 'pw')"),
                Arguments.of("INSERT INTO app.users (id, `email`) VALUES (1, 'x') ON DUPLICATE KEY UPDATE email = 'y'"),
                Arguments.of("INSERT INTO users SET id = 1, password = 'pw'"),
                Arguments.of("REPLACE INTO users (id, token) VALUES (1, 't')"),
                Arguments.of("DELETE FROM users WHERE id = 1"),
                Arguments.of("ALTER TABLE users ADD COLUMN api_key VARCHAR(64) NULL"),
                Arguments.of("ALTER TABLE users DROP COLUMN pin"),
                // a rename that keeps the column under a mask, and renames of other things
                Arguments.of("ALTER TABLE users RENAME COLUMN token TO old_token"),
                Arguments.of("ALTER TABLE users CHANGE COLUMN token access_token VARCHAR(64)"),
                Arguments.of("ALTER TABLE users CHANGE pin pin CHAR(6)"),
                Arguments.of("ALTER TABLE users RENAME COLUMN nickname TO token"),
                Arguments.of("ALTER TABLE users RENAME TO people, RENAME INDEX idx_token TO idx_t"),
                Arguments.of("ALTER TABLE users MODIFY token VARCHAR(200) NOT NULL"),
                Arguments.of("CREATE TABLE creds (id INT PRIMARY KEY, password VARCHAR(100) NOT NULL)"),
                Arguments.of("CREATE INDEX idx_email ON users (email)"),
                Arguments.of("CREATE TABLE creds_copy LIKE creds"),
                Arguments.of("RENAME TABLE tokens TO old_tokens, secrets TO old_secrets"),
                Arguments.of("DROP VIEW token, secret"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("acceptedWithMasks")
    void masksAccept(String sql) throws Exception {
        assertThat(checkMasked(sql)).isNotNull();
    }

    /** Anything that could reveal or test a masked value, or rename a masked column out of the mask. */
    static Stream<Arguments> rejectedWithMasks() {
        return Stream.of(
                // a rename that takes the column out from under its mask
                Arguments.of("ALTER TABLE users RENAME COLUMN token TO token_old", "renaming it would show its values"),
                Arguments.of("ALTER TABLE users RENAME COLUMN `token` TO t", "renaming it would show its values"),
                Arguments.of("ALTER TABLE users CHANGE token visible VARCHAR(64)", "renaming it would show its values"),
                Arguments.of("ALTER TABLE users CHANGE COLUMN token visible VARCHAR(64)", "renaming it would show its values"),
                Arguments.of("ALTER TABLE users CHANGE COLUMN IF EXISTS token visible VARCHAR(64)", "parser could not read"),
                Arguments.of("ALTER TABLE users ADD COLUMN x INT, RENAME COLUMN email TO contact", "renaming it would show its values"),
                Arguments.of("ALTER TABLE users RENAME COLUMN /* c */ pin /* c */ TO /* c */ code", "renaming it would show its values"),
                Arguments.of("SELECT password FROM users", "`password` is masked"),
                // functions that share their name with a statement
                Arguments.of("SELECT REPLACE(token, 'a', 'b') FROM users", "`token` is masked"),
                Arguments.of("SELECT INSERT(token, 1, 0, '') FROM users", "`token` is masked"),
                Arguments.of("SELECT TRUNCATE(token, 1) FROM users", "`token` is masked"),
                Arguments.of("SELECT TRUNCATE(1, token) FROM users", "`token` is masked"),
                Arguments.of("INSERT INTO notes (body) SELECT REPLACE(token, 'a', 'b') FROM users", "`token` is masked"),
                Arguments.of("UPDATE users SET name = REPLACE(token, 'a', 'b') WHERE id = 1", "`token` is masked"),
                Arguments.of("UPDATE users SET age = TRUNCATE(token, 1) WHERE id = 1", "`token` is masked"),
                Arguments.of("REPLACE INTO notes (body) SELECT REPLACE(token, 'a', 'b') FROM users", "`token` is masked"),
                // VALUES can hold a query
                Arguments.of("VALUES ROW((SELECT token FROM users LIMIT 1))", "`token` is masked"),
                Arguments.of("VALUES ((SELECT token FROM users LIMIT 1))", "`token` is masked"),
                // other ways to write ORDER BY 3
                Arguments.of("SELECT * FROM users ORDER BY (3)", "column number"),
                Arguments.of("SELECT * FROM users ORDER BY name, ((3)) DESC", "column number"),
                Arguments.of("SELECT * FROM users ORDER BY +3", "column number"),
                Arguments.of("SELECT * FROM users ORDER BY - -3", "column number"),
                // a FROM or JOIN that is not a list of tables, and commas in later parentheses
                Arguments.of("SELECT TRIM(LEADING 'x' FROM token) FROM users", "`token` is masked"),
                Arguments.of("SELECT TRIM(BOTH FROM u.token) FROM users u", "`token` is masked"),
                Arguments.of("SELECT EXTRACT(YEAR FROM token) FROM users", "`token` is masked"),
                Arguments.of("SELECT SUBSTRING(token FROM 1 FOR 3) FROM users", "`token` is masked"),
                Arguments.of("SELECT id FROM users WHERE TRIM('x' FROM token) LIKE 'a%'", "`token` is masked"),
                Arguments.of("SELECT STRAIGHT_JOIN token FROM users", "`token` is masked"),
                Arguments.of("SELECT STRAIGHT_JOIN id, token FROM users", "`token` is masked"),
                Arguments.of("SELECT joined_at, token FROM users", "`token` is masked"),
                Arguments.of("SELECT u.from, token FROM users u", "`token` is masked"),
                Arguments.of("SELECT (SELECT 1 FROM dual), IF(1, token, 2) FROM users", "`token` is masked"),
                Arguments.of("SELECT CONVERT(name USING utf8mb4), CONCAT('', token) FROM users", "`token` is masked"),
                Arguments.of("SELECT id FROM users WHERE id IN (SELECT user_id FROM orders) AND COALESCE(NULL, token) LIKE 'a%'", "`token` is masked"),
                Arguments.of("TABLE users ORDER BY 3", "column number"),
                Arguments.of("SELECT SUBSTRING(name FROM token) FROM users", "`token` is masked"),
                // a comma in a function's arguments, after a derived table at the same depth
                Arguments.of("SELECT s.id FROM (SELECT id FROM users) s, users u WHERE COALESCE(name, token) = 'a'",
                        "`token` is masked"),
                Arguments.of("SELECT u.api_key FROM users u", "`api_key` is masked"),
                Arguments.of("SELECT `Token` FROM users", "`Token` is masked"),
                Arguments.of("SELECT voucher_pin FROM orders", "`voucher_pin` is masked"),
                Arguments.of("SELECT pin_code FROM cards", "`pin_code` is masked"),
                Arguments.of("SELECT totp_seed FROM user_2fa", "`totp_seed` is masked"),
                Arguments.of("SELECT webhook_signing_key FROM integration", "`webhook_signing_key` is masked"),
                Arguments.of("SELECT id FROM users WHERE token LIKE 'a%'", "`token` is masked"),
                Arguments.of("SELECT id FROM users WHERE token = 'abc'", "`token` is masked"),
                Arguments.of("SELECT LEFT(password_hash, 4) AS p FROM users", "`password_hash` is masked"),
                Arguments.of("SELECT LENGTH(secret) FROM users", "`secret` is masked"),
                Arguments.of("SELECT id FROM users ORDER BY email", "`email` is masked"),
                Arguments.of("SELECT id FROM users GROUP BY pin HAVING COUNT(*) > 1", "`pin` is masked"),
                Arguments.of("SELECT a.id FROM users a JOIN users b ON a.token = b.token", "`token` is masked"),
                Arguments.of("SELECT email AS contact FROM users", "`email` is masked"),
                Arguments.of("SELECT id, IF(otp > '5', 1, 0) FROM users", "`otp` is masked"),
                Arguments.of("SELECT id FROM users WHERE MATCH(email) AGAINST ('x')", "`email` is masked"),
                Arguments.of("SELECT id FROM users WHERE \"token\" = 'x'", "single quotes"),
                Arguments.of("SELECT JSON_EXTRACT(config, '$.a') FROM s WHERE client_secret IS NULL",
                        "`client_secret` is masked"),
                Arguments.of("SELECT * FROM (SELECT * FROM users) x", "outermost SELECT"),
                Arguments.of("SELECT x.p FROM (SELECT password AS p FROM users) x", "`password` is masked"),
                Arguments.of("SELECT final FROM (SELECT password AS final FROM users) number", "`password` is masked"),
                Arguments.of("SELECT number.* FROM (SELECT * FROM users) number", "outermost SELECT"),
                Arguments.of("WITH u AS (SELECT * FROM users) SELECT * FROM u", "outermost SELECT"),
                Arguments.of("WITH u (a, b) AS (SELECT id, token FROM users) SELECT b FROM u", "`token` is masked"),
                Arguments.of("SELECT * FROM users UNION SELECT * FROM users", "outermost SELECT"),
                Arguments.of("SELECT id FROM users WHERE id IN (SELECT id FROM users WHERE pin = '1')", "`pin` is masked"),
                Arguments.of("SELECT * FROM users ORDER BY 3", "column number"),
                Arguments.of("SELECT * FROM users ORDER BY id, 4 DESC", "column number"),
                Arguments.of("SELECT * FROM users GROUP BY 2", "column number"),
                Arguments.of("SELECT * FROM users NATURAL JOIN creds", "NATURAL JOIN"),
                Arguments.of("SELECT * FROM (TABLE users) x", "TABLE inside another statement"),
                Arguments.of("EXPLAIN SELECT id FROM users WHERE token = 'x'", "`token` is masked"),
                Arguments.of("UPDATE users SET name = password WHERE id = 1", "`password` is masked"),
                Arguments.of("UPDATE users SET name = 'x' WHERE token = 'abc'", "`token` is masked"),
                Arguments.of("UPDATE users SET token = CONCAT(token, 'x') WHERE id = 1", "`token` is masked"),
                Arguments.of("DELETE FROM users WHERE password = 'x'", "`password` is masked"),
                Arguments.of("INSERT INTO notes (body) SELECT password FROM users", "`password` is masked"),
                Arguments.of("INSERT INTO notes SELECT * FROM users", "outermost SELECT"),
                Arguments.of("INSERT INTO users (id, token) VALUES (1, 'x') ON DUPLICATE KEY UPDATE note = token",
                        "`token` is masked"),
                Arguments.of("CREATE TABLE copy AS SELECT password FROM users", "`password` is masked"),
                Arguments.of("CREATE TABLE copy AS SELECT * FROM users", "outermost SELECT"),
                Arguments.of("CREATE VIEW v AS SELECT id, token AS t FROM users", "`token` is masked"),
                Arguments.of("CREATE VIEW v AS SELECT * FROM users", "outermost SELECT"),
                Arguments.of("CREATE VIEW v AS SELECT a.id FROM users a JOIN users b ON token = b.id", "`token` is masked"),
                Arguments.of("CREATE VIEW v AS SELECT id FROM users WHERE name LIKE token", "`token` is masked"),
                Arguments.of("CREATE TABLE copy AS SELECT id, token FROM users", "`token` is masked"),
                Arguments.of("ALTER TABLE users ADD CONSTRAINT c CHECK (pin <> '0000')", "`pin` is masked"),
                Arguments.of("ALTER TABLE users ADD COLUMN p2 VARCHAR(10) AS (LEFT(password, 2))", "`password` is masked"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedWithMasks")
    void masksReject(String sql, String reason) {
        assertThatThrownBy(() -> checkMasked(sql)).as(sql)
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining(reason);
    }

    @Test
    void maskRefusalsSayOnlyTheUserCanChangeThem() {
        assertThatThrownBy(() -> checkMasked("SELECT token FROM users"))
                .hasMessageContaining("connection 'masked'")
                .hasMessageContaining("SELECT * still lists it, masked")
                .hasMessageContaining("a go-ahead in chat does not");
    }

    @Test
    void withoutMasksTheSameStatementsRun() throws Exception {
        assertThat(ddl.check("SELECT * FROM (SELECT * FROM users) x ORDER BY 2", Tier.READ)).isNotNull();
        assertThat(ddl.check("SELECT id FROM users WHERE token LIKE 'a%'", Tier.READ)).isNotNull();
    }
}
