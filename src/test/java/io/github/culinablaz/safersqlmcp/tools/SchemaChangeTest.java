package io.github.culinablaz.safersqlmcp.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.dialect.mysql.sql.MySqlEngine;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;

/** The words a schema change is approved by. */
class SchemaChangeTest {

    private static final SchemaChange.Table ORDERS = new SchemaChange.Table("shop", "orders", true, 3000L);
    private static final SchemaChange.Table NEW = new SchemaChange.Table("shop", "orders", false, null);

    private static ChangeDetails describe(String sql, String columnType, SchemaChange.Table... tables)
            throws SqlRejectedException {
        MySqlEngine engine = new MySqlEngine();
        Classification c = engine.classify(sql);
        return SchemaChange.describe(c, Arrays.asList(tables), engine.columnChange(c), columnType);
    }

    @Test
    void whatIsLostIsSpelledOut() throws Exception {
        ChangeDetails column = describe("ALTER TABLE orders DROP COLUMN shipped_at", "datetime", ORDERS);
        assertThat(column.summary()).isEqualTo("Drop column shipped_at from orders");
        assertThat(column.button()).isEqualTo("Drop the column");
        assertThat(column.facts()).containsExactly(List.of("Removes", "the column orders.shipped_at (datetime)"),
                List.of("Deletes", "its value in about 3,000 rows"));

        ChangeDetails table = describe("DROP TABLE orders", null, ORDERS);
        assertThat(table.summary()).isEqualTo("Drop table orders");
        assertThat(table.facts()).containsExactly(List.of("Removes", "the table shop.orders"),
                List.of("Deletes", "about 3,000 rows"));
        assertThat(describe("TRUNCATE TABLE orders", null, ORDERS).facts())
                .containsExactly(List.of("Deletes", "every row in shop.orders, about 3,000 rows"));
    }

    @Test
    void additionsAndTheRest() throws Exception {
        assertThat(describe("CREATE TABLE orders (id INT)", null, NEW).facts())
                .containsExactly(List.of("Adds", "the table shop.orders"));
        assertThat(describe("CREATE TABLE IF NOT EXISTS orders (id INT)", null, ORDERS).facts())
                .containsExactly(List.of("There now", "shop.orders, about 3,000 rows"));
        ChangeDetails index = describe("CREATE INDEX i ON orders (total)", null, ORDERS);
        assertThat(index.summary()).isEqualTo("Add an index to orders");
        assertThat(index.facts()).containsExactly(List.of("Table", "shop.orders, about 3,000 rows"));
        ChangeDetails several = describe("ALTER TABLE orders DROP COLUMN a, ADD COLUMN b INT", null, ORDERS);
        assertThat(several.summary()).isEqualTo("Change the definition of orders");
        assertThat(several.facts()).containsExactly(List.of("Table", "shop.orders, about 3,000 rows"));
    }

    @Test
    void theEditorsLineKeepsItsForm() {
        assertThat(ORDERS.line()).isEqualTo("shop.orders (about 3000 rows)");
        assertThat(NEW.line()).isEqualTo("shop.orders (does not exist yet)");
        assertThat(new SchemaChange.Table(null, "x", null, null).line()).isEqualTo("x");
    }
}
