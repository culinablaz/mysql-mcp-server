package io.github.culinablaz.safersqlmcp.approval;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the setup page needs to put a {@link SetupHost.Change} into words, beyond its text. Every part may be missing:
 * the page then says less, and always shows the statement itself.
 *
 * @param verb for a write: {@code insert}, {@code update}, {@code delete}, {@code replace}, {@code upsert} (an INSERT
 *     that also changes rows that exist) or {@code call}
 * @param tables the tables it changes, with their schema where known
 * @param cascades rows it changes in other tables through foreign keys: {@code table}, {@code effect} and
 *     {@code rows}, which is {@code null} when they could not be counted
 * @param summary for a schema change, what it does in a few words ("Drop column shipped_at from orders")
 * @param button for a schema change, the same for the button that runs it ("Drop the column")
 * @param facts for a schema change, what it adds or removes: pairs of a label and a text
 * @param reads for a slow read, the steps of its plan
 */
public record ChangeDetails(String verb, List<String> tables, List<Map<String, Object>> cascades, String summary,
        String button, List<List<String>> facts, List<Map<String, Object>> reads) {

    public static final ChangeDetails NONE = new ChangeDetails(null, List.of(), List.of(), null, null, List.of(),
            List.of());

    /** Names come from the statement and the database, so they get the same treatment as the statement's text. */
    public ChangeDetails {
        tables = tables.stream().map(TextDirection::visible).toList();
        cascades = cascades.stream().map(ChangeDetails::visible).toList();
        summary = TextDirection.visible(summary);
        facts = facts.stream().map(f -> f.stream().map(TextDirection::visible).toList()).toList();
        reads = reads.stream().map(ChangeDetails::visible).toList();
    }

    public static ChangeDetails write(String verb, List<String> tables, List<Map<String, Object>> cascades) {
        return new ChangeDetails(verb, tables, cascades, null, null, List.of(), List.of());
    }

    public static ChangeDetails schema(List<String> tables, String summary, String button, List<List<String>> facts) {
        return new ChangeDetails(null, tables, List.of(), summary, button, facts, List.of());
    }

    public static ChangeDetails read(List<Map<String, Object>> reads) {
        return new ChangeDetails(null, List.of(), List.of(), null, null, List.of(), reads);
    }

    private static Map<String, Object> visible(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<>(map);
        out.replaceAll((k, v) -> v instanceof String s ? TextDirection.visible(s) : v);
        return out;
    }

    /** For the page's API. */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verb", verb);
        out.put("tables", tables);
        out.put("cascades", cascades);
        out.put("summary", summary);
        out.put("button", button);
        out.put("facts", facts);
        out.put("reads", reads);
        return out;
    }
}
