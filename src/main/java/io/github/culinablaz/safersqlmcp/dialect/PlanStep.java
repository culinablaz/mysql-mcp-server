package io.github.culinablaz.safersqlmcp.dialect;

import java.text.NumberFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * One table a query's plan reads.
 *
 * @param table the table's name, or the plan's own name for something that is no table, such as {@code <derived2>}
 * @param alias what the query calls it, or {@code null} when that is the table's name
 * @param how how it is read, in words
 * @param rows about how many rows
 */
public record PlanStep(String table, String alias, String how, long rows) {

    /** For the setup page. */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table);
        out.put("alias", alias);
        out.put("how", how);
        out.put("rows", rows);
        return out;
    }

    /** "orders (o): reads every row, no index used, about 19,400,000 rows". */
    @Override
    public String toString() {
        return table + (alias == null ? "" : " (" + alias + ")") + ": " + how + ", about "
                + NumberFormat.getIntegerInstance(Locale.ROOT).format(rows) + " rows";
    }
}
