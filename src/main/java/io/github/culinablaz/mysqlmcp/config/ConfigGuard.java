package io.github.culinablaz.mysqlmcp.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Decides what of a config file that the user has not confirmed may take effect. A change that
 * gives the agent less, or the same, applies; one that gives it more waits for the user, and the
 * connection keeps its accepted settings until then:
 * <ul>
 * <li>a new connection, or one that connects elsewhere, as another user, with another password
 * reference or tunnel command (it could send a saved password to another server, or run a command);
 * <li>higher access, DROP or CALL allowed, approval of changes or the read-only grant check off;
 * <li>more databases, fewer blocked tables or masked columns, weaker TLS, public key retrieval;
 * <li>the audit log turned off, moved, or without the SQL.
 * </ul>
 * Descriptions, limits, the default schema, {@code privacyReviewed} (it only stops a reminder) and removed
 * connections apply at once.
 */
public final class ConfigGuard {

    /**
     * @param config what to run
     * @param waiting the changes that wait for the user, one line each, for the setup page and the log
     *     (names and settings, never a host or a password)
     */
    public record Result(ServerConfig config, List<String> waiting) {
    }

    private ConfigGuard() {
    }

    /**
     * @param next the config the file has now
     * @param running the config the server runs, or {@code null} at startup
     * @param approved the last config the user confirmed, or {@code null} if there is none
     */
    public static Result check(ServerConfig next, ServerConfig running, ServerConfig approved) {
        List<String> waiting = new ArrayList<>();
        Map<String, ConnectionProfile> connections = new LinkedHashMap<>();
        for (ConnectionProfile p : next.connections().values()) {
            ConnectionProfile now = running == null ? null : running.connections().get(p.name());
            ConnectionProfile ok = approved == null ? null : approved.connections().get(p.name());
            if ((now != null && widening(now, p).isEmpty()) || (ok != null && widening(ok, p).isEmpty())) {
                connections.put(p.name(), p);
            } else if (now != null || ok != null) {
                ConnectionProfile keep = now != null ? now : ok;
                connections.put(p.name(), keep);
                widening(keep, p).forEach(w -> waiting.add(p.name() + ": " + w));
            } else {
                waiting.add(p.name() + ": new connection");
            }
        }
        AuditConfig audit = next.audit();
        boolean auditOk = (running == null && approved == null)
                || (running != null && !auditWidens(running.audit(), audit))
                || (approved != null && !auditWidens(approved.audit(), audit));
        if (!auditOk) {
            audit = running != null ? running.audit() : approved.audit();
            waiting.add("audit log: " + (!next.audit().enabled() ? "turned off"
                    : !next.audit().logSql() ? "SQL left out" : "moved to another file"));
        }
        ServerConfig safe = new ServerConfig(next.source(), next.defaults(), audit, next.setup(), connections);
        return new Result(safe, List.copyOf(waiting));
    }

    /**
     * The part of {@code next} (read from {@code text}) that may run: all of it when the user confirmed
     * exactly this text in the setup page, otherwise what {@link #check} allows against the running
     * config and the last confirmed one.
     */
    public static Result guard(String text, ServerConfig next, ServerConfig running, ConfigApproval approval) {
        ConfigApproval.Record record = approval.read();
        if (record.state() == ConfigApproval.State.VALID && record.text().equals(text)) {
            return new Result(next, List.of());
        }
        ServerConfig approved = null;
        if (record.state() == ConfigApproval.State.VALID) {
            try {
                approved = new ConfigLoader(warning -> { }).parse(record.text(), next.source());
            } catch (ConfigException e) {
                approved = null; // Confirmed by an older version that read it differently; compare with the running one.
            }
        }
        return check(next, running, approved);
    }

    /** What {@code after} allows that {@code before} does not; empty when it allows nothing more. */
    static List<String> widening(ConnectionProfile before, ConnectionProfile after) {
        List<String> out = new ArrayList<>();
        if (!Objects.equals(before.host(), after.host()) || before.port() != after.port()
                || !Objects.equals(before.tunnel(), after.tunnel())) {
            out.add(after.hasTunnel() || before.hasTunnel() ? "tunnel command changed" : "connects to another address");
        }
        if (!before.type().equals(after.type())) {
            out.add("database type " + before.type() + " -> " + after.type());
        }
        if (!Objects.equals(before.user(), after.user())) {
            out.add("another user");
        }
        if (!Objects.equals(before.password(), after.password())) {
            out.add("another password reference");
        }
        if (after.access().ordinal() > before.access().ordinal()) {
            out.add("access " + before.access().configName() + " -> " + after.access().configName());
        }
        if (after.allowDrop() && !before.allowDrop()) {
            out.add("DROP and TRUNCATE allowed");
        }
        if (after.allowCall() && !before.allowCall()) {
            out.add("CALL allowed");
        }
        // Also when writes are new: read-only connections have nothing to confirm.
        if (after.access().allowsWrites() && !after.confirmChanges()
                && (before.confirmChanges() || !before.access().allowsWrites())) {
            out.add("changes no longer wait for approval");
        }
        // Raising access already says more than this: the check only applies to read-only connections.
        if (before.requireReadOnlyGrants() && !after.requireReadOnlyGrants() && after.access() == AccessLevel.READ_ONLY) {
            out.add("read-only grant check off");
        }
        Set<String> schemas = lower(before.schemas());
        if (!schemas.isEmpty() && (after.schemas().isEmpty() || !schemas.containsAll(lower(after.schemas())))) {
            out.add("more databases allowed");
        }
        List<String> unblocked = missing(before.denyTableData(), after.denyTableData());
        if (!unblocked.isEmpty()) {
            out.add("rows no longer blocked: " + String.join(", ", unblocked));
        }
        List<String> unmasked = missing(before.maskColumns(), after.maskColumns());
        if (!unmasked.isEmpty()) {
            out.add("no longer masked: " + String.join(", ", unmasked));
        }
        if (after.sslMode().ordinal() < before.sslMode().ordinal()) {
            out.add("TLS " + before.sslMode() + " -> " + after.sslMode());
        }
        if (after.allowPublicKeyRetrieval() && !before.allowPublicKeyRetrieval()) {
            out.add("public key retrieval allowed");
        }
        return out;
    }

    private static boolean auditWidens(AuditConfig before, AuditConfig after) {
        return (before.enabled() && !after.enabled()) || (before.logSql() && !after.logSql())
                || (before.enabled() && !Objects.equals(before.file(), after.file()));
    }

    private static Set<String> lower(List<String> items) {
        return items.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    private static List<String> missing(List<String> before, List<String> after) {
        Set<String> kept = lower(after);
        return before.stream().filter(s -> !kept.contains(s.toLowerCase(Locale.ROOT))).toList();
    }
}
