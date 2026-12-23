package io.github.culinablaz.safersqlmcp.dialect.mysql;

import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.ANALYZE_STATEMENT;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXECUTION_TIME_MILLIS;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_ANALYZE;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.EXPLAIN_TREE;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.INDEX_EXPRESSIONS;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.ROLES_NEED_USING;
import static io.github.culinablaz.safersqlmcp.dialect.mysql.MySqlQuirk.STATEMENT_TIME_SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.dialect.Explain;
import io.github.culinablaz.safersqlmcp.dialect.PlanStep;
import io.github.culinablaz.safersqlmcp.dialect.ServerIdentity;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.dialect.ServerVersion;

class MySqlDialectTest {

    private static final String Q = "SELECT * FROM t";
    private final MySqlDriver driver = new MySqlDriver();

    private MySqlDialect server(String version) {
        return (MySqlDialect) driver.attach(MySqlDriver.identity(version));
    }

    @Test
    void identifiesTheProductAndVersion() {
        assertThat(MySqlDriver.identity("11.4.14-MariaDB-ubu2404"))
                .isEqualTo(new ServerIdentity("mariadb", ServerVersion.of(11, 4, 14), "11.4.14-MariaDB-ubu2404"));
        // MariaDB puts 5.5.5- in front for replication clients; that is not its version.
        assertThat(MySqlDriver.identity("5.5.5-10.11.20-MariaDB").version()).isEqualTo(ServerVersion.of(10, 11, 20));
        assertThat(MySqlDriver.identity("8.4.13")).isEqualTo(
                new ServerIdentity("mysql", ServerVersion.of(8, 4, 13), "8.4.13"));
        assertThat(MySqlDriver.identity("8.0.36-0ubuntu0.22.04.1").version()).isEqualTo(ServerVersion.of(8, 0, 36));
        assertThat(server("8.4.13").productName()).isEqualTo("MySQL");
        assertThat(server("10.11.6-MariaDB").productName()).isEqualTo("MariaDB");
    }

    @Test
    void theQuirkTableFollowsTheVersions() {
        assertThat(server("8.4.13").quirks()).containsExactlyInAnyOrder(EXECUTION_TIME_MILLIS, ROLES_NEED_USING,
                INDEX_EXPRESSIONS, EXPLAIN_TREE, EXPLAIN_ANALYZE);
        assertThat(server("8.0.15").quirks()).containsExactlyInAnyOrder(EXECUTION_TIME_MILLIS, ROLES_NEED_USING,
                INDEX_EXPRESSIONS);
        assertThat(server("5.7.44").quirks()).containsExactly(EXECUTION_TIME_MILLIS);
        assertThat(server("10.11.6-MariaDB").quirks()).containsExactlyInAnyOrder(STATEMENT_TIME_SECONDS,
                ANALYZE_STATEMENT);
        assertThat(server("11.4.14-MariaDB").quirks()).containsExactlyInAnyOrder(STATEMENT_TIME_SECONDS,
                ANALYZE_STATEMENT);
    }

    @Test
    void timeLimitsUseEachServersVariable() {
        assertThat(server("11.4.14-MariaDB").timeLimitAssignment(15)).isEqualTo("max_statement_time = 15");
        assertThat(server("8.4.13").timeLimitAssignment(15)).isEqualTo("max_execution_time = 15000");
        assertThat(server("5.6.51").timeLimitAssignment(15)).isNull();
    }

    @Test
    void mysqlUsesTreeJsonAndExplainAnalyze() {
        MySqlDialect mysql = server("8.4.13");
        assertThat(mysql.explain("tree", false, Q)).isEqualTo(new Explain("EXPLAIN FORMAT=TREE " + Q, "tree"));
        assertThat(mysql.explain("json", false, Q)).isEqualTo(new Explain("EXPLAIN FORMAT=JSON " + Q, "json"));
        assertThat(mysql.explain("tree", true, Q)).isEqualTo(new Explain("EXPLAIN ANALYZE " + Q, "tree"));
        assertThatThrownBy(() -> mysql.explain("json", true, Q)).hasMessage(
                "On MySQL, analyze only works with format tree.");
    }

    @Test
    void olderMysqlFallsBackWhereItLacksAFormat() {
        assertThat(server("8.0.15").explain("tree", false, Q)).isEqualTo(new Explain("EXPLAIN " + Q, "traditional"));
        assertThatThrownBy(() -> server("8.0.17").explain("tree", true, Q)).hasMessageContaining("no EXPLAIN ANALYZE");
    }

    @Test
    void mariadbUsesClassicExplainAndAnalyzeStatement() {
        MySqlDialect mariadb = server("11.4.14-MariaDB");
        assertThat(mariadb.explain("tree", false, Q)).isEqualTo(new Explain("EXPLAIN " + Q, "traditional"));
        assertThat(mariadb.explain("json", false, Q)).isEqualTo(new Explain("EXPLAIN FORMAT=JSON " + Q, "json"));
        assertThat(mariadb.explain("tree", true, Q)).isEqualTo(new Explain("ANALYZE " + Q, "traditional"));
        assertThat(mariadb.explain("json", true, Q)).isEqualTo(new Explain("ANALYZE FORMAT=JSON " + Q, "json"));
    }

    @Test
    void indexColumnsReadExpressionsOnlyWhereTheyExist() {
        assertThat(catalog("8.4.13").indexColumn()).contains("EXPRESSION");
        assertThat(catalog("8.0.12").indexColumn()).isEqualTo("COLUMN_NAME");
        assertThat(catalog("11.4.14-MariaDB").indexColumn()).isEqualTo("COLUMN_NAME");
    }

    private MySqlCatalog catalog(String version) {
        return (MySqlCatalog) server(version).catalog();
    }

    @Test
    void thePlanIsDescribedInWords() {
        assertThat(MySqlDialect.planFact("page_views", Map.of(), "ALL", null, 19_400_000L))
                .hasToString("page_views: reads every row, no index used, about 19,400,000 rows");
        assertThat(MySqlDialect.planFact("p", Map.of(), "index", "idx_pv_customer", "20000000"))
                .hasToString("p: reads the whole index idx_pv_customer, about 20,000,000 rows");
        assertThat(MySqlDialect.planFact("p", Map.of(), "ref", "idx_pv_customer", 40_000L))
                .hasToString("p: uses index idx_pv_customer, about 40,000 rows");
        assertThat(MySqlDialect.planFact(null, Map.of(), null, null, null)).isNull();

        PlanStep aliased = MySqlDialect.planFact("O", Map.of("o", new TableRef("shop", "orders")), "ALL", null, 3000L);
        assertThat(aliased).isEqualTo(new PlanStep("orders", "O", "reads every row, no index used", 3000));
        assertThat(aliased).hasToString("orders (O): reads every row, no index used, about 3,000 rows");
    }
}
