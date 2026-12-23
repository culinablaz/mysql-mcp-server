package io.github.culinablaz.safersqlmcp.tools;

import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.audit.AuditLog;
import io.github.culinablaz.safersqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.safersqlmcp.exec.QueryExecutor;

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
