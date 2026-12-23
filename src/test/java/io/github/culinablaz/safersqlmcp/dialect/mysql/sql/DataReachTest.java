package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.sql.SqlPolicy;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.Tier;
import io.github.culinablaz.safersqlmcp.sql.token.FunctionCalls;
import io.github.culinablaz.safersqlmcp.sql.token.TableScan;

/**
 * {@code schemas} allowlist and {@code denyTableData}, checked against the tables a statement names, and the
 * stored functions that could read tables it does not name.
 */
class DataReachTest {

    private final StatementClassifier classifier = new StatementClassifier();
    private final MySqlEngine engine = new MySqlEngine();
    private final SqlPolicy policy = new SqlPolicy(engine, TestProfiles.builder("staging")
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
        "SELECT * FROM (TABLE other_schema.t) x",
        // Words that end a FROM list elsewhere, but not here.
        "SELECT * FROM orders USE INDEX FOR ORDER BY (i), integration_tokens",
        "SELECT * FROM orders o IGNORE KEY FOR GROUP BY (i), integration_tokens",
        "SELECT * FROM (orders o IGNORE KEY FOR GROUP BY (i), integration_tokens)",
        "SELECT * FROM orders FOR SYSTEM_TIME ALL, integration_tokens",
        "SELECT * FROM orders o JOIN t ON o.where = t.select, integration_tokens",
        "SELECT * FROM orders o JOIN t ON window = 1, integration_tokens",
        "SELECT * FROM orders o JOIN t ON returning = 1, integration_tokens",
        // Other spellings of a table reference.
        "SELECT * FROM { OJ integration_tokens i LEFT JOIN orders o ON o.id = i.id }",
        "SELECT * FROM orders, { OJ integration_tokens i LEFT JOIN orders o ON o.id = i.id }",
        "SELECT * FROM .integration_tokens",
        "SELECT STRAIGHT_JOIN o.id, i.token FROM orders o STRAIGHT_JOIN integration_tokens i",
        "SELECT 1.FROM integration_tokens",
        "SELECT*FROM`integration_tokens`",
        "SELECT 1 UNION ALL TABLE integration_tokens",
        // Subqueries in unusual places.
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
        "SELECT STRAIGHT_JOIN o.id, p.name FROM orders o STRAIGHT_JOIN catalog.products p",
        "SELECT * FROM orders o WHERE o.id IN (1, 2) ORDER BY o.id, o.user_id",
        "SELECT * FROM orders o GROUP BY o.id, o.user_id",
        "SELECT o.id FROM orders o LIMIT 1, 2",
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
        SqlPolicy noDefault = new SqlPolicy(engine, TestProfiles.builder("nodb").database(null).schemas("app").build());
        assertThat(noDefault.check("WITH recent AS (SELECT * FROM app.orders) SELECT * FROM recent", Tier.READ))
                .isNotNull();
        assertThatThrownBy(() -> noDefault.check(
                "WITH recent AS (SELECT * FROM app.orders) SELECT * FROM recent, other.t", Tier.READ))
                .hasMessageContaining("other");
    }

    @Test
    void unqualifiedTablesNeedADefaultSchemaWhenSchemasAreRestricted() {
        SqlPolicy noDefault = new SqlPolicy(engine, TestProfiles.builder("nodb").database(null).schemas("app").build());
        assertThatThrownBy(() -> noDefault.check("SELECT * FROM orders", Tier.READ))
                .hasMessageContaining("Qualify");
    }

