package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

/** The statement types the policy accepts. Anything else is rejected before it reaches MySQL. */
public enum StatementKind {
    SELECT(Tier.READ, "SELECT"),
    TABLE(Tier.READ, "TABLE"),
    VALUES(Tier.READ, "VALUES"),
    SHOW(Tier.READ, "SHOW"),
    DESCRIBE(Tier.READ, "DESCRIBE"),
    EXPLAIN(Tier.READ, "EXPLAIN"),

    INSERT(Tier.WRITE, "INSERT"),
    REPLACE(Tier.WRITE, "REPLACE"),
    UPDATE(Tier.WRITE, "UPDATE"),
    DELETE(Tier.WRITE, "DELETE"),
    CALL(Tier.WRITE, "CALL"),

    CREATE_TABLE(Tier.DDL, "CREATE TABLE"),
    CREATE_VIEW(Tier.DDL, "CREATE VIEW"),
    CREATE_INDEX(Tier.DDL, "CREATE INDEX"),
    ALTER_TABLE(Tier.DDL, "ALTER TABLE"),
    ALTER_VIEW(Tier.DDL, "ALTER VIEW"),
    DROP_TABLE(Tier.DDL, "DROP TABLE"),
    DROP_VIEW(Tier.DDL, "DROP VIEW"),
    DROP_INDEX(Tier.DDL, "DROP INDEX"),
    TRUNCATE(Tier.DDL, "TRUNCATE TABLE"),
    RENAME_TABLE(Tier.DDL, "RENAME TABLE");

    private final Tier tier;
    private final String label;

    StatementKind(Tier tier, String label) {
        this.tier = tier;
        this.label = label;
    }

    public Tier tier() {
        return tier;
    }

    /** SQL-style name, for messages and the audit log. */
    public String label() {
        return label;
    }

    /** Queries that return rows from tables: SELECT (including WITH ... SELECT), TABLE, VALUES. */
    public boolean isQuery() {
        return this == SELECT || this == TABLE || this == VALUES;
    }

    /** INSERT, REPLACE, UPDATE and DELETE. */
    public boolean isDml() {
        return this == INSERT || this == REPLACE || this == UPDATE || this == DELETE;
    }

    /** Statements that destroy data or objects and therefore need {@code allowDrop}. */
    public boolean isDrop() {
        return this == DROP_TABLE || this == DROP_VIEW || this == DROP_INDEX || this == TRUNCATE;
    }
}
