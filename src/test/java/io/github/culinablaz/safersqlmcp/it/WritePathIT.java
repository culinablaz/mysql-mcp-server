package io.github.culinablaz.safersqlmcp.it;

import static io.github.culinablaz.safersqlmcp.it.ToolHarness.structured;
import static io.github.culinablaz.safersqlmcp.it.ToolHarness.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.it.MySqlServers.Server;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** execute_write and execute_ddl against real MySQL 8.0 and 8.4 servers. */
@Testcontainers(disabledWithoutDocker = true)
// Both classes drop and recreate app.w_items: they take turns (classes otherwise run side by side).
@ResourceLock("app.w_items")
class WritePathIT {

    static Stream<Server> servers() {
        return MySqlServers.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writesCommitAndReturnGeneratedKeys(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(readWrite(server, 2))) {
            CallToolResult insert = tools.call("execute_write", "connection", "rw", "sql",
                    "INSERT INTO w_items (grp, v) VALUES (9, 1), (9, 2)");
            assertThat(insert.isError()).as(text(insert)).isFalse();
            assertThat(structured(insert)).containsEntry("affectedRows", 2L).containsEntry("committed", true);
            assertThat(structured(insert).get("generatedKeys")).asList().containsExactly("6", "7");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE grp = 9")).isEqualTo(2);

            CallToolResult update = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_items SET v = 42 WHERE id = 1");
            assertThat(structured(update)).containsEntry("affectedRows", 1L).containsEntry("committed", true);
            assertThat(count(server, "SELECT v FROM app.w_items WHERE id = 1")).isEqualTo(42);
        }
    }

    /** A write may set a masked column; it may not read one (in WHERE, or on the right of SET). */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writesSetMaskedColumnsButDoNotReadThem(Server server) throws Exception {
        resetItems(server);
        ProfileRuntime runtime = server.runtime(server.profile("rw", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE)
                .maskColumns("v").build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(runtime)) {
            CallToolResult update = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_items SET v = 7 WHERE id = 1");
            assertThat(update.isError()).as(text(update)).isFalse();
            assertThat(count(server, "SELECT v FROM app.w_items WHERE id = 1")).isEqualTo(7);

            CallToolResult insert = tools.call("execute_write", "connection", "rw", "sql",
                    "INSERT INTO w_items (grp, v) VALUES (5, 8)");
            assertThat(insert.isError()).as(text(insert)).isFalse();

            for (String sql : List.of("UPDATE w_items SET grp = 3 WHERE v = 7",
                    "UPDATE w_items SET grp = v WHERE id = 1",
                    "DELETE FROM w_items WHERE v > 4")) {
                CallToolResult refused = tools.call("execute_write", "connection", "rw", "sql", sql);
                assertThat(refused.isError()).as(sql).isTrue();
                assertThat(text(refused)).as(sql).contains("`v` is masked");
            }
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE grp = 3")).isZero();
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(6);
        }
    }

