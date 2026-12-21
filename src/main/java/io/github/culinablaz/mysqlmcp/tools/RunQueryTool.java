package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ErrorMessages;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Classification;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.StatementKind;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Tier;
import io.github.culinablaz.mysqlmcp.exec.QueryResult;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code run_query}: one read statement in a read-only transaction that is always rolled back. A read
 * that runs past the connection's time limit is offered to the user, who may let it run once more with
 * up to {@code maxApprovedQueryTimeoutSeconds}. The agent cannot answer that question.
 */
public final class RunQueryTool extends AbstractTool {

    public static final String NAME = "run_query";

    private final List<String> connections;

    public RunQueryTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("One SELECT, WITH, TABLE, VALUES, SHOW, DESCRIBE or EXPLAIN statement"),
                        "max_rows", Schemas.integer("Return at most this many rows (capped by the connection)", 1,
                                10_000)),
                        Schemas.readRequired(connections, "sql")))
                .title("Run read-only query")
                .description("Run one read-only SQL query (SELECT, SHOW, ...) on a MySQL or MariaDB database. "
                        + "Always add LIMIT. Rows come back as arrays in column order; BIGINT and DECIMAL as strings.")
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection(connections);
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        int cap = runtime.profile().limits().maxRows();
        int maxRows = Math.min(cap, call.optionalInt("max_rows", cap, 1, 10_000));
        Classification c = runtime.policy().check(sql, Tier.READ);
        call.statementType = c.label();
        QueryResult result;
        try {
            result = context.executor().query(runtime, c, maxRows);
        } catch (SQLException e) {
            Limits limits = runtime.profile().limits();
            if (!ErrorMessages.isTimeout(e, runtime.profile()) || !limits.asksBeforeLongerRuns()) {
                throw e;
            }
            return askForLongerRun(call, runtime, c, maxRows, e);
        }
        call.rows = (long) result.rowCount();
        return data(result.toStructured());
    }

    private CallToolResult askForLongerRun(Invocation call, ProfileRuntime runtime, Classification c, int maxRows,
            SQLException timeout) throws SQLException, ConnectionUnavailableException {
        Limits limits = runtime.profile().limits();
        int longer = limits.maxApprovedQueryTimeoutSeconds();
        List<String> plan = planFacts(runtime, c);
        String stopped = "It was stopped after the connection's " + limits.queryTimeoutSeconds() + "-second limit.";
        String planText = plan.isEmpty() ? null : "What the plan expects to read (estimates):\n- " + String.join("\n- ", plan);
        SetupHost.Change ask = new SetupHost.Change(runtime.name(), c.label(), c.sql().strip(), -1, null, planText,
                stopped, call.callKey(), longer);
        UserApproval.Outcome answer = UserApproval.ask(context, call, ask);
        if (answer.status() == ChangeStatus.UNAVAILABLE) {
            throw timeout; // nobody to ask: the usual timeout message
        }
        if (!answer.approved()) {
            call.statementType = c.label() + " (longer run " + answer.status().wireName() + ")";
            return error(UserApproval.longReadRefusal(answer));
        }
        call.statementType = c.label() + " (longer run approved)";
        QueryResult result;
        try {
            result = context.executor().query(runtime, c, maxRows, limits.withQueryTimeout(longer));
        } catch (SQLException e) {
            if (ErrorMessages.isTimeout(e, runtime.profile())) {
                return error("The user let this statement run for up to " + longer + " seconds, and it was stopped "
                        + "again. Tell the user; do not split it into smaller pieces, which gives totals from "
                        + "different moments. An index, or a narrower question, is the way forward.");
            }
            throw e;
        }
        call.rows = (long) result.rowCount();
        Map<String, Object> out = new LinkedHashMap<>(result.toStructured());
        out.put("note", "The user approved one run of up to " + longer + " seconds for this statement. Ask again "
                + "before running another statement this slow.");
        if (answer.note() != null) {
            out.put("userNote", answer.note());
        }
        return data(out);
    }

    /** What EXPLAIN says each table read will cost, in words; empty when there is no plan to show. */
    private List<String> planFacts(ProfileRuntime runtime, Classification c) {
        if (c.kind() != StatementKind.SELECT) {
            return List.of();
        }
        try {
            return context.executor().inReadTransaction(runtime, connection -> {
                List<String> out = new ArrayList<>();
                try (Statement s = connection.createStatement()) {
                    s.setEscapeProcessing(false);
                    s.setQueryTimeout(runtime.profile().limits().queryTimeoutSeconds());
                    try (ResultSet rs = s.executeQuery("EXPLAIN " + c.sql())) {
                        while (rs.next() && out.size() < 6) {
                            String fact = planFact(rs.getString("table"), rs.getString("type"), rs.getString("key"),
                                    rs.getObject("rows"));
                            if (fact != null) {
                                out.add(fact);
                            }
                        }
                    }
                }
                return out;
            });
        } catch (SQLException | ConnectionUnavailableException | RuntimeException e) {
            return List.of(); // the question is still worth asking without the plan
        }
    }

    static String planFact(String table, String type, String key, Object rows) {
        if (table == null || rows == null) {
            return null;
        }
        String count = NumberFormat.getIntegerInstance(Locale.ROOT).format(Long.parseLong(rows.toString()));
        String how = switch (type == null ? "" : type) {
            case "ALL" -> "reads every row, no index used";
            case "index" -> "reads the whole index " + key;
            default -> key == null ? "reads rows" : "uses index " + key;
        };
        return table + ": " + how + ", about " + count + " rows";
    }
}
