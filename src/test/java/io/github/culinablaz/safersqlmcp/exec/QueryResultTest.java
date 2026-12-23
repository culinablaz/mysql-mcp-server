package io.github.culinablaz.safersqlmcp.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class QueryResultTest {

    @Test
    void masksAreExplained() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("name", "VARCHAR"),
                new ColumnInfo("email", "VARCHAR", true)), List.of(List.of("Ana", "***")), false, null, 3);
        assertThat(result.maskedColumns()).containsExactly("email");
        assertThat(result.toStructured().get("note").toString())
                .contains("maskColumns: email").contains("only the user can change");
    }

    @Test
    void noNoteWithoutMaskedColumns() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("name", "VARCHAR")), List.of(List.of("Ana")),
                false, null, 3);
        assertThat(result.maskNote()).isNull();
        assertThat(result.toStructured()).doesNotContainKey("note");
    }

    @Test
    void cutTextComesWithTheWayToReadTheRest() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("slug", "VARCHAR"),
                new ColumnInfo("body", "TEXT", false, 1000)), List.of(List.of("returns", "x…[cut 2812 chars]")),
                false, null, 3);
        String note = result.cutNote();
        assertThat(note).contains("over 1000 characters was cut (body)")
                .contains("SUBSTRING(body, 1001, 1000), SUBSTRING(body, 2001, 1000)");
        assertThat(result.toStructured().get("note")).isEqualTo(note);
    }

    @Test
    void cutExpressionsGetAPlaceholderAndNotesCombine() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("email", "VARCHAR", true),
                new ColumnInfo("SUBSTRING(body, 1, 2000)", "TEXT", false, 1000)), List.of(List.of("***", "x")),
                false, null, 3);
        assertThat(result.cutNote()).contains("SUBSTRING(<column>, 1001, 1000)");
        assertThat(result.notes()).hasSize(2);
        assertThat(result.toStructured().get("note").toString()).contains("maskColumns: email").contains("was cut");
    }

    @Test
    void truncationSaysWhichLimitCutTheRows() {
        QueryResult rows = new QueryResult(List.of(new ColumnInfo("id", "INT")), List.of(List.of(1)), true, "rows", 3);
        assertThat(rows.toStructured().get("note").toString()).contains("row limit").contains("Add LIMIT");
        QueryResult size = new QueryResult(List.of(new ColumnInfo("id", "INT")), List.of(List.of(1)), true, "size", 3);
        assertThat(size.toStructured().get("note").toString()).contains("response size limit");
    }

    @Test
    void readerMarksCutColumnsButNotMaskedOnes() {
        ResultReader reader = new ResultReader(10, 5, 10_000, List.of());
        assertThat(reader.cut("abcdefgh")).isEqualTo("abcde…[cut 3 chars]");
        assertThat(reader.cut("abc")).isEqualTo("abc");
    }
}
