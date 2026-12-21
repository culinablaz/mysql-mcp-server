package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.approval.SetupHost;
import io.github.culinablaz.mysqlmcp.audit.AuditLog;
import io.github.culinablaz.mysqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.mysqlmcp.exec.QueryExecutor;

/** What every tool needs. */
public record ToolContext(ConnectionRegistry registry, QueryExecutor executor, AuditLog audit, SetupHost setup,
        ServerNotices notices) {

    public ToolContext {
        setup = setup == null ? SetupHost.NONE : setup;
        notices = notices == null ? new ServerNotices() : notices;
    }

    public ToolContext(ConnectionRegistry registry, QueryExecutor executor, AuditLog audit, SetupHost setup) {
        this(registry, executor, audit, setup, null);
    }

    public ToolContext(ConnectionRegistry registry, QueryExecutor executor, AuditLog audit) {
        this(registry, executor, audit, SetupHost.NONE);
    }
}
