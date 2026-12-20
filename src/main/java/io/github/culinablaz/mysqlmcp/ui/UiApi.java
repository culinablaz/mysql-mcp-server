package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import io.github.culinablaz.mysqlmcp.config.ConfigApproval;
import io.github.culinablaz.mysqlmcp.config.ConfigException;
import io.github.culinablaz.mysqlmcp.config.ConfigGuard;
import io.github.culinablaz.mysqlmcp.config.ConfigLoader;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.config.FilePermissions;
import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.config.SecretRef;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.ServerConfig;
import io.github.culinablaz.mysqlmcp.config.SslMode;
import io.github.culinablaz.mysqlmcp.config.TunnelCommand;
import io.github.culinablaz.mysqlmcp.tools.SetupHost;

/**
 * What the setup UI can do. Passwords only ever travel from the browser to here: no response
 * contains one. A saved password goes into its own file next to the config, readable only by the
 * owner (the way ~/.pgpass or ~/.aws/credentials work), and config.yaml refers to it with
 * {@code file:}, so the config stays safe to show or share.
 *
 * <p>A saved password is only ever sent to the address it was saved for: when the host, port or
 * user of a connection changes, the password must be typed again. That keeps a proposal from the
 * agent (or a slip in the form) from sending it to another server.
 */
final class UiApi {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final List<String> LIMIT_KEYS = List.of("maxRows", "maxCellChars", "maxResponseKb",
            "queryTimeoutSeconds", "lockWaitTimeoutSeconds", "maxAffectedRows", "maxApprovedQueryTimeoutSeconds");
    private static final Map<String, Integer> BUILT_IN_LIMITS = builtInLimits();

    /** An error with an HTTP status and a message for the user. */
    static final class ApiException extends Exception {
        final int status;
        /** Refused because of edits made outside the page; the page then shows them. */
        final boolean unconfirmed;

        ApiException(int status, String message) {
            this(status, message, false);
        }

        ApiException(int status, String message, boolean unconfirmed) {
            super(message);
            this.status = status;
            this.unconfirmed = unconfirmed;
        }
    }

    /** Told after every change to the config file. */
    @FunctionalInterface
    interface Listener {
        /** @return connections the running server could not load, with the reason */
        Map<String, String> saved();
    }

    private static final String ADDRESS_CHANGED = "The server address or user changed, so the saved password is not "
            + "used for it. Enter the password.";

    private final ConfigDocument doc;
    private final SecretResolver resolver;
    private final ClientSetup client;
    private final Path secretsDir;
    private final Proposals proposals;
    private final ChangeApprovals changes;
    private final Listener listener;
    private final boolean hosted;

    /** The UI of {@code mysql-mcp-server setup}: no proposals, and servers pick changes up from the file. */
    UiApi(ConfigDocument doc, SecretResolver resolver, ClientSetup client) {
        this(doc, resolver, client, null, Map::of, false);
    }

    /**
     * @param proposals the agent's proposals, or {@code null} when there is no agent
     * @param hosted whether this page runs inside an MCP server, which applies saves at once
     */
    UiApi(ConfigDocument doc, SecretResolver resolver, ClientSetup client, Proposals proposals,
            Listener listener, boolean hosted) {
        this(doc, resolver, client, proposals, null, listener, hosted);
    }

    /**
     * @param changes changes waiting for the user's approval, or {@code null} when there is no agent
     */
    UiApi(ConfigDocument doc, SecretResolver resolver, ClientSetup client, Proposals proposals,
            ChangeApprovals changes, Listener listener, boolean hosted) {
        this.doc = doc;
        this.resolver = resolver;
        this.client = client;
        this.secretsDir = doc.path().toAbsolutePath().getParent().resolve("secrets");
        this.proposals = proposals;
        this.changes = changes;
        this.listener = listener;
        this.hosted = hosted;
    }

    // ---------------------------------------------------------------- state