    /** Tables whose structure stays visible while statements that use their rows are refused. */
    private final SqlPolicy dataHidden = new SqlPolicy(engine, TestProfiles.builder("structure")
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
                new SqlPolicy(engine, TestProfiles.builder("deny").denyTableData("secrets").build()),
                new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*token*").build()),
                new SqlPolicy(engine, TestProfiles.builder("allow").schemas("app", "mysql", "sys").build()))) {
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
                new SqlPolicy(engine, TestProfiles.builder("deny").denyTableData("secrets").build()),
                new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*token*").build()))) {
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
        SqlPolicy masked = new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*token*").build());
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
        SqlPolicy masked = new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*token*").build());
        assertThatThrownBy(() -> masked.check(sql, Tier.READ)).as(sql)
                .isInstanceOf(SqlRejectedException.class).hasMessageContaining("connection 'masked'");
    }

    /** A subquery in SHOW reads rows, and which lines come back (or an error) gives them away. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SHOW TABLES WHERE (SELECT token FROM users LIMIT 1) LIKE 'a%'",
        "SHOW TABLES WHERE extractvalue(1, concat(0x7e, (SELECT token FROM users LIMIT 1)))",
        "SHOW TABLES WHERE (TABLE secrets LIMIT 1) > (1, 'a')",
        "SHOW TABLES WHERE ((/* c */ TABLE secrets LIMIT 1)) > (1, 'a')",
        "SHOW DATABASES WHERE 1 IN (WITH x AS (TABLE secrets) SELECT 1 FROM x)",
        "SHOW COLUMNS FROM orders WHERE EXISTS (TABLE secrets)",
        "SHOW INDEX FROM orders WHERE 1 = (VALUES ROW((TABLE secrets)))",
        "SHOW VARIABLES WHERE (TABLE secrets LIMIT 1) > (1, 'a')",
    })
    void limitedReachRefusesSubqueriesInShow(String sql) throws Exception {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThatThrownBy(() -> limited.check(sql, Tier.READ)).as(sql)
                    .isInstanceOf(SqlRejectedException.class).hasMessageContaining("SHOW with a subquery");
        }
        SqlPolicy open = new SqlPolicy(engine, TestProfiles.builder("open").build());
        assertThat(open.check(sql, Tier.READ)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SHOW CREATE TABLE orders",
        "SHOW TABLE STATUS WHERE (Name = 'orders')",
        "SHOW COLUMNS FROM orders WHERE Field IN ('id', 'total') AND (Type LIKE 'int%')",
    })
    void limitedReachKeepsShowWithAPlainWhere(String sql) throws Exception {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThat(limited.check(sql, Tier.READ)).as(sql).isNotNull();
        }
    }

    // ---------------------------------------------------------------- stored functions

    /** Every profile that limits reach, with {@code secret_of} and {@code fmt_price} as the server's stored functions. */
    private List<SqlPolicy> limitedWithFunctions() {
        List<SqlPolicy> limited = List.of(
                new SqlPolicy(engine, TestProfiles.builder("allow").access(AccessLevel.DDL).schemas("app").build()),
                new SqlPolicy(engine, TestProfiles.builder("deny").access(AccessLevel.DDL)
                        .denyTableData("secrets").build()),
                new SqlPolicy(engine, TestProfiles.builder("masked").access(AccessLevel.DDL)
                        .maskColumns("*token*").build()));
        limited.forEach(p -> p.storedFunctions(() -> Set.of("secret_of", "fmt_price", "prix_été")));
        return limited;
    }

    /** A stored function reads tables the statement does not name, so limited reach refuses the call. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT app.secret_of(42)",
        "SELECT other.anything(1)",
        "SELECT `app`.`secret_of`(42)",
        "SELECT app . secret_of (42)",
        "SELECT app./* c */secret_of/* c */(42)",
        "SELECT secret_of(42)",
        "SELECT SECRET_OF (42)",
        "SELECT `secret_of`(42)",
        // The servers ignore accents in routine names, in the call and in the stored name.
        "SELECT sécret_of(42)",
        "SELECT `SECRËT_OF`(42)",
        "SELECT prix_ete(42)",
        "SELECT id FROM orders WHERE total > fmt_price(1)",
        "SELECT id FROM orders ORDER BY (SELECT secret_of(id))",
        "SELECT id FROM orders o JOIN customers c ON app.secret_of(o.id) = c.name",
        "WITH secret_of (n) AS (SELECT 1) SELECT secret_of(n) FROM secret_of",
        "TABLE orders ORDER BY secret_of(id)",
        "VALUES ROW(secret_of(1))",
        "EXPLAIN SELECT secret_of(42)",
        "EXPLAIN ANALYZE SELECT app.secret_of(42)",
        "SHOW TABLES WHERE secret_of(1) = 'x'",
        "SHOW COLUMNS FROM orders WHERE app.secret_of(1) = Field",
    })
    void limitedReachRefusesStoredFunctions(String sql) {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThatThrownBy(() -> limited.check(sql, Tier.READ)).as(sql)
                    .isInstanceOf(SqlRejectedException.class)
                    .hasMessageContaining("stored function")
                    .hasMessageContaining(limited.connection());
        }
    }

    /** Forms the parser cannot read today are refused as well, and stay refused if it learns them. */
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT \"secret_of\"(42)",
        "SELECT HIGH_PRIORITY app.secret_of(1)",
        "INSERT INTO orders (total) SELECT HIGH_PRIORITY app.secret_of(1)",
    })
    void storedFunctionsBehindParserGapsAreRefused(String sql) throws Exception {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThatThrownBy(() -> limited.check(sql, sql.startsWith("INSERT") ? Tier.WRITE : Tier.READ)).as(sql)
                    .isInstanceOf(SqlRejectedException.class);
        }
        StatementKind kind = sql.startsWith("INSERT") ? StatementKind.INSERT : StatementKind.SELECT;
        assertThat(FunctionCalls.scan(SqlLexer.tokenize(sql, true), kind)).as(sql)
                .anyMatch(call -> call.name().equals("secret_of"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "INSERT INTO orders (total) VALUES (secret_of(1))",
        "INSERT INTO app.orders (total) VALUES (1) ON DUPLICATE KEY UPDATE total = app.fmt_price(total)",
        "REPLACE INTO orders (id, total) VALUES (1, fmt_price(2))",
        "UPDATE orders SET total = secret_of(id) WHERE id = 1",
        "DELETE FROM orders WHERE id = app.secret_of(1)",
    })
    void limitedReachRefusesStoredFunctionsInWrites(String sql) {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThatThrownBy(() -> limited.check(sql, Tier.WRITE)).as(sql)
                    .isInstanceOf(SqlRejectedException.class).hasMessageContaining("stored function");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "CREATE TABLE copy AS SELECT app.secret_of(1) AS t",
        "CREATE VIEW v AS SELECT secret_of(id) AS t FROM orders",
        "CREATE INDEX i ON orders ((secret_of(id)))",
        "ALTER TABLE orders ADD COLUMN x INT DEFAULT (app.fmt_price(1))",
    })
    void limitedReachRefusesStoredFunctionsInDdl(String sql) {
        for (SqlPolicy limited : limitedWithFunctions()) {
            assertThatThrownBy(() -> limited.check(sql, Tier.DDL)).as(sql)
                    .isInstanceOf(SqlRejectedException.class).hasMessageContaining("stored function");
        }
    }

    /** Built-in functions, and a table or CTE with its column list, are not stored function calls. */
    @Test
    void limitedReachKeepsBuiltInFunctionsAndColumnLists() throws Exception {
        for (SqlPolicy limited : limitedWithFunctions()) {
            for (String sql : List.of(
                    "SELECT COUNT(*), MAX(total), COALESCE(SUM(total), 0) FROM orders WHERE id IN (1, 2)",
                    "SELECT ROW_NUMBER() OVER (PARTITION BY customer_id ORDER BY id) FROM orders",
                    "SELECT * FROM orders USE INDEX (idx_orders_customer) WHERE (id = 1)",
                    "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 5) SELECT n FROM c",
                    "SELECT secret_of FROM orders",
                    "SELECT 'app.secret_of(1)' /* secret_of(1) */")) {
                assertThat(limited.check(sql, Tier.READ)).as(sql).isNotNull();
            }
            for (String sql : List.of(
                    "INSERT INTO app.orders (customer_id, total) VALUES (1, 2)",
                    "INSERT IGNORE app.orders (customer_id) VALUES (1)",
                    "INSERT LOW_PRIORITY INTO `app`.`orders` (customer_id) SELECT id FROM customers",
                    "REPLACE INTO app.orders (id, total) VALUES (1, ROUND(2.5))")) {
                assertThat(limited.check(sql, Tier.WRITE)).as(sql).isNotNull();
            }
            for (String sql : List.of(
                    "CREATE TABLE app.things (id INT PRIMARY KEY, price DECIMAL(10,2), KEY idx_price (price))",
                    "CREATE TABLE IF NOT EXISTS app.things (id INT, FOREIGN KEY (id) REFERENCES app.orders (id))",
                    "CREATE INDEX idx_total ON app.orders (total)",
                    "CREATE VIEW app.v (a, b) AS SELECT id, total FROM orders")) {
                assertThat(limited.check(sql, Tier.DDL)).as(sql).isNotNull();
            }
        }
    }

    /** Without schemas, denyTableData or masks nothing is limited, so stored functions stay callable. */
    @Test
    void unlimitedProfilesCallStoredFunctions() throws Exception {
        SqlPolicy open = new SqlPolicy(engine, TestProfiles.readOnly("open"));
        open.storedFunctions(() -> {
            throw new AssertionError("an unlimited profile does not need the function list");
        });
        assertThat(open.check("SELECT app.secret_of(42), secret_of(1)", Tier.READ)).isNotNull();
    }

    /** The list is only read for a statement with a call that could be a stored function. */
    @Test
    void anUnreadableFunctionListRefusesCallsOnly() throws Exception {
        SqlPolicy masked = new SqlPolicy(engine, TestProfiles.builder("masked").maskColumns("*token*").build());
        masked.storedFunctions(() -> {
            throw new SqlRejectedException("could not be read");
        });
        assertThat(masked.check("SELECT id FROM orders", Tier.READ)).isNotNull();
        assertThatThrownBy(() -> masked.check("SELECT COUNT(*) FROM orders", Tier.READ))
                .isInstanceOf(SqlRejectedException.class).hasMessageContaining("could not be read");
    }

    @Test
    void searchFiltering() {
        assertThat(policy.isSchemaDenied("other")).isTrue();
        assertThat(policy.isSchemaDenied("app")).isFalse();
        assertThat(policy.isDataDenied("app", "integration_tokens")).isTrue();
        assertThat(policy.isDataDenied("app", "orders")).isFalse();
    }
}
