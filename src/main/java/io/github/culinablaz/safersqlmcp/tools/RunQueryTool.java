package io.github.culinablaz.safersqlmcp.tools;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema;

import io.github.culinablaz.safersqlmcp.approval.ChangeDetails;
import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.safersqlmcp.db.ErrorMessages;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.dialect.PlanStep;
import io.github.culinablaz.safersqlmcp.exec.QueryResult;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.StatementKind;
import io.github.culinablaz.safersqlmcp.sql.Tier;

/**
 * {@code run_query}: one read statement in a read-only transaction that is always rolled back. A read
 * that runs past the connection's time limit is offered to the user, who may let it run once more with
 * up to {@code maxApprovedQueryTimeoutSeconds}. The agent cannot answer that question.
 */
public final class RunQueryTool extends AbstractTool {

    public static final String NAME = "run_query";

    public RunQueryTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.readConnection(),
                        "sql", Schemas.string("One SELECT, WITH, TABLE, VALUES, SHOW, DESCRIBE or EXPLAIN statement"),
                        "max_rows", Schemas.integer("Return at most this many rows (capped by the connection)", 1,
                                10_000)),
                        "sql"))
                .title("Run read-only query")
                .description("Run one read-only SQL query (SELECT, SHOW, ...) on a MySQL, MariaDB or PostgreSQL database. "
                        + "Always add LIMIT. Rows come back as arrays in column order; BIGINT and DECIMAL as strings.")
                .annotations(READ_ONLY)
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.readConnection();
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
            SQLException timeout) throws SQLException, ConnectionUnavailableException, SqlRejectedException {
        Limits limits = runtime.profile().limits();
        int longer = limits.maxApprovedQueryTimeoutSeconds();
        List<PlanStep> plan = planFacts(runtime, c);
        String stopped = "It was stopped after the connection's " + limits.queryTimeoutSeconds() + "-second limit.";
        String planText = plan.isEmpty() ? null : "What the plan expects to read (estimates):\n- " + plan.stream().map(PlanStep::toString).collect(Collectors.joining("\n- "));
        SetupHost.Change ask = new SetupHost.Change(runtime.name(), c.label(), c.sql().strip(), -1, null, planText,
                stopped, call.callKey(), longer,
                ChangeDetails.read(plan.stream().map(PlanStep::toMap).toList()));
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
            long start = System.nanoTime();
            result = UserApproval.follow(context.setup(), ask, runtime.profile(),
                    () -> context.executor().query(runtime, c, maxRows, limits.withQueryTimeout(longer)), r -> null,
                    r -> "It finished in " + seconds(System.nanoTime() - start) + ".");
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

    private static String seconds(long nanos) {
        long s = Math.max(1, Math.round(nanos / 1e9));
        return s == 1 ? "1 second" : s + " seconds";
    }

    /** What EXPLAIN says each table read will cost, in words; empty when there is no plan to show. */
    private List<PlanStep> planFacts(ProfileRuntime runtime, Classification c) {
        if (c.kind() != StatementKind.SELECT) {
            return List.of();
        }
        try {
            return context.executor().inReadTransaction(runtime, connection -> runtime.dialect().planFacts(connection,
                    c.sql(), runtime.profile().limits().readBackstopSeconds()));
        } catch (SQLException | ConnectionUnavailableException | RuntimeException e) {
            return List.of(); // the question is still worth asking without the plan
        }
    }
}