    synchronized Map<String, Object> state() {
        doc.refresh();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hosted", hosted);
        out.put("configPath", doc.path().toAbsolutePath().toString());
        out.put("configExists", doc.exists());
        out.put("loadError", doc.loadError());
        out.put("warnings", doc.warnings());
        out.put("secretsDir", secretsDir.toString());
        Map<String, Object> defaults = new LinkedHashMap<>();
        Map<String, Object> d = doc.section("defaults");
        BUILT_IN_LIMITS.forEach((key, value) -> defaults.put(key, d.getOrDefault(key, value)));
        out.put("defaults", defaults);
        Map<String, Object> a = doc.section("audit");
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("enabled", a.getOrDefault("enabled", true));
        audit.put("file", a.getOrDefault("file", io.github.culinablaz.mysqlmcp.config.AuditConfig.defaults().file()
                .toString()));
        audit.put("logSql", a.getOrDefault("logSql", true));
        out.put("audit", audit);
        List<Map<String, Object>> connections = new ArrayList<>();
        for (Map.Entry<String, Object> e : doc.connections().entrySet()) {
            Map<String, Object> c = describeConnection(e.getKey(), asMap(e.getValue()));
            @SuppressWarnings("unchecked")
            Map<String, Object> password = (Map<String, Object>) c.get("password");
            Path file = passwordFile(str(asMap(e.getValue()).get("password")));
            password.put("managed", file != null && file.equals(secretsDir.resolve(e.getKey()).toAbsolutePath().normalize()));
            connections.add(c);
        }
        out.put("connections", connections);
        out.put("client", client.describe());
        out.put("agentProposals", !Boolean.FALSE.equals(doc.section("setup").get("agentProposals")));
        Proposals.Pending p = proposals == null ? null : proposals.current();
        if (p != null) {
            Map<String, Object> proposal = new LinkedHashMap<>();
            proposal.put("id", p.id());
            proposal.put("name", p.name());
            proposal.put("edit", p.edit());
            proposal.put("reason", p.reason());
            proposal.put("connection", p.connection());
            proposal.put("changes", p.changes());
            proposal.put("addressChanged", p.addressChanged());
            proposal.put("needsConfirmation", p.needsConfirmation());
            out.put("proposal", proposal);
        }
        ChangeApprovals.Pending change = changes == null ? null : changes.waiting();
        if (change != null) {
            out.put("change", Map.of("id", change.id(), "connection", change.change().connection(),
                    "statementType", change.change().statementType(), "runSeconds", change.change().runSeconds()));
        }
        Unconfirmed u = unconfirmed();
        if (u != null) {
            Map<String, Object> edited = new LinkedHashMap<>();
            edited.put("id", u.id());
            edited.put("changes", u.changes());
            edited.put("canUndo", u.approvedText() != null);
            out.put("unconfirmed", edited);
        }
        return out;
    }

    // ---------------------------------------------------------------- edits made outside the page

    /**
     * Changes in the file that give the agent more and that no setup page confirmed.
     *
     * @param id identifies the file text, so a confirmation covers only the text the user saw
     * @param approvedText the last confirmed text, or {@code null} when there is no usable record
     */
    private record Unconfirmed(String id, List<String> changes, String approvedText) {
    }

    /**
     * What waits for the user's confirmation, or {@code null} when nothing does. With no record yet
     * (no server has run with this file), the file is taken as it is, as the server takes it.
     */
    private Unconfirmed unconfirmed() {
        String text = doc.text();
        if (text == null || text.isBlank() || doc.loadError() != null) {
            return null;
        }
        ConfigApproval.Record record = doc.approval().read();
        if (record.state() == ConfigApproval.State.NONE
                || (record.state() == ConfigApproval.State.VALID && record.text().equals(text))) {
            return null;
        }
        ServerConfig file;
        try {
            file = new ConfigLoader(warning -> { }).parse(text, doc.path());
        } catch (ConfigException e) {
            return null; // loadError covers it.
        }
        ServerConfig approved = null;
        String approvedText = null;
        if (record.state() == ConfigApproval.State.VALID) {
            approvedText = record.text();
            try {
                approved = new ConfigLoader(warning -> { }).parse(approvedText, doc.path());
            } catch (ConfigException e) {
                approved = null;
            }
        }
        List<String> waiting = ConfigGuard.check(file, null, approved).waiting();
        return waiting.isEmpty() ? null : new Unconfirmed(textId(text), waiting, approvedText);
    }

