package io.github.culinablaz.safersqlmcp.sql;

import java.util.Set;

/**
 * Finds the user-defined functions whose effects a read-only transaction or a rollback does not hold back, such as
 * one that changes data over a connection of its own. The connection looks them up on the server; {@link SqlPolicy}
 * asks only when {@link SqlEngine#functionsMayAct()} says the database has them.
 */
@FunctionalInterface
public interface ActingFunctions {

    /** For a policy that is not bound to a server: none. */
    ActingFunctions NONE = (calls, names) -> Set.of();

    /**
     * @param calls the names the statement calls, lower-cased
     * @param names every name in the statement, lower-cased: some databases call a function without parentheses
     *     ({@code t.f} for {@code f(t)})
     * @return the names among them that may run such a function
     * @throws SqlRejectedException when the functions cannot be read, so the statement cannot be checked
     */
    Set<String> among(Set<String> calls, Set<String> names) throws SqlRejectedException;
}
