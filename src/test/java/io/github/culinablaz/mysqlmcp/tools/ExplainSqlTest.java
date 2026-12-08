package io.github.culinablaz.mysqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.mysqlmcp.db.ServerFlavor;

class ExplainSqlTest {

    private static final String Q = "SELECT * FROM t";

    @Test
    void mysqlUsesTreeJsonAndExplainAnalyze() {
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MYSQL, "tree", false, Q)).isEqualTo("EXPLAIN FORMAT=TREE " + Q);
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MYSQL, "json", false, Q)).isEqualTo("EXPLAIN FORMAT=JSON " + Q);
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MYSQL, "tree", true, Q)).isEqualTo("EXPLAIN ANALYZE " + Q);
    }

    @Test
    void mariadbUsesClassicExplainAndAnalyzeStatement() {
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MARIADB, "tree", false, Q)).isEqualTo("EXPLAIN " + Q);
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MARIADB, "json", false, Q)).isEqualTo("EXPLAIN FORMAT=JSON " + Q);
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MARIADB, "tree", true, Q)).isEqualTo("ANALYZE " + Q);
        assertThat(ExplainQueryTool.explainSql(ServerFlavor.MARIADB, "json", true, Q)).isEqualTo("ANALYZE FORMAT=JSON " + Q);
    }

    @Test
    void detectsTheFlavorFromTheVersionString() {
        assertThat(ServerFlavor.fromVersion("11.4.14-MariaDB-ubu2404")).isEqualTo(ServerFlavor.MARIADB);
        assertThat(ServerFlavor.fromVersion("5.5.5-10.11.20-MariaDB")).isEqualTo(ServerFlavor.MARIADB);
        assertThat(ServerFlavor.fromVersion("8.4.13")).isEqualTo(ServerFlavor.MYSQL);
        assertThat(ServerFlavor.MARIADB.timeLimitAssignment(15)).isEqualTo("max_statement_time = 15");
        assertThat(ServerFlavor.MYSQL.timeLimitAssignment(15)).isEqualTo("max_execution_time = 15000");
    }
}
