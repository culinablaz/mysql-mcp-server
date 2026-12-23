package io.github.culinablaz.safersqlmcp.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresClassifier;
import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresEngine;
import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresLexer;
import io.github.culinablaz.safersqlmcp.it.PostgresServers.Server;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.token.Token;

/**
 * Checks the PostgreSQL engine's reading of a statement against the server's own. The server is the oracle: with
 * {@code compute_query_id} on, {@code EXPLAIN (VERBOSE, FORMAT JSON)} gives the plan, which names every relation
 * the statement reads or changes and, for a write, the operation, and the query identifier, a hash of the
 * statement as the server parsed it, which leaves out comments, whitespace and the values of constants.
 *
 * <p>For each statement (reads and writes on the fixture, and probes written to trip a lexer that strays from
 * PostgreSQL's rules on comments, dollar quotes and escapes) the server must agree on:
 * <ul>
 *   <li><b>Its kind.</b> A write's plan is a ModifyTable of the same operation; a read's is not.</li>
 *   <li><b>Its tables.</b> Every relation in the plan is one the engine named (a view stands for its tables).</li>
 *   <li><b>What is code.</b> The engine's parser copy ({@link PostgresClassifier#placeholderSql}, comments removed
 *       and strings replaced) has the same query identifier as the original.</li>
 *   <li><b>What is not.</b> Mutants that only change whitespace, comments or the text inside strings keep the query
 *       identifier, and the engine accepts them as the same kind.</li>
 * </ul>
 * Statements are explained, not run, as the superuser inside a transaction that is rolled back.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresOracleIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final PostgresEngine ENGINE = new PostgresEngine();
    /** The fixture's views and the tables a plan shows for them. */
    private static final Map<String, Set<String>> VIEWS = Map.of("public.paid_orders", Set.of("public.orders"));

    static final List<String> STATEMENTS = List.of(
            // reads
            "SELECT id, name FROM customers ORDER BY id",
            "select c.name, o.total from customers c join orders o on o.customer_id = c.id where o.status = 'paid'",
            "WITH recent AS (SELECT * FROM orders WHERE total > 5) SELECT count(*) FROM recent",
            "WITH RECURSIVE t(n) AS (VALUES (1) UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT sum(n) FROM t",
            "SELECT DISTINCT ON (customer_id) customer_id, id FROM orders ORDER BY customer_id, id DESC",
            "SELECT \"Amount\" FROM sales.\"Big Table\"",
            "SELECT * FROM Sales.\"Big Table\" b WHERE b.id = 1",
            "TABLE customers",
            "VALUES (1, 'a'), (2, 'b')",
            "SELECT * FROM paid_orders",
            "SELECT id FROM orders o WHERE EXISTS (SELECT 1 FROM customers c WHERE c.id = o.customer_id)",
            "SELECT * FROM generate_series(1, 3) AS g(n)",
            "SELECT count(*) FILTER (WHERE status = 'paid') FROM orders",
            "SELECT row_number() OVER (PARTITION BY customer_id ORDER BY id) FROM orders",
            "SELECT * FROM ONLY customers WHERE id = 1",
            // table names the scan has to find on its own
            "SELECT * FROM ONLY (customers)",
            "SELECT o.id FROM customers c JOIN ONLY orders o ON o.customer_id = c.id",
            "SELECT count(*) FROM customers, ONLY orders",
            "SELECT count(*) FROM customers *, orders",
            "SELECT 1 AS from FROM customers",
            "SELECT 1 AS join, id FROM customers",
            "SELECT id join FROM customers",
            "SELECT 1 table FROM customers",
            "SELECT count(*) FROM customers set, orders",
            "SELECT count(*) FROM customers AS values, orders",
            "SELECT count(*) FROM customers straight_join JOIN orders ON true",
            "SELECT count(*) FROM (SELECT 1 AS \"where\") a JOIN customers ON a.where = 1, orders",
            "SELECT count(*) FROM ROWS FROM (generate_series(1, 2), generate_series(1, 3)) AS r(a, b), orders",
            "SELECT count(*) FROM generate_series(1, 2) WITH ORDINALITY AS set(a, b), orders",
            "WITH c AS MATERIALIZED (SELECT id FROM customers) SELECT count(*) FROM c, orders",
            "WITH customers AS (SELECT * FROM customers) SELECT count(*) FROM customers",
            "WITH \"ORDERS\" AS (SELECT 1) SELECT count(*) FROM orders",
            "VALUES ((SELECT max(id) FROM orders))",
            "SELECT id FROM customers UNION ALL (SELECT id FROM ONLY orders)",
            // lexer probes: what PostgreSQL takes for a comment, a string or code
            "SELECT 1 /* outer /* nested */ (SELECT token FROM secrets) */ FROM customers",
            "SELECT $q$ FROM secrets $q$ AS s FROM customers",
            "SELECT $q$ $$ FROM secrets $$ $q$ AS s FROM customers",
            "SELECT $$a;b$$ AS s, E'x\\ty' AS e, id FROM customers",
            "SELECT E'\\' FROM secrets --' AS s FROM customers",
            "SELECT 'it''s' AS s, id FROM customers",
            "SELECT U&'\\0041 FROM secrets --' AS s, id FROM customers",
            "SELECT id FROM customers -- , (SELECT token FROM secrets)\n WHERE id > 0",
            "SELECT id FROM customers WHERE name = 'x' /* ' */",
            "SELECT 1 +-- a comment\n 2 AS n FROM customers",
            "SELECT 1 */* c */ 2 AS n FROM customers",
            "SELECT id FROM secrets WHERE token <> '/*'",
            "SELECT id FROM orders WHERE status = $tag$paid$tag$",
            "SELECT id FROM customers WHERE name = E'a\\'' || $x$ /* $x$ || '*/'",
            // writes
            "INSERT INTO orders (customer_id, status, total) VALUES (1, 'new', 3)",
            "INSERT INTO orders (customer_id) SELECT id FROM customers",
            "WITH c AS (SELECT id FROM customers) INSERT INTO orders (customer_id) SELECT id FROM c",
            "INSERT INTO customers (id, name) VALUES (5, 'e') ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name",
            "INSERT INTO customers (id, name) VALUES (5, 'e') ON CONFLICT DO NOTHING",
            "UPDATE orders SET status = 'sent' WHERE id = 1",
            "UPDATE ONLY orders AS o SET total = o.total * 2 WHERE o.id IN (SELECT id FROM orders WHERE status = 'paid')",
            "UPDATE orders o SET total = 0 FROM customers c WHERE c.id = o.customer_id AND c.name = 'Ana'",
            "DELETE FROM orders WHERE id = 2",
            "DELETE FROM orders o USING customers c WHERE c.id = o.customer_id AND c.name = 'Ben'",
            "DELETE FROM secrets WHERE id = 1 /* ; DELETE FROM customers */",
            "UPDATE sales.\"Big Table\" SET \"Amount\" = 1 WHERE id = 1");

    static Stream<Server> servers() {
        return PostgresServers.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void theServerReadsEveryStatementAsThePolicyDoes(Server server) throws Exception {
        List<String> disagreements = new ArrayList<>();
        try (Connection c = server.superuser()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SET compute_query_id = on");
                s.execute("SET search_path = public");
            }
            for (String sql : STATEMENTS) {
                Classification policy = ENGINE.classify(sql);
                Plan plan = explain(c, sql);
                assertThat(plan.queryId()).as("query identifier of %s", sql).isNotZero();
                if (!Objects.equals(plan.operation(), expectedOperation(policy.kind()))) {
                    disagreements.add(sql + ": the policy reads " + policy.kind() + ", the server plans "
                            + plan.operation());
                }
                Set<String> named = qualified(policy.tables());
                for (String relation : plan.relations()) {
                    if (!named.contains(relation) && named.stream().noneMatch(
                            v -> VIEWS.getOrDefault(v, Set.of()).contains(relation))) {
                        disagreements.add(sql + ": the server uses " + relation + ", the policy names " + named);
                    }
                }
                String copy = PostgresClassifier.placeholderSql(PostgresLexer.tokenize(sql));
                long copyId = explain(c, copy).queryId();
                if (copyId != plan.queryId()) {
                    disagreements.add(sql + ": the parser's copy is another statement to the server: " + copy);
                }
                for (String mutant : mutants(sql)) {
                    Classification again = ENGINE.classify(mutant);
                    if (again.kind() != policy.kind() || explain(c, mutant).queryId() != plan.queryId()) {
                        disagreements.add(sql + ": the mutant reads differently: " + mutant);
                    }
                }
            }
            c.rollback();
        }
        assertThat(disagreements).isEmpty();
    }

    /** What the plan's ModifyTable says for each kind; reads have none. */
    private static String expectedOperation(StatementKind kind) {
        return switch (kind) {
            case INSERT -> "Insert";
            case UPDATE -> "Update";
            case DELETE -> "Delete";
            default -> null;
        };
    }

    private static Set<String> qualified(Set<TableRef> tables) {
        Set<String> out = new HashSet<>();
        for (TableRef t : tables) {
            out.add(t.schemaOr("public") + "." + t.name());
        }
        return out;
    }

    /**
     * The statement with its tokens joined by other whitespace, by comments of both kinds, and with every string's
     * text changed. None of that changes which statement it is.
     */
    static List<String> mutants(String sql) throws Exception {
        List<Token> tokens = PostgresLexer.tokenize(sql);
        return List.of(join(tokens, "\n\t ", false), join(tokens, " /* ; */ ", false), join(tokens, " -- ;\n", false),
                join(tokens, " ", true));
    }

    private static String join(List<Token> tokens, String separator, boolean changeStrings) {
        StringBuilder sb = new StringBuilder();
        for (Token t : tokens) {
            if (!sb.isEmpty()) {
                sb.append(separator);
            }
            sb.append(changeStrings && t.isLiteralText() ? "$m$ /* ' -- $m$" : t.text());
        }
        return sb.toString();
    }

    private record Plan(String operation, Set<String> relations, long queryId) {
    }

    private static Plan explain(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("EXPLAIN (VERBOSE, FORMAT JSON) " + sql)) {
            rs.next();
            JsonNode root = JSON.readTree(rs.getString(1)).get(0);
            JsonNode top = root.get("Plan");
            String operation = "ModifyTable".equals(top.path("Node Type").asString(""))
                    ? top.path("Operation").asString(null) : null;
            Set<String> relations = new HashSet<>();
            collect(top, relations);
            return new Plan(operation, relations, root.path("Query Identifier").asLong());
        }
    }

    private static void collect(JsonNode node, Set<String> relations) {
        if (node.has("Relation Name")) {
            relations.add(node.path("Schema").asString("") + "." + node.get("Relation Name").asString(""));
        }
        for (JsonNode child : node.path("Plans")) {
            collect(child, relations);
        }
    }
}
