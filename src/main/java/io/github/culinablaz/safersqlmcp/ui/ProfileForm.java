package io.github.culinablaz.safersqlmcp.ui;

import static io.github.culinablaz.safersqlmcp.config.ConfigKeys.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;
import io.github.culinablaz.safersqlmcp.config.SecretRef;
import io.github.culinablaz.safersqlmcp.dialect.DialectDriver;
import io.github.culinablaz.safersqlmcp.dialect.Dialects;

/**
 * Between the setup page's connection form and a connection in config.yaml: the form a saved
 * connection is shown in, and the YAML a filled-in form is saved as. Both are plain maps, as the
 * page sends JSON and the file is YAML; {@link #toProfile} checks one with the server's own loader.
 */
final class ProfileForm {

    private ProfileForm() {
    }

    /** The port a connection of this type uses when none is set: its driver's (3306 for MySQL, 5432 for PostgreSQL). */
    static int defaultPort(String type) {
        String t = type == null || type.isBlank() ? Dialects.DEFAULT_TYPE : type.strip();
        return Dialects.find(t).map(DialectDriver::defaultPort).orElse(3306);
    }

    /** A saved connection as the form shows it: limits apart, the password only described. */
    static Map<String, Object> describe(String name, Map<String, Object> raw) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (!e.getKey().equals(PASSWORD) && !e.getKey().equals(DENY_TABLES) && !LIMITS.contains(e.getKey())) {
                c.put(e.getKey(), e.getValue());
            }
        }
        // The older denyTables key means the same as denyTableData now; the form shows one list and saves it there.
        if (raw.get(DENY_TABLES) instanceof List<?> old && !old.isEmpty()) {
            List<Object> merged = new ArrayList<>(raw.get(DENY_TABLE_DATA) instanceof List<?> l ? l : List.of());
            for (Object item : old) {
                if (merged.stream().noneMatch(m -> String.valueOf(m).equalsIgnoreCase(String.valueOf(item)))) {
                    merged.add(item);
                }
            }
            c.put(DENY_TABLE_DATA, merged);
        }
        Map<String, Object> limits = new LinkedHashMap<>();
        for (String key : LIMITS) {
            if (raw.containsKey(key)) {
                limits.put(key, raw.get(key));
            }
        }
        c.put("limits", limits);
        c.put(PASSWORD, describeSecret(raw.get(PASSWORD)));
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

    /** The profile as YAML wants it: only the keys that differ from the defaults. */
    static Map<String, Object> toYaml(Map<String, Object> form, String passwordRef) throws ApiException {
        Map<String, Object> p = new LinkedHashMap<>();
        putText(p, DESCRIPTION, form.get(DESCRIPTION));
        // Only another driver's type is written: mysql is the default, and covers MariaDB.
        String type = str(form.get(TYPE));
        if (type != null && !type.isBlank() && !type.strip().equalsIgnoreCase("mysql")) {
            p.put(TYPE, type.strip());
        }
        String tunnel = str(form.get(TUNNEL));
        if (tunnel != null && !tunnel.isBlank()) {
            // The server connects to the tunnel's local port; host and port are not used.
            p.put(TUNNEL, tunnel.strip());
        } else {
            putText(p, HOST, form.get(HOST));
            Integer port = integer(form.get(PORT), PORT);
            if (port != null && port != defaultPort(type)) {
                p.put(PORT, port);
            }
        }
        putText(p, DATABASE, form.get(DATABASE));
        putText(p, USER, form.get(USER));
        if (passwordRef != null) {
            p.put(PASSWORD, passwordRef);
        }
        String access = str(form.get(ACCESS));
        p.put(ACCESS, access == null || access.isBlank() ? "read-only" : access);
        putFlag(p, ALLOW_DROP, form.get(ALLOW_DROP));
        putFlag(p, ALLOW_CALL, form.get(ALLOW_CALL));
        // On by default for connections that can change data, so only "off" is written.
        if (!p.get(ACCESS).equals("read-only") && Boolean.FALSE.equals(form.get(CONFIRM_CHANGES))) {
            p.put(CONFIRM_CHANGES, false);
        }
        String sslMode = str(form.get(SSL_MODE));
        if (sslMode != null && !sslMode.isBlank() && !sslMode.equalsIgnoreCase("PREFERRED")) {
            p.put(SSL_MODE, sslMode);
        }
        putFlag(p, ALLOW_PUBLIC_KEY_RETRIEVAL, form.get(ALLOW_PUBLIC_KEY_RETRIEVAL));
        if (p.get(ACCESS).equals("read-only")) {
            putFlag(p, REQUIRE_READ_ONLY_GRANTS, form.get(REQUIRE_READ_ONLY_GRANTS));
        }
        putFlag(p, PRIVACY_REVIEWED, form.get(PRIVACY_REVIEWED));
        putList(p, SCHEMAS, form.get(SCHEMAS));
        putList(p, DENY_TABLE_DATA, form.get(DENY_TABLE_DATA));
        putList(p, MASK_COLUMNS, form.get(MASK_COLUMNS));
        Map<String, Object> limits = asMap(form.get("limits"));
        for (String key : LIMITS) {
            Integer v = integer(limits.get(key), key);
            if (v != null) {
                p.put(key, v);
            }
        }
        for (String key : List.of(POOL_SIZE, CONNECT_TIMEOUT_SECONDS)) {
            Integer v = integer(form.get(key), key);
            if (v != null) {
                p.put(key, v);
            }
        }
        return p;
    }

    /** Validates a single profile with the server's loader and returns it. */
    static ConnectionProfile toProfile(String name, Map<String, Object> profile) throws ApiException {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put(name, profile);
        root.put(CONNECTIONS, connections);
        try {
            ConfigDocument.Validated v = ConfigDocument.validate(root, Path.of("config.yaml"));
            return v.config().connections().get(name);
        } catch (ConfigException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /**
     * Whether type, host, port, tunnel or user in {@code form} differ from the saved connection. A tunnel
     * command decides where the password goes, so changing it counts too.
     */
    static boolean addressChanged(Map<String, Object> saved, Map<String, Object> form) {
        String savedType = type(saved);
        String formType = type(form);
        if (!savedType.equals(formType)) {
            return true; // another kind of server, also behind the same tunnel command
        }
        String savedTunnel = Objects.toString(saved.get(TUNNEL), "").strip();
        String formTunnel = Objects.toString(form.get(TUNNEL), "").strip();
        if (!savedTunnel.equals(formTunnel)) {
            return true;
        }
        if (!formTunnel.isEmpty()) {
            return !Objects.equals(Objects.toString(saved.get(USER), ""), Objects.toString(form.get(USER), ""));
        }
        String savedHost = Objects.toString(saved.get(HOST), "").strip();
        String formHost = Objects.toString(form.get(HOST), "").strip();
        Integer savedPort;
        Integer formPort;
        try {
            savedPort = Objects.requireNonNullElse(integer(saved.get(PORT), PORT), defaultPort(savedType));
            formPort = Objects.requireNonNullElse(integer(form.get(PORT), PORT), defaultPort(formType));
        } catch (ApiException e) {
            return true;
        }
        return !savedHost.equalsIgnoreCase(formHost) || !savedPort.equals(formPort)
                || !Objects.equals(Objects.toString(saved.get(USER), ""), Objects.toString(form.get(USER), ""));
    }

    /** The driver's own name for the connection's type, so {@code postgresql} and {@code postgres} are the same. */
    private static String type(Map<String, Object> connection) {
        String type = Objects.toString(connection.get(TYPE), "").strip();
        String known = type.isEmpty() ? Dialects.DEFAULT_TYPE : type;
        return Dialects.find(known).map(DialectDriver::type).orElse(known);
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

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    static String str(Object o) {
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
}
