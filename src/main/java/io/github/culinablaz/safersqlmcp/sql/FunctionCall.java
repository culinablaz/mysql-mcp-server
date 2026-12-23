package io.github.culinablaz.safersqlmcp.sql;

/**
 * A name a statement may call as a function: any name directly before {@code (}, read from the
 * tokens, so quoting and comments cannot hide one. A stored function can read tables the
 * statement does not name, so {@link SqlPolicy} refuses the ones it finds when the connection
 * limits what can be read.
 *
 * <p>A driver's scan errs towards reporting: built-in functions, type names and keywords before
 * {@code (} may be here too, and the policy only acts on a qualified name or one that is a stored
 * function on the server.
 *
 * @param schema the qualifier before the name, lower-cased, or {@code null} for a bare name
 * @param name the name, lower-cased
 */
public record FunctionCall(String schema, String name) {

    public boolean qualified() {
        return schema != null;
    }

    @Override
    public String toString() {
        return (schema == null ? "" : schema + ".") + name + "()";
    }
}
