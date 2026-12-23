package io.github.culinablaz.safersqlmcp.dialect.postgres;

import io.github.culinablaz.safersqlmcp.dialect.QuirkTable;
import io.github.culinablaz.safersqlmcp.dialect.ServerVersion;

/**
 * Where PostgreSQL versions differ in ways the server relies on. Each flag names the tests that cover it;
 * {@link #TABLE} says which servers have it. The integration tests run on PostgreSQL 15 and 18, so a row for
 * another version needs that image added to CI.
 */
public enum PostgresQuirk {
    /**
     * {@code transaction_timeout} limits a whole transaction (PostgreSQL 17+); the session reset sets it so an
     * idle transaction cannot hold locks past the statement limit. Covered by {@code PostgresDialectTest},
     * {@code PostgresReadIT.sessionIsResetOnEveryBorrow}.
     */
    TRANSACTION_TIMEOUT;

    static final String POSTGRES = "postgres";

    /** Which servers have which flags. Rows only ever add flags; a server's flags are every matching row's. */
    static final QuirkTable<PostgresQuirk> TABLE = QuirkTable.builder(PostgresQuirk.class)
            .since(POSTGRES, ServerVersion.of(17, 0, 0), TRANSACTION_TIMEOUT)
            .build();
}
