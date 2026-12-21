package io.github.culinablaz.mysqlmcp.dialect.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.mysqlmcp.TestProfiles;
import io.github.culinablaz.mysqlmcp.config.AccessLevel;
import io.github.culinablaz.mysqlmcp.dialect.Explain;
import io.github.culinablaz.mysqlmcp.dialect.ServerVersion;

/** The PostgreSQL driver's choices that need no server. */
class PostgresDialectTest {

    private final PostgresDriver driver = new PostgresDriver();

    private PostgresDialect server(String version) {
        return (PostgresDialect) driver.attach(PostgresDriver.identity(version));
    }

    @Test
    void readsTheVersionAsTheServerReportsIt() {
        assertThat(PostgresDriver.identity("18.1 (Debian 18.1-1.pgdg13+1)").version())
                .isEqualTo(ServerVersion.of(18, 1, 0));
        assertThat(PostgresDriver.identity("15.10").version()).isEqualTo(ServerVersion.of(15, 10, 0));
    }

    @Test
    void transactionTimeoutOnlyFromSeventeen() {
        assertThat(server("16.6").quirks()).doesNotContain(PostgresQuirk.TRANSACTION_TIMEOUT);
        assertThat(server("17.0").quirks()).contains(PostgresQuirk.TRANSACTION_TIMEOUT);
    }

    @Test
    void explainsWithOptionLists() {
        PostgresDialect pg = server("18.1");
        assertThat(pg.explain("tree", false, "SELECT 1")).isEqualTo(new Explain("EXPLAIN (FORMAT TEXT) SELECT 1", "text"));
        assertThat(pg.explain("json", true, "SELECT 1"))
                .isEqualTo(new Explain("EXPLAIN (ANALYZE, FORMAT JSON) SELECT 1", "json"));
    }

    @Test
    void thePlanIsDescribedInWords() {
        assertThat(PostgresDialect.planFact("page_views", "Seq Scan", null, 19_400_000L))
                .isEqualTo("page_views: reads every row, no index used, about 19,400,000 rows");
        assertThat(PostgresDialect.planFact("p", "Index Scan", "idx_pv_customer", 40_000L))
                .isEqualTo("p: uses index idx_pv_customer, about 40,000 rows");
        assertThat(PostgresDialect.planFact(null, "Hash Join", null, 5L)).isNull();
    }

    @Test
    void connectionsAreReadOnlyAndNeedADatabaseForNow() {
        assertThat(driver.unsupported(TestProfiles.builder("pg").type("postgres").database("app").build())).isNull();
        assertThat(driver.unsupported(TestProfiles.builder("pg").type("postgres").database(null).build()))
                .contains("needs database");
        assertThat(driver.unsupported(TestProfiles.builder("pg").type("postgres").database("app")
                .access(AccessLevel.READ_WRITE).build())).contains("read-only for now");
        assertThat(driver.unsupported(TestProfiles.builder("pg").type("postgres").database("app")
                .maskColumns("*token*").build())).contains("maskColumns");
    }

    @Test
    void unqualifiedNamesAreInTheFirstListedSchema() {
        assertThat(PostgresDriver.defaultSchema(TestProfiles.builder("pg").type("postgres").database("app").build()))
                .isEqualTo("public");
        assertThat(PostgresDriver.defaultSchema(TestProfiles.builder("pg").type("postgres").database("app")
                .schemas("sales", "public").build())).isEqualTo("sales");
    }

    @Test
    void urlsAreBuiltByTheServer() {
        assertThat(driver.jdbcUrl(TestProfiles.builder("pg").type("postgres").host("db.internal", 5433)
                .database("my app").build(), 5433)).isEqualTo("jdbc:postgresql://db.internal:5433/my%20app");
        assertThat(driver.forcedProperties(TestProfiles.builder("pg").type("postgres").database("app").build()))
                .containsEntry("preferQueryMode", "extended").containsEntry("logServerErrorDetail", "false");
    }
}
