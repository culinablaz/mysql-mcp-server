package io.github.culinablaz.safersqlmcp.ui;

import static io.github.culinablaz.safersqlmcp.ui.ProfileForm.addressChanged;
import static io.github.culinablaz.safersqlmcp.ui.ProfileForm.asMap;
import static io.github.culinablaz.safersqlmcp.ui.ProfileForm.integer;
import static io.github.culinablaz.safersqlmcp.ui.ProfileForm.str;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.culinablaz.safersqlmcp.approval.ChangeStatus;
import io.github.culinablaz.safersqlmcp.approval.SetupHost;
import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.AuditConfig;
import io.github.culinablaz.safersqlmcp.config.ConfigGuard;
import io.github.culinablaz.safersqlmcp.config.ConfigKeys;
import io.github.culinablaz.safersqlmcp.config.ConfigLoader;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.Limits;
import io.github.culinablaz.safersqlmcp.config.SecretRef;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;
import io.github.culinablaz.safersqlmcp.config.SetupConfig;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;
import io.github.culinablaz.safersqlmcp.ui.editors.ClientSetup;

/**
 * What the setup UI can do. Passwords only ever travel from the browser to here: no response
 * contains one. A saved password goes into its own file next to the config, readable only by the
 * owner (the way ~/.pgpass or ~/.aws/credentials work), and config.yaml refers to it with
 * {@code file:}, so the config stays safe to show or share ({@link PasswordFiles}).
 *
 * <p>The form's fields map to config.yaml in {@link ProfileForm}; an agent's proposal is compared with
 * the saved connection in {@link ProposalReview}.
 *
 * <p>A saved password is only ever sent to the address it was saved for: when the host, port or
 * user of a connection changes, the password must be typed again. That keeps a proposal from the
 * agent (or a slip in the form) from sending it to another server.
 */
final class UiApi {

    private static final Logger LOG = LoggerFactory.getLogger(UiApi.class);
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Map<String, Integer> BUILT_IN_LIMITS = Limits.BUILT_IN.asMap();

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
    private final PasswordFiles passwords;
    private final Proposals proposals;
    private final ChangeApprovals changes;
    private final Listener listener;
    private final boolean hosted;

