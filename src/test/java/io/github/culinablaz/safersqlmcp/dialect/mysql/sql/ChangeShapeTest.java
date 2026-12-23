package io.github.culinablaz.safersqlmcp.dialect.mysql.sql;

import java.util.Map;
import java.util.List;
import java.util.Arrays;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.culinablaz.safersqlmcp.sql.ChangeShape;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;


/** The SELECT that shows which rows a write would touch, cut from the write's own text. */
class ChangeShapeTest {

    private final StatementClassifier classifier = new StatementClassifier();

    private ChangeShape shape(String sql) throws SqlRejectedException {
        return ChangeShapes.of(classifier.classify(sql));
    }

    @Test
    void anInsertsRowsKeepOnlyPlainLiterals() throws Exception {
        assertThat(shape("INSERT INTO t (id, `Name`, n) VALUES (1, 'a,(b', -2), (NOW(), \"c\", 1 + 1)").values())
                .isEqualTo(new ChangeShape.Values(List.of("id", "Name", "n"),
                        List.of(List.of("1", "'a,(b'", "-2"), Arrays.asList(null, "\"c\"", null))));
        assertThat(shape("INSERT t VALUES (1, NULL)").values())
                .isEqualTo(new ChangeShape.Values(List.of(), List.of(Arrays.asList("1", null))));
        assertThat(shape("INSERT INTO t (id) SELECT id FROM u").values()).isNull();
        assertThat(shape("INSERT INTO t SET id = 1").values()).isNull();
        assertThat(shape("INSERT INTO t (id) VALUES (1) ON DUPLICATE KEY UPDATE id = 2")).isEqualTo(ChangeShape.OTHER);
    }

    @Test
    void anAlterThatAddsOrDropsOneColumnIsNamed() throws Exception {
        MySqlEngine engine = new MySqlEngine();
        assertThat(engine.columnChange(engine.classify("ALTER TABLE shop.t DROP COLUMN `a b`")))
                .isEqualTo(new ColumnChange(true, "a b"));
        assertThat(engine.columnChange(engine.classify("ALTER TABLE t DROP a"))).isEqualTo(new ColumnChange(true, "a"));
        assertThat(engine.columnChange(engine.classify("ALTER TABLE t ADD COLUMN c DECIMAL(10,2) NOT NULL DEFAULT 0 AFTER b")))
                .isEqualTo(new ColumnChange(false, "c"));
        // Anything more, or anything else, is not described as a column.
        for (String sql : List.of("ALTER TABLE t DROP COLUMN a, DROP COLUMN b", "ALTER TABLE t DROP INDEX i",
                "ALTER TABLE t DROP PRIMARY KEY", "ALTER TABLE t ADD INDEX (a)",
                "ALTER TABLE t ADD UNIQUE KEY u (a)", "ALTER TABLE t MODIFY a INT", "DROP TABLE t")) {
            assertThat(engine.columnChange(engine.classify(sql))).as(sql).isNull();
        }
    }

    @Test
    void aliasesLeadToTheirTables() {
        assertThat(MySqlEngine.aliases("SELECT * FROM orders o JOIN shop.customers AS C ON c.id = o.c, items LEFT JOIN `x` y "
                + "USING (id) WHERE o.id IN (SELECT i.id FROM other i) LIMIT 1")).isEqualTo(Map.of(
                        "o", new TableRef(null, "orders"), "c", new TableRef("shop", "customers"),
                        "y", new TableRef(null, "x"), "i", new TableRef(null, "other")));
        assertThat(MySqlEngine.aliases("SELECT 1 FROM a t WHERE EXISTS (SELECT 1 FROM b t)")).isEmpty();
        assertThat(MySqlEngine.aliases("SELECT 1 FROM a WHERE id = 1")).isEmpty();
    }

    @Test
    void updateKeepsItsTableAndCondition() throws Exception {
        ChangeShape s = shape("UPDATE products SET price = 15 WHERE id = 17");
        assertThat(s.kind()).isEqualTo(ChangeShape.Kind.UPDATE);
        assertThat(s.target().name()).isEqualTo("products");
        assertThat(s.rowsSql()).isEqualTo("SELECT * FROM products WHERE id = 17");
    }

    @Test
    void updateWithModifiersAliasSubqueriesOrderAndLimit() throws Exception {
        assertThat(shape("UPDATE LOW_PRIORITY IGNORE app.products AS p SET p.price = p.price * 2, p.note = 'x WHERE y' "
                + "WHERE p.id IN (SELECT id FROM app.sale WHERE kind = 'a' ORDER BY id LIMIT 3) ORDER BY p.id LIMIT 5")
                .rowsSql()).isEqualTo("SELECT * FROM app.products AS p WHERE p.id IN (SELECT id FROM app.sale WHERE "
                        + "kind = 'a' ORDER BY id LIMIT 3) ORDER BY p.id LIMIT 5");
    }

    @Test
    void aWhereInsideTheSetClauseIsNotTheStatementsWhere() throws Exception {
        assertThat(shape("UPDATE t SET a = (SELECT MAX(b) FROM u WHERE u.c = 1) LIMIT 10").rowsSql())
                .isEqualTo("SELECT * FROM t LIMIT 10");
    }

