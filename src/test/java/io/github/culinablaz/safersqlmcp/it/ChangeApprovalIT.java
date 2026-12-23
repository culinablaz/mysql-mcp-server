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
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.TestProfiles;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.it.MySqlServers.Server;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/** The before/after preview of a write, and changes that wait for the user's approval, on every server. */
@Testcontainers(disabledWithoutDocker = true)
// Both classes drop and recreate app.w_items: they take turns (classes otherwise run side by side).
@ResourceLock("app.w_items")
class ChangeApprovalIT {

    static Stream<Server> servers() {
        return MySqlServers.all();
    }

    /** Stands in for the user at the setup page: keeps what it was shown and answers as told. */
    static final class FakeUser implements SetupHost {
        final List<Change> shown = new ArrayList<>();
        Approval answer = new Approval(ChangeStatus.APPROVED, null);
        SqlAction meanwhile = () -> { };
        final List<String> told = new ArrayList<>();

        @Override
        public void changeRan(Change change, boolean ok, String message) {
            told.add(ok + ": " + message);
        }

        @Override
        public boolean proposalsEnabled() {
            return false;
        }

        @Override
        public String open() throws UnavailableException {
            throw new UnavailableException("not here");
        }

        @Override
        public Answer propose(Proposal proposal, Consumer<String> progress) throws UnavailableException {
            throw new UnavailableException("not here");
        }

        @Override
        public Approval confirmChange(Change change, Consumer<String> progress) {
            shown.add(change);
            try {
                meanwhile.run();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            return answer;
        }
    }

