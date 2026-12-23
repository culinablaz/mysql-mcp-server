package io.github.culinablaz.safersqlmcp.dialect;

/**
 * The statement that shows a plan, and the format the plan comes back in.
 *
 * @param sql the EXPLAIN (or ANALYZE) statement to run
 * @param format the format of its output, as {@code explain_query} reports it ({@code tree}, {@code json},
 *     {@code traditional})
 */
public record Explain(String sql, String format) {
}
