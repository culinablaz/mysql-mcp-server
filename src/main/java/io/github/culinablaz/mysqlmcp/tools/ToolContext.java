package io.github.culinablaz.mysqlmcp.tools;

import io.github.culinablaz.mysqlmcp.audit.AuditLog;
import io.github.culinablaz.mysqlmcp.db.ConnectionRegistry;
import io.github.culinablaz.mysqlmcp.exec.QueryExecutor;

/** What every tool needs. */
public record ToolContext(ConnectionRegistry registry, QueryExecutor executor, AuditLog audit) {
}
