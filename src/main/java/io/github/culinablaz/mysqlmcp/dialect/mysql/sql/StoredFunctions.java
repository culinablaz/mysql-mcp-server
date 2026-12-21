package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import java.util.Set;


/**
 * The functions a bare {@code name(...)} can reach on a connection besides the built-in ones: the
 * stored functions of its default schema that the account may run, and loadable functions where
 * the account can list them. The connection reads them from the server; {@link SqlPolicy} asks
 * only when a profile limits what can be read.
 */
@FunctionalInterface
public interface StoredFunctions {

    /** For a policy that is not bound to a server: no stored functions. */
    StoredFunctions NONE = Set::of;

    /**
     * The names, lower-cased.
     *
     * @throws SqlRejectedException when they cannot be read, so the statement cannot be checked
     */
    Set<String> names() throws SqlRejectedException;
}
