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
 * <li>a longer time limit for queries (it lets a read run that would otherwise ask the user first), or a
 * higher row limit for writes on a connection whose changes do not wait for approval (there it is the only
 * cap on what one statement can change);
 * <li>the audit log turned off, moved, or without the SQL;
 * <li>approvals moved from the setup window back to the editor ({@code setup.approveIn: window} removed
 * or set to {@code editor}): an editor can answer its own dialog, so only the window proves that a
 * person answered, and whoever chose the window keeps it until they say otherwise.
 * </ul>
 * Descriptions, the other limits, the default schema, {@code privacyReviewed} (it only stops a reminder) and removed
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
        SetupConfig setup = next.setup();
        boolean editorOk = !setup.approveInEditor() || (running == null && approved == null)
                || (running != null && running.setup().approveInEditor())
                || (approved != null && approved.setup().approveInEditor());
        if (!editorOk) {
            setup = new SetupConfig(setup.agentProposals(), false);
            waiting.add("approvals: asked in the editor first");
        }
        ServerConfig safe = new ServerConfig(next.source(), next.defaults(), audit, setup, connections);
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

    /**
     * One way a changed connection gives the agent more.
     *
     * @param key the connection setting it comes from, as the config file spells it ({@code host} also
     *     stands for {@code port})
     * @param text what changed, for the setup page and the log (never a host or a password)
     */
    public record Widening(String key, String text) {
    }

    /** What {@code after} allows that {@code before} does not, one line each; empty when it allows nothing more. */
    static List<String> widening(ConnectionProfile before, ConnectionProfile after) {
        return widenings(before, after).stream().map(Widening::text).toList();
    }

    /**
     * What {@code after} allows that {@code before} does not; empty when it allows nothing more. The one
     * rule for config file edits and for the agent's proposals.
     */
    public static List<Widening> widenings(ConnectionProfile before, ConnectionProfile after) {
        List<Widening> out = new ArrayList<>();
        if (!Objects.equals(before.host(), after.host()) || before.port() != after.port()
                || !Objects.equals(before.tunnel(), after.tunnel())) {
            out.add(after.hasTunnel() || before.hasTunnel()
                    ? new Widening(ConfigKeys.TUNNEL, "tunnel command changed")
                    : new Widening(ConfigKeys.HOST, "connects to another address"));
        }
        if (!before.type().equals(after.type())) {
            out.add(new Widening(ConfigKeys.TYPE, "database type " + before.type() + " -> " + after.type()));
        }
        if (!Objects.equals(before.user(), after.user())) {
            out.add(new Widening(ConfigKeys.USER, "another user"));
        }
        if (!Objects.equals(before.password(), after.password())) {
            out.add(new Widening(ConfigKeys.PASSWORD, "another password reference"));
        }
        if (after.access().allowsMoreThan(before.access())) {
            out.add(new Widening(ConfigKeys.ACCESS,
                    "access " + before.access().configName() + " -> " + after.access().configName()));
        }
        if (after.allowDrop() && !before.allowDrop()) {
            out.add(new Widening(ConfigKeys.ALLOW_DROP, "DROP and TRUNCATE allowed"));
        }
        if (after.allowCall() && !before.allowCall()) {
            out.add(new Widening(ConfigKeys.ALLOW_CALL, "CALL allowed"));
        }
        // Also when writes are new: read-only connections have nothing to confirm.
        if (after.access().allowsWrites() && !after.confirmChanges()
                && (before.confirmChanges() || !before.access().allowsWrites())) {
            out.add(new Widening(ConfigKeys.CONFIRM_CHANGES, "changes no longer wait for approval"));
        }
        // Raising access already says more than this: the check only applies to read-only connections.
        if (before.requireReadOnlyGrants() && !after.requireReadOnlyGrants() && after.access() == AccessLevel.READ_ONLY) {
            out.add(new Widening(ConfigKeys.REQUIRE_READ_ONLY_GRANTS, "read-only grant check off"));
        }
        Set<String> schemas = lower(before.schemas());
        if (!schemas.isEmpty() && (after.schemas().isEmpty() || !schemas.containsAll(lower(after.schemas())))) {
            out.add(new Widening(ConfigKeys.SCHEMAS, "more databases allowed"));
        }
        List<String> unblocked = missing(before.denyTableData(), after.denyTableData());
        if (!unblocked.isEmpty()) {
            out.add(new Widening(ConfigKeys.DENY_TABLE_DATA, "rows no longer blocked: " + String.join(", ", unblocked)));
        }
        List<String> unmasked = missing(before.maskColumns(), after.maskColumns());
        if (!unmasked.isEmpty()) {
            out.add(new Widening(ConfigKeys.MASK_COLUMNS, "no longer masked: " + String.join(", ", unmasked)));
        }
        if (after.sslMode().weakerThan(before.sslMode())) {
            out.add(new Widening(ConfigKeys.SSL_MODE, "TLS " + before.sslMode() + " -> " + after.sslMode()));
        }
        if (after.allowPublicKeyRetrieval() && !before.allowPublicKeyRetrieval()) {
            out.add(new Widening(ConfigKeys.ALLOW_PUBLIC_KEY_RETRIEVAL, "public key retrieval allowed"));
        }
        Limits was = before.limits();
        Limits now = after.limits();
        if (now.queryTimeoutSeconds() > was.queryTimeoutSeconds()) {
            out.add(new Widening(ConfigKeys.QUERY_TIMEOUT_SECONDS,
                    "query time limit " + was.queryTimeoutSeconds() + " s -> " + now.queryTimeoutSeconds() + " s"));
        }
        // With approval on, the user sees each change's row count before it runs, so the cap adds little.
        if (after.access().allowsWrites() && !after.confirmChanges() && now.maxAffectedRows() > was.maxAffectedRows()) {
            out.add(new Widening(ConfigKeys.MAX_AFFECTED_ROWS,
                    "row limit for writes " + was.maxAffectedRows() + " -> " + now.maxAffectedRows()));
        }
        return out;
    }

    /**
     * What a new connection allows beyond the narrowest one at the same address: read-only, TLS preferred,
     * no public key retrieval, nothing else turned on. Its database list, blocked tables and masks only
     * narrow it.
     */
    public static List<Widening> wideningsOfNew(ConnectionProfile p) {
        ConnectionProfile narrowest = new ConnectionProfile(p.name(), p.description(), p.type(), p.host(), p.port(),
                p.tunnel(), p.database(), p.user(), p.password(), AccessLevel.READ_ONLY, false, false, false,
                SslMode.PREFERRED, false, false, List.of(), List.of(), List.of(), p.privacyReviewed(), p.limits(),
                p.poolSize(), p.connectTimeoutSeconds());
        return widenings(narrowest, p);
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
