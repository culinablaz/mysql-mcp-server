package io.github.culinablaz.mysqlmcp.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import io.github.culinablaz.mysqlmcp.config.ConfigException;
import io.github.culinablaz.mysqlmcp.config.ConnectionProfile;
import io.github.culinablaz.mysqlmcp.config.FilePermissions;
import io.github.culinablaz.mysqlmcp.config.Limits;
import io.github.culinablaz.mysqlmcp.config.SecretRef;
import io.github.culinablaz.mysqlmcp.config.SecretResolver;
import io.github.culinablaz.mysqlmcp.config.SecretStore;

/**
 * What the setup UI can do. Passwords only ever travel from the browser to here: no response
 * contains one, and saved passwords go to the OS password store (or, without one, to a file only
 * the owner can read), never into config.yaml.
 */
final class UiApi {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final List<String> LIMIT_KEYS = List.of("maxRows", "maxCellChars", "maxResponseKb",
            "queryTimeoutSeconds", "lockWaitTimeoutSeconds", "maxAffectedRows");
    private static final Map<String, Integer> BUILT_IN_LIMITS = builtInLimits();

    /** An error with an HTTP status and a message for the user. */
    static final class ApiException extends Exception {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final ConfigDocument doc;
    private final Optional<SecretStore> store;
    private final SecretResolver resolver;
    private final ClientSetup client;
    private final Path secretsDir;

    UiApi(ConfigDocument doc, Optional<SecretStore> store, SecretResolver resolver, ClientSetup client) {
        this.doc = doc;
        this.store = store;
        this.resolver = resolver;
        this.client = client;
        this.secretsDir = doc.path().toAbsolutePath().getParent().resolve("secrets");
    }

    // ---------------------------------------------------------------- state

