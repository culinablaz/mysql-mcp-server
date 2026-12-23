package io.github.culinablaz.safersqlmcp.it;

import static io.github.culinablaz.safersqlmcp.it.ToolHarness.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.culinablaz.safersqlmcp.config.AccessLevel;
import io.github.culinablaz.safersqlmcp.dialect.postgres.sql.PostgresClassifier;
import io.github.culinablaz.safersqlmcp.it.PostgresServers.Server;

/**
 * Functions that act outside their transaction, on real PostgreSQL servers: user-defined ones are found by what
 * they do, and the built-in ones are all either refused by name or known to be harmless.
 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresFunctionsIT {

    /** Built-in volatile functions that change nothing beyond the statement, or that only a superuser may call to look. */
    private static final Set<String> HARMLESS = Set.of(
            "amvalidate", "array_sample", "array_shuffle", "bernoulli", "brinhandler", "bthandler", "clock_timestamp",
            "current_query", "currtid2", "currval", "dsnowball_init", "dsnowball_lexize", "gen_random_uuid",
            "ginhandler", "gisthandler", "hashhandler", "heap_tableam_handler", "lastval", "pg_available_wal_summaries",
            "pg_blocking_pids", "pg_collation_actual_version", "pg_control_checkpoint", "pg_control_init",
            "pg_control_recovery", "pg_control_system", "pg_current_logfile", "pg_current_wal_flush_lsn",
            "pg_current_wal_insert_lsn", "pg_current_wal_lsn", "pg_database_collation_actual_version",
            "pg_database_size", "pg_get_aios", "pg_get_backend_memory_contexts", "pg_get_dsm_registry_allocations",
            "pg_get_loaded_modules", "pg_get_multixact_members", "pg_get_multixact_stats", "pg_get_sequence_data",
            "pg_get_shmem_allocations", "pg_get_shmem_allocations_numa", "pg_get_wait_events",
            "pg_get_wal_replay_pause_state", "pg_get_wal_resource_managers", "pg_get_wal_summarizer_state",
            "pg_indexes_size", "pg_is_in_recovery", "pg_is_wal_replay_paused", "pg_isolation_test_session_is_blocked",
            "pg_jit_available", "pg_last_committed_xact", "pg_last_wal_receive_lsn", "pg_last_wal_replay_lsn",
            "pg_last_xact_replay_timestamp", "pg_lock_status", "pg_notification_queue_usage", "pg_partition_ancestors",
            "pg_partition_tree", "pg_prepared_xact", "pg_relation_size",
            "pg_safe_snapshot_blocking_pids", "pg_sequence_last_value", "pg_show_replication_origin_status",
            "pg_stat_clear_snapshot", "pg_stat_force_next_flush", "pg_stat_get_backend_io", "pg_stat_get_backend_wal",
            "pg_stat_get_io", "pg_stat_get_lock", "pg_stat_get_recovery_prefetch", "pg_stat_get_xact_blocks_fetched",
            "pg_stat_get_xact_blocks_hit", "pg_stat_get_xact_function_calls", "pg_stat_get_xact_function_self_time",
            "pg_stat_get_xact_function_total_time", "pg_stat_get_xact_numscans", "pg_stat_get_xact_tuples_deleted",
            "pg_stat_get_xact_tuples_fetched", "pg_stat_get_xact_tuples_hot_updated",
            "pg_stat_get_xact_tuples_inserted", "pg_stat_get_xact_tuples_newpage_updated",
            "pg_stat_get_xact_tuples_returned", "pg_stat_get_xact_tuples_updated", "pg_stat_have_stats",
            "pg_table_size", "pg_tablespace_size", "pg_total_relation_size", "pg_wal_summary_contents",
            "pg_xact_commit_timestamp", "pg_xact_commit_timestamp_origin", "pg_xact_status", "plpgsql_call_handler",
            "plpgsql_inline_handler", "plpgsql_validator", "random", "random_normal", "setseed", "spghandler", "system",
            "timeofday", "txid_status", "uuidv4", "uuidv7");

    private static final List<String> SETUP = List.of(
            "DROP SCHEMA IF EXISTS fn CASCADE",
            "CREATE SCHEMA fn",
            "CREATE EXTENSION dblink SCHEMA fn",
            "CREATE EXTENSION pgcrypto SCHEMA fn",
            "CREATE EXTENSION pg_trgm SCHEMA fn",
            "CREATE EXTENSION amcheck SCHEMA fn",
            "CREATE TABLE fn.log (id int)",
            "CREATE TABLE fn.item (id int, name text)",
            "INSERT INTO fn.item VALUES (1, 'a')",
            // changes data over a second connection, as its owner
            "CREATE FUNCTION fn.outside(i int) RETURNS text LANGUAGE sql STABLE SECURITY DEFINER AS "
                    + "$$ SELECT fn.dblink_exec('dbname=app user=postgres', 'INSERT INTO fn.log VALUES (' || i || ')') $$",
            "CREATE FUNCTION fn.behind(i int) RETURNS text LANGUAGE plpgsql AS $$ BEGIN RETURN fn.outside(i); END $$",
            "CREATE FUNCTION fn.\"Quoted One\"(i int) RETURNS text LANGUAGE sql AS $$ SELECT fn.behind(i) $$",
            "CREATE FUNCTION fn.quoting(i int) RETURNS text LANGUAGE sql AS $$ SELECT fn.\"Quoted One\"(i) $$",
            "CREATE FUNCTION fn.standard(i int) RETURNS text LANGUAGE sql BEGIN ATOMIC SELECT fn.outside(i); END",
            "CREATE FUNCTION fn.of_row(r fn.item) RETURNS text LANGUAGE sql AS $$ SELECT fn.outside(r.id) $$",
            "CREATE FUNCTION fn.step(s text, i int) RETURNS text LANGUAGE sql AS $$ SELECT fn.outside(i) $$",
            "CREATE AGGREGATE fn.gather(int) (SFUNC = fn.step, STYPE = text)",
            "CREATE FUNCTION fn.runs(q text) RETURNS void LANGUAGE plpgsql AS $$ BEGIN EXECUTE q; END $$",
            "CREATE FUNCTION fn.writes_file() RETURNS void LANGUAGE plpgsql AS "
                    + "$$ BEGIN COPY fn.item TO '/tmp/item.txt'; END $$",
            "CREATE FUNCTION fn.nap() RETURNS void LANGUAGE internal AS 'pg_backend_pid'",
            // harmless ones
            "CREATE FUNCTION fn.price(i int) RETURNS text LANGUAGE sql AS $$ SELECT 'EUR ' || i $$",
            "CREATE FUNCTION fn.count_items() RETURNS bigint LANGUAGE plpgsql AS "
                    + "$$ DECLARE n bigint; BEGIN SELECT count(*) INTO n FROM fn.item; RETURN n; END $$",
            "CREATE FUNCTION fn.again(i int) RETURNS int LANGUAGE sql AS $$ SELECT i $$",
            "CREATE OR REPLACE FUNCTION fn.again(i int) RETURNS int LANGUAGE sql AS "
                    + "$$ SELECT CASE WHEN i > 0 THEN fn.again(i - 1) ELSE 0 END $$",
            "GRANT USAGE ON SCHEMA fn TO reader, writer",
            "GRANT EXECUTE ON FUNCTION fn.bt_index_check(regclass) TO reader",
            "GRANT SELECT ON ALL TABLES IN SCHEMA fn TO reader, writer",
            "GRANT INSERT, UPDATE ON fn.item TO writer");

    static Stream<Server> servers() {
        return PostgresServers.all();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void functionsThatActOutsideTheTransactionAreRefused(Server server) throws Exception {
        try (Connection c = server.superuser(); Statement s = c.createStatement()) {
            for (String sql : SETUP) {
                s.execute(sql);
            }
        }
        // PostgreSQL's own read-only transaction does not stop it: that is why this server has to.
        try (Connection c = server.as("reader", "reader_pw"); Statement s = c.createStatement()) {
            s.execute("BEGIN READ ONLY");
            s.execute("SELECT fn.outside(0)");
            s.execute("ROLLBACK");
        }
        assertThat(logged(server)).isEqualTo(1);

        try (ToolHarness tools = new ToolHarness(server.runtime(server.profile("pg", "reader", "reader_pw").build(),
                "reader_pw"))) {
            for (String sql : List.of("SELECT fn.outside(1)", "SELECT FN . Outside /* c */ (1)", "SELECT fn.behind(1)",
                    "SELECT fn.\"Quoted One\"(1)", "SELECT fn.quoting(1)", "SELECT fn.standard(1)",
                    "SELECT fn.of_row(i) FROM fn.item i", "SELECT i.of_row FROM fn.item i",
                    "SELECT fn.gather(id) FROM fn.item", "SELECT fn.runs('SELECT 1')", "SELECT fn.writes_file()",
                    "SELECT fn.nap()", "EXPLAIN SELECT fn.outside(1)", "SELECT fn.bt_index_check('customers_pkey')",
                    "WITH a AS (SELECT fn.outside(1)) SELECT * FROM a")) {
                CallToolResult result = tools.call("run_query", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isTrue();
                assertThat(text(result)).as(sql).contains("outside the transaction");
            }
            CallToolResult explained = tools.call("explain_query", "connection", "pg", "sql", "SELECT fn.outside(1)");
            assertThat(explained.isError()).as(text(explained)).isTrue();
            for (String sql : List.of("SELECT fn.price(id), name FROM fn.item", "SELECT fn.count_items()",
                    "SELECT fn.again(3)", "SELECT fn.similarity('abc', 'abd')", "SELECT fn.digest('a', 'sha256')",
                    "SELECT fn.gen_salt('bf')", "SELECT count(*), max(id), gen_random_uuid() FROM fn.item",
                    "SHOW search_path", "SHOW TIME ZONE", "SHOW TRANSACTION ISOLATION LEVEL",
                    "SHOW plpgsql.variable_conflict")) {
                CallToolResult result = tools.call("run_query", "connection", "pg", "sql", sql);
                assertThat(result.isError()).as("%s: %s", sql, text(result)).isFalse();
            }
        }
        // A dry run and the affected-row limit promise a rollback, so writes refuse them too.
        try (ToolHarness tools = new ToolHarness(server.runtime(server.profile("pg", "writer", "writer_pw")
                .access(AccessLevel.READ_WRITE).build(), "writer_pw"))) {
            CallToolResult write = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE fn.item SET name = fn.outside(id) WHERE id = 1", "dry_run", true);
            assertThat(write.isError()).as(text(write)).isTrue();
            assertThat(text(write)).contains("outside the transaction");
            CallToolResult fine = tools.call("execute_write", "connection", "pg", "sql",
                    "UPDATE fn.item SET name = fn.price(id) WHERE id = 1");
            assertThat(fine.isError()).as(text(fine)).isFalse();
        }
        assertThat(logged(server)).isEqualTo(1);
    }

    /** A function a new PostgreSQL version adds fails here until someone decides which list it goes on. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    void everyVolatileBuiltInFunctionIsReviewed(Server server) throws Exception {
        Set<String> unknown = new TreeSet<>();
        try (Connection c = server.superuser(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT DISTINCT proname FROM pg_proc WHERE pronamespace = 'pg_catalog'::regnamespace "
                        + "AND provolatile = 'v' AND prorettype <> 'trigger'::regtype")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (!PostgresClassifier.isDenied(name) && !HARMLESS.contains(name) && !name.equals("nextval")) {
                    unknown.add(name);
                }
            }
        }
        assertThat(unknown).as("neither refused in PostgresClassifier nor listed as harmless").isEmpty();
    }

    private static long logged(Server server) throws SQLException {
        try (Connection c = server.superuser(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM fn.log")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