    @Test
    void commentsAndTheWithClauseStay() throws Exception {
        assertThat(shape("WITH x AS (SELECT 1 AS id) UPDATE t /* why */ SET a = 1 WHERE id IN (SELECT id FROM x)")
                .rowsSql()).isEqualTo("WITH x AS (SELECT 1 AS id) SELECT * FROM t WHERE id IN (SELECT id FROM x)");
        assertThat(shape("UPDATE t SET a = 1 WHERE id = 1 -- first\n AND b = 2").rowsSql())
                .isEqualTo("SELECT * FROM t WHERE id = 1 -- first\n AND b = 2");
    }

    @Test
    void deleteForms() throws Exception {
        assertThat(shape("DELETE FROM orders WHERE id = 5").rowsSql()).isEqualTo("SELECT * FROM orders WHERE id = 5");
        assertThat(shape("DELETE QUICK IGNORE FROM app.orders o WHERE o.id < 10 ORDER BY o.id LIMIT 3").rowsSql())
                .isEqualTo("SELECT * FROM app.orders o WHERE o.id < 10 ORDER BY o.id LIMIT 3");
        assertThat(shape("DELETE FROM orders LIMIT 2").rowsSql()).isEqualTo("SELECT * FROM orders LIMIT 2");
        assertThat(shape("DELETE FROM orders WHERE id = 5").kind()).isEqualTo(ChangeShape.Kind.DELETE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE orders o JOIN customers c ON c.id = o.customer_id SET o.note = c.name WHERE o.id = 1",
        "UPDATE orders o STRAIGHT_JOIN customers c ON c.id = o.customer_id SET o.note = 'x' WHERE o.id = 1",
        "DELETE o FROM orders o JOIN customers c ON c.id = o.customer_id WHERE c.id = 1",
        "DELETE FROM o USING orders o, customers c WHERE c.id = o.customer_id AND c.id = 1",
        "REPLACE INTO orders (id, note) VALUES (1, 'x')",
        "INSERT INTO orders (id, note) VALUES (1, 'x') ON DUPLICATE KEY UPDATE note = 'y'",
    })
    void formsWithoutARowPreview(String sql) throws Exception {
        ChangeShape s = shape(sql);
        assertThat(s.kind()).as(sql).isEqualTo(ChangeShape.Kind.OTHER);
        assertThat(s.rowsSql()).isNull();
    }

    @Test
    void insertsAreFoundByTheirNewKeys() throws Exception {
        assertThat(shape("INSERT INTO orders (note) VALUES ('ON DUPLICATE KEY')").kind()).isEqualTo(ChangeShape.Kind.INSERT);
        assertThat(shape("INSERT INTO orders (note) SELECT name FROM customers WHERE id < 3").kind())
                .isEqualTo(ChangeShape.Kind.INSERT);
    }

    /** Only these get a second try with sql_safe_updates off; a missing or plain condition stays refused. */
    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE t SET a = 1 WHERE id IN (SELECT id FROM u)",
        "DELETE FROM t WHERE id IN (SELECT id FROM (SELECT id FROM t WHERE b = 2) x)",
        "UPDATE t JOIN u ON u.id = t.id SET t.a = 1 WHERE t.id = (SELECT MAX(id) FROM v)",
        "WITH x AS (SELECT id FROM u) UPDATE t SET a = 1 WHERE id IN (SELECT id FROM x)",
        "DELETE FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.id = t.id) AND b > 0",
    })
    void whereWithASubquery(String sql) throws Exception {
        assertThat(ChangeShapes.whereHasSubquery(classifier.classify(sql))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE t SET a = 1",
        "UPDATE t SET a = (SELECT MAX(b) FROM u)",
        "UPDATE t SET a = (SELECT MAX(b) FROM u WHERE u.c = 1)",
        "DELETE FROM t WHERE b > 0",
        "WITH x AS (SELECT id FROM u WHERE id > 1) DELETE FROM t",
        "INSERT INTO t SELECT * FROM u WHERE id IN (SELECT id FROM v)",
    })
    void noWhereOrNoSubquery(String sql) throws Exception {
        assertThat(ChangeShapes.whereHasSubquery(classifier.classify(sql))).isFalse();
    }

    @Test
    void namesTheColumnsAnUpdateSets() throws Exception {
        assertThat(setColumns("UPDATE t x SET x.Id = 5, `name` = IF(a = 1, 'b', 'c'), n = n + 1 WHERE z = 1"))
                .containsExactlyInAnyOrder("id", "name", "n");
        assertThat(setColumns("UPDATE t SET a = b = 1 ORDER BY c LIMIT 1")).containsExactly("a");
        assertThat(setColumns("DELETE FROM t WHERE a = 1")).isEmpty();
    }

    private static Set<String> setColumns(String sql) throws SqlRejectedException {
        return ChangeShapes.setColumns(new StatementClassifier().classify(sql));
    }

    /** Text direction characters are data in a string, and only there. */
    @Test
    void stringsMayHoldTextDirectionCharacters() throws Exception {
        assertThat(new StatementClassifier().classify("INSERT INTO t VALUES ('\u200Fabc')").kind())
                .isEqualTo(StatementKind.INSERT);
    }
}
