package io.github.culinablaz.safersqlmcp.sql;

import java.util.Set;


/**
 * What the policy found out about one statement.
 *
 * @param kind the statement type
 * @param sql the statement to send to MySQL: the input up to its last token, without a trailing
 *     semicolon or trailing comments
 * @param tables tables and views the statement reads or changes, or {@code null} when they could
 *     not be determined (some SHOW forms); read it through {@link #tablesKnown()} and {@link #tables()}
 * @param targets tables the statement writes to or changes the definition of (empty for reads)
 * @param identifiers every identifier-like word in the statement, lower-cased
 * @param dropsData DROP, TRUNCATE, or an ALTER TABLE that drops or discards something
 * @param inner for EXPLAIN, the explained statement
 * @param analyze for EXPLAIN, whether it is EXPLAIN ANALYZE (which runs the statement)
 * @param cteNames names the statement defines with {@code WITH name AS (...)}, lower-cased
 * @param calls every name the statement may call as a function (see {@link FunctionCall})
 */
public record Classification(
        StatementKind kind,
        String sql,
        Set<TableRef> tables,
        Set<TableRef> targets,
        Set<String> identifiers,
        boolean dropsData,
        Classification inner,
        boolean analyze,
        Set<String> cteNames,
        Set<FunctionCall> calls) {

    public Classification {
        cteNames = cteNames == null ? Set.of() : Set.copyOf(cteNames);
        calls = calls == null ? Set.of() : Set.copyOf(calls);
    }

    public Classification(StatementKind kind, String sql, Set<TableRef> tables, Set<TableRef> targets,
            Set<String> identifiers, boolean dropsData, Classification inner, boolean analyze) {
        this(kind, sql, tables, targets, identifiers, dropsData, inner, analyze, Set.of(), Set.of());
    }

    /** A query: it changes nothing. */
    public static Classification read(StatementKind kind, String sql, Set<TableRef> tables, Set<String> identifiers,
            Set<String> cteNames, Set<FunctionCall> calls) {
        return new Classification(kind, sql, tables, Set.of(), identifiers, false, null, false, cteNames, calls);
    }

    /** A statement that changes nothing and has no CTEs, such as a SHOW or DESCRIBE. */
    public static Classification read(StatementKind kind, String sql, Set<TableRef> tables, Set<String> identifiers,
            Set<FunctionCall> calls) {
        return read(kind, sql, tables, identifiers, Set.of(), calls);
    }

    /** {@code EXPLAIN} of {@code inner}: it names what {@code inner} names. */
    public static Classification explain(Classification inner, String sql, boolean analyze) {
        return new Classification(StatementKind.EXPLAIN, sql, inner.tables, Set.of(), inner.identifiers(), false, inner,
                analyze, inner.cteNames(), inner.calls());
    }

    /** Whether the tables the statement names are known. When they are not, the policy must assume any table. */
    public boolean tablesKnown() {
        return tables != null;
    }

    /**
     * The tables and views the statement names.
     *
     * @throws IllegalStateException when they are not known: ask {@link #tablesKnown()} first. Code that
     *     forgets fails here and refuses the statement, rather than reading "no tables".
     */
    @Override
    public Set<TableRef> tables() {
        if (tables == null) {
            throw new IllegalStateException("The tables of this " + kind.label() + " statement are not known.");
        }
        return tables;
    }

    /** Label for messages and the audit log, such as {@code SELECT} or {@code EXPLAIN SELECT}. */
    public String label() {
        if (kind == StatementKind.EXPLAIN && inner != null) {
            return (analyze ? "EXPLAIN ANALYZE " : "EXPLAIN ") + inner.label();
        }
        return kind.label();
    }
}
