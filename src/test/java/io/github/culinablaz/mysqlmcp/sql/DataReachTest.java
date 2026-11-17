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
        "WITH integration_tokens AS (SELECT 1 AS a) SELECT * FROM integration_tokens",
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
