package io.github.culinablaz.safersqlmcp.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The before/after text the user and the agent read. */
class ChangePreviewTest {

    @Test
    void anUpdateShowsOldAndNewValuesInTheColumnsThatChange() {
        ChangePreview p = new ChangePreview("update", List.of("id", "name", "price"), List.of("id"),
                List.of(List.of(17, "Lamp", "12.50"), List.of(18, "Desk", "99.00")),
                List.of(List.of(17, "Lamp", "15.00"), List.of(18, "Desk", "99.00")), 3, null);
        assertThat(p.toText()).isEqualTo("""
                Rows it would change:
                id = 17, name = Lamp, price = 12.50 → 15.00.
                id = 18, name = Desk, price = 99.00.
                … and 3 more rows.""");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) p.toMap().get("rows");
        assertThat(rows.get(0)).isEqualTo(Map.of("before", List.of(17, "Lamp", "12.50"),
                "after", List.of(17, "Lamp", "15.00")));
    }

    @Test
    void deletesInsertsNullsAndLongValues() {
        ChangePreview delete = new ChangePreview("delete", List.of("id", "note"), List.of("id"),
                List.of(Arrays.asList(5, null)), null, 0, null);
        assertThat(delete.toText()).isEqualTo("Rows it would delete:\nid = 5, note = NULL.");

        ChangePreview insert = new ChangePreview("insert", List.of("id", "note"), List.of("id"), null,
                List.of(List.of(9, "x".repeat(60) + "\nnext")), 0, "Masked columns (card) show *** and are not compared.");
        assertThat(insert.toText()).isEqualTo("Rows it would add:\nid = 9, note = " + "x".repeat(39) + "….\n"
                + "Masked columns (card) show *** and are not compared.");
    }

    /** A change deep inside a long value must be in the part that is shown. */
    @Test
    void longValuesAreCutAroundTheirFirstDifference() {
        String start = "a".repeat(500);
        List<List<Object>> before = List.of(new ArrayList<>(Arrays.asList(1, start + "OLD" + "z".repeat(500), start, null)));
        List<List<Object>> after = List.of(new ArrayList<>(Arrays.asList(1, start + "NEW" + "z".repeat(500), start, start)));

        PreviewCapture.shorten(before, after, 200);

        assertThat(before.get(0).get(1).toString()).hasSize(202).startsWith("…aaa").contains("aOLDz").endsWith("z…");
        assertThat(after.get(0).get(1).toString()).hasSize(202).contains("aNEWz");
        assertThat(before.get(0).get(2)).isEqualTo("a".repeat(200) + "…").isEqualTo(after.get(0).get(2));
        assertThat(before.get(0).get(0)).isEqualTo(1);
        assertThat(before.get(0).get(3)).isNull();
        assertThat(after.get(0).get(3)).isEqualTo("a".repeat(200) + "…");

        List<List<Object>> longer = List.of(new ArrayList<>(List.of(start + "😀x")));
        List<List<Object>> shorter = List.of(new ArrayList<>(List.of(start)));
        PreviewCapture.shorten(longer, shorter, 100);
        assertThat(longer.get(0).get(0).toString()).endsWith("a😀x");
        assertThat(shorter.get(0).get(0).toString()).startsWith("…").endsWith("a").doesNotContain("x");
    }

    @Test
    void otherStatementsOnlyCarryANote() {
        ChangePreview p = ChangePreview.other("No row preview for this kind of statement.");
        assertThat(p.toText()).isEqualTo("No row preview for this kind of statement.");
        assertThat(p.toMap()).containsEntry("kind", "other").containsEntry("rows", List.of());
    }
}