    /**
     * Ways a masked value could come back without the statement reading its column. The server's errors quote
     * row values (a duplicate key, a value that does not convert), a dry run shows rows, and a rename would
     * move the column out from under its mask. Each one shows the value on a connection without masks, and
     * none does with the mask.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void maskedValuesDoNotComeBackThroughErrorsPreviewsOrRenames(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.m_pairs");
            s.execute("CREATE TABLE app.m_pairs (id INT PRIMARY KEY, token VARCHAR(100), grp INT, "
                    + "UNIQUE KEY uq_grp_token (grp, token))");
            s.execute("INSERT INTO app.m_pairs VALUES (1, 'secret-token', 1), (2, 'secret-token', 2)");
        }
        ProfileRuntime open = server.runtime(server.profile("open", "mcp_rw", "rw_pw", AccessLevel.DDL).build(),
                "rw_pw");
        ProfileRuntime masked = server.runtime(server.profile("masked", "mcp_rw", "rw_pw", AccessLevel.DDL)
                .maskColumns("token").build(), "rw_pw");
        // Statements that fail on the server with an error that quotes the stored token.
        List<List<String>> failing = List.of(
                List.of("execute_write", "UPDATE m_pairs SET grp = 1 WHERE id = 2"),
                List.of("execute_ddl", "ALTER TABLE m_pairs MODIFY token INT"),
                List.of("execute_ddl", "ALTER TABLE m_pairs ADD UNIQUE KEY uq_token (token)"),
                List.of("execute_ddl", "CREATE UNIQUE INDEX uq_token ON m_pairs (token)"));
        try (ToolHarness tools = new ToolHarness(open, masked)) {
            for (List<String> call : failing) {
                String sql = call.get(1);
                CallToolResult shown = tools.call(call.get(0), "connection", "open", "sql", sql);
                assertThat(shown.isError()).as(sql).isTrue();
                assertThat(text(shown)).as(sql).contains("secret-token");
                CallToolResult hidden = tools.call(call.get(0), "connection", "masked", "sql", sql);
                assertThat(hidden.isError()).as(sql).isTrue();
                assertThat(text(hidden)).as(sql).contains("'***'").doesNotContain("secret-token");
            }
            // A dry run fails the same way, and one that works shows the rows with the column masked.
            assertThat(text(tools.call("execute_write", "connection", "masked", "sql",
                    "UPDATE m_pairs SET grp = 1 WHERE id = 2", "dry_run", true)))
                    .contains("uq_grp_token").doesNotContain("secret-token");
            CallToolResult preview = tools.call("execute_write", "connection", "masked", "sql",
                    "UPDATE m_pairs SET grp = 7 WHERE id = 2", "dry_run", true);
            assertThat(preview.isError()).as(text(preview)).isFalse();
            assertThat(text(preview)).contains("***").doesNotContain("secret-token");

            for (String rename : List.of("ALTER TABLE m_pairs RENAME COLUMN token TO plain_name",
                    "ALTER TABLE m_pairs CHANGE token plain_name VARCHAR(100)",
                    "ALTER TABLE m_pairs ADD COLUMN plain_name VARCHAR(100) DEFAULT (token)",
                    "ALTER TABLE m_pairs ADD COLUMN plain_name VARCHAR(100) AS (token)")) {
                CallToolResult refused = tools.call("execute_ddl", "connection", "masked", "sql", rename);
                assertThat(refused.isError()).as(rename).isTrue();
                assertThat(text(refused)).as(rename).contains("masked");
            }
            assertThat(text(tools.call("run_query", "connection", "masked", "sql", "SELECT * FROM m_pairs")))
                    .contains("***").doesNotContain("secret-token", "plain_name");
            // What the rename would have done, on the connection without masks.
            assertThat(tools.call("execute_ddl", "connection", "open", "sql",
                    "ALTER TABLE m_pairs RENAME COLUMN token TO plain_name").isError()).isFalse();
            assertThat(text(tools.call("run_query", "connection", "masked", "sql", "SELECT plain_name FROM m_pairs")))
                    .contains("secret-token");
        } finally {
            try (Connection c = server.root(); Statement s = c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS app.m_pairs");
            }
        }
    }

    /**
     * What a mask cannot hide: whether a write went through. A unique key on a masked column answers
     * "does this exact value exist" to an agent that may write it, as it does to anyone who may insert. The
     * answer is yes or no for a value the agent already has; the stored values themselves are never quoted.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aUniqueKeyStillSaysWhetherAGuessedValueExists(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.m_tokens");
            s.execute("CREATE TABLE app.m_tokens (id INT PRIMARY KEY, token VARCHAR(100), UNIQUE KEY uq_token (token))");
            s.execute("INSERT INTO app.m_tokens VALUES (1, 'secret-token')");
        }
        ProfileRuntime masked = server.runtime(server.profile("masked", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE)
                .maskColumns("token").build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(masked)) {
            CallToolResult hit = tools.call("execute_write", "connection", "masked", "sql",
                    "INSERT INTO m_tokens (id, token) VALUES (2, 'secret-token')", "dry_run", true);
            assertThat(hit.isError()).isTrue();
            assertThat(text(hit)).contains("Duplicate entry '***' for key").doesNotContain("secret-token");
            CallToolResult miss = tools.call("execute_write", "connection", "masked", "sql",
                    "INSERT INTO m_tokens (id, token) VALUES (2, 'a-guess')", "dry_run", true);
            assertThat(miss.isError()).as(text(miss)).isFalse();
            assertThat(count(server, "SELECT COUNT(*) FROM app.m_tokens")).isEqualTo(1);
        } finally {
            try (Connection c = server.root(); Statement s = c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS app.m_tokens");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void tooManyAffectedRowsRollBack(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(readWrite(server, 2))) {
            CallToolResult result = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(result.isError()).isFalse();
            assertThat(structured(result)).containsEntry("affectedRows", 3L).containsEntry("committed", false)
                    .containsEntry("rolledBack", true);
            assertThat(text(result)).contains("more than the limit of 2 per write on connection 'rw'",
                    "do not split it", "ask the user");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isZero();

            CallToolResult lower = tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE FROM w_items WHERE grp = 2", "max_affected_rows", 1);
            assertThat(structured(lower)).containsEntry("rolledBack", true);
            assertThat(text(lower)).contains("the limit of 1 set for this call", "allows up to 2")
                    .doesNotContain("ask the user");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void dryRunAlwaysRollsBack(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            CallToolResult result = tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE FROM w_items WHERE grp = 1", "dry_run", true);
            assertThat(structured(result)).containsEntry("affectedRows", 3L).containsEntry("dryRun", true)
                    .containsEntry("committed", false);
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void safeUpdatesRefuseUnboundedWrites(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            for (String sql : List.of("DELETE FROM w_items", "UPDATE w_items SET v = 1", "DELETE FROM w_items WHERE v > 0")) {
                CallToolResult result = tools.call("execute_write", "connection", "rw", "sql", sql);
                assertThat(result.isError()).as(sql).isTrue();
                assertThat(text(result)).as(sql).contains("1175", "key column");
            }
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
        }
    }

    /** sql_safe_updates also refuses a key compared with a subquery; that one runs, under the row limit. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void safeUpdatesLetAKeySubqueryThrough(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(readWrite(server, 2))) {
            assertThat(text(tools.call("list_connections"))).contains("\"maxAffectedRows\":2");
            CallToolResult result = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_items SET v = 9 WHERE id IN (SELECT id FROM (SELECT id FROM w_items WHERE grp = 2) x)");
            assertThat(result.isError()).as(text(result)).isFalse();
            assertThat(structured(result)).containsEntry("affectedRows", 2L).containsEntry("committed", true);
            CallToolResult tooMany = tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE FROM w_items WHERE id IN (SELECT id FROM (SELECT id FROM w_items WHERE grp = 1) x)");
            assertThat(structured(tooMany)).containsEntry("rolledBack", true);
            // The setting is back on afterwards: a write without WHERE is still refused.
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql", "DELETE FROM w_items")))
                    .contains("1175");
        }
        assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 9")).isEqualTo(2);
        assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void refusesWritesThatCannotRollBack(Server server) throws Exception {
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            CallToolResult result = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE legacy SET v = 2 WHERE id = 1");
            assertThat(text(result)).contains("MyISAM");
            assertThat(count(server, "SELECT v FROM app.legacy WHERE id = 1")).isEqualTo(1);
        }
    }

    /**
     * A table that cannot roll back, reached through a view or an alias: a dry run, or a change the user
     * rejects, would stay. Views over InnoDB tables, and joins that only read such a table, still work.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void refusesWritesThatCannotRollBackBehindViewsAndAliases(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP VIEW IF EXISTS app.w_mi_view, app.w_nested_view, app.w_inno_view, app.w_unseen_view");
            s.execute("DROP TABLE IF EXISTS app.w_mi, app.w_inno");
            s.execute("CREATE TABLE app.w_mi (id INT PRIMARY KEY, v INT) ENGINE=MyISAM");
            s.execute("CREATE TABLE app.w_inno (id INT PRIMARY KEY, v INT) ENGINE=InnoDB");
            s.execute("INSERT INTO app.w_mi VALUES (1, 1), (2, 1)");
            s.execute("INSERT INTO app.w_inno VALUES (1, 1), (2, 1)");
            s.execute("CREATE VIEW app.w_mi_view AS SELECT id, v FROM app.w_mi");
            s.execute("CREATE VIEW app.w_nested_view AS SELECT id, v FROM app.w_mi_view");
            s.execute("CREATE VIEW app.w_inno_view AS SELECT id, v FROM app.w_inno WHERE id > 0");
            s.execute("CREATE VIEW app.w_unseen_view AS SELECT id FROM other.t");
        }
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            for (String sql : List.of(
                    "UPDATE w_mi_view SET v = 9 WHERE id = 1",
                    "UPDATE w_nested_view SET v = 9 WHERE id = 1",
                    "INSERT INTO w_mi_view VALUES (9, 9)",
                    "DELETE FROM w_mi_view WHERE id = 1",
                    "DELETE m FROM w_mi AS m WHERE m.id = 1",
                    "DELETE m FROM w_inno i JOIN w_mi AS m ON m.id = i.id WHERE i.id = 1",
                    "DELETE w_inno FROM w_mi AS w_inno WHERE w_inno.id = 1",
                    "UPDATE w_inno i JOIN (w_mi m) ON m.id = i.id SET m.v = 9 WHERE i.id = 1")) {
                CallToolResult dryRun = tools.call("execute_write", "connection", "rw", "sql", sql, "dry_run", true);
                assertThat(dryRun.isError()).as(sql).isTrue();
                assertThat(text(dryRun)).as(sql).contains("MyISAM");
            }
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "INSERT INTO w_unseen_view VALUES (1)"))).contains("cannot see which tables view");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_mi WHERE v = 1")).isEqualTo(2);
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_mi")).isEqualTo(2);

            for (String sql : List.of(
                    "UPDATE w_inno_view SET v = 2 WHERE id = 1",
                    "DELETE i FROM w_inno AS i JOIN w_mi m ON m.id = i.id WHERE i.id = 1")) {
                CallToolResult written = tools.call("execute_write", "connection", "rw", "sql", sql);
                assertThat(written.isError()).as(sql + ": " + text(written)).isFalse();
                assertThat(structured(written)).as(sql).containsEntry("affectedRows", 1L)
                        .containsEntry("committed", true);
            }
            // A CTE is no table, so it is not looked for. MariaDB 10.11 and 11.4 have no WITH ... UPDATE.
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "WITH c AS (SELECT 2 AS id) UPDATE w_inno i JOIN c ON c.id = i.id SET i.v = 5 WHERE i.id = 2")))
                    .containsAnyOf("\"committed\":true", "Error 1064");
        }
    }

    /** The statement names no such table, but its trigger writes to one: the server says what did not roll back. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void saysWhenATriggersChangeDidNotRollBack(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_logged, app.w_log");
            s.execute("CREATE TABLE app.w_logged (id INT PRIMARY KEY) ENGINE=InnoDB");
            s.execute("CREATE TABLE app.w_log (id INT) ENGINE=MyISAM");
            s.execute("CREATE TRIGGER app.w_logged_ai AFTER INSERT ON app.w_logged FOR EACH ROW "
                    + "INSERT INTO app.w_log VALUES (NEW.id)");
        }
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            CallToolResult dryRun = tools.call("execute_write", "connection", "rw", "sql",
                    "INSERT INTO w_logged VALUES (1)", "dry_run", true);
            assertThat(dryRun.isError()).as(text(dryRun)).isTrue();
            assertThat(text(dryRun)).contains("not all of it");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_logged")).isZero();
        }
    }

    /** Rows that go or change through foreign keys: counted, named, and part of the row limit. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void countsRowsBehindForeignKeys(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_note, app.w_grandchild, app.w_child, app.w_parent, app.w_tree");
            s.execute("CREATE TABLE app.w_parent (id INT PRIMARY KEY, code INT NOT NULL UNIQUE, v INT)");
            s.execute("CREATE TABLE app.w_child (id INT PRIMARY KEY, a INT, b INT, "
                    + "FOREIGN KEY (a) REFERENCES app.w_parent (id) ON DELETE CASCADE, "
                    + "FOREIGN KEY (b) REFERENCES app.w_parent (id) ON DELETE CASCADE)");
            s.execute("CREATE TABLE app.w_grandchild (id INT PRIMARY KEY, child INT, "
                    + "FOREIGN KEY (child) REFERENCES app.w_child (id) ON DELETE CASCADE)");
            s.execute("CREATE TABLE app.w_note (id INT PRIMARY KEY, code INT, "
                    + "FOREIGN KEY (code) REFERENCES app.w_parent (code) ON DELETE SET NULL ON UPDATE CASCADE)");
            s.execute("CREATE TABLE app.w_tree (id INT PRIMARY KEY, up INT, "
                    + "FOREIGN KEY (up) REFERENCES app.w_tree (id) ON DELETE CASCADE)");
            s.execute("INSERT INTO app.w_parent VALUES (1, 10, 0), (2, 20, 0), (3, 30, 0)");
            // Child 1 refers to parent 1 twice, and counts once.
            s.execute("INSERT INTO app.w_child VALUES (1, 1, 1), (2, 1, 2), (3, 2, NULL)");
            s.execute("INSERT INTO app.w_grandchild VALUES (1, 1), (2, 1), (3, 2), (4, 3)");
            s.execute("INSERT INTO app.w_note VALUES (1, 10), (2, 20)");
            s.execute("INSERT INTO app.w_tree VALUES (1, NULL), (2, 1), (3, 2)");
        }
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100))) {
            String delete = "DELETE FROM w_parent WHERE id = 1";
            CallToolResult dryRun = tools.call("execute_write", "connection", "rw", "sql", delete, "dry_run", true);
            assertThat(text(dryRun)).contains("deletes 2 rows in app.w_child", "deletes 3 rows in app.w_grandchild",
                    "changes 1 row in app.w_note");
            assertThat(structured(dryRun)).containsEntry("affectedRows", 1L);

            // 1 + 2 + 3 + 1 rows: over a limit of 6, within one of 7.
            CallToolResult over = tools.call("execute_write", "connection", "rw", "sql", delete, "max_affected_rows", 6);
            assertThat(text(over)).contains("changed 7 rows (6 of them through foreign keys)");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_child")).isEqualTo(3);

            // An update of the key others refer to, and one that leaves it alone.
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_parent SET code = 11 WHERE id = 1", "dry_run", true)))
                    .contains("changes 1 row in app.w_note");
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_parent SET v = 1 WHERE id = 1", "dry_run", true))).doesNotContain("foreign keys");
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE FROM w_parent WHERE id = 3", "dry_run", true))).doesNotContain("foreign keys");

            // Not counted, but named: a table that refers to itself, and a multi-table DELETE.
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE FROM w_tree WHERE id = 1", "dry_run", true))).contains("may delete rows in app.w_tree");
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql",
                    "DELETE p FROM w_parent p JOIN w_note n ON n.code = p.code WHERE p.id = 1", "dry_run", true)))
                    .contains("may delete rows in app.w_child");

            CallToolResult done = tools.call("execute_write", "connection", "rw", "sql", delete, "max_affected_rows", 7);
            assertThat(structured(done)).as(text(done)).containsEntry("committed", true);
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_child")).isEqualTo(1);
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_grandchild")).isEqualTo(1);
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_note WHERE code IS NULL")).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void lockWaitsFailFast(Server server) throws Exception {
        resetItems(server);
        Limits oneSecondLocks = new Limits(200, 1000, 64, 15, 1, 1000);
        ProfileRuntime runtime = server.runtime(server.profile("rw", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE)
                .limits(oneSecondLocks).build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(runtime); Connection holder = server.root();
                Statement s = holder.createStatement()) {
            s.execute("START TRANSACTION");
            s.executeQuery("SELECT * FROM app.w_items WHERE id = 1 FOR UPDATE").close();
            long start = System.nanoTime();
            CallToolResult result = tools.call("execute_write", "connection", "rw", "sql",
                    "UPDATE w_items SET v = 7 WHERE id = 1");
            long millis = (System.nanoTime() - start) / 1_000_000;
            s.execute("ROLLBACK");
            assertThat(result.isError()).isTrue();
            assertThat(text(result)).contains("1205");
            assertThat(millis).isLessThan(8_000);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void callNeedsAllowCall(Server server) throws Exception {
        ProfileRuntime withCall = server.runtime(server.profile("call", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE)
                .allowCall(true).build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(readWrite(server, 100), withCall)) {
            assertThat(text(tools.call("execute_write", "connection", "rw", "sql", "CALL touch_order(1)")))
                    .contains("CALL is not enabled");
            CallToolResult result = tools.call("execute_write", "connection", "call", "sql", "CALL touch_order(1)");
            assertThat(result.isError()).as(text(result)).isFalse();
            assertThat(structured(result)).containsEntry("committed", true);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void ddlRunsAndDropNeedsAllowDrop(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.ddl_new");
        }
        ProfileRuntime ddl = server.runtime(server.profile("ddl", "mcp_rw", "rw_pw", AccessLevel.DDL).build(), "rw_pw");
        ProfileRuntime drop = server.runtime(server.profile("drop", "mcp_rw", "rw_pw", AccessLevel.DDL).allowDrop(true)
                .build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(ddl, drop)) {
            // Agents take a missing "DROP allowed" as no restriction, so the missing permission is spelled out.
            assertThat(ToolHarness.accessList(tools.call("list_connections")))
                    .contains("ddl [ddl (no DROP, TRUNCATE or ALTER ... DROP)]")
                    .contains("drop [ddl (DROP/TRUNCATE allowed)]");
            CallToolResult create = tools.call("execute_ddl", "connection", "ddl", "sql",
                    "CREATE TABLE ddl_new (id INT PRIMARY KEY, name VARCHAR(10))");
            assertThat(create.isError()).as(text(create)).isFalse();
            assertThat(text(create)).contains("cannot be rolled back")
                    .contains("Undoing it needs DROP or ALTER ... DROP, which connection 'ddl' does not allow");
            assertThat(tools.call("execute_ddl", "connection", "ddl", "sql", "ALTER TABLE ddl_new ADD COLUMN extra INT")
                    .isError()).isFalse();
            assertThat(tools.call("execute_ddl", "connection", "ddl", "sql", "CREATE INDEX ix_name ON ddl_new (name)")
                    .isError()).isFalse();
            assertThat(text(tools.call("execute_ddl", "connection", "ddl", "sql", "DROP TABLE ddl_new")))
                    .contains("allowDrop");
            assertThat(text(tools.call("execute_ddl", "connection", "ddl", "sql", "ALTER TABLE ddl_new DROP COLUMN extra")))
                    .contains("allowDrop");
            CallToolResult dropped = tools.call("execute_ddl", "connection", "drop", "sql", "DROP TABLE ddl_new");
            assertThat(dropped.isError()).as(text(dropped)).isFalse();
            assertThat(text(dropped)).contains("cannot be rolled back").doesNotContain("does not allow");
            assertThat(count(server, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'app' "
                    + "AND TABLE_NAME = 'ddl_new'")).isZero();
        }
    }

    /**
     * The write tools are always listed (clients that never reread the list must still reach a connection
     * widened later), so the connection's access refuses at call time, before anything runs.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writeToolsRefuseConnectionsThatDoNotAllowThem(Server server) throws SQLException {
        resetItems(server);
        ProfileRuntime ro = server.runtime(server.profile("ro", "mcp_ro", "ro_pw", AccessLevel.READ_ONLY).build(), "ro_pw");
        try (ToolHarness tools = new ToolHarness(ro, readWrite(server, 10))) {
            assertThat(tools.has("execute_write")).isTrue();
            assertThat(tools.has("execute_ddl")).isTrue();
            CallToolResult write = tools.call("execute_write", "connection", "ro", "sql",
                    "UPDATE w_items SET v = 0 WHERE id = 1");
            assertThat(write.isError()).isTrue();
            assertThat(text(write)).contains("'ro' is read-only");
            CallToolResult dryRun = tools.call("execute_write", "connection", "ro", "sql",
                    "UPDATE w_items SET v = 0 WHERE id = 1", "dry_run", true);
            assertThat(text(dryRun)).contains("'ro' is read-only");
            CallToolResult ddl = tools.call("execute_ddl", "connection", "rw", "sql", "CREATE TABLE ddl_refused (id INT)");
            assertThat(ddl.isError()).isTrue();
            assertThat(text(ddl)).contains("does not allow DDL");
        }
        assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isZero();
        assertThat(count(server, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'app' "
                + "AND TABLE_NAME = 'ddl_refused'")).isZero();
    }

    private static ProfileRuntime readWrite(Server server, int maxAffectedRows) {
        return server.runtime(server.profile("rw", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE)
                .limits(new Limits(200, 1000, 64, 15, 5, maxAffectedRows)).build(), "rw_pw");
    }

    private static void resetItems(Server server) throws SQLException {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_items");
            s.execute("CREATE TABLE app.w_items (id INT AUTO_INCREMENT PRIMARY KEY, grp INT, v INT, KEY (grp))");
            s.execute("INSERT INTO app.w_items (grp, v) VALUES (1, 1), (1, 2), (1, 3), (2, 4), (2, 5)");
        }
    }

    private static long count(Server server, String sql) throws SQLException {
        try (Connection c = server.root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            List<Long> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
            return values.get(0);
        }
    }
}
