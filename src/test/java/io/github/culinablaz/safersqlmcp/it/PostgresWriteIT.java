package io.github.culinablaz.safersqlmcp.it;

import static io.github.culinablaz.safersqlmcp.it.ToolHarness.structured;
import static io.github.culinablaz.safersqlmcp.it.ToolHarness.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.it.PostgresServers.Server;

/**
 * Writes and DDL on real PostgreSQL servers: what commits, what a dry run and the row limit roll back, what masked
 * columns let through, and what is refused. Each test works on tables of its own in the {@code work} schema, which
 * the {@code builder} account owns.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresWriteIT {

    static Stream<Server> servers() {
        return PostgresServers.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writesCommitAndReportTheirKeys(Server server) throws Exception {
        items(server, "w_commit");
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.READ_WRITE, 100).build())) {
            CallToolResult insert = tools.call("execute_write", "connection", "pg", "sql",
                    "INSERT INTO w_commit (grp, v) VALUES (9, 'a'), (9, 'b')");
            assertThat(insert.isError()).as(text(insert)).isFalse();
            assertThat(structured(insert)).containsEntry("affectedRows", 2L).containsEntry("committed", true);
            assertThat(structured(insert).get("generatedKeys")).asList().containsExactly("4", "5");

            CallToolResult upsert = tools.call("execute_write", "connection", "pg", "sql",
                    "INSERT INTO w_commit (id, grp, v) VALUES (1, 1, 'z') ON CONFLICT (id) DO UPDATE SET v = EXCLUDED.v");
            assertThat(structured(upsert)).as(text(upsert)).containsEntry("affectedRows", 1L);

            CallToolResult update = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_commit SET v = 'x' WHERE grp = 9");
            assertThat(structured(update)).containsEntry("affectedRows", 2L).containsEntry("committed", true);
            assertThat(count(server, "SELECT count(*) FROM work.w_commit WHERE v IN ('x', 'z')")).isEqualTo(3);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void dryRunsShowTheRowsAndChangeNothing(Server server) throws Exception {
        items(server, "w_dry");
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.READ_WRITE, 100).build())) {
            CallToolResult update = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE ONLY w_dry AS d SET v = 'new' WHERE d.grp = 1", "dry_run", true);
            assertThat(update.isError()).as(text(update)).isFalse();
            assertThat(structured(update)).containsEntry("affectedRows", 2L).containsEntry("dryRun", true)
                    .containsEntry("committed", false);
            Map<String, Object> preview = preview(update);
            assertThat(preview).containsEntry("kind", "update").containsEntry("keyColumns", List.of("id"));
            assertThat(text(update)).contains("\"before\"", "\"after\"", "new");

            CallToolResult delete = tools.call("execute_write", "connection", "pg", "sql",
                    "DELETE FROM w_dry WHERE grp = 2", "dry_run", true);
            assertThat(preview(delete)).containsEntry("kind", "delete");
            assertThat(text(delete)).contains("\"c\"");

            CallToolResult insert = tools.call("execute_write", "connection", "pg", "sql",
                    "INSERT INTO w_dry (grp, v) VALUES (3, 'd')", "dry_run", true);
            assertThat(preview(insert)).as(text(insert)).containsEntry("kind", "insert");
            assertThat(text(insert)).contains("\"d\"");

            assertThat(count(server, "SELECT count(*) FROM work.w_dry")).isEqualTo(3);
            assertThat(count(server, "SELECT count(*) FROM work.w_dry WHERE v = 'new'")).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void tooManyRowsRollBack(Server server) throws Exception {
        items(server, "w_limit");
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.READ_WRITE, 1).build())) {
            CallToolResult result = tools.call("execute_write", "connection", "pg", "sql", "DELETE FROM w_limit WHERE id > 0");
            assertThat(result.isError()).as(text(result)).isFalse();
            assertThat(structured(result)).containsEntry("affectedRows", 3L).containsEntry("rolledBack", true);
            assertThat(count(server, "SELECT count(*) FROM work.w_limit")).isEqualTo(3);
        }
    }

    private static final List<String> REFUSED_WRITES = List.of(
            "DELETE FROM w_refused",
            "UPDATE w_refused SET v = 'x'",
            "DELETE FROM w_refused RETURNING *",
            "WITH d AS (DELETE FROM w_refused RETURNING *) INSERT INTO w_refused SELECT * FROM d",
            "WITH d AS (DELETE FROM w_refused RETURNING 1) SELECT * FROM d",
            "UPDATE w_refused SET v = 'x' WHERE id = 1; DELETE FROM w_refused",
            "INSERT INTO w_refused (grp, v) SELECT 1, pg_read_file('/etc/passwd')",
            "UPDATE w_refused SET v = (SELECT setval('w_refused_id_seq', 1)::text)",
            "DELETE FROM w_refused WHERE pg_sleep(30) IS NULL",
            "MERGE INTO w_refused USING w_refused o ON o.id = w_refused.id WHEN MATCHED THEN DELETE",
            "COPY w_refused FROM PROGRAM 'id'",
            "TRUNCATE w_refused",
            "CALL nothing()",
            "SET default_transaction_read_only = on",
            "DELETE FROM remote_customers WHERE id = 1");

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void refusedWritesChangeNothing(Server server) throws Exception {
        items(server, "w_refused");
        long customers = count(server, "SELECT count(*) FROM public.customers");
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.READ_WRITE, 100).build())) {
            for (String sql : REFUSED_WRITES) {
                CallToolResult result = tools.call("execute_write", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isTrue();
            }
            assertThat(text(tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE remote_customers SET name = 'x' WHERE id = 1"))).contains("foreign table");
            assertThat(text(tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE remote_view SET name = 'x' WHERE id = 1"))).contains("foreign table");
        }
        assertThat(count(server, "SELECT count(*) FROM work.w_refused")).isEqualTo(3);
        assertThat(count(server, "SELECT count(*) FROM public.customers")).isEqualTo(customers);
    }

    /**
     * The write tools are always listed, so a connection's access refuses at call time, before anything
     * runs, as on MySQL ({@code WritePathIT.writeToolsRefuseConnectionsThatDoNotAllowThem}).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void writeToolsRefuseConnectionsThatDoNotAllowThem(Server server) throws Exception {
        items(server, "w_access");
        ProfileRuntime ro = server.runtime(server.profile("ro", "builder", "builder_pw")
                .access(AccessLevel.READ_ONLY).schemas("work").build(), "builder_pw");
        ProfileRuntime rw = server.runtime(server.profile("rw", "builder", "builder_pw")
                .access(AccessLevel.READ_WRITE).schemas("work").build(), "builder_pw");
        try (ToolHarness tools = new ToolHarness(ro, rw)) {
            assertThat(tools.has("execute_write")).isTrue();
            assertThat(tools.has("execute_ddl")).isTrue();
            CallToolResult write = tools.call("execute_write", "connection", "ro", "sql",
                    "UPDATE w_access SET v = 'changed' WHERE id = 1");
            assertThat(write.isError()).isTrue();
            assertThat(text(write)).contains("'ro' is read-only");
            assertThat(text(tools.call("execute_write", "connection", "ro", "sql",
                    "UPDATE w_access SET v = 'changed' WHERE id = 1", "dry_run", true))).contains("'ro' is read-only");
            CallToolResult ddl = tools.call("execute_ddl", "connection", "rw", "sql", "CREATE TABLE ddl_refused (id int)");
            assertThat(ddl.isError()).isTrue();
            assertThat(text(ddl)).contains("does not allow DDL");
        }
        assertThat(count(server, "SELECT count(*) FROM work.w_access WHERE v = 'changed'")).isZero();
        assertThat(count(server, "SELECT count(*) FROM pg_class WHERE relname = 'ddl_refused'")).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void maskedColumnsAreSetButNeverRead(Server server) throws Exception {
        items(server, "w_masked");
        ProfileRuntime runtime = builder(server, AccessLevel.DDL, 100).maskColumns("v").build();
        try (ToolHarness tools = new ToolHarness(runtime)) {
            assertThat(tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_masked SET v = 'secret-value' WHERE id = 1").isError()).isFalse();
            CallToolResult all = tools.call("run_query", "connection", "pg", "sql", "SELECT * FROM w_masked ORDER BY id");
            assertThat(text(all)).contains("***").doesNotContain("secret-value");
            CallToolResult preview = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_masked SET grp = 7 WHERE id = 1", "dry_run", true);
            assertThat(preview.isError()).as(text(preview)).isFalse();
            assertThat(text(preview)).contains("***").doesNotContain("secret-value");
            for (List<String> call : List.of(
                    List.of("run_query", "SELECT to_jsonb(w) FROM w_masked w"),
                    List.of("run_query", "SELECT w::text FROM w_masked w"),
                    List.of("run_query", "SELECT w.*::text FROM w_masked w"),
                    List.of("run_query", "SELECT c FROM w_masked AS x(a, b, c)"),
                    List.of("run_query", "SELECT id FROM w_masked WHERE v LIKE 's%'"),
                    List.of("execute_write", "UPDATE w_masked SET grp = length(v) WHERE id = 1"),
                    List.of("execute_ddl", "ALTER TABLE w_masked ALTER COLUMN v TYPE int USING v::int"),
                    List.of("execute_ddl", "ALTER TABLE w_masked RENAME v TO plain"),
                    List.of("execute_ddl", "CREATE VIEW w_open AS SELECT * FROM w_masked"))) {
                CallToolResult refused = tools.call(call.get(0), "connection", "pg", "sql", call.get(1));
                assertThat(refused.isError()).as(call.get(1)).isTrue();
                assertThat(text(refused)).as(call.get(1)).doesNotContain("secret-value");
            }
            // A conversion that fails on the stored value: PostgreSQL quotes it, the server hides it.
            CallToolResult cast = tools.call("execute_ddl", "connection", "pg", "sql",
                    "ALTER TABLE w_masked ALTER COLUMN grp TYPE int USING (grp::text || 'x')::int");
            assertThat(cast.isError()).isTrue();
            assertThat(text(cast)).contains("'***'").doesNotContain("1x");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void ddlChangesTheSchemaWithinItsLimits(Server server) throws Exception {
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS work.d_t, work.d_copy CASCADE");
        }
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.DDL, 100).build())) {
            for (String sql : List.of(
                    "CREATE TABLE d_t (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name text NOT NULL)",
                    "CREATE INDEX d_t_name ON d_t (lower(name))",
                    "ALTER TABLE d_t ADD COLUMN note text",
                    "CREATE VIEW d_v AS SELECT id, name FROM d_t",
                    "CREATE TABLE d_copy AS SELECT id, name FROM d_t")) {
                CallToolResult result = tools.call("execute_ddl", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isFalse();
            }
            for (String sql : List.of("DROP TABLE d_copy", "TRUNCATE d_t", "ALTER TABLE d_t DROP COLUMN note",
                    "DROP INDEX d_t_name", "ALTER TABLE d_t OWNER TO reader", "ALTER TABLE d_t DISABLE TRIGGER ALL",
                    "CREATE TEMP TABLE x (id int)", "CREATE TABLE public.elsewhere (id int)")) {
                CallToolResult refused = tools.call("execute_ddl", "connection", "pg", "sql", sql);
                assertThat(refused.isError()).as(sql).isTrue();
            }
        }
        try (ToolHarness tools = new ToolHarness(builder(server, AccessLevel.DDL, 100).allowDrop(true).build())) {
            assertThat(text(tools.call("execute_ddl", "connection", "pg", "sql", "DROP TABLE d_t CASCADE")))
                    .contains("CASCADE is not allowed");
            for (String sql : List.of("DROP VIEW d_v", "DROP INDEX d_t_name", "TRUNCATE d_copy", "DROP TABLE d_copy")) {
                CallToolResult result = tools.call("execute_ddl", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isFalse();
            }
        }
        assertThat(count(server, "SELECT count(*) FROM pg_class WHERE relname IN ('d_v', 'd_copy', 'd_t_name')"))
                .isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void changesWaitForApproval(Server server) throws Exception {
        items(server, "w_ask");
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS work.w_ask_ddl");
        }
        ChangeApprovalIT.FakeUser user = new ChangeApprovalIT.FakeUser();
        try (ToolHarness tools = new ToolHarness(user, builder(server, AccessLevel.DDL, 100).confirmChanges().build())) {
            CallToolResult approved = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_ask SET v = 'yes' WHERE grp = 1");
            assertThat(structured(approved)).as(text(approved)).containsEntry("committed", true)
                    .containsEntry("affectedRows", 2L).containsEntry("approval", "approved");
            assertThat(user.shown.get(0).affectedRows()).isEqualTo(2);
            assertThat(user.shown.get(0).previewText()).contains("yes");
            assertThat(user.shown.get(0).details().tables()).containsExactly("work.w_ask");
            assertThat(user.told).containsExactly("true: null");

            user.answer = new SetupHost.Approval(ChangeStatus.REJECTED, null);
            CallToolResult rejected = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_ask SET v = 'no' WHERE grp = 1");
            assertThat(structured(rejected)).containsEntry("committed", false).containsEntry("approval", "rejected");
            CallToolResult noTable = tools.call("execute_ddl", "connection", "pg", "sql", "CREATE TABLE w_ask_ddl (id int)");
            assertThat(structured(noTable)).containsEntry("success", false).containsEntry("approval", "rejected");
            assertThat(count(server, "SELECT count(*) FROM pg_class WHERE relname = 'w_ask_ddl'")).isZero();

            // Another session adds a matching row while the user looks: not what they approved, so it rolls back.
            user.answer = new SetupHost.Approval(ChangeStatus.APPROVED, null);
            user.meanwhile = () -> {
                try (Connection c = server.superuser(); Statement s = c.createStatement()) {
                    s.execute("INSERT INTO work.w_ask (grp, v) VALUES (1, 'late')");
                }
            };
            CallToolResult moved = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_ask SET v = 'no' WHERE grp = 1");
            assertThat(structured(moved)).as(text(moved)).containsEntry("rolledBack", true);
            user.meanwhile = () -> { };
            CallToolResult table = tools.call("execute_ddl", "connection", "pg", "sql", "CREATE TABLE w_ask_ddl (id int)");
            assertThat(structured(table)).as(text(table)).containsEntry("success", true);
        }
        assertThat(count(server, "SELECT count(*) FROM work.w_ask WHERE v = 'no'")).isZero();
        assertThat(count(server, "SELECT count(*) FROM work.w_ask WHERE v = 'yes'")).isEqualTo(2);
        assertThat(count(server, "SELECT count(*) FROM pg_class WHERE relname = 'w_ask_ddl'")).isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void anAllowedCallRunsAndADryRunUndoesIt(Server server) throws Exception {
        items(server, "w_call");
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("CREATE OR REPLACE PROCEDURE work.add_item(g int) LANGUAGE sql "
                    + "AS $$ INSERT INTO work.w_call (grp, v) VALUES (g, 'called') $$");
            s.execute("GRANT EXECUTE ON PROCEDURE work.add_item(int) TO builder");
        }
        // Not limited to a schema: there a procedure is refused, since what it reaches cannot be seen.
        ProfileRuntime open = server.runtime(server.profile("pg", "builder", "builder_pw").access(AccessLevel.READ_WRITE)
                .allowCall(true).build(), "builder_pw");
        try (ToolHarness tools = new ToolHarness(open)) {
            CallToolResult dry = tools.call("execute_write", "connection", "pg", "sql", "CALL work.add_item(8)",
                    "dry_run", true);
            assertThat(dry.isError()).as(text(dry)).isFalse();
            assertThat(count(server, "SELECT count(*) FROM work.w_call WHERE v = 'called'")).isZero();
            CallToolResult call = tools.call("execute_write", "connection", "pg", "sql", "CALL work.add_item(8)");
            assertThat(structured(call)).as(text(call)).containsEntry("committed", true);
            assertThat(count(server, "SELECT count(*) FROM work.w_call WHERE v = 'called'")).isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------ helpers

    /** The builder account on the work schema: its tables are unqualified, and public is out of reach. */
    private static BuilderProfile builder(Server server, AccessLevel access, int maxAffectedRows) {
        return new BuilderProfile(server, server.profile("pg", "builder", "builder_pw").access(access)
                .schemas("work").limits(new Limits(200, 1000, 64, 15, 5, maxAffectedRows)));
    }

    private record BuilderProfile(Server server, io.github.culinablaz.safersqlmcp.TestProfiles.Builder profile) {
        BuilderProfile maskColumns(String... patterns) {
            profile.maskColumns(patterns);
            return this;
        }

        BuilderProfile confirmChanges() {
            profile.confirmChanges(true);
            return this;
        }

        BuilderProfile allowDrop(boolean allow) {
            profile.allowDrop(allow);
            return this;
        }

        ProfileRuntime build() {
            return server.runtime(profile.build(), "builder_pw");
        }
    }

    /** A fresh {@code work.<name>} with three rows in groups 1, 1 and 2, owned by builder. */
    /** As {@code WritePathIT.countsRowsBehindForeignKeys}, with a child in another schema and names in mixed case. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void countsRowsBehindForeignKeys(Server server) throws Exception {
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS cascades CASCADE");
            s.execute("DROP TABLE IF EXISTS work.w_parent CASCADE");
            s.execute("CREATE SCHEMA cascades");
            s.execute("CREATE TABLE work.w_parent (id int PRIMARY KEY, code int NOT NULL UNIQUE, v int)");
            s.execute("CREATE TABLE cascades.\"Child\" (id int PRIMARY KEY, a int REFERENCES work.w_parent ON DELETE CASCADE, "
                    + "b int REFERENCES work.w_parent ON DELETE CASCADE)");
            // Not the table above: PostgreSQL keeps the two names apart.
            s.execute("CREATE TABLE cascades.child (id int PRIMARY KEY)");
            s.execute("CREATE TABLE cascades.grandchild (id int, child int REFERENCES cascades.\"Child\" "
                    + "ON DELETE CASCADE, day int) PARTITION BY RANGE (day)");
            s.execute("CREATE TABLE cascades.grandchild_1 PARTITION OF cascades.grandchild FOR VALUES FROM (0) TO (10)");
            s.execute("CREATE TABLE cascades.note (id int, code int DEFAULT 30 REFERENCES work.w_parent (code) "
                    + "ON DELETE SET DEFAULT ON UPDATE CASCADE)");
            s.execute("CREATE TABLE cascades.hidden (id int, code int REFERENCES work.w_parent (code) "
                    + "ON DELETE SET NULL ON UPDATE CASCADE)");
            s.execute("INSERT INTO work.w_parent VALUES (1, 10, 0), (2, 20, 0), (3, 30, 0)");
            // Child 1 refers to parent 1 twice, and counts once.
            s.execute("INSERT INTO cascades.\"Child\" VALUES (1, 1, 1), (2, 1, 2), (3, 2, NULL)");
            s.execute("INSERT INTO cascades.grandchild VALUES (1, 1, 1), (2, 1, 1), (3, 2, 1), (4, 3, 1)");
            s.execute("INSERT INTO cascades.note VALUES (1, 10), (2, 20)");
            s.execute("INSERT INTO cascades.hidden VALUES (1, 10)");
            s.execute("GRANT SELECT, UPDATE, DELETE ON work.w_parent TO builder");
            s.execute("GRANT USAGE ON SCHEMA cascades TO builder");
            s.execute("GRANT SELECT ON cascades.\"Child\", cascades.grandchild, cascades.note TO builder");
        }
        ProfileRuntime runtime = server.runtime(server.profile("pg", "builder", "builder_pw")
                .access(AccessLevel.READ_WRITE).confirmChanges(false).schemas("work").build(), "builder_pw");
        try (ToolHarness tools = new ToolHarness(runtime)) {
            String delete = "DELETE FROM w_parent WHERE id = 1";
            CallToolResult dryRun = tools.call("execute_write", "connection", "pg", "sql", delete, "dry_run", true);
            assertThat(text(dryRun)).contains("deletes 2 rows in cascades.Child", "deletes 3 rows in cascades.grandchild",
                    "changes 1 row in cascades.note", "may change rows in cascades.hidden")
                    .doesNotContain("grandchild_1");
            assertThat(structured(dryRun)).containsEntry("affectedRows", 1L);

            // 1 + 2 + 3 + 1 rows: over a limit of 6, within one of 7. The table it cannot read stays out.
            CallToolResult over = tools.call("execute_write", "connection", "pg", "sql", delete, "max_affected_rows", 6);
            assertThat(text(over)).contains("changed 7 rows (6 of them through foreign keys)");
            assertThat(count(server, "SELECT count(*) FROM cascades.\"Child\"")).isEqualTo(3);

            assertThat(text(tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_parent SET (v, code) = (1, 11) WHERE id = 1", "dry_run", true)))
                    .contains("changes 1 row in cascades.note", "may change rows in cascades.hidden");
            assertThat(text(tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE w_parent SET v = 1 WHERE id = 1", "dry_run", true))).doesNotContain("foreign keys");

            CallToolResult done = tools.call("execute_write", "connection", "pg", "sql", delete, "max_affected_rows", 7);
            assertThat(structured(done)).as(text(done)).containsEntry("committed", true);
            assertThat(count(server, "SELECT count(*) FROM cascades.\"Child\"")).isEqualTo(1);
            assertThat(count(server, "SELECT count(*) FROM cascades.grandchild")).isEqualTo(1);
        }
    }

    private static void items(Server server, String name) throws SQLException {
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS work." + name);
            s.execute("CREATE TABLE work." + name + " (id serial PRIMARY KEY, grp int, v text)");
            s.execute("ALTER TABLE work." + name + " OWNER TO builder");
            s.execute("INSERT INTO work." + name + " (grp, v) VALUES (1, 'a'), (1, 'b'), (2, 'c')");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> preview(CallToolResult result) {
        assertThat(result.isError()).as(text(result)).isFalse();
        return (Map<String, Object>) structured(result).get("preview");
    }

    private static long count(Server server, String sql) throws SQLException {
        try (Connection c = server.superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
