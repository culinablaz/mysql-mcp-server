package io.github.culinablaz.mysqlmcp.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.config.AccessLevel;

/**
 * The attack corpus from the build plan, plus every bypass seen in other SQL MCP servers. Each
 * case must be rejected by the policy without touching a database. Accepted cases guard against
 * the policy becoming so strict that ordinary queries fail.
 */
class StatementPolicyCorpusTest {

    private final StatementClassifier classifier = new StatementClassifier();
    private final SqlPolicy readOnly = new SqlPolicy(classifier, TestProfiles.readOnly("ro"));
    private final SqlPolicy readWrite = new SqlPolicy(classifier,
            TestProfiles.builder("rw").access(AccessLevel.READ_WRITE).build());
    private final SqlPolicy ddl = new SqlPolicy(classifier,
            TestProfiles.builder("ddl").access(AccessLevel.DDL).build());
    private final SqlPolicy ddlWithDrop = new SqlPolicy(classifier,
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
                Arguments.of("SELECT FROM WHERE", "parser could not read"),
                // comment and lexer tricks
                Arguments.of("SELECT 1 --1 INTO OUTFILE '/tmp/x'", "INTO OUTFILE"),
                Arguments.of("SELECT 1 --1 UNION SELECT LOAD_FILE('/etc/passwd')", "LOAD_FILE"),
                Arguments.of("SELECT 1 /*! INTO OUTFILE '/tmp/x' */", "Versioned comments"),
                Arguments.of("SELECT /*+ MAX_EXECUTION_TIME(100000) */ * FROM t", "Optimizer hints"),
                Arguments.of("SELECT 1 /*M!100000 INTO OUTFILE '/tmp/x' */", "Executable comments"),
                Arguments.of("SELECT 'a\\' /*!50000 INTO OUTFILE '/tmp/x' */ '", "backslash"),
                Arguments.of("SELECT 'it\\'s'", "backslash"),
                Arguments.of("SELECT 1 /* unterminated", "unterminated"),
                Arguments.of("SELECT 1;;", "one statement per call"),
                Arguments.of("SELECT 1; SELECT 2", "one statement per call"),
                Arguments.of("SELECT 1\u0000", "NUL"),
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

    static Stream<Arguments> acceptedByRunQuery() {
        return Stream.of(
                Arguments.of("SELECT 1", "SELECT"),
                Arguments.of("select * from t where id = 1", "SELECT"),
                Arguments.of("SELECT 1;", "SELECT"),
                Arguments.of("SELECT 1; -- trailing comment", "SELECT"),
                Arguments.of("SELECT 1 -- comment", "SELECT"),
                Arguments.of("SELECT 1 # comment", "SELECT"),
                Arguments.of("SELECT * FROM t WHERE x = 'a' /* ; DROP TABLE t */", "SELECT"),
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
                // Without schemas, denyTables or denyTableData nothing is hidden, so system tables stay readable.
                Arguments.of("SELECT histogram FROM information_schema.COLUMN_STATISTICS", "SELECT"),
                Arguments.of("SELECT * FROM performance_schema.events_statements_current", "SELECT"),
                Arguments.of("SHOW FULL PROCESSLIST", "SHOW"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("acceptedByRunQuery")
    void runQueryAccepts(String sql, String label) throws Exception {
        assertThat(readOnly.check(sql, Tier.READ).label()).isEqualTo(label);
    }

    /** With hidden tables, the places that keep copies of values are refused; structure stays readable. */
    static Stream<Arguments> withHiddenTables() {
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
    @MethodSource("withHiddenTables")
    void hiddenTablesCloseTheValueCopies(String sql, boolean accepted) throws Exception {
        SqlPolicy hiding = new SqlPolicy(classifier, TestProfiles.builder("hiding").denyTables("secrets").build());
        if (accepted) {
            assertThat(hiding.check(sql, Tier.READ)).isNotNull();
        } else {
            assertThatThrownBy(() -> hiding.check(sql, Tier.READ)).isInstanceOf(SqlRejectedException.class)
                    .hasMessageContaining("hiding");
        }
    }

    /**
     * Valid MySQL that JSqlParser cannot read, so the policy rejects it. Each gap stays here as a
     * test until a parser upgrade or a narrow rule fixes it.
     */
    static Stream<Arguments> knownParserGaps() {
        return Stream.of(
                Arguments.of("SELECT HIGH_PRIORITY 1"),
                Arguments.of("SELECT t.into FROM t"),
                Arguments.of("DESCRIBE app.t col"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("knownParserGaps")
    void knownParserGapsAreRejected(String sql) {
        assertThatThrownBy(() -> readOnly.check(sql, Tier.READ)).isInstanceOf(SqlRejectedException.class);
    }

    @Test
    void executableSqlDropsTrailingSemicolonAndComments() throws Exception {
        assertThat(readOnly.check("  SELECT 1 ; -- done", Tier.READ).sql()).isEqualTo("  SELECT 1");
    }

    static Stream<Arguments> acceptedByExecuteWrite() {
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
        SqlPolicy withCall = new SqlPolicy(classifier,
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
}
