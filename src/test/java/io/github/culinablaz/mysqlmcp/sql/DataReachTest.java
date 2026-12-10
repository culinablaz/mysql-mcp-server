package io.github.culinablaz.mysqlmcp.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.config.AccessLevel;

/** {@code schemas} allowlist and {@code denyTableData}, checked against the tables a statement names. */
class DataReachTest {

    private final StatementClassifier classifier = new StatementClassifier();
    private final SqlPolicy policy = new SqlPolicy(classifier, TestProfiles.builder("staging")
            .database("app")
            .access(AccessLevel.READ_WRITE)
            .schemas("app", "catalog")
            .denyTableData("*.integration_tokens", "app.private_*", "user_secrets")
            .build());

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM integration_tokens",
        "SELECT * FROM catalog.integration_tokens",
        "SELECT * FROM `app`.`INTEGRATION_TOKENS`",
        "SELECT * FROM app.private_notes",
        "SELECT * FROM private_notes",
        "SELECT * FROM user_secrets",
        "SELECT * FROM t WHERE id IN (SELECT id FROM integration_tokens)",
        "SELECT * FROM t JOIN catalog.user_secrets s ON s.id = t.id",
        "WITH x AS (SELECT * FROM integration_tokens) SELECT * FROM x",
        "SELECT * FROM other_schema.t",
        "SELECT * FROM mysql.user",
        "TABLE integration_tokens",
        "EXPLAIN SELECT * FROM integration_tokens",
        "SHOW TABLES FROM other_schema",
        "SHOW COLUMNS FROM t FROM other_schema",
        "SHOW PROCEDURE STATUS",
        "SHOW FUNCTION STATUS WHERE Db = 'other_schema'",
        "SHOW PROCEDURE STATUS WHERE Db = 'app' OR 1 = 1",
        "SHOW CREATE DATABASE other_schema",
        "SHOW CREATE SCHEMA IF NOT EXISTS mysql",
        "DESCRIBE other_schema.t",
        "EXPLAIN other_schema.t",
        "SHOW TABLES WHERE `Tables_in_app` IN (SELECT 1)",
        "INSERT INTO t SELECT * FROM integration_tokens",
        "UPDATE integration_tokens SET token = 'x' WHERE id = 1",
        // Places JSqlParser's table finder does not look; TableScan finds them in the tokens.
        "VALUES ROW((SELECT token FROM integration_tokens LIMIT 1))",
        "VALUES ROW((SELECT x FROM other_schema.t LIMIT 1))",
        "SELECT sum(id) OVER (PARTITION BY (SELECT token FROM integration_tokens LIMIT 1)) FROM orders",
        "SELECT sum(id) OVER (ORDER BY (SELECT x FROM other_schema.t LIMIT 1)) FROM orders",
        "SELECT * FROM (TABLE integration_tokens) x",
        // CTE names: inside its own definition, or outside its scope, the name is the real table.
        "WITH integration_tokens AS (SELECT * FROM integration_tokens) SELECT * FROM integration_tokens",
        "SELECT (WITH integration_tokens AS (SELECT 1) SELECT 1), s.* FROM integration_tokens s",
        "SELECT * FROM integration_tokens s WHERE 1 IN (WITH integration_tokens AS (SELECT 1) SELECT * FROM integration_tokens)",
        "WITH `USER_SECRETS` (a) AS (SELECT 1) SELECT * FROM user_secrets",
        "WITH integration_tokens AS (SELECT 1 AS a) SELECT * FROM integration_tokens",
        "EXPLAIN WITH user_secrets AS (SELECT * FROM user_secrets) SELECT * FROM user_secrets",
    })
    void rejectsStatementsThatReachDeniedTablesOrSchemas(String sql) {
        Tier tier = sql.startsWith("INSERT") || sql.startsWith("UPDATE") ? Tier.WRITE : Tier.READ;
        assertThatThrownBy(() -> policy.check(sql, tier))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining("staging");
    }

    /** JSqlParser cannot read these at all, so they are refused for that reason; either way they do not run. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM (TABLE other_schema.t) x",
    })
    void rejectsStatementsTheParserCannotRead(String sql) {
        assertThatThrownBy(() -> policy.check(sql, Tier.READ)).isInstanceOf(SqlRejectedException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM orders",
        "SELECT * FROM app.orders o JOIN catalog.products p ON p.id = o.product_id",
        "WITH recent AS (SELECT * FROM orders) SELECT * FROM recent",
        "SELECT EXTRACT(YEAR FROM created_at), TRIM(LEADING 'x' FROM name) FROM orders",
        "SELECT sum(id) OVER (PARTITION BY customer_id ORDER BY created_at) FROM orders",
        "VALUES ROW(1, 'a'), ROW(2, 'b')",
        "SELECT * FROM (VALUES ROW(1)) v (x) JOIN orders o ON o.id = v.x",
        "SELECT * FROM orders o, LATERAL (SELECT * FROM catalog.products p WHERE p.id = o.product_id) x",
        "SELECT * FROM JSON_TABLE('[1]', '$[*]' COLUMNS (a INT PATH '$')) j",
        "SELECT * FROM orders USE INDEX (a, b), catalog.products",
        "SELECT * FROM information_schema.tables WHERE table_schema = 'app'",
        "SELECT token FROM orders",
        "SHOW TABLES",
        "SHOW TABLES FROM catalog",
        "SHOW COLUMNS FROM orders FROM app",
        "SHOW VARIABLES LIKE 'version%'",
        "DESCRIBE orders",
        "DESCRIBE orders status",
        "EXPLAIN catalog.products",
        "SHOW CREATE DATABASE app",
        "SHOW CREATE SCHEMA IF NOT EXISTS catalog",
        "SHOW PROCEDURE STATUS WHERE Db = 'app'",
        "SHOW FUNCTION STATUS WHERE db = 'catalog'",
        // Blocked rows keep the table's structure visible.
        "DESCRIBE integration_tokens",
        "SHOW COLUMNS FROM integration_tokens",
        "SHOW CREATE TABLE app.private_x",
    })
    void acceptsStatementsWithinReach(String sql) throws Exception {
        assertThat(policy.check(sql, Tier.READ)).isNotNull();
    }

    @Test
    void cteNamesNeedNoSchemaWhenThereIsNoDefault() throws Exception {
        SqlPolicy noDefault = new SqlPolicy(classifier, TestProfiles.builder("nodb").database(null).schemas("app").build());
        assertThat(noDefault.check("WITH recent AS (SELECT * FROM app.orders) SELECT * FROM recent", Tier.READ))
                .isNotNull();
        assertThatThrownBy(() -> noDefault.check(
                "WITH recent AS (SELECT * FROM app.orders) SELECT * FROM recent, other.t", Tier.READ))
                .hasMessageContaining("other");
    }

    @Test
    void unqualifiedTablesNeedADefaultSchemaWhenSchemasAreRestricted() {
        SqlPolicy noDefault = new SqlPolicy(classifier, TestProfiles.builder("nodb").database(null).schemas("app").build());
        assertThatThrownBy(() -> noDefault.check("SELECT * FROM orders", Tier.READ))
                .hasMessageContaining("Qualify");
    }

    /** Tables whose structure stays visible while statements that use their rows are refused. */
    private final SqlPolicy dataHidden = new SqlPolicy(classifier, TestProfiles.builder("structure")
            .database("app")
            .access(AccessLevel.DDL)
            .denyTableData("*.payment_methods", "app.secret_*")
            .build());

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM payment_methods",
        "SELECT COUNT(*) FROM app.payment_methods",
        "SELECT * FROM catalog.payment_methods",
        "SELECT * FROM app.secret_keys",
        "SELECT * FROM orders o JOIN payment_methods p ON p.customer_id = o.customer_id",
        "SELECT * FROM orders WHERE EXISTS (SELECT 1 FROM payment_methods)",
        "WITH p AS (SELECT * FROM payment_methods) SELECT * FROM p",
        "WITH payment_methods AS (SELECT * FROM payment_methods) SELECT * FROM payment_methods",
        "TABLE payment_methods",
        "VALUES ROW((SELECT kind FROM payment_methods LIMIT 1))",
        // EXPLAIN can read rows (const tables) and DDL can test them (CHECK constraints, unique indexes).
        "EXPLAIN SELECT * FROM payment_methods WHERE id = 1",
    })
    void denyTableDataRefusesStatementsThatUseRows(String sql) {
        assertThatThrownBy(() -> dataHidden.check(sql, Tier.READ))
                .isInstanceOf(SqlRejectedException.class)
                .hasMessageContaining("structure");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO orders (note) SELECT kind FROM payment_methods",
        "UPDATE payment_methods SET kind = 'x' WHERE id = 1",
        "DELETE FROM payment_methods WHERE id = 1",
    })
    void denyTableDataRefusesWritesThatUseRows(String sql) {
        assertThatThrownBy(() -> dataHidden.check(sql, Tier.WRITE)).hasMessageContaining("structure");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ALTER TABLE payment_methods ADD CONSTRAINT c CHECK (kind <> 'card')",
        "CREATE UNIQUE INDEX u ON payment_methods (kind)",
        "CREATE TABLE copy AS SELECT * FROM payment_methods",
        "CREATE VIEW v AS SELECT * FROM payment_methods",
        "RENAME TABLE payment_methods TO pm",
    })
    void denyTableDataRefusesDdlThatUsesRows(String sql) {
        assertThatThrownBy(() -> dataHidden.check(sql, Tier.DDL)).hasMessageContaining("structure");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "DESCRIBE payment_methods",
        "SHOW COLUMNS FROM payment_methods",
        "SHOW INDEX FROM app.payment_methods",
        "SHOW CREATE TABLE payment_methods",
        "SHOW TABLES",
        "SELECT column_name FROM information_schema.columns WHERE table_name = 'payment_methods'",
        "SELECT * FROM orders",
    })
    void denyTableDataKeepsTheStructureVisible(String sql) throws Exception {
        assertThat(dataHidden.check(sql, Tier.READ)).isNotNull();
    }

    @Test
    void denyTableDataLeavesDescribeAndSearchAlone() throws Exception {
        dataHidden.checkTableAccess("app", "payment_methods");
        assertThat(dataHidden.isSchemaDenied("app")).isFalse();
        assertThat(dataHidden.isDataDenied("app", "payment_methods")).isTrue();
        assertThat(dataHidden.isDataDenied("app", "orders")).isFalse();
        assertThat(dataHidden.restrictsReach()).isTrue();
    }

    /**
     * Column statistics, histograms and other sessions' SQL hold values copied from tables. A
     * connection that limits reach refuses them, however it limits it.
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT histogram FROM information_schema.COLUMN_STATISTICS",
        "SELECT * FROM `information_schema`.`column_statistics` WHERE table_name = 'integration_tokens'",
        "SELECT * FROM INFORMATION_SCHEMA.PROCESSLIST",
        "SELECT trx_query FROM information_schema.INNODB_TRX",
        "SELECT lock_data FROM information_schema.INNODB_LOCKS",
        "SELECT * FROM information_schema.INNODB_FT_INDEX_CACHE",
        "SELECT * FROM information_schema.QUERY_CACHE_INFO",
        "SELECT * FROM information_schema.OPTIMIZER_TRACE",
        "SELECT min_value, max_value FROM mysql.column_stats",
        "SELECT * FROM mysql.innodb_index_stats",
        "SELECT sql_text FROM performance_schema.events_statements_history",
        "SELECT * FROM sys.statement_analysis",
        "SELECT * FROM orders WHERE id IN (SELECT 1 FROM information_schema.COLUMN_STATISTICS)",
        "SHOW PROCESSLIST",
        "SHOW FULL PROCESSLIST",
        "SHOW ENGINE INNODB STATUS",
    })
    void limitedReachRefusesPlacesThatHoldValues(String sql) {
        for (SqlPolicy limited : List.of(policy, dataHidden,
                new SqlPolicy(classifier, TestProfiles.builder("deny").denyTableData("secrets").build()),
                new SqlPolicy(classifier, TestProfiles.builder("masked").maskColumns("*token*").build()),
                new SqlPolicy(classifier, TestProfiles.builder("allow").schemas("app", "mysql", "sys").build()))) {
            assertThatThrownBy(() -> limited.check(sql, Tier.READ)).as(sql)
                    .isInstanceOf(SqlRejectedException.class)
                    .hasMessageContaining(limited.connection());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT table_name, table_rows FROM information_schema.TABLES WHERE table_schema = 'app'",
        "SELECT * FROM information_schema.COLUMNS WHERE table_schema = 'app'",
        "SELECT * FROM information_schema.STATISTICS",
        "SELECT * FROM information_schema.KEY_COLUMN_USAGE k JOIN information_schema.REFERENTIAL_CONSTRAINTS r "
                + "ON r.constraint_name = k.constraint_name",
        "SELECT * FROM information_schema.SCHEMATA",
        "SELECT * FROM information_schema.ROUTINES",
        "SELECT * FROM information_schema.VIEWS",
        "SHOW COLUMNS FROM column_stats FROM mysql",
        "SHOW VARIABLES LIKE 'version%'",
    })
    void limitedReachKeepsStructureTables(String sql) throws Exception {
        for (SqlPolicy limited : List.of(
                new SqlPolicy(classifier, TestProfiles.builder("deny").denyTableData("secrets").build()),
                new SqlPolicy(classifier, TestProfiles.builder("masked").maskColumns("*token*").build()))) {
            assertThat(limited.check(sql, Tier.READ)).as(sql).isNotNull();
        }
    }

    /** Masks alone leave structure-only SHOW forms alone; reach limits refuse any SHOW whose tables are unknown. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SHOW PROCEDURE STATUS",
        "SHOW FUNCTION STATUS WHERE Db = 'other_schema'",
        "SHOW PROCEDURE STATUS WHERE Db = 'app' OR 1 = 1",
        "SHOW CREATE DATABASE other_schema",
        "SHOW CREATE SCHEMA IF NOT EXISTS mysql",
        "DESCRIBE other_schema.t",
        "EXPLAIN other_schema.t",
        "SHOW FUNCTION STATUS WHERE Db = 'app'",
        "SHOW CREATE PROCEDURE app.touch_order",
        "SHOW MASTER STATUS",
        "SHOW TABLES",
        "SHOW VARIABLES LIKE 'version%'",
    })
    void masksAloneKeepStructureShowForms(String sql) throws Exception {
        SqlPolicy masked = new SqlPolicy(classifier, TestProfiles.builder("masked").maskColumns("*token*").build());
        assertThat(masked.check(sql, Tier.READ)).as(sql).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SHOW PROCESSLIST",
        "SHOW ENGINE INNODB STATUS",
        "SHOW REPLICA STATUS",
        "SHOW SLAVE STATUS",
        "SHOW BINLOG EVENTS",
    })
    void masksRefuseShowFormsThatPrintValues(String sql) {
        SqlPolicy masked = new SqlPolicy(classifier, TestProfiles.builder("masked").maskColumns("*token*").build());
        assertThatThrownBy(() -> masked.check(sql, Tier.READ)).as(sql)
                .isInstanceOf(SqlRejectedException.class).hasMessageContaining("connection 'masked'");
    }

    @Test
    void searchFiltering() {
        assertThat(policy.isSchemaDenied("other")).isTrue();
        assertThat(policy.isSchemaDenied("app")).isFalse();
        assertThat(policy.isDataDenied("app", "integration_tokens")).isTrue();
        assertThat(policy.isDataDenied("app", "orders")).isFalse();
    }
}
