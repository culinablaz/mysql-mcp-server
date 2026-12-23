package io.github.culinablaz.safersqlmcp.dialect;

import java.util.Set;


/**
 * What {@code SHOW GRANTS} says the account may do.
 *
 * @param writePrivileges privileges that let the account change data, schema, users or the server
 * @param extraPrivileges privileges a read-only account should not need but that cannot write
 *     (PROCESS, LOCK TABLES, ...)
 * @param riskyPrivileges privileges no connection an agent uses should hold, whatever its access level: they reach
 *     the server's files, other sessions, stored code or other accounts (FILE, SUPER, PROCESS, CREATE ROUTINE,
 *     EXECUTE, GRANT OPTION, ...)
 */
public record GrantReport(Set<String> writePrivileges, Set<String> extraPrivileges, Set<String> riskyPrivileges) {

    public GrantReport(Set<String> writePrivileges, Set<String> extraPrivileges) {
        this(writePrivileges, extraPrivileges, Set.of());
    }

    public boolean canWrite() {
        return !writePrivileges.isEmpty();
    }

    public boolean risky() {
        return !riskyPrivileges.isEmpty();
    }
}