    synchronized Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configPath", doc.path().toAbsolutePath().toString());
        out.put("configExists", doc.exists());
        out.put("loadError", doc.loadError());
        out.put("warnings", doc.warnings());
        Map<String, Object> secretStore = new LinkedHashMap<>();
        secretStore.put("available", store.isPresent());
        secretStore.put("name", store.map(SecretStore::name).orElse(null));
        secretStore.put("askEveryTime", store.map(SecretStore::supportsAskEveryTime).orElse(false));
        out.put("secretStore", secretStore);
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
            password.put("managed", managedRef(e.getKey()).values().contains(
                    String.valueOf(asMap(e.getValue()).get("password"))));
            connections.add(c);
        }
        out.put("connections", connections);
        out.put("client", client.describe());
        return out;
    }

    private static Map<String, Object> describeConnection(String name, Map<String, Object> raw) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (!e.getKey().equals("password") && !LIMIT_KEYS.contains(e.getKey())) {
                c.put(e.getKey(), e.getValue());
            }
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
            case SecretRef.Keyring k -> {
                out.put("kind", "keyring");
                out.put("name", k.account());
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
        String password = passwordForTest(secret, str(body.get("original")));
        return ConnectionTester.test(profile, password);
    }

    private String passwordForTest(Map<String, Object> secret, String original) throws ApiException {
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
        Object existing = original == null ? null : asMap(doc.connections().get(original)).get("password");
        if (existing == null) {
            return "";
        }
        try {
            return resolver.resolve(SecretRef.parse(String.valueOf(existing)), "the saved password");
        } catch (ConfigException | IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    // ---------------------------------------------------------------- save / delete

    synchronized Map<String, Object> saveConnection(String name, Map<String, Object> body) throws ApiException {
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

        String ref;
        switch (mode == null ? "keep" : mode) {
            case "keyring" -> {
                if (store.isEmpty()) {
                    throw new ApiException(400, "No OS password store is available here. Choose \"Protected file\".");
                }
                ref = managedRef(name).get("keyring");
            }
            case "file" -> ref = managedRef(name).get("file");
            case "env" -> {
                String envName = str(secret.get("envName"));
                if (envName == null || !ENV_NAME.matcher(envName).matches()) {
                    throw new ApiException(400, "Enter the name of the environment variable, for example "
                            + "MYSQL_PASSWORD.");
                }
                ref = "${env:" + envName + "}";
            }
            case "keep" -> ref = previousRef;
            case "none" -> ref = null;
            default -> throw new ApiException(400, "Unknown password storage '" + mode + "'.");
        }
        boolean stored = "keyring".equals(mode) || "file".equals(mode);
        if (stored && !newPassword && !ref.equals(previousRef)) {
            // Renamed, or moved to another kind of storage: carry the saved password over.
            typed = movablePassword(previousRef, "keyring".equals(mode) ? store.get().name() : "a protected file");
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

        Map<String, Object> profile = profileMap(asMap(body.get("connection")), ref);
        if (original != null && !original.equals(name)) {
            connections.remove(original);
        }
        connections.put(name, profile);
        try {
            ConfigDocument.validate(root, doc.path());
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        }
        if (newPassword && "keyring".equals(mode)) {
            boolean ask = Boolean.TRUE.equals(secret.get("askEveryTime"));
            try {
                store.get().store(name, typed, ask);
            } catch (IOException | RuntimeException e) {
                throw new ApiException(500, "Could not save the password in the " + store.get().name() + ": "
                        + e.getMessage());
            }
        } else if (newPassword && "file".equals(mode)) {
            writeSecretFile(name, typed);
        }
        save(root);
        if (previousRef != null && !previousRef.equals(ref)) {
            forgetIfUnused(previousRef);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", name);
        out.put("restartHint", "Restart the mysql server in your editor (or the editor) to use the change.");
        return out;
    }

    synchronized Map<String, Object> deleteConnection(String name) throws ApiException {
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
        return Map.of("deleted", name);
    }

    synchronized Map<String, Object> saveSettings(Map<String, Object> body) throws ApiException {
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
        save(root);
        return Map.of("saved", "settings");
    }

    Map<String, Object> writeCursor() throws ApiException {
        try {
            return Map.of("written", client.writeCursor().toString());
        } catch (IOException e) {
            throw new ApiException(500, e.getMessage());
        }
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
        putText(p, "host", form.get("host"));
        Integer port = integer(form.get("port"), "port");
        if (port != null && port != 3306) {
            p.put("port", port);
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
        String sslMode = str(form.get("sslMode"));
        if (sslMode != null && !sslMode.isBlank() && !sslMode.equalsIgnoreCase("PREFERRED")) {
            p.put("sslMode", sslMode);
        }
        putFlag(p, "allowPublicKeyRetrieval", form.get("allowPublicKeyRetrieval"));
        putFlag(p, "requireReadOnlyGrants", form.get("requireReadOnlyGrants"));
        putList(p, "schemas", form.get("schemas"));
        putList(p, "denyTables", form.get("denyTables"));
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

    /** The references the UI itself creates for a connection: {@code keyring:<name>} and its protected file. */
    private Map<String, String> managedRef(String name) {
        return Map.of("keyring", "keyring:" + name, "file", "file:" + secretsDir.resolve(name));
    }

    /** The saved password, when it can be moved to other storage without retyping it. */
    private String movablePassword(String previousRef, String where) throws ApiException {
        SecretRef ref;
        try {
            ref = previousRef == null ? new SecretRef.None() : SecretRef.parse(previousRef);
        } catch (IllegalArgumentException e) {
            ref = new SecretRef.None();
        }
        if (!(ref instanceof SecretRef.Plain || ref instanceof SecretRef.Keyring || ref instanceof SecretRef.File)) {
            throw new ApiException(400, "Enter the password to save it in " + where + ".");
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

    /** Removes a keyring entry or protected file once no connection refers to it any more. */
    private void forgetIfUnused(String ref) {
        for (Object profile : doc.connections().values()) {
            if (ref.equals(String.valueOf(asMap(profile).get("password")))) {
                return;
            }
        }
        try {
            SecretRef parsed = SecretRef.parse(ref);
            if (parsed instanceof SecretRef.Keyring k && store.isPresent()) {
                store.get().delete(k.account());
            } else if (parsed instanceof SecretRef.File f && f.path().toAbsolutePath().startsWith(secretsDir)) {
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
