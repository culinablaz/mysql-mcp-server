package io.github.culinablaz.safersqlmcp.sql;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The part of a database driver that reads SQL: it classifies a statement in that database's own
 * syntax and knows where the server keeps values. {@link SqlPolicy} applies a profile's rules on top
 * and is the same for every database.
 *
 * <p>An engine must fail closed: when it cannot read a statement, or its lexer and parser disagree,
 * {@link #classify} rejects it.
 */
public interface SqlEngine {

    /** Reads one statement: its kind, the tables it names and changes, the functions it may call. */
    Classification classify(String sql) throws SqlRejectedException;

    /**
     * Refuses a statement that could reveal the values of a masked column: anything but writing to it, or a
     * {@code *} anywhere but the outermost {@code SELECT}.
     */
    void checkMasks(Classification statement, List<GlobPattern> masks, String connection)
            throws SqlRejectedException;

    /** Where the rows of a classified write are, for a dry run's preview. */
    ChangeShape changeShape(Classification write);

    /** The columns an UPDATE sets, without their table, spelled as {@link #nameKey} spells them. */
    Set<String> setColumns(Classification write);

    /** The one column an ALTER TABLE adds or drops, or {@code null} when it does anything else. */
    ColumnChange columnChange(Classification ddl);

    /**
     * How names from the server's catalog are compared: lower case by default. PostgreSQL keeps {@code "Users"}
     * and {@code users} apart.
     */
    default String nameKey(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /** Schemas whose objects writes and DDL may never change, lower-cased. */
    Set<String> systemSchemas();

    /** The schema that describes the others; the schema allowlist always lets it through. */
    String catalogSchema();

    /**
     * Whether a table can hold values copied from other tables (statistics, other sessions' SQL), so a
     * profile that limits reach may not read it. {@code schema} is as written; compare it case-insensitively.
     */
    boolean holdsCopiedValues(String schema, String table);

    /** The tables {@link #holdsCopiedValues} refuses, in words, for the message that refuses one. */
    String structureTablesHint();

    /**
     * For a statement whose tables are not known: whether it can show values from outside the statement
     * (other sessions' SQL, lock data).
     */
    boolean mayShowValues(Classification c) throws SqlRejectedException;

    /**
     * Whether this is a SHOW with a subquery in it, which reads rows like any query and gives them away through
     * which lines it lists. Only for databases whose SHOW takes a WHERE clause.
     */
    default boolean showsThroughSubquery(Classification c) throws SqlRejectedException {
        return false;
    }

    /**
     * Whether a user-defined function can act outside its transaction, so that neither a read-only transaction nor
     * a rollback holds it back. {@link SqlPolicy} then asks {@link ActingFunctions} about the functions a statement
     * uses.
     */
    default boolean functionsMayAct() {
        return false;
    }
}
