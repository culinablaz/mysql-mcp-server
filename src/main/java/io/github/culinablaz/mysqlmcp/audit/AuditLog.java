package io.github.culinablaz.mysqlmcp.audit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.mysqlmcp.config.AuditConfig;
import io.github.culinablaz.mysqlmcp.config.FilePermissions;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends one JSON line per tool call. The file is created readable by its owner only. A
 * failure to write is logged and does not fail the tool call.
 */
public final class AuditLog implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AuditLog.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final boolean logSql;
    private final BufferedWriter writer;
    private final Path file;
    private boolean failed;

    private AuditLog(boolean logSql, BufferedWriter writer, Path file) {
        this.logSql = logSql;
        this.writer = writer;
        this.file = file;
    }

    /** An audit log that writes nothing. */
    public static AuditLog disabled() {
        return new AuditLog(false, null, null);
    }

    public static AuditLog open(AuditConfig config) throws IOException {
        if (!config.enabled()) {
            return disabled();
        }
        Path file = config.file().toAbsolutePath();
        if (file.getParent() != null) {
            FilePermissions.createPrivateDirectories(file.getParent());
        }
        boolean created = !Files.exists(file);
        BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        if (created) {
            FilePermissions.restrictToOwner(file);
        }
        return new AuditLog(config.logSql(), writer, file);
    }

    public Path file() {
        return file;
    }

    public synchronized void record(AuditEvent event) {
        if (writer == null) {
            return;
        }
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("time", event.time().toString());
        put(line, "client", event.client());
        line.put("tool", event.tool());
        put(line, "connection", event.connection());
        put(line, "statementType", event.statementType());
        if (logSql) {
            put(line, "sql", event.sql());
        }
        put(line, "rows", event.rows());
        put(line, "affectedRows", event.affectedRows());
        line.put("durationMs", event.durationMs());
        line.put("outcome", event.outcome());
        put(line, "error", event.error());
        try {
            writer.write(JSON.writeValueAsString(line));
            writer.newLine();
            writer.flush();
            failed = false;
        } catch (IOException | RuntimeException e) {
            if (!failed) {
                LOG.error("Cannot write the audit log {}: {}", file, e.getMessage());
                failed = true;
            }
        }
    }

    private static void put(Map<String, Object> line, String key, Object value) {
        if (value != null) {
            line.put(key, value);
        }
    }

    @Override
    public synchronized void close() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException e) {
                LOG.warn("Closing the audit log failed: {}", e.getMessage());
            }
        }
    }
}
