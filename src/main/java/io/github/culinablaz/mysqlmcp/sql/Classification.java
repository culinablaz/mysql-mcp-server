package io.github.culinablaz.mysqlmcp.sql;

import java.util.Set;

/**
 * What the policy found out about one statement.
 *
 * @param kind the statement type
 * @param sql the statement to send to MySQL: the input up to its last token, without a trailing
 *     semicolon or trailing comments
 * @param tables tables and views the statement reads or changes, or {@code null} when they could
 *     not be determined (some SHOW forms)
 * @param targets tables the statement writes to or changes the definition of (empty for reads)
 * @param identifiers every identifier-like word in the statement, lower-cased
 * @param dropsData DROP, TRUNCATE, or an ALTER TABLE that drops or discards something
 * @param inner for EXPLAIN, the explained statement
 * @param analyze for EXPLAIN, whether it is EXPLAIN ANALYZE (which runs the statement)
 * @param cteNames names the statement defines with {@code WITH name AS (...)}, lower-cased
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
        Set<String> cteNames) {

    public Classification {
        cteNames = cteNames == null ? Set.of() : Set.copyOf(cteNames);
    }

    public Classification(StatementKind kind, String sql, Set<TableRef> tables, Set<TableRef> targets,
            Set<String> identifiers, boolean dropsData, Classification inner, boolean analyze) {
        this(kind, sql, tables, targets, identifiers, dropsData, inner, analyze, Set.of());
    }

    /** Label for messages and the audit log, such as {@code SELECT} or {@code EXPLAIN SELECT}. */
    public String label() {
        if (kind == StatementKind.EXPLAIN && inner != null) {
            return (analyze ? "EXPLAIN ANALYZE " : "EXPLAIN ") + inner.label();
        }
        return kind.label();
    }
}
