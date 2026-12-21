package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

/** Risk tier of a statement, and of the tool that runs it. */
public enum Tier {
    /** Reads: {@code run_query}, {@code explain_query}. */
    READ,
    /** Data changes: {@code execute_write}. */
    WRITE,
    /** Schema changes: {@code execute_ddl}. */
    DDL
}
