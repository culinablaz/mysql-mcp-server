package io.github.culinablaz.safersqlmcp.dialect.mysql;

import io.github.culinablaz.safersqlmcp.dialect.QuirkTable;
import io.github.culinablaz.safersqlmcp.dialect.ServerVersion;

/**
 * Where MySQL and MariaDB versions differ in ways the server relies on. Each flag names the tests that cover
 * it; {@link #TABLE} says which servers have it. The integration tests run on MySQL 8.0 and 8.4 and MariaDB
 * 10.11 and 11.4, so a row for another version needs those images added to CI.
 */
public enum MySqlQuirk {
    /**
     * {@code max_execution_time}, in milliseconds, limits SELECT run time (MySQL 5.7.8+). Covered by
     * {@code MySqlDialectTest}, {@code ReadPathIT.anApprovedRunStillStopsAtTheLongerLimit}.
     */
    EXECUTION_TIME_MILLIS,
    /**
     * {@code max_statement_time}, in seconds, limits every statement's run time (MariaDB 10.1+). Covered by
     * {@code MySqlDialectTest}, {@code ReadPathIT.anApprovedRunStillStopsAtTheLongerLimit}.
     */
    STATEMENT_TIME_SECONDS,
    /**
     * Active roles' privileges show in {@code SHOW GRANTS} only with {@code USING} (MySQL 8.0+; MariaDB lists the
     * current role's grants itself). Covered by {@code GrantCheckIT.privilegesFromActiveRolesCount}.
     */
    ROLES_NEED_USING,
    /**
     * {@code information_schema.STATISTICS.EXPRESSION} holds functional index parts (MySQL 8.0.13+). Covered by
     * {@code MySqlDialectTest}, {@code ReadPathIT.searchesAndDescribes}.
     */
    INDEX_EXPRESSIONS,
    /** {@code EXPLAIN FORMAT=TREE} (MySQL 8.0.16+). Covered by {@code MySqlDialectTest}, {@code ReadPathIT.explainsQueries}. */
    EXPLAIN_TREE,
    /**
     * {@code EXPLAIN ANALYZE}, tree output only (MySQL 8.0.18+). Covered by {@code MySqlDialectTest},
     * {@code ReadPathIT.explainsQueries}.
     */
    EXPLAIN_ANALYZE,
    /**
     * {@code ANALYZE [FORMAT=JSON] statement} runs and explains; no tree format (MariaDB 10.1+). Covered by
     * {@code MySqlDialectTest}, {@code ReadPathIT.explainsQueries}.
     */
    ANALYZE_STATEMENT;

    static final String MYSQL = "mysql";
    static final String MARIADB = "mariadb";

    /** Which servers have which flags. Rows only ever add flags; a server's flags are every matching row's. */
    static final QuirkTable<MySqlQuirk> TABLE = QuirkTable.builder(MySqlQuirk.class)
            .since(MYSQL, ServerVersion.of(5, 7, 8), EXECUTION_TIME_MILLIS)
            .since(MYSQL, ServerVersion.of(8, 0, 0), ROLES_NEED_USING)
            .since(MYSQL, ServerVersion.of(8, 0, 13), INDEX_EXPRESSIONS)
            .since(MYSQL, ServerVersion.of(8, 0, 16), EXPLAIN_TREE)
            .since(MYSQL, ServerVersion.of(8, 0, 18), EXPLAIN_ANALYZE)
            .since(MARIADB, ServerVersion.of(10, 1, 0), STATEMENT_TIME_SECONDS, ANALYZE_STATEMENT)
            .build();
}
