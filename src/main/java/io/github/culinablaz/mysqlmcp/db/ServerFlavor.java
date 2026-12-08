package io.github.culinablaz.mysqlmcp.db;

import java.util.Locale;

/**
 * MySQL or MariaDB, detected from {@code SELECT VERSION()} on the first connection. The two
 * differ in a few places the server cares about: the statement time limit variable, EXPLAIN
 * syntax, and how active roles show up in {@code SHOW GRANTS}.
 */
public enum ServerFlavor {
    MYSQL("MySQL"),
    MARIADB("MariaDB");

    private final String product;

    ServerFlavor(String product) {
        this.product = product;
    }

    /** {@code MySQL} or {@code MariaDB}. */
    public String product() {
        return product;
    }

    /** MariaDB versions contain {@code MariaDB}, as in {@code 11.4.14-MariaDB-ubu2404}. */
    public static ServerFlavor fromVersion(String version) {
        return version != null && version.toLowerCase(Locale.ROOT).contains("mariadb") ? MARIADB : MYSQL;
    }

    /**
     * The session assignment that limits statement run time: {@code max_execution_time} in
     * milliseconds on MySQL (SELECT only), {@code max_statement_time} in seconds on MariaDB (every
     * statement).
     */
    public String timeLimitAssignment(int seconds) {
        return this == MARIADB
                ? "max_statement_time = " + seconds
                : "max_execution_time = " + (seconds * 1000L);
    }

    /**
     * SQL for an index column in {@code information_schema.STATISTICS}. MySQL 8.0.13+ stores
     * functional index parts in {@code EXPRESSION}; MariaDB has no such column.
     */
    public String indexColumnExpression() {
        return this == MARIADB ? "COLUMN_NAME" : "COALESCE(COLUMN_NAME, CONCAT('(', EXPRESSION, ')'))";
    }
}
