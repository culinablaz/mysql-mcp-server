package io.github.culinablaz.mysqlmcp.exec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Outcome of {@code execute_write}.
 *
 * @param affectedRows rows matched by UPDATE, deleted by DELETE or written by INSERT/REPLACE
 * @param generatedKeys AUTO_INCREMENT values created, as strings
 * @param committed whether the change was committed
 * @param dryRun whether this was a dry run (always rolled back)
 * @param message one-line summary
 * @param elapsedMs time spent running the statement
 * @param preview on a dry run, what it would change; otherwise {@code null}
 */
public record WriteResult(long affectedRows, List<String> generatedKeys, boolean committed, boolean dryRun,
        String message, long elapsedMs, ChangePreview preview) {

    public WriteResult(long affectedRows, List<String> generatedKeys, boolean committed, boolean dryRun,
            String message, long elapsedMs) {
        this(affectedRows, generatedKeys, committed, dryRun, message, elapsedMs, null);
    }

    public Map<String, Object> toStructured() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("affectedRows", affectedRows);
        out.put("generatedKeys", generatedKeys);
        out.put("committed", committed);
        out.put("rolledBack", !committed);
        out.put("dryRun", dryRun);
        out.put("message", message);
        out.put("elapsedMs", elapsedMs);
        if (preview != null) {
            out.put("preview", preview.toMap());
        }
        return out;
    }
}
