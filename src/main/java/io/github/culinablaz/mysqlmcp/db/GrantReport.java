package io.github.culinablaz.mysqlmcp.db;

import java.util.Set;

/**
 * What {@code SHOW GRANTS} says the account may do.
 *
 * @param writePrivileges privileges that let the account change data, schema, users or the server
 * @param extraPrivileges privileges a read-only account should not need but that cannot write
 *     (PROCESS, LOCK TABLES, ...)
 */
public record GrantReport(Set<String> writePrivileges, Set<String> extraPrivileges) {

    public boolean canWrite() {
        return !writePrivileges.isEmpty();
    }
}
