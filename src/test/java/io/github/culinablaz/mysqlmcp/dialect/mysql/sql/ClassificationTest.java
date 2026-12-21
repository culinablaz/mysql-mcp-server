package io.github.culinablaz.mysqlmcp.dialect.mysql.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.mysqlmcp.sql.Classification;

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
}
