package io.github.culinablaz.mysqlmcp.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.config.AccessLevel;

/** {@code schemas} allowlist and {@code denyTables}, checked against the tables a statement names. */
class DataReachTest {

    private final StatementClassifier classifier = new StatementClassifier();
    private final SqlPolicy policy = new SqlPolicy(classifier, TestProfiles.builder("staging")
            .database("app")
            .access(AccessLevel.READ_WRITE)
            .schemas("app", "catalog")
            .denyTables("*.integration_tokens", "app.private_*", "user_secrets")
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
        "DESCRIBE integration_tokens",
        "EXPLAIN SELECT * FROM integration_tokens",
        "SHOW COLUMNS FROM integration_tokens",
        "SHOW CREATE TABLE app.private_x",
        "SHOW TABLES FROM other_schema",
        "SHOW PROCEDURE STATUS",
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

    @Test
    void searchFiltering() {
        assertThat(policy.isDenied("app", "integration_tokens")).isTrue();
        assertThat(policy.isDenied("other", "orders")).isTrue();
        assertThat(policy.isDenied("app", "orders")).isFalse();
    }
}