    private static String textId(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Saving from the page would confirm the edits made elsewhere along with it, so it waits for an answer. */
    private void requireConfirmed() throws ApiException {
        if (unconfirmed() != null) {
            throw new ApiException(409, "The config file was changed outside this page in ways that give the agent "
                    + "more. Apply or undo those changes first (see the top of the page).", true);
        }
    }

    /** Confirms the file as it is, edits made outside the page included; {@code id} is what the page showed. */
    synchronized Map<String, Object> confirmConfig(String id) throws ApiException {
        doc.refresh();
        Unconfirmed u = unconfirmed();
        if (u == null) {
            return Map.of("confirmed", true, "problems", Map.of());
        }
        if (!u.id().equals(id)) {
            throw new ApiException(409, "The config file changed again. Check the new list of changes.");
        }
        try {
            doc.approval().approve(doc.text());
        } catch (IOException e) {
            throw new ApiException(500, "Could not record the confirmation: " + e.getMessage());
        }
        return Map.of("confirmed", true, "problems", listener.saved());
    }

    /** Puts back the last config confirmed here, dropping the edits made outside the page. */
    synchronized Map<String, Object> undoConfig() throws ApiException {
        doc.refresh();
        Unconfirmed u = unconfirmed();
        if (u == null) {
            return Map.of("undone", false);
        }
        if (u.approvedText() == null) {
            throw new ApiException(409, "There is no confirmed version to go back to. Apply the changes, or edit "
                    + doc.path().getFileName() + " by hand.");
        }
        try {
            doc.restore(u.approvedText());
        } catch (IOException e) {
            throw new ApiException(500, "Could not write " + doc.path() + ": " + e.getMessage());
        }
        listener.saved();
        return Map.of("undone", true);
    }

    private static Map<String, Object> describeConnection(String name, Map<String, Object> raw) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (!e.getKey().equals("password") && !e.getKey().equals("denyTables") && !LIMIT_KEYS.contains(e.getKey())) {
                c.put(e.getKey(), e.getValue());
            }
        }
        // The older denyTables key means the same as denyTableData now; the form shows one list and saves it there.
        if (raw.get("denyTables") instanceof List<?> old && !old.isEmpty()) {
            List<Object> merged = new ArrayList<>(raw.get("denyTableData") instanceof List<?> l ? l : List.of());
            for (Object item : old) {
                if (merged.stream().noneMatch(m -> String.valueOf(m).equalsIgnoreCase(String.valueOf(item)))) {
                    merged.add(item);
                }
            }
            c.put("denyTableData", merged);
        }
        Map<String, Object> limits = new LinkedHashMap<>();
        for (String key : LIMIT_KEYS) {
            if (raw.containsKey(key)) {
                limits.put(key, raw.get(key));
            }
        }
        c.put("limits", limits);
        c.put("password", describeSecret(raw.get("password")));
        return c;
    }

    /** What kind of password reference a profile has. Never the value. */
    static Map<String, Object> describeSecret(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        SecretRef ref;
        try {
            ref = SecretRef.parse(raw == null ? null : String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            out.put("kind", "invalid");
            return out;
        }
        switch (ref) {
            case SecretRef.None n -> out.put("kind", "none");
            case SecretRef.Plain p -> out.put("kind", "plain");
            case SecretRef.Env env -> {
                out.put("kind", "env");
                out.put("name", env.name());
            }
            case SecretRef.File file -> {
                out.put("kind", "file");
                out.put("path", file.path().toString());
            }
            case SecretRef.Command c -> out.put("kind", "cmd");
        }
        return out;
    }

    // ---------------------------------------------------------------- test

    Map<String, Object> test(Map<String, Object> body) throws ApiException {
        Map<String, Object> form = asMap(body.get("connection"));
        Map<String, Object> secret = asMap(body.get("secret"));
        String name = str(form.get("name"));
        ConnectionProfile profile = toProfile(name == null || name.isBlank() ? "test" : name, profileMap(form, null));
        String password;
        synchronized (this) {
            doc.refresh();
            checkProposedTunnel(profile, str(body.get("original")), body);
            password = passwordForTest(secret, str(body.get("original")), form);
        }
        // Outside the lock: connecting can take a while.
        return ConnectionTester.test(profile, password);
    }

    /**
     * Test runs the tunnel command, so a command the agent proposed runs only once the user has
     * ticked the box, as a save would need.
     */
    private void checkProposedTunnel(ConnectionProfile profile, String original, Map<String, Object> body)
            throws ApiException {
        if (!profile.hasTunnel() || proposals == null) {
            return;
        }
        Map<String, Object> saved = original == null ? Map.of() : asMap(doc.connections().get(original));
        if (profile.tunnel().equals(str(saved.get("tunnel")))) {
            return;
        }
        Proposals.Pending p = proposals.current();
        if (p != null && profile.tunnel().equals(str(p.connection().get("tunnel")))
                && !Boolean.TRUE.equals(body.get("confirmEscalation"))) {
            throw new ApiException(409, "Test runs the proposed tunnel command. Tick the box to confirm the "
                    + "highlighted changes first.");
        }
    }

    private String passwordForTest(Map<String, Object> secret, String original, Map<String, Object> form)
            throws ApiException {
        String typed = str(secret.get("password"));
        if (typed != null && !typed.isEmpty()) {
            return typed;
        }
        String mode = str(secret.get("mode"));
        if ("env".equals(mode)) {
            String envName = str(secret.get("envName"));
            String value = envName == null ? null : System.getenv(envName);
            if (value == null) {
                throw new ApiException(400, "Environment variable " + envName + " is not set for this UI. Type the "
                        + "password to test, or start the UI from a shell where it is set.");
            }
            return value;
        }
        if ("none".equals(mode)) {
            return "";
        }
        Map<String, Object> saved = original == null ? Map.of() : asMap(doc.connections().get(original));
        Object existing = saved.get("password");
        if (existing == null) {
            return "";
        }
        if (addressChanged(saved, form)) {
            throw new ApiException(400, ADDRESS_CHANGED);
        }
        try {
            return resolver.resolve(SecretRef.parse(String.valueOf(existing)), "the saved password");
        } catch (ConfigException | IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    // ---------------------------------------------------------------- save / delete

    synchronized Map<String, Object> saveConnection(String name, Map<String, Object> body) throws ApiException {
        doc.refresh();
        requireConfirmed();
        Proposals.Pending proposal = null;
        String proposalId = str(body.get("proposal"));
        if (proposalId != null) {
            proposal = proposals == null ? null : proposals.current();
            if (proposal == null || !proposal.id().equals(proposalId)) {
                throw new ApiException(409, "This proposal is no longer open: it expired, or the agent replaced it.");
            }
            if (proposal.needsConfirmation() && !Boolean.TRUE.equals(body.get("confirmEscalation"))) {
                throw new ApiException(409, "Tick the box to confirm the highlighted changes first.");
            }
        }
        if (name == null || !NAME.matcher(name).matches()) {
            throw new ApiException(400, "Connection names may use letters, digits, '-' and '_' (at most 64 "
                    + "characters, starting with a letter or digit).");
        }
        String original = str(body.get("original"));
        Map<String, Object> root = doc.copy();
        Map<String, Object> connections = asMutableMap(root, "connections");
        if ((original == null || !original.equals(name)) && connections.containsKey(name)) {
            throw new ApiException(409, "A connection named '" + name + "' already exists.");
        }
        Map<String, Object> previous = original == null ? Map.of() : asMap(connections.get(original));
        Map<String, Object> secret = asMap(body.get("secret"));
        String mode = str(secret.get("mode"));
        String typed = str(secret.get("password"));
        boolean newPassword = typed != null && !typed.isEmpty();
        String previousRef = previous.get("password") == null ? null : String.valueOf(previous.get("password"));
        Map<String, Object> form = asMap(body.get("connection"));
        boolean addressChanged = previousRef != null && addressChanged(previous, form);

        String ref;
        switch (mode == null ? "keep" : mode) {
            case "file" -> ref = savedFileRef(name);
            case "env" -> {
                String envName = str(secret.get("envName"));
                if (envName == null || !ENV_NAME.matcher(envName).matches()) {
                    throw new ApiException(400, "Enter the name of the environment variable, for example "
                            + "MYSQL_PASSWORD.");
                }
                ref = "${env:" + envName + "}";
            }
            case "keep" -> {
                if (addressChanged) {
                    throw new ApiException(400, ADDRESS_CHANGED);
                }
                ref = previousRef;
            }
            case "none" -> ref = null;
            default -> throw new ApiException(400, "Unknown password storage '" + mode + "'.");
        }
        boolean stored = "file".equals(mode);
        if (stored && !newPassword && addressChanged) {
            throw new ApiException(400, ADDRESS_CHANGED);
        }
        if (stored && !newPassword && !ref.equals(previousRef)) {
            // Renamed, or moved out of config.yaml: carry the saved password over.
            typed = movablePassword(previousRef);
            newPassword = true;
        }
        if (stored && newPassword) {
            for (Map.Entry<String, Object> e : connections.entrySet()) {
                if (!e.getKey().equals(original) && ref.equals(str(asMap(e.getValue()).get("password")))) {
                    throw new ApiException(409, "Connection '" + e.getKey() + "' uses the same saved password. "
                            + "Rename this connection, or edit that one.");
                }
            }
        }

        Map<String, Object> profile = profileMap(form, ref);
        // The form does not show the database type: an edit keeps the one saved.
        if (!profile.containsKey("type") && previous.get("type") != null && !form.containsKey("type")) {
            profile.put("type", previous.get("type"));
        }
        if (original != null && !original.equals(name)) {
            connections.remove(original);
        }
        connections.put(name, profile);
        try {
            ConfigDocument.validate(root, doc.path());
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        }
        if (stored && newPassword) {
            writeSecretFile(name, typed);
        }
        save(root);
        if (previousRef != null && !previousRef.equals(ref)) {
            forgetIfUnused(previousRef);
        }
        Map<String, String> problems = listener.saved();
        if (proposal != null) {
            proposals.finish(proposal.id(), new Proposals.Decision("approved", name, str(profile.get("access")),
                    problems.get(name)));
        }
        return saved(name, problems);
    }

    /** The answer to a save: whether the running server could use the change. */
    private Map<String, Object> saved(String name, Map<String, String> problems) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", name);
        out.put("hosted", hosted);
        out.put("problems", problems);
        return out;
    }

    // ---------------------------------------------------------------- changes

    static final int MAX_NOTE = 500;

    /** The change {@code id}: everything the page shows while it waits, or how it ended. */
    Map<String, Object> change(String id) throws ApiException {
        ChangeApprovals.Pending p = changes == null ? null : changes.waiting(id);
        Map<String, Object> out = new LinkedHashMap<>();
        if (p == null) {
            String ended = changes == null ? null : changes.ended(id);
            if (ended == null) {
                throw new ApiException(404, "This change is not known here.");
            }
            out.put("status", ended);
            return out;
        }
        SetupHost.Change c = p.change();
        out.put("status", "waiting");
        out.put("id", p.id());
        out.put("connection", c.connection());
        out.put("statementType", c.statementType());
        out.put("sql", c.sql());
        out.put("affectedRows", c.affectedRows());
        out.put("preview", c.preview());
        out.put("previewText", c.previewText());
        out.put("warning", c.warning());
        out.put("runSeconds", c.runSeconds());
        out.put("secondsLeft", Math.max(0, java.time.Duration.between(java.time.Instant.now(), p.expires()).toSeconds()));
        return out;
    }

    /** The user's answer to the change {@code id}, with an optional note for the agent. */
    Map<String, Object> answerChange(String id, boolean approve, Map<String, Object> body) throws ApiException {
        String note = str(body.get("note"));
        note = note == null || note.isBlank() ? null : note.strip();
        if (note != null && note.length() > MAX_NOTE) {
            throw new ApiException(400, "Keep the message to the agent under " + MAX_NOTE + " characters.");
        }
        if (changes == null || !changes.finish(id, new ChangeApprovals.Decision(approve ? "approved" : "rejected",
                note))) {
            String ended = changes == null ? null : changes.ended(id);
            throw new ApiException(409, "This change is no longer waiting"
                    + (ended == null ? "" : switch (ended) {
                        case "expired" -> ": it waited too long, so the agent was told nobody answered";
                        case "withdrawn" -> ": the agent stopped waiting for it";
                        case "dismissed" -> ": its window was closed, so the agent was told nobody answered";
                        default -> ": it was already " + ended;
                    }) + ". Nothing was run.");
        }
        return Map.of("status", approve ? "approved" : "rejected");
    }

    /** The user said no to the agent's proposal {@code id}. */
    synchronized Map<String, Object> rejectProposal(String id) throws ApiException {
        if (proposals == null || !proposals.finish(id, Proposals.Decision.of("rejected"))) {
            throw new ApiException(409, "This proposal is no longer open: it expired, or the agent replaced it.");
        }
        return Map.of("rejected", true);
    }

    synchronized Map<String, Object> deleteConnection(String name) throws ApiException {
        doc.refresh();
        requireConfirmed();
        Map<String, Object> root = doc.copy();
        Map<String, Object> connections = asMutableMap(root, "connections");
        Object removed = connections.remove(name);
        if (removed == null) {
            throw new ApiException(404, "There is no connection named '" + name + "'.");
        }
        save(root);
        Object ref = asMap(removed).get("password");
        if (ref != null) {
            forgetIfUnused(String.valueOf(ref));
        }
        listener.saved();
        return Map.of("deleted", name);
    }

    synchronized Map<String, Object> saveSettings(Map<String, Object> body) throws ApiException {
        doc.refresh();
        requireConfirmed();
        Map<String, Object> root = doc.copy();
        Map<String, Object> defaultsIn = asMap(body.get("defaults"));
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (String key : LIMIT_KEYS) {
            Integer v = integer(defaultsIn.get(key), key);
            if (v != null && !v.equals(BUILT_IN_LIMITS.get(key))) {
                defaults.put(key, v);
            }
        }
        if (defaults.isEmpty()) {
            root.remove("defaults");
        } else {
            root.put("defaults", defaults);
        }
        Map<String, Object> auditIn = asMap(body.get("audit"));
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("enabled", !Boolean.FALSE.equals(auditIn.get("enabled")));
        String file = str(auditIn.get("file"));
        if (file != null && !file.isBlank()) {
            audit.put("file", file.strip());
        }
        audit.put("logSql", !Boolean.FALSE.equals(auditIn.get("logSql")));
        root.put("audit", audit);
        if (body.containsKey("agentProposals")) {
            Map<String, Object> setup = new LinkedHashMap<>(asMap(root.get("setup")));
            // On by default, so only "off" is written down.
            if (Boolean.FALSE.equals(body.get("agentProposals"))) {
                setup.put("agentProposals", false);
            } else {
                setup.remove("agentProposals");
            }
            if (setup.isEmpty()) {
                root.remove("setup");
            } else {
                root.put("setup", setup);
            }
        }
        save(root);
        listener.saved();
        return Map.of("saved", "settings");
    }

    /**
     * Adds this server to an editor ({@code action: add}, with {@code replace} to replace another server of
     * the same name and {@code allowReadTools} for Claude Code) or removes it ({@code action: remove}).
     */
    synchronized Map<String, Object> editor(String id, Map<String, Object> body) throws ApiException {
        if (!client.fromJar()) {
            throw new ApiException(409, "Run the server from its jar to add it to an editor.");
        }
        String action = str(body.get("action"));
        try {
            if ("add".equals(action)) {
                client.add(id, Boolean.TRUE.equals(body.get("replace")), !Boolean.FALSE.equals(body.get("allowReadTools")),
                        secretsDir);
            } else if ("remove".equals(action)) {
                client.remove(id, secretsDir);
            } else {
                throw new ApiException(400, "Say whether to add or remove the server.");
            }
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, e.getMessage());
        } catch (IOException e) {
            throw new ApiException(409, e.getMessage());
        }
        return client.describe();
    }

    // ---------------------------------------------------------------- proposals

    private static final List<String> PROPOSAL_KEYS = List.of("description", "host", "port", "tunnel", "user",
            "database", "access", "schemas", "denyTableData", "maskColumns", "sslMode", "allowPublicKeyRetrieval",
            "privacyReviewed");

    /**
     * Records the agent's proposal for the user to review. Checks it the way a save would, so the
     * agent hears about mistakes at once rather than the user.
     */
    synchronized Proposals.Pending propose(String name, String reason, Map<String, Object> fields) throws ApiException {
        if (proposals == null) {
            throw new ApiException(409, "Proposals are not available here.");
        }
        doc.refresh();
        if (doc.loadError() != null) {
            // Not the error itself: it may quote the file.
            throw new ApiException(409, "The config file has a problem the user must fix first. Call open_setup so "
                    + "they can see it.");
        }
        if (name == null || !NAME.matcher(name).matches()) {
            throw new ApiException(400, "Connection names may use letters, digits, '-' and '_' (at most 64 "
                    + "characters, starting with a letter or digit).");
        }
        Map<String, Object> saved = asMap(doc.connections().get(name));
        boolean edit = doc.connections().containsKey(name);
        Map<String, Object> before = edit ? describeConnection(name, saved) : new LinkedHashMap<>(Map.of("name", name));
        Map<String, Object> after = new LinkedHashMap<>(before);
        for (String key : PROPOSAL_KEYS) {
            if (fields.containsKey(key)) {
                after.put(key, fields.get(key));
            }
        }
        // A tunnel replaces host and port; a host without a tunnel means connecting directly again.
        String tunnel = str(fields.get("tunnel"));
        if (tunnel != null && !tunnel.isBlank()) {
            tunnel = tunnel.strip();
            after.put("tunnel", tunnel);
            after.remove("host");
            after.remove("port");
            if (!tunnel.equals(str(saved.get("tunnel")))) {
                try {
                    TunnelCommand.parse(tunnel).checkSuggested();
                } catch (IllegalArgumentException e) {
                    throw new ApiException(400, e.getMessage());
                }
            }
        } else if (fields.containsKey("tunnel") || fields.containsKey("host")) {
            after.remove("tunnel");
        }
        // Flags that the proposed access level does not allow go, as they do in the form.
        String access = Objects.toString(after.get("access"), "read-only");
        if (!"ddl".equals(access)) {
            after.remove("allowDrop");
        }
        if ("read-only".equals(access)) {
            after.remove("allowCall");
        } else {
            after.remove("requireReadOnlyGrants");
        }
        if (!edit) {
            after.put("password", describeSecret(null));
        }
        String ref = saved.get("password") == null ? null : String.valueOf(saved.get("password"));
        ConnectionProfile proposed = toProfile(name, profileMap(after, ref));
        ConnectionProfile current = edit ? toProfile(name, saved) : null;

        List<Map<String, Object>> changes = new ArrayList<>();
        boolean addressChanged = false;
        boolean escalates = false;
        for (String key : PROPOSAL_KEYS) {
            Object from = current == null ? null : value(current, key);
            Object to = value(proposed, key);
            if (current != null && Objects.equals(from, to) || current == null && !fields.containsKey(key)) {
                continue;
            }
            String flag = null;
            if (key.equals("tunnel") && to != null) {
                // It runs on the user's computer: always shown, always needs the tick.
                flag = "command";
                escalates = true;
                addressChanged |= edit;
            } else if (edit && List.of("host", "port", "user", "tunnel").contains(key)) {
                flag = "address";
                addressChanged = true;
            } else if (escalates(key, current, proposed)) {
                flag = "escalation";
                escalates = true;
            }
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("field", key);
            change.put("from", from);
            change.put("to", to);
            change.put("flag", flag);
            changes.add(change);
        }
        if (edit && changes.isEmpty()) {
            throw new ApiException(400, "That is how connection '" + name + "' is set up already.");
        }
        return proposals.add(name, edit, after, reason, changes, addressChanged, escalates);
    }

    /** A setting as the review shows it. */
    private static Object value(ConnectionProfile p, String key) {
        return switch (key) {
            case "description" -> p.description();
            case "host" -> p.hasTunnel() ? null : p.host();
            case "port" -> p.hasTunnel() ? null : p.port();
            case "tunnel" -> p.tunnel();
            case "user" -> p.user();
            case "database" -> p.database();
            case "access" -> p.access().configName();
            case "schemas" -> p.schemas();
            case "denyTableData" -> p.denyTableData();
            case "maskColumns" -> p.maskColumns();
            case "sslMode" -> p.sslMode().name();
            case "allowPublicKeyRetrieval" -> p.allowPublicKeyRetrieval();
            case "privacyReviewed" -> p.privacyReviewed();
            default -> throw new IllegalArgumentException(key);
        };
    }

    /** Whether the change gives the agent more than it had, or makes the login easier to intercept. */
    private static boolean escalates(String key, ConnectionProfile before, ConnectionProfile after) {
        return switch (key) {
            case "access" -> before == null ? after.access() != io.github.culinablaz.mysqlmcp.config.AccessLevel.READ_ONLY
                    : after.access().ordinal() > before.access().ordinal();
            case "schemas" -> before != null && !before.schemas().isEmpty()
                    && (after.schemas().isEmpty() || !lower(before.schemas()).containsAll(lower(after.schemas())));
            // Taking a table or a mask away lets the agent read values it could not; adding one only narrows.
            case "denyTableData" -> before != null
                    && !lower(after.denyTableData()).containsAll(lower(before.denyTableData()));
            case "maskColumns" -> before != null && !lower(after.maskColumns()).containsAll(lower(before.maskColumns()));
            case "sslMode" -> before == null ? after.sslMode() == SslMode.DISABLED
                    : after.sslMode().ordinal() < before.sslMode().ordinal();
            case "allowPublicKeyRetrieval" -> after.allowPublicKeyRetrieval();
            default -> false;
        };
    }

    private static List<String> lower(List<String> items) {
        return items.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
    }

    /**
     * Whether host, port, tunnel or user in {@code form} differ from the saved connection. A tunnel
     * command decides where the password goes, so changing it counts too.
     */
    private static boolean addressChanged(Map<String, Object> saved, Map<String, Object> form) {
        String savedTunnel = Objects.toString(saved.get("tunnel"), "").strip();
        String formTunnel = Objects.toString(form.get("tunnel"), "").strip();
        if (!savedTunnel.equals(formTunnel)) {
            return true;
        }
        if (!formTunnel.isEmpty()) {
            return !Objects.equals(Objects.toString(saved.get("user"), ""), Objects.toString(form.get("user"), ""));
        }
        String savedHost = Objects.toString(saved.get("host"), "").strip();
        String formHost = Objects.toString(form.get("host"), "").strip();
        Integer savedPort;
        Integer formPort;
        try {
            savedPort = Objects.requireNonNullElse(integer(saved.get("port"), "port"), 3306);
            formPort = Objects.requireNonNullElse(integer(form.get("port"), "port"), 3306);
        } catch (ApiException e) {
            return true;
        }
        return !savedHost.equalsIgnoreCase(formHost) || !savedPort.equals(formPort)
                || !Objects.equals(Objects.toString(saved.get("user"), ""), Objects.toString(form.get("user"), ""));
    }

    // ---------------------------------------------------------------- helpers

    private void save(Map<String, Object> root) throws ApiException {
        try {
            doc.save(root);
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        } catch (IOException e) {
            throw new ApiException(500, "Could not write " + doc.path() + ": " + e.getMessage());
        }
    }

    /** The profile as YAML wants it: only the keys that differ from the defaults. */
    static Map<String, Object> profileMap(Map<String, Object> form, String passwordRef) throws ApiException {
        Map<String, Object> p = new LinkedHashMap<>();
        putText(p, "description", form.get("description"));
        // Only another driver's type is written: mysql is the default, and covers MariaDB.
        String type = str(form.get("type"));
        if (type != null && !type.isBlank() && !type.strip().equalsIgnoreCase("mysql")) {
            p.put("type", type.strip());
        }
        String tunnel = str(form.get("tunnel"));
        if (tunnel != null && !tunnel.isBlank()) {
            // The server connects to the tunnel's local port; host and port are not used.
            p.put("tunnel", tunnel.strip());
        } else {
            putText(p, "host", form.get("host"));
            Integer port = integer(form.get("port"), "port");
            if (port != null && port != 3306) {
                p.put("port", port);
            }
        }
        putText(p, "database", form.get("database"));
        putText(p, "user", form.get("user"));
        if (passwordRef != null) {
            p.put("password", passwordRef);
        }
        String access = str(form.get("access"));
        p.put("access", access == null || access.isBlank() ? "read-only" : access);
        putFlag(p, "allowDrop", form.get("allowDrop"));
        putFlag(p, "allowCall", form.get("allowCall"));
        // On by default for connections that can change data, so only "off" is written.
        if (!p.get("access").equals("read-only") && Boolean.FALSE.equals(form.get("confirmChanges"))) {
            p.put("confirmChanges", false);
        }
        String sslMode = str(form.get("sslMode"));
        if (sslMode != null && !sslMode.isBlank() && !sslMode.equalsIgnoreCase("PREFERRED")) {
            p.put("sslMode", sslMode);
        }
        putFlag(p, "allowPublicKeyRetrieval", form.get("allowPublicKeyRetrieval"));
        // On by default for read-only connections, so only "off" is written.
        if (p.get("access").equals("read-only") && Boolean.FALSE.equals(form.get("requireReadOnlyGrants"))) {
            p.put("requireReadOnlyGrants", false);
        }
        putFlag(p, "privacyReviewed", form.get("privacyReviewed"));
        putList(p, "schemas", form.get("schemas"));
        putList(p, "denyTableData", form.get("denyTableData"));
        putList(p, "maskColumns", form.get("maskColumns"));
        Map<String, Object> limits = asMap(form.get("limits"));
        for (String key : LIMIT_KEYS) {
            Integer v = integer(limits.get(key), key);
            if (v != null) {
                p.put(key, v);
            }
        }
        Integer poolSize = integer(form.get("poolSize"), "poolSize");
        if (poolSize != null) {
            p.put("poolSize", poolSize);
        }
        Integer connectTimeout = integer(form.get("connectTimeoutSeconds"), "connectTimeoutSeconds");
        if (connectTimeout != null) {
            p.put("connectTimeoutSeconds", connectTimeout);
        }
        return p;
    }

    /** Validates a single profile with the server's loader and returns it. */
    private static ConnectionProfile toProfile(String name, Map<String, Object> profile) throws ApiException {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put(name, profile);
        root.put("connections", connections);
        try {
            ConfigDocument.Validated v = ConfigDocument.validate(root, Path.of("config.yaml"));
            return v.config().connections().get(name);
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /** The reference the UI writes for a connection's saved password. */
    private String savedFileRef(String name) {
        return "file:" + secretsDir.resolve(name);
    }

    /** The saved password, when it can be moved to its own file without retyping it. */
    private String movablePassword(String previousRef) throws ApiException {
        SecretRef ref;
        try {
            ref = previousRef == null ? new SecretRef.None() : SecretRef.parse(previousRef);
        } catch (IllegalArgumentException e) {
            ref = new SecretRef.None();
        }
        if (!(ref instanceof SecretRef.Plain || ref instanceof SecretRef.File)) {
            throw new ApiException(400, "Enter the password to save it.");
        }
        try {
            return resolver.resolve(ref, "the saved password");
        } catch (ConfigException e) {
            throw new ApiException(400, "Could not read the saved password to move it (" + e.getMessage()
                    + "). Enter it again.");
        }
    }

    private static Map<String, Integer> builtInLimits() {
        Limits b = Limits.BUILT_IN;
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("maxRows", b.maxRows());
        m.put("queryTimeoutSeconds", b.queryTimeoutSeconds());
        m.put("maxCellChars", b.maxCellChars());
        m.put("maxResponseKb", b.maxResponseKb());
        m.put("lockWaitTimeoutSeconds", b.lockWaitTimeoutSeconds());
        m.put("maxAffectedRows", b.maxAffectedRows());
        m.put("maxApprovedQueryTimeoutSeconds", b.maxApprovedQueryTimeoutSeconds());
        return java.util.Collections.unmodifiableMap(m);
    }

    private void writeSecretFile(String name, String secret) throws ApiException {
        try {
            FilePermissions.createPrivateDirectories(secretsDir);
            Path file = secretsDir.resolve(name);
            Files.deleteIfExists(file);
            Files.writeString(file, "");
            FilePermissions.restrictToOwner(file);
            Files.writeString(file, secret, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ApiException(500, "Could not write the password file: " + e.getMessage());
        }
    }

    /** The file a {@code file:} reference points to ({@code ~} expanded), or {@code null}. */
    private static Path passwordFile(String ref) {
        try {
            return ref != null && SecretRef.parse(ref) instanceof SecretRef.File f ? f.path().toAbsolutePath().normalize()
                    : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Removes a password file the UI wrote once no connection refers to it any more. */
    private void forgetIfUnused(String ref) {
        Path file = passwordFile(ref);
        for (Object profile : doc.connections().values()) {
            String other = String.valueOf(asMap(profile).get("password"));
            if (ref.equals(other) || (file != null && file.equals(passwordFile(other)))) {
                return;
            }
        }
        try {
            SecretRef parsed = SecretRef.parse(ref);
            if (parsed instanceof SecretRef.File f && f.path().toAbsolutePath().startsWith(secretsDir)) {
                Files.deleteIfExists(f.path());
            }
        } catch (IOException | IllegalArgumentException e) {
            // Leftovers are harmless; the config no longer points at them.
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMutableMap(Map<String, Object> root, String key) {
        Object o = root.get(key);
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        root.put(key, created);
        return created;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static void putText(Map<String, Object> p, String key, Object value) {
        String s = str(value);
        if (s != null && !s.isBlank()) {
            p.put(key, s.strip());
        }
    }

    private static void putFlag(Map<String, Object> p, String key, Object value) {
        if (Boolean.TRUE.equals(value)) {
            p.put(key, true);
        }
    }

    private static void putList(Map<String, Object> p, String key, Object value) {
        List<String> items = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String s = str(item);
                if (s != null && !s.isBlank()) {
                    items.add(s.strip());
                }
            }
        }
        if (!items.isEmpty()) {
            p.put(key, items);
        }
    }

    static Integer integer(Object value, String field) throws ApiException {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        String s = String.valueOf(value).strip();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new ApiException(400, field + " must be a whole number.");
        }
    }
}
