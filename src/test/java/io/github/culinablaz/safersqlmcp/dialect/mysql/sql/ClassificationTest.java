package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;

class ClassificationTest {

    private final StatementClassifier classifier = new StatementClassifier();

    @Test
    void unknownTablesMustBeAskedForNotReadAsNone() throws Exception {
        Classification c = classifier.classify("SHOW PROCESSLIST");
        assertThat(c.tablesKnown()).isFalse();
        assertThatThrownBy(c::tables).isInstanceOf(IllegalStateException.class);

        Classification select = classifier.classify("SELECT * FROM app.orders");
        assertThat(select.tablesKnown()).isTrue();
        assertThat(select.tables()).containsExactly(Names.parse("app.orders"));
    }

    @Test
    void explainNamesWhatItExplains() throws Exception {
        Classification c = classifier.classify("EXPLAIN SELECT * FROM app.orders");
        assertThat(c.tables()).containsExactly(Names.parse("app.orders"));
        assertThat(classifier.classify("EXPLAIN SELECT 1").tables()).isEmpty();
    }

    /** A write's targets are tables, never aliases: the engine and system schema checks look them up by name. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DELETE FROM a WHERE id = 1                                         | a
            DELETE FROM a AS x WHERE id IN (SELECT id FROM b JOIN c USING (id)) | a
            DELETE x FROM a AS x WHERE x.id = 1                                | a
            DELETE X FROM a x JOIN b ON b.id = x.id                            | a
            DELETE `x` FROM db.a `x` JOIN b USING (id)                         | db.a
            DELETE b FROM a AS b JOIN b AS c ON b.id = c.id                    | a
            DELETE x, y FROM a x JOIN b y ON x.id = y.id JOIN c ON c.id = x.id | a, b
            DELETE a FROM db.a WHERE a.id = 1                                  | db.a
            UPDATE a x JOIN b y ON x.id = y.id SET x.v = 1                     | a, b
            UPDATE a JOIN (b) ON a.id = b.id SET b.v = 1                       | a, b
            UPDATE a JOIN (b JOIN c ON b.id = c.id) ON a.id = b.id SET c.v = 1 | a, b, c
            UPDATE a JOIN (SELECT id FROM b) d ON a.id = d.id SET a.v = 1      | a
            """)
    void targetsAreTheTablesBehindTheAliases(String sql, String expected) throws Exception {
        assertThat(classifier.classify(sql).targets())
                .containsExactlyInAnyOrder(Arrays.stream(expected.split(", ")).map(Names::parse).toArray(TableRef[]::new));
    }

    /** A target that cannot be told apart makes every table one, or the statement is refused. */
    @ParameterizedTest
    @ValueSource(strings = {
        "DELETE FROM x USING a AS x JOIN b ON b.id = x.id",
        "DELETE x FROM (a AS x JOIN b ON b.id = x.id)",
        "DELETE nobody FROM a AS x JOIN b ON b.id = x.id",
    })
    void unclearTargetsCountEveryTable(String sql) {
        Classification c;
        try {
            c = classifier.classify(sql);
        } catch (SqlRejectedException e) {
            return;
        }
        assertThat(c.targets()).as(sql).contains(Names.parse("a"));
    }

    @Test
    void aViewsTablesComeFromItsDefinition() {
        assertThat(MySqlEngine.viewTables("select `v`.`id` AS `id` from (`app`.`a` `v` join `app`.`b` on((`v`.`id` = "
                + "`app`.`b`.`id`))) where exists(select 1 from `other`.`c`)"))
                .containsExactlyInAnyOrder(Names.parse("app.a"), Names.parse("app.b"), Names.parse("other.c"));
        assertThat(MySqlEngine.viewTables("")).isEmpty();
    }
}
