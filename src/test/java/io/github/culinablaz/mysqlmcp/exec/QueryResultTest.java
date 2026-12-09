package io.github.culinablaz.mysqlmcp.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class QueryResultTest {

    @Test
    void masksAreExplainedInBothForms() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("name", "VARCHAR"),
                new ColumnInfo("email", "VARCHAR", true)), List.of(List.of("Ana", "***")), false, null, 3);
        assertThat(result.maskedColumns()).containsExactly("email");
        assertThat(result.toStructured().get("note").toString())
                .contains("maskColumns: email").contains("only the user can change");
        assertThat(TextTable.render(result)).endsWith(result.maskNote());
    }

    @Test
    void noNoteWithoutMaskedColumns() {
        QueryResult result = new QueryResult(List.of(new ColumnInfo("name", "VARCHAR")), List.of(List.of("Ana")),
                false, null, 3);
        assertThat(result.maskNote()).isNull();
        assertThat(result.toStructured()).doesNotContainKey("note");
        assertThat(TextTable.render(result)).doesNotContain("maskColumns");
    }
}