    /** The UI of {@code safer-sql-mcp setup}: no proposals, and servers pick changes up from the file. */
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
        this.passwords = new PasswordFiles(doc.path(), resolver);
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
        out.put("secretsDir", passwords.dir().toString());
        Map<String, Object> defaults = new LinkedHashMap<>();
        Map<String, Object> d = doc.section("defaults");
        BUILT_IN_LIMITS.forEach((key, value) -> defaults.put(key, d.getOrDefault(key, value)));
        out.put("defaults", defaults);
        Map<String, Object> a = doc.section("audit");
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("enabled", a.getOrDefault("enabled", true));
        audit.put("file", a.getOrDefault("file", AuditConfig.defaults().file()
                .toString()));
        audit.put("logSql", a.getOrDefault("logSql", true));
        out.put("audit", audit);
        List<Map<String, Object>> connections = new ArrayList<>();
        for (Map.Entry<String, Object> e : doc.connections().entrySet()) {
            Map<String, Object> c = ProfileForm.describe(e.getKey(), asMap(e.getValue()));
            @SuppressWarnings("unchecked")
            Map<String, Object> password = (Map<String, Object>) c.get(ConfigKeys.PASSWORD);
            password.put("managed", passwords.isManaged(e.getKey(), asMap(e.getValue()).get(ConfigKeys.PASSWORD)));
            connections.add(c);
        }
        out.put("connections", connections);
        out.put("client", client.describe());
        out.put("agentProposals", !Boolean.FALSE.equals(doc.section("setup").get("agentProposals")));
        Object approveIn = doc.section("setup").get(ConfigKeys.APPROVE_IN);
        out.put("approveIn", approveIn == null ? SetupConfig.WINDOW : approveIn);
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
            edited.put("commands", u.commands());
            out.put("unconfirmed", edited);
        }
        return out;
    }

    // ---------------------------------------------------------------- edits made outside the page

    /**
     * Changes in the file that give the agent more and that no setup page confirmed.
     *
     * @param id identifies the file text, so a confirmation covers only the text the user saw
     * @param commands by connection, the commands that keeping the changes would let run on this computer
     * @param approvedText the last confirmed text
     */
    private record Unconfirmed(String id, List<String> changes, Map<String, List<String>> commands,
            String approvedText) {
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
        String confirmed = doc.approval().read();
        ServerConfig file;
        try {
            file = new ConfigLoader(warning -> { }).parse(text, doc.path());
        } catch (ConfigException e) {
            return null; // loadError covers it.
        }
        ConfigGuard.Result result = ConfigGuard.compare(text, file, null, confirmed);
        if (result.waiting().isEmpty()) {
            return null;
        }
        Map<String, List<String>> commands = new LinkedHashMap<>();
        for (String name : result.held()) {
            ConnectionProfile now = file.connections().get(name);
            ConnectionProfile before = result.config().connections().get(name);
            List<String> run = new ArrayList<>();
            if (now.hasTunnel() && (before == null || !now.tunnel().equals(before.tunnel()))) {
                run.add(now.tunnel());
            }
            if (now.password() instanceof SecretRef.Command c && (before == null || !c.equals(before.password()))) {
                run.add(c.command());
            }
            if (!run.isEmpty()) {
                commands.put(name, run);
            }
        }
        return new Unconfirmed(textId(text), result.waiting(), commands, confirmed);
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
        return Map.of("confirmed", true, "problems", afterSave());
    }

    /** Puts back the last config confirmed here, dropping the edits made outside the page. */
    synchronized Map<String, Object> undoConfig() throws ApiException {
        doc.refresh();
        Unconfirmed u = unconfirmed();
        if (u == null) {
            return Map.of("undone", false);
        }
        try {
            doc.restore(u.approvedText());
        } catch (IOException e) {
            throw new ApiException(500, "Could not write " + doc.path() + ": " + e.getMessage());
        }
        afterSave();
        return Map.of("undone", true);
    }

    // ---------------------------------------------------------------- test

    Map<String, Object> test(Map<String, Object> body) throws ApiException {
        Map<String, Object> form = asMap(body.get("connection"));
        Map<String, Object> secret = asMap(body.get("secret"));
        String name = str(form.get("name"));
        ConnectionProfile profile = ProfileForm.toProfile(name == null || name.isBlank() ? "test" : name,
                ProfileForm.toYaml(form, null));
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
            case "file" -> ref = passwords.refFor(name);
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
            typed = passwords.movable(previousRef);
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

        Map<String, Object> profile = ProfileForm.toYaml(form, ref);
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
            passwords.write(name, typed);
        }
        save(root);
        if (previousRef != null && !previousRef.equals(ref)) {
            passwords.forgetIfUnused(previousRef, doc.connections().values());
        }
        Map<String, String> problems = afterSave();
        if (proposal != null) {
            proposals.finish(proposal.id(), new Proposals.Decision(Proposals.Decision.Status.APPROVED, name, str(profile.get("access")),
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
            ChangeApprovals.Ended ended = changes == null ? null : changes.ended(id);
            if (ended == null) {
                throw new ApiException(404, "This change is not known here.");
            }
            out.put("status", ended.status().wireName());
            if (ended.outcome() != null) {
                out.put("outcome", ended.outcome().toMap());
            }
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
        out.putAll(c.details().toMap());
        out.put("secondsLeft", Math.max(0, Duration.between(Instant.now(), p.expires()).toSeconds()));
        return out;
    }

    /** The user's answer to the change {@code id}, with an optional note for the agent. */
    Map<String, Object> answerChange(String id, boolean approve, Map<String, Object> body) throws ApiException {
        String note = str(body.get("note"));
        note = note == null || note.isBlank() ? null : note.strip();
        if (note != null && note.length() > MAX_NOTE) {
            throw new ApiException(400, "Keep the message to the agent under " + MAX_NOTE + " characters.");
        }
        ChangeStatus answer = approve ? ChangeStatus.APPROVED : ChangeStatus.REJECTED;
        if (changes == null || !changes.finish(id, new ChangeApprovals.Decision(answer, note))) {
            ChangeApprovals.Ended ended = changes == null ? null : changes.ended(id);
            throw new ApiException(409, "This change is no longer waiting"
                    + (ended == null ? "" : switch (ended.status()) {
                        case EXPIRED -> ": it waited too long, so the agent was told nobody answered";
                        case WITHDRAWN -> ": the agent stopped waiting for it";
                        case DISMISSED -> ": its window was closed, so the agent was told it was not approved";
                        default -> ": it was already " + ended.status().wireName();
                    }) + ". Nothing was run.");
        }
        return Map.of("status", answer.wireName());
    }

    /** The user said no to the agent's proposal {@code id}. */
    synchronized Map<String, Object> rejectProposal(String id) throws ApiException {
        if (proposals == null || !proposals.finish(id, Proposals.Decision.of(Proposals.Decision.Status.REJECTED))) {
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
            passwords.forgetIfUnused(String.valueOf(ref), doc.connections().values());
        }
        afterSave();
        return Map.of("deleted", name);
    }

    synchronized Map<String, Object> saveSettings(Map<String, Object> body) throws ApiException {
        doc.refresh();
        requireConfirmed();
        Map<String, Object> root = doc.copy();
        Map<String, Object> defaultsIn = asMap(body.get("defaults"));
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (String key : ConfigKeys.LIMITS) {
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
        if (body.containsKey("agentProposals") || body.containsKey(ConfigKeys.APPROVE_IN)) {
            Map<String, Object> setup = new LinkedHashMap<>(asMap(root.get("setup")));
            // Only what differs from the default is written down.
            if (body.containsKey("agentProposals")) {
                if (Boolean.FALSE.equals(body.get("agentProposals"))) {
                    setup.put("agentProposals", false);
                } else {
                    setup.remove("agentProposals");
                }
            }
            if (body.containsKey(ConfigKeys.APPROVE_IN)) {
                Object where = body.get(ConfigKeys.APPROVE_IN);
                if (SetupConfig.EDITOR.equals(where) || SetupConfig.CHAT.equals(where)) {
                    setup.put(ConfigKeys.APPROVE_IN, where);
                } else if (where == null || SetupConfig.WINDOW.equals(where)) {
                    setup.remove(ConfigKeys.APPROVE_IN);
                } else {
                    throw new ApiException(400, "approveIn must be window, editor or chat.");
                }
            }
            if (setup.isEmpty()) {
                root.remove("setup");
            } else {
                root.put("setup", setup);
            }
        }
        save(root);
        afterSave();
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
                        passwords.dir());
                client.allowWriteTools(everyChangeAsks());
            } else if ("remove".equals(action)) {
                client.remove(id, passwords.dir());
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
        Map<String, Object> before = edit ? ProfileForm.describe(name, saved) : new LinkedHashMap<>(Map.of("name", name));
        Map<String, Object> after = ProposalReview.apply(before, fields, str(saved.get(ConfigKeys.TUNNEL)), edit);
        String ref = str(saved.get(ConfigKeys.PASSWORD));
        ConnectionProfile proposed = ProfileForm.toProfile(name, ProfileForm.toYaml(after, ref));
        ConnectionProfile current = edit ? ProfileForm.toProfile(name, saved) : null;
        ProposalReview.Result review = ProposalReview.compare(current, proposed, fields.keySet());
        if (edit && review.changes().isEmpty()) {
            throw new ApiException(400, "That is how connection '" + name + "' is set up already.");
        }
        return proposals.add(name, edit, after, reason, review.changes(), review.addressChanged(), review.escalates());
    }

    // ---------------------------------------------------------------- helpers

    /**
     * After the file changed through this page: keeps Claude Code's own prompt for the write tools in step
     * with the config (off while every connection that can change data asks, back on otherwise), then tells
     * the listener. Turning asking off only takes effect through this page, so this is the one place it
     * needs to happen.
     */
    private Map<String, String> afterSave() {
        try {
            if (client != null) {
                client.allowWriteTools(everyChangeAsks());
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not update Claude Code's permissions for the write tools: {}", e.getMessage());
        }
        return listener.saved();
    }

    /** Whether every connection in the file that can change data asks the user before each change. */
    private boolean everyChangeAsks() {
        String text = doc.text();
        if (text == null || text.isBlank()) {
            return true;
        }
        try {
            return new ConfigLoader(warning -> { }).parse(text, doc.path()).connections().values().stream()
                    .allMatch(p -> !p.access().allowsWrites() || p.confirmChanges());
        } catch (ConfigException e) {
            return false;
        }
    }


    private void save(Map<String, Object> root) throws ApiException {
        try {
            doc.save(root);
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        } catch (IOException e) {
            throw new ApiException(500, "Could not write " + doc.path() + ": " + e.getMessage());
        }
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
}
