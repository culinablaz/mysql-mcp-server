package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.ChangeStatus;
import io.github.culinablaz.mysqlmcp.approval.InvalidArgumentException;
import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.github.culinablaz.mysqlmcp.db.ConnectionUnavailableException;
import io.github.culinablaz.mysqlmcp.db.ProfileRuntime;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Classification;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.SqlRejectedException;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.TableRef;
import io.github.culinablaz.mysqlmcp.dialect.mysql.sql.Tier;
import io.github.culinablaz.mysqlmcp.exec.QueryResult;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;

/**
 * {@code execute_ddl}: CREATE, ALTER, DROP, TRUNCATE or RENAME of a table, view or index.
 * Registered only when at least one connection has {@code access: ddl}. DROP and TRUNCATE also
 * need {@code allowDrop: true}.
 */
public final class ExecuteDdlTool extends AbstractTool {

    public static final String NAME = "execute_ddl";
    static final String NOTE = "DDL commits immediately and cannot be rolled back.";

    private final List<String> connections;

    public ExecuteDdlTool(ToolContext context, List<String> connections) {
        super(context);
        this.connections = connections;
    }

    @Override
    public McpSchema.Tool definition() {
        return McpSchema.Tool.builder(NAME, Schemas.object(Schemas.props(
                        "connection", Schemas.enumOf(null, connections),
                        "sql", Schemas.string("One CREATE, ALTER, DROP, TRUNCATE or RENAME statement")),
                        "connection", "sql"))
                .title("Execute DDL")
                .description("Create, alter, drop, truncate or rename a table, view or index. " + NOTE
                        + " If the user expects to undo it, tell them before running it.")
                .annotations(DESTRUCTIVE)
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
        if (runtime.profile().confirmChanges()) {
            SetupHost.Change change = new SetupHost.Change(runtime.name(), c.label(), sql.strip(), -1, null,
                    tablesLine(runtime, c), c.dropsData() ? "It deletes data and cannot be undone." : NOTE,
                    call.callKey());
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
        List<String> warnings = context.executor().ddl(runtime, c);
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

    /** "Tables it changes: app.orders (about 1200 rows)." from the server's row estimates. */
    private String tablesLine(ProfileRuntime runtime, Classification c) {
        List<String> parts = new ArrayList<>();
        for (TableRef t : c.targets()) {
            String schema = t.schemaOr(runtime.profile().database());
            if (schema == null) {
                parts.add(t.name());
                continue;
            }
            String name = schema + "." + t.name();
            try {
                QueryResult r = context.executor().metadata(runtime, "SELECT TABLE_ROWS FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?", List.of(schema, t.name()), 1);
                if (r.rows().isEmpty()) {
                    parts.add(name + " (does not exist yet)");
                } else {
                    Object rows = r.rows().get(0).get(0);
                    parts.add(name + (rows == null ? "" : " (about " + rows + " rows)"));
                }
            } catch (SQLException | ConnectionUnavailableException e) {
                parts.add(name);
            }
        }
        return parts.isEmpty() ? null : "Tables it changes: " + String.join(", ", parts) + ".";
    }
}