    interface SqlAction {
        void run() throws SQLException;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aDryRunShowsTheRowsBeforeAndAfter(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(runtime(server, rw(server, false)))) {
            CallToolResult update = dryRun(tools, "UPDATE w_items SET v = v + 10 WHERE grp = 1");
            assertThat(preview(update).get("rows").toString()).contains("{before=[1, 1], after=[1, 11]}",
                    "{before=[3, 3], after=[3, 13]}");
            assertThat(preview(update)).containsEntry("kind", "update").containsEntry("columns", List.of("id", "v"))
                    .containsEntry("keyColumns", List.of("id"));

            CallToolResult delete = dryRun(tools, "DELETE FROM w_items WHERE id = 4");
            assertThat(preview(delete)).containsEntry("kind", "delete").containsEntry("columns", List.of("id", "grp", "v"));
            assertThat(preview(delete).get("rows").toString()).contains("{before=[4, 2, 4], after=null}");

            CallToolResult insert = dryRun(tools, "INSERT INTO w_items (grp, v) VALUES (9, 90), (9, 91)");
            assertThat(preview(insert).get("rows").toString()).contains(", 9, 90]}", ", 9, 91]}");
            assertThat(preview(insert)).containsEntry("kind", "insert");

            CallToolResult unchanged = dryRun(tools, "UPDATE w_items SET v = 5 WHERE id = 5");
            assertThat(preview(unchanged).get("note").toString()).contains("No values change");

            CallToolResult replace = dryRun(tools, "REPLACE INTO w_items (id, grp, v) VALUES (1, 1, 7)");
            assertThat(preview(replace)).containsEntry("kind", "other");
            assertThat(preview(replace).get("note").toString()).contains("No row preview");

            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
            assertThat(count(server, "SELECT SUM(v) FROM app.w_items")).isEqualTo(15);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void anInsertThatGivesItsOwnKeysShowsTheNewRows(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_codes");
            s.execute("CREATE TABLE app.w_codes (code VARCHAR(20), part INT, label VARCHAR(20) DEFAULT 'none', PRIMARY KEY (code, part))");
            s.execute("INSERT INTO app.w_codes VALUES ('old', 1, 'there')");
        }
        try (ToolHarness tools = new ToolHarness(runtime(server, rw(server, false)))) {
            CallToolResult insert = dryRun(tools, "INSERT INTO w_codes (part, code) VALUES (-1, 'it''s'), (2, \"b\")");
            assertThat(preview(insert)).containsEntry("kind", "insert").containsEntry("keyColumns", List.of("code", "part"));
            assertThat(preview(insert).get("rows").toString()).contains("[b, 2, none]", "[it's, -1, none]");

            // A row that was there already is not shown as new, and a computed key is not guessed at.
            CallToolResult ignored = dryRun(tools, "INSERT IGNORE INTO w_codes (code, part) VALUES ('old', 1), ('new', 1)");
            assertThat(preview(ignored)).containsEntry("kind", "other");
            CallToolResult computed = dryRun(tools, "INSERT INTO w_codes (code, part) VALUES (CONCAT('a', 'b'), 1)");
            assertThat(preview(computed).get("note").toString()).contains("the values are in the statement");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aChangeDeepInALongValueIsShown(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_long");
            s.execute("CREATE TABLE app.w_long (id INT PRIMARY KEY, body TEXT)");
            s.execute("INSERT INTO app.w_long VALUES (1, CONCAT(REPEAT('a', 3000), 'live', REPEAT('b', 3000)))");
        }
        try (ToolHarness tools = new ToolHarness(runtime(server, rw(server, false)))) {
            CallToolResult update = dryRun(tools, "UPDATE w_long SET body = REPLACE(body, 'live', 'test') WHERE id = 1");
            assertThat(preview(update)).containsEntry("columns", List.of("id", "body"));
            assertThat(preview(update).get("rows").toString()).contains("aliveb", "atestb").hasSizeLessThan(600);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void thePreviewKeepsMasksAndSaysWhatItCannotShow(Server server) throws Exception {
        resetItems(server);
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_nokey");
            s.execute("CREATE TABLE app.w_nokey (a INT, b INT)");
            s.execute("INSERT INTO app.w_nokey VALUES (1, 1), (2, 2)");
        }
        try (ToolHarness tools = new ToolHarness(runtime(server, rw(server, false).maskColumns("v")))) {
            CallToolResult masked = dryRun(tools, "UPDATE w_items SET v = 99 WHERE id = 1");
            assertThat(preview(masked).get("note").toString()).contains("No visible values change", "Masked columns (v)")
                    .doesNotContain("No values change");
            assertThat(text(masked)).doesNotContain("99");

            CallToolResult noKey = dryRun(tools, "UPDATE w_nokey SET b = 5 WHERE a = 1 LIMIT 1");
            assertThat(preview(noKey).get("note").toString()).contains("no primary key");
            assertThat(preview(noKey).get("rows").toString()).contains("after=null");

            CallToolResult newKey = dryRun(tools, "UPDATE w_items SET id = 50 WHERE id = 2");
            assertThat(preview(newKey).get("note").toString()).contains("It changes the rows' key");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void anApprovedChangeRunsAndTheAgentReadsTheUsersNote(Server server) throws Exception {
        resetItems(server);
        FakeUser user = new FakeUser();
        user.answer = new SetupHost.Approval(ChangeStatus.APPROVED, "fine, it's the test data");
        try (ToolHarness tools = new ToolHarness(user, runtime(server, rw(server, true)))) {
            CallToolResult result = write(tools, "UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(result.isError()).as(text(result)).isFalse();
            assertThat(structured(result)).containsEntry("committed", true).containsEntry("approval", "approved")
                    .containsEntry("userNote", "fine, it's the test data");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isEqualTo(3);

            SetupHost.Change asked = user.shown.get(0);
            assertThat(asked.connection()).isEqualTo("rw");
            assertThat(asked.sql()).isEqualTo("UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(asked.affectedRows()).isEqualTo(3);
            assertThat(asked.previewText()).contains("id = 1, v = 1 → 0.", "id = 2, v = 2 → 0.", "id = 3, v = 3 → 0.");
            assertThat(asked.preview()).containsEntry("kind", "update");
            assertThat(asked.details().verb()).isEqualTo("update");
            assertThat(asked.details().tables()).containsExactly("app.w_items");
            assertThat(user.told).containsExactly("true: null");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void aRejectedChangeRunsNothing(Server server) throws Exception {
        resetItems(server);
        FakeUser user = new FakeUser();
        user.answer = new SetupHost.Approval(ChangeStatus.REJECTED, "not these rows");
        try (ToolHarness tools = new ToolHarness(user, runtime(server, rw(server, true)))) {
            CallToolResult result = write(tools, "DELETE FROM w_items WHERE grp = 2");
            assertThat(result.isError()).isFalse();
            assertThat(text(result)).contains("rejected", "\"not these rows\"", "Ask them");
            assertThat(structured(result)).containsEntry("committed", false).containsEntry("approval", "rejected")
                    .containsEntry("userNote", "not these rows");
            assertThat(user.shown.get(0).previewText()).contains("Rows it would delete:");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);

            user.answer = new SetupHost.Approval(ChangeStatus.EXPIRED, null);
            CallToolResult late = write(tools, "DELETE FROM w_items WHERE grp = 2");
            assertThat(text(late)).contains("did not answer");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);

            user.answer = new SetupHost.Approval(ChangeStatus.BUSY, null);
            CallToolResult busy = write(tools, "DELETE FROM w_items WHERE grp = 2");
            assertThat(busy.isError()).isTrue();
            assertThat(text(busy)).contains("Another change is waiting");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items")).isEqualTo(5);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void withNoWayToAskNothingRuns(Server server) throws Exception {
        resetItems(server);
        try (ToolHarness tools = new ToolHarness(SetupHost.NONE, runtime(server, rw(server, true)))) {
            CallToolResult result = write(tools, "UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(result.isError()).isTrue();
            assertThat(text(result)).contains("needs the user's approval", "Nothing was changed",
                    "a go-ahead in chat does not");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void dataThatChangesWhileTheUserLooksIsNotChangedUnseen(Server server) throws Exception {
        resetItems(server);
        FakeUser user = new FakeUser();
        user.meanwhile = () -> {
            try (Connection c = server.root(); Statement s = c.createStatement()) {
                s.execute("INSERT INTO app.w_items (grp, v) VALUES (1, 7)");
            }
        };
        try (ToolHarness tools = new ToolHarness(user, runtime(server, rw(server, true)))) {
            CallToolResult result = write(tools, "UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(structured(result)).containsEntry("committed", false).containsEntry("rolledBack", true);
            assertThat(text(result)).contains("it now changes 4 rows, but the user approved 3");
            assertThat(user.told).singleElement().asString().startsWith("false: The data changed while you were looking");
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void noQuestionForDryRunsEmptyChangesOrChangesOverTheLimit(Server server) throws Exception {
        resetItems(server);
        FakeUser user = new FakeUser();
        try (ToolHarness tools = new ToolHarness(user, runtime(server, rw(server, true)
                .limits(new Limits(200, 1000, 64, 15, 5, 2))))) {
            assertThat(structured(dryRun(tools, "DELETE FROM w_items WHERE id = 1"))).containsEntry("dryRun", true);
            CallToolResult none = write(tools, "UPDATE w_items SET v = 1 WHERE id = 999");
            assertThat(text(none)).contains("changes no rows", "not asked");
            CallToolResult tooMany = write(tools, "UPDATE w_items SET v = 0 WHERE grp = 1");
            assertThat(structured(tooMany)).containsEntry("rolledBack", true);
            assertThat(text(tooMany)).contains("more than the limit of 2");
            assertThat(user.shown).isEmpty();
            assertThat(count(server, "SELECT COUNT(*) FROM app.w_items WHERE v = 0")).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void schemaChangesWaitForApprovalToo(Server server) throws Exception {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.ddl_approved");
        }
        FakeUser user = new FakeUser();
        user.answer = new SetupHost.Approval(ChangeStatus.REJECTED, null);
        ProfileRuntime ddl = server.runtime(server.profile("ddl", "mcp_rw", "rw_pw", AccessLevel.DDL)
                .confirmChanges(true).allowDrop(true).build(), "rw_pw");
        try (ToolHarness tools = new ToolHarness(user, ddl)) {
            String create = "CREATE TABLE ddl_approved (id INT PRIMARY KEY)";
            CallToolResult rejected = tools.call("execute_ddl", "connection", "ddl", "sql", create);
            assertThat(rejected.isError()).isFalse();
            assertThat(structured(rejected)).containsEntry("success", false).containsEntry("approval", "rejected");
            assertThat(tableExists(server, "ddl_approved")).isFalse();
            SetupHost.Change asked = user.shown.get(0);
            assertThat(asked.affectedRows()).isEqualTo(-1);
            assertThat(asked.previewText()).isEqualTo("Tables it changes: app.ddl_approved (does not exist yet).");
            assertThat(asked.warning()).contains("cannot be rolled back");

            user.answer = new SetupHost.Approval(ChangeStatus.APPROVED, null);
            CallToolResult approved = tools.call("execute_ddl", "connection", "ddl", "sql", create);
            assertThat(structured(approved)).as(text(approved)).containsEntry("success", true)
                    .containsEntry("approval", "approved");
            assertThat(tableExists(server, "ddl_approved")).isTrue();
            CallToolResult alter = tools.call("execute_ddl", "connection", "ddl", "sql",
                    "ALTER TABLE ddl_approved ADD COLUMN note VARCHAR(10)");
            assertThat(structured(alter)).as(text(alter)).containsEntry("success", true);
            assertThat(user.shown.get(2).previewText()).isEqualTo("Tables it changes: app.ddl_approved (about 0 rows).");
            assertThat(user.shown.get(2).details().summary()).isEqualTo("Add column note to ddl_approved");
            assertThat(asked.details().summary()).isEqualTo("Create table ddl_approved");
            assertThat(user.told).containsExactly("true: null", "true: null");
            user.answer = new SetupHost.Approval(ChangeStatus.REJECTED, null);
            tools.call("execute_ddl", "connection", "ddl", "sql", "ALTER TABLE ddl_approved DROP COLUMN note");
            assertThat(user.shown.get(3).details().facts()).containsExactly(
                    List.of("Removes", "the column ddl_approved.note (varchar(10))"),
                    List.of("Deletes", "its value in about 0 rows"));
        }
    }

    private static TestProfiles.Builder rw(Server server, boolean confirm) {
        return server.profile("rw", "mcp_rw", "rw_pw", AccessLevel.READ_WRITE).confirmChanges(confirm)
                .limits(new Limits(200, 1000, 64, 15, 5, 100));
    }

    private static ProfileRuntime runtime(Server server, TestProfiles.Builder profile) {
        return server.runtime(profile.build(), "rw_pw");
    }

    private static CallToolResult dryRun(ToolHarness tools, String sql) {
        CallToolResult result = tools.call("execute_write", "connection", "rw", "sql", sql, "dry_run", true);
        assertThat(result.isError()).as(text(result)).isFalse();
        return result;
    }

    private static CallToolResult write(ToolHarness tools, String sql) {
        return tools.call("execute_write", "connection", "rw", "sql", sql);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> preview(CallToolResult result) {
        return (Map<String, Object>) structured(result).get("preview");
    }

    private static void resetItems(Server server) throws SQLException {
        try (Connection c = server.root(); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS app.w_items");
            s.execute("CREATE TABLE app.w_items (id INT AUTO_INCREMENT PRIMARY KEY, grp INT, v INT, KEY (grp))");
            s.execute("INSERT INTO app.w_items (grp, v) VALUES (1, 1), (1, 2), (1, 3), (2, 4), (2, 5)");
        }
    }

    private static boolean tableExists(Server server, String table) throws SQLException {
        return count(server, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'app' "
                + "AND TABLE_NAME = '" + table + "'") > 0;
    }

    private static long count(Server server, String sql) throws SQLException {
        try (Connection c = server.root(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
