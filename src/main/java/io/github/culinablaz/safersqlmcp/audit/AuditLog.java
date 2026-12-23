package io.github.culinablaz.safersqlmcp.audit;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.config.AuditConfig;
import io.github.culinablaz.safersqlmcp.config.FilePermissions;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends one JSON line per tool call. The file is created readable by its owner only. A
 * failure to write is logged and does not fail the tool call.
 *
 * <p>The log does not grow without limit: when the file reaches {@link #MAX_BYTES} it becomes
 * {@code <file>.1}, the earlier {@code .1} becomes {@code .2}, and so on up to {@link #KEPT_FILES}
 * older files; the oldest is deleted. Every editor runs its own server on the same file, so each line
 * is written with its own open, append and close, and a rotation is done under a lock file: a server
 * never keeps writing to a file another one has moved away.
 */
public final class AuditLog implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AuditLog.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The size at which the file is rotated. */
    public static final long MAX_BYTES = 10L * 1024 * 1024;
    /** How many rotated files are kept next to the current one. */
    public static final int KEPT_FILES = 3;

    private final boolean logSql;
    private final Path file;
    private final long maxBytes;
    private boolean failed;

    private AuditLog(boolean logSql, Path file, long maxBytes) {
        this.logSql = logSql;
        this.file = file;
        this.maxBytes = maxBytes;
    }

    /** An audit log that writes nothing. */
    public static AuditLog disabled() {
        return new AuditLog(false, null, MAX_BYTES);
    }

    public static AuditLog open(AuditConfig config) throws IOException {
        return open(config, MAX_BYTES);
    }

    /** {@link #open(AuditConfig)} with another rotation size, for tests. */
    static AuditLog open(AuditConfig config, long maxBytes) throws IOException {
        if (!config.enabled()) {
            return disabled();
        }
        Path file = config.file().toAbsolutePath();
        if (file.getParent() != null) {
            FilePermissions.createPrivateDirectories(file.getParent());
        }
        // Fail now, not on the first tool call, when the file cannot be written.
        append(file, "");
        return new AuditLog(config.logSql(), file, maxBytes);
    }

    public Path file() {
        return file;
    }

    public synchronized void record(AuditEvent event) {
        if (file == null) {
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
            rotateIfFull();
            append(file, JSON.writeValueAsString(line) + System.lineSeparator());
            failed = false;
        } catch (IOException | RuntimeException e) {
            if (!failed) {
                LOG.error("Cannot write the audit log {}: {}", file, e.getMessage());
                failed = true;
            }
        }
    }

    private static void append(Path file, String text) throws IOException {
        boolean created = !Files.exists(file);
        Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                StandardOpenOption.WRITE);
        if (created) {
            FilePermissions.restrictToOwner(file);
        }
    }

    /** Moves a full file aside. A failure leaves the file as it is: the line is still written to it. */
    private void rotateIfFull() {
        try {
            if (!Files.exists(file) || Files.size(file) < maxBytes) {
                return;
            }
            Path lock = sibling("lock");
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock held = channel.lock()) {
                // Another server may have rotated it while this one waited for the lock.
                if (!Files.exists(file) || Files.size(file) < maxBytes) {
                    return;
                }
                Files.deleteIfExists(sibling(String.valueOf(KEPT_FILES)));
                for (int i = KEPT_FILES - 1; i >= 1; i--) {
                    Path older = sibling(String.valueOf(i));
                    if (Files.exists(older)) {
                        Files.move(older, sibling(String.valueOf(i + 1)), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                Files.move(file, sibling("1"), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not rotate the audit log {}: {}", file, e.getMessage());
        }
    }

    private Path sibling(String suffix) {
        return file.resolveSibling(file.getFileName() + "." + suffix);
    }

    private static void put(Map<String, Object> line, String key, Object value) {
        if (value != null) {
            line.put(key, value);
        }
    }

    @Override
    public void close() {
        // Nothing stays open between lines.
    }
}
