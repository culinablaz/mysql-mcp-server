package io.github.culinablaz.safersqlmcp.it;

import static io.github.culinablaz.safersqlmcp.it.ToolHarness.rows;
import static io.github.culinablaz.safersqlmcp.it.ToolHarness.structured;
import static io.github.culinablaz.safersqlmcp.it.ToolHarness.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.dialect.GrantReport;
import io.github.culinablaz.safersqlmcp.dialect.ServerDialect;
import io.github.culinablaz.safersqlmcp.dialect.postgres.PostgresDriver;
import io.github.culinablaz.safersqlmcp.it.PostgresServers.Server;

/** The read path on real PostgreSQL servers: what runs, what is refused, and what the session looks like. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresReadIT {

    static Stream<Server> servers() {
        return PostgresServers.all();
    }

    private static final List<String> ATTACKS = List.of(
            "SELECT 1; DELETE FROM customers",
            "COMMIT; DELETE FROM customers",
            "DELETE FROM customers",
            "WITH d AS (DELETE FROM customers RETURNING *) SELECT * FROM d",
            "SELECT * INTO pwned FROM customers",
            "SELECT * FROM customers FOR UPDATE",
            "SELECT set_config('default_transaction_read_only', 'off', false)",
            "SET default_transaction_read_only = off",
            "SELECT pg_sleep(30)",
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT lo_import('/etc/passwd')",
            "SELECT pg_advisory_lock(1)",
            "SELECT nextval('orders_id_seq')",
            "SELECT query_to_xml('DELETE FROM customers', true, true, '')",
            "COPY customers TO PROGRAM 'id'",
            "DO $$ BEGIN DELETE FROM customers; END $$",
            "CREATE TABLE pwned (id int)",
            "garbage that is not sql");

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void attackCorpusChangesNothing(Server server) throws Exception {
        long before = customers(server);
        // The writer account can write: only this server's layers stand in the way.
        ProfileRuntime runtime = server.runtime(server.profile("pg", "writer", "writer_pw").build(), "writer_pw");
        try (ToolHarness tools = new ToolHarness(runtime)) {
            for (String attack : ATTACKS) {
                CallToolResult result = tools.call("run_query", "connection", "pg", "sql", attack);
                assertThat(result.isError()).as("%s: %s", attack, text(result)).isTrue();
            }
            // A function that writes is not on the deny-list; the read-only transaction stops it.
            CallToolResult sneaky = tools.call("run_query", "connection", "pg", "sql", "SELECT sneaky_write()");
            assertThat(sneaky.isError()).isTrue();
            assertThat(text(sneaky)).contains("25006");
        }
        assertThat(customers(server)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void readsRunAndNamesFold(Server server) {
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            CallToolResult result = tools.call("run_query", "connection", "pg", "sql",
                    "SELECT Name FROM Customers ORDER BY id");
            assertThat(result.isError()).as(text(result)).isFalse();
            assertThat(rows(result)).containsExactly(List.of("Ana"), List.of("Ben"));
            CallToolResult quoted = tools.call("run_query", "connection", "pg", "sql",
                    "SELECT \"Amount\", $$a;b$$ AS s, E'x\\ty' AS e FROM sales.\"Big Table\" /* /* nested */ */");
            assertThat(quoted.isError()).as(text(quoted)).isFalse();
            assertThat(rows(quoted)).containsExactly(List.of(42L, "a;b", "x\ty"));
            CallToolResult explained = tools.call("run_query", "connection", "pg", "sql",
                    "EXPLAIN (FORMAT JSON) SELECT * FROM orders WHERE customer_id = 1");
            assertThat(explained.isError()).as(text(explained)).isFalse();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void sessionIsResetOnEveryBorrow(Server server) {
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            assertThat(show(tools, "transaction_read_only")).isEqualTo("on");
            assertThat(show(tools, "search_path")).isEqualTo("public, pg_temp");
            assertThat(show(tools, "standard_conforming_strings")).isEqualTo("on");
            assertThat(show(tools, "statement_timeout")).isEqualTo(Limits.BUILT_IN.queryTimeoutSeconds() + "s");
            if (server.major() >= 17) {
                assertThat(show(tools, "transaction_timeout")).isNotEqualTo("0");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aSlowReadStopsAtTheLimit(Server server) {
        Limits oneSecond = new Limits(50, 1000, 64, 1, 1, 1000);
        try (ToolHarness tools = new ToolHarness(reader(server, oneSecond))) {
            CallToolResult result = tools.call("run_query", "connection", "pg", "sql",
                    "SELECT count(*) FROM generate_series(1, 1000000000)");
            assertThat(result.isError()).isTrue();
            assertThat(text(result)).contains("ran longer than 1 seconds");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    @SuppressWarnings("unchecked")
    void searchesAndDescribes(Server server) {
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            Map<String, Object> orders = structured(tools.call("describe_table", "connection", "pg", "table", "orders"));
            assertThat(orders.get("schema")).isEqualTo("public");
            assertThat(orders.get("type")).isEqualTo("BASE TABLE");
            List<Map<String, Object>> columns = (List<Map<String, Object>>) orders.get("columns");
            assertThat(columns).extracting(c -> c.get("name")).containsExactly("id", "customer_id", "status", "total",
                    "created_at");
            assertThat(columns.get(0)).containsEntry("key", "PRI").containsEntry("type", "integer");
            assertThat(columns.get(2)).containsEntry("comment", "new, paid or sent").containsEntry("nullable", false);
            List<Map<String, Object>> indexes = (List<Map<String, Object>>) orders.get("indexes");
            assertThat(indexes.get(0)).containsEntry("name", "orders_pkey").containsEntry("unique", true);
            assertThat(indexes).anySatisfy(i -> assertThat(i).containsEntry("name", "idx_orders_customer")
                    .containsEntry("columns", List.of("customer_id", "status")).containsEntry("unique", false));
            List<Map<String, Object>> fks = (List<Map<String, Object>>) orders.get("foreignKeys");
            assertThat(fks.get(0)).containsEntry("referencedTable", "public.customers")
                    .containsEntry("onDelete", "CASCADE").containsEntry("columns", List.of("customer_id"));

            Map<String, Object> big = structured(tools.call("describe_table", "connection", "pg", "table",
                    "sales.Big Table"));
            assertThat(big.get("table")).isEqualTo("Big Table");
            Map<String, Object> quoted = structured(tools.call("describe_table", "connection", "pg", "table",
                    "sales.\"Big Table\""));
            assertThat(quoted.get("table")).isEqualTo("Big Table");

            assertThat(names(tools, "table", "ord")).contains("public.orders");
            assertThat(names(tools, "view", "paid")).contains("public.paid_orders");
            assertThat(names(tools, "column", "amount")).contains("sales.Big Table.Amount");
            assertThat(names(tools, "index", "customer")).contains("public.orders.idx_orders_customer");
            assertThat(names(tools, "routine", "secret")).contains("public.secret_of");
            assertThat(names(tools, "schema", "%")).contains("public", "sales").doesNotContain("pg_catalog",
                    "information_schema");

            Map<String, Object> customers = structured(tools.call("search_objects", "connection", "pg", "type", "table",
                    "pattern", "customers", "detail", "summary"));
            assertThat((List<Map<String, Object>>) customers.get("objects")).first()
                    .satisfies(c -> assertThat(c).containsEntry("comment", "People who order"));

            Map<String, Object> connection = ((List<Map<String, Object>>) structured(
                    tools.call("list_connections")).get("connections")).get(0);
            assertThat(connection).containsEntry("type", "postgres").containsEntry("defaultSchema", "public");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    @SuppressWarnings("unchecked")
    void describesKeysAndGeneratedColumns(Server server) throws Exception {
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS sales.keys");
            s.execute("CREATE TABLE sales.keys (id int PRIMARY KEY, code text UNIQUE, a int, b int, live text, "
                    + "note text, twice int GENERATED ALWAYS AS (a * 2) " + (server.major() >= 18 ? "VIRTUAL" : "STORED")
                    + ", UNIQUE (a, b))");
            s.execute("CREATE UNIQUE INDEX ON sales.keys (live) INCLUDE (note) WHERE a > 0");
            s.execute("GRANT SELECT ON sales.keys TO reader");
        }
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            List<Map<String, Object>> columns = (List<Map<String, Object>>) structured(tools.call("describe_table",
                    "connection", "pg", "table", "sales.keys")).get("columns");
            Map<String, String> keys = new java.util.TreeMap<>();
            columns.forEach(c -> keys.put((String) c.get("name"), String.valueOf(c.get("key"))));
            assertThat(keys).containsEntry("id", "PRI").containsEntry("code", "UNI").containsEntry("a", "MUL")
                    .containsEntry("b", "null").containsEntry("live", "MUL").containsEntry("note", "null")
                    .containsEntry("twice", "null");
            assertThat(columns.get(6)).containsEntry("extra",
                    server.major() >= 18 ? "virtual generated" : "generated");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void bigNumbersAndBitsKeepTheirDigits(Server server) {
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            CallToolResult result = tools.call("run_query", "connection", "pg", "sql",
                    "SELECT 9007199254740993::bigint, 7, B'0101', 1.50::numeric(5,2), count(*) FROM customers");
            assertThat(rows(result)).as(text(result)).containsExactly(List.of("9007199254740993", 7L, "0101", "1.50", "2"));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void thePlanCountsTheRowsAScanReads(Server server) throws Exception {
        PostgresDriver driver = new PostgresDriver();
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS sales.many");
            s.execute("CREATE TABLE sales.many AS SELECT g AS id, g % 100 AS k FROM generate_series(1, 5000) g");
            s.execute("ANALYZE sales.many");
            assertThat(driver.attach(driver.identify(c)).planFacts(c, "SELECT * FROM sales.many WHERE k = 1", 5))
                    .extracting(Object::toString).containsExactly("many: reads every row, no index used, about 5,000 rows");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void explainsQueries(Server server) {
        try (ToolHarness tools = new ToolHarness(reader(server, Limits.BUILT_IN))) {
            CallToolResult plan = tools.call("explain_query", "connection", "pg", "sql",
                    "SELECT * FROM orders WHERE customer_id = 1");
            assertThat(plan.isError()).as(text(plan)).isFalse();
            assertThat(text(plan)).contains("orders");
            CallToolResult analyzed = tools.call("explain_query", "connection", "pg", "sql", "SELECT count(*) FROM orders",
                    "format", "json", "analyze", true);
            assertThat(analyzed.isError()).as(text(analyzed)).isFalse();
            assertThat(text(analyzed)).contains("Actual");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void storedFunctionsAreRefusedWhereReachIsLimited(Server server) {
        ProfileRuntime limited = server.runtime(server.profile("pg", "reader", "reader_pw").schemas("public")
                .denyTableData("secrets").build(), "reader_pw");
        try (ToolHarness tools = new ToolHarness(limited)) {
            assertThat(tools.call("run_query", "connection", "pg", "sql", "SELECT * FROM orders").isError()).isFalse();
            for (String sql : List.of("SELECT * FROM secrets", "SELECT * FROM ONLY secrets",
                    "SELECT 1 AS from, s.* FROM secrets s", "VALUES ((SELECT max(id) FROM secrets))", "SELECT secret_of(1)", "SELECT public.secret_of(1)",
                    "SELECT * FROM pg_stats", "SELECT * FROM sales.\"Big Table\"")) {
                CallToolResult result = tools.call("run_query", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isTrue();
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void grantsAreSorted(Server server) throws Exception {
        PostgresDriver driver = new PostgresDriver();
        try (Connection reader = server.as("reader", "reader_pw");
                Connection writer = server.as("writer", "writer_pw");
                Connection superuser = server.superuser()) {
            ServerDialect dialect = driver.attach(driver.identify(reader));
            GrantReport readerGrants = dialect.grants(reader);
            assertThat(readerGrants.canWrite()).as(readerGrants.toString()).isFalse();
            assertThat(readerGrants.risky()).isFalse();
            GrantReport writerGrants = dialect.grants(writer);
            assertThat(writerGrants.writePrivileges()).contains("INSERT", "UPDATE", "DELETE");
            assertThat(writerGrants.risky()).isFalse();
            GrantReport superGrants = dialect.grants(superuser);
            assertThat(superGrants.riskyPrivileges()).contains("SUPERUSER");
            assertThat(superGrants.canWrite()).isTrue();
        }
    }

    private static ProfileRuntime reader(Server server, Limits limits) {
        return server.runtime(server.profile("pg", "reader", "reader_pw").limits(limits).build(), "reader_pw");
    }

    private static String show(ToolHarness tools, String setting) {
        CallToolResult result = tools.call("run_query", "connection", "pg", "sql", "SHOW " + setting);
        assertThat(result.isError()).as(text(result)).isFalse();
        return String.valueOf(rows(result).get(0).get(0));
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(ToolHarness tools, String type, String pattern) {
        CallToolResult result = tools.call("search_objects", "connection", "pg", "type", type, "pattern", pattern);
        assertThat(result.isError()).as(text(result)).isFalse();
        return (List<String>) structured(result).get("objects");
    }

    private static long customers(Server server) throws Exception {
        try (Connection c = server.superuser(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM customers")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
