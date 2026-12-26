package io.github.culinablaz.safersqlmcp.tools;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema;

import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.safersqlmcp.db.ProfileRuntime;
import io.github.culinablaz.safersqlmcp.exec.QueryResult;
import io.github.culinablaz.safersqlmcp.sql.Classification;
import io.github.culinablaz.safersqlmcp.sql.ColumnChange;
import io.github.culinablaz.safersqlmcp.sql.SqlEngine;
import io.github.culinablaz.safersqlmcp.sql.SqlRejectedException;
import io.github.culinablaz.safersqlmcp.sql.TableRef;
import io.github.culinablaz.safersqlmcp.sql.Tier;

/**
 * {@code execute_ddl}: CREATE, ALTER, DROP, TRUNCATE or RENAME of a table, view or index.
 * Runs only on connections with {@code access: ddl}; DROP and TRUNCATE also need
 * {@code allowDrop: true}.
 */
public final class ExecuteDdlTool extends AbstractTool {

    public static final String NAME = "execute_ddl";
    private static final int MAX_COLUMNS = 5000;
    static final String NOTE = "DDL commits immediately and cannot be rolled back.";

    public ExecuteDdlTool(ToolContext context) {
        super(context);
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.connection(),
                        "sql", Schemas.string("One CREATE, ALTER, DROP, TRUNCATE or RENAME statement")),
                        "connection", "sql"))
                .title("Execute DDL")
                .description("Create, alter, drop, truncate or rename a table, view or index, on a connection whose "
                        + "access allows schema changes (list_connections). " + NOTE
                        + " If the user expects to undo it, tell them before running it.")
                .annotations(DESTRUCTIVE)
                .meta(ApprovalCardTool.cardFor(context))
                .build();
    }

    @Override
    protected CallToolResult execute(Invocation call)
            throws InvalidArgumentException, SqlRejectedException, ConnectionUnavailableException, SQLException {
        ProfileRuntime runtime = call.connection();
        String sql = call.requiredString("sql");
        call.recordSql(sql);
        Classification c = runtime.policy().check(sql, Tier.DDL);
        call.statementType = c.label();
        UserApproval.Outcome approval = null;
        SetupHost.Change change = null;
        if (runtime.profile().confirmChanges()) {
            List<SchemaChange.Table> tables = tables(runtime, c);
            ColumnChange column = runtime.policy().engine().columnChange(c);
            String line = tables.isEmpty() ? null : "Tables it changes: "
                    + tables.stream().map(SchemaChange.Table::line).collect(Collectors.joining(", ")) + ".";
            change = new SetupHost.Change(runtime.name(), c.label(), sql.strip(), -1, null,
                    line, c.dropsData() ? "It deletes data and cannot be undone." : NOTE,
                    call.callKey())
                    .with(SchemaChange.describe(c, tables, column, columnType(runtime, tables, column)));
            approval = UserApproval.ask(context, call, change);
            if (!approval.approved()) {
                call.statementType = c.label() + " (" + approval.status().wireName() + ")";
                String message = UserApproval.refusal(approval, runtime.name());
                if (approval.status() == ChangeStatus.BUSY || approval.status() == ChangeStatus.UNAVAILABLE) {
                    return error(message);
                }
                Map<String, Object> structured = new LinkedHashMap<>();
                structured.put("success", false);
                structured.put("statementType", c.label());
                structured.put("note", message);
                structured.putAll(UserApproval.refusedStructured(approval));
                return success(structured);
            }
            call.statementType = c.label() + " (approved)";
        }
        long start = System.nanoTime();
        List<String> warnings = change == null ? context.executor().ddl(runtime, c)
                : UserApproval.follow(context.setup(), change, runtime.profile(),
                        () -> context.executor().ddl(runtime, c), r -> null, r -> null);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("success", true);
        structured.put("statementType", c.label());
        structured.put("warnings", warnings);
        String note = runtime.profile().allowDrop() ? NOTE : NOTE + " Undoing it needs DROP or ALTER ... DROP, "
                + "which connection '" + runtime.name() + "' does not allow.";
        structured.put("note", note);
        structured.put("elapsedMs", elapsedMs);
        if (approval != null) {
            structured.put("approval", "approved");
            if (approval.note() != null) {
                structured.put("userNote", approval.note());
            }
        }
        return success(structured);
    }

    /** The tables it names, with the server's row estimates. */
    private List<SchemaChange.Table> tables(ProfileRuntime runtime, Classification c) {
        List<SchemaChange.Table> out = new ArrayList<>();
        for (TableRef t : c.targets()) {
            String schema = t.schemaOr(runtime.policy().defaultSchema());
            Boolean exists = null;
            Long rows = null;
            if (schema != null) {
                try {
                    QueryResult r = context.executor().metadata(runtime, runtime.dialect().catalog().rowEstimate(),
                            List.of(schema, t.name()), 1);
                    exists = !r.rows().isEmpty();
                    Object estimate = exists ? r.rows().get(0).get(0) : null;
                    rows = estimate == null ? null : Long.valueOf(estimate.toString());
                } catch (SQLException | ConnectionUnavailableException e) {
                    exists = null; // the question is worth asking without the estimate
                }
            }
            out.add(new SchemaChange.Table(schema, t.name(), exists, rows));
        }
        return out;
    }

    /** The type of the one column it drops, or {@code null}. */
    private String columnType(ProfileRuntime runtime, List<SchemaChange.Table> tables, ColumnChange column) {
        if (column == null || !column.drops() || tables.size() != 1 || tables.get(0).schema() == null) {
            return null;
        }
        SqlEngine engine = runtime.policy().engine();
        try {
            QueryResult r = context.executor().metadata(runtime, runtime.dialect().catalog().columns(),
                    List.of(tables.get(0).schema(), tables.get(0).name()), MAX_COLUMNS);
            return r.rows().stream().filter(row -> engine.nameKey(String.valueOf(row.get(0)))
                    .equals(engine.nameKey(column.column()))).map(row -> String.valueOf(row.get(1))).findFirst().orElse(null);
        } catch (SQLException | ConnectionUnavailableException e) {
            return null;
        }
    }
}
