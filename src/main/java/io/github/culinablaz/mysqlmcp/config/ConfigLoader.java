package io.github.culinablaz.mysqlmcp.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import io.github.culinablaz.mysqlmcp.dialect.DialectDriver;
import io.github.culinablaz.mysqlmcp.dialect.Dialects;

/**
 * Reads and validates the YAML config file. Unknown keys are errors, so a typo such as
 * {@code requireReadOnlyGrant} cannot silently turn a safety check off.
 */
public final class ConfigLoader {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigLoader.class);

    private static final Pattern PROFILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    /** A DNS name, IPv4 address, or IPv6 address (optionally in brackets). Nothing that could add URL parts. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,252}|\\[?[0-9A-Fa-f:.]{2,45}]?");

    private static final Set<String> ROOT_KEYS = Set.of("defaults", "audit", "setup", "connections");
    private static final Set<String> SETUP_KEYS = Set.of("agentProposals");
    private static final Set<String> LIMIT_KEYS = Set.of("maxRows", "maxCellChars", "maxResponseKb",
            "queryTimeoutSeconds", "lockWaitTimeoutSeconds", "maxAffectedRows", "maxApprovedQueryTimeoutSeconds");
    private static final Set<String> AUDIT_KEYS = Set.of("enabled", "file", "logSql");
    private static final Set<String> PROFILE_KEYS = union(LIMIT_KEYS, Set.of("description", "host", "port",
            "database", "user", "password", "access", "type", "allowDrop", "allowCall", "confirmChanges", "sslMode",
            "allowPublicKeyRetrieval", "requireReadOnlyGrants", "schemas", "denyTables", "denyTableData", "maskColumns",
            "maskSecrets", "privacyReviewed", "tunnel", "poolSize", "connectTimeoutSeconds"));

    private static final YAMLMapper YAML = YAMLMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private final Consumer<String> warnings;

    public ConfigLoader() {
        this(LOG::warn);
    }

    public ConfigLoader(Consumer<String> warnings) {
        this.warnings = warnings;
    }

    /** Reads, permission-checks and validates the config file. */
    public ServerConfig load(Path file) throws ConfigException {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            throw new ConfigException("config file not found: " + file
                    + " (create it, or pass another path with --config)");
        } catch (IOException e) {
            throw new ConfigException("cannot read config file " + file + ": " + e.getMessage());
        }
        FilePermissions.warnIfOthersCanRead(file, "config file", warnings);
        return parse(text, file);
    }

    /** Parses config text. {@code source} is only used in messages. */
    public ServerConfig parse(String yaml, Path source) throws ConfigException {
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (JacksonException e) {
            throw new ConfigException("config file " + source + " is not valid YAML: " + e.getOriginalMessage());
        }
        if (root == null || root.isMissingNode() || root.isNull()) {
            return ServerConfig.empty(source);
        }
        requireObject(root, "config");
        checkKeys(root, "config", ROOT_KEYS);

        Limits defaults = limits(root.get("defaults"), "defaults", Limits.BUILT_IN);
        AuditConfig audit = audit(root.get("audit"));
        SetupConfig setup = setup(root.get("setup"));

        JsonNode connections = root.get("connections");
        Map<String, ConnectionProfile> profiles = new LinkedHashMap<>();
        if (connections == null || connections.isNull()) {
            return new ServerConfig(source, defaults, audit, setup, profiles);
        }
        requireObject(connections, "connections");
        for (Map.Entry<String, JsonNode> entry : connections.properties()) {
            String name = entry.getKey();
            String path = "connections." + name;
            if (!PROFILE_NAME.matcher(name).matches()) {
                throw new ConfigException(path + ": connection names may use letters, digits, '-' and '_' "
                        + "(at most 64 characters, starting with a letter or digit)");
            }
            profiles.put(name, profile(name, entry.getValue(), path, defaults));
        }
        return new ServerConfig(source, defaults, audit, setup, profiles);
    }

    private ConnectionProfile profile(String name, JsonNode node, String path, Limits defaults)
            throws ConfigException {
        requireObject(node, path);
        checkKeys(node, path, PROFILE_KEYS);

        String description = optString(node, "description", path, "");
        String type = optString(node, "type", path, Dialects.DEFAULT_TYPE);
        DialectDriver driver = Dialects.find(type).orElseThrow(() -> new ConfigException(path + ".type '" + type
                + "' is not a database this server supports; use one of " + String.join(", ", Dialects.typeNames())));
        String tunnel = optString(node, "tunnel", path, null);
        String host;
        int port;
        if (tunnel != null) {
            try {
                tunnel = TunnelCommand.parse(tunnel).text();
            } catch (IllegalArgumentException e) {
                throw new ConfigException(path + ".tunnel: " + e.getMessage());
            }
            if (node.has("host") || node.has("port")) {
                throw new ConfigException(path + ": leave host and port out when tunnel is set; the server connects "
                        + "to the tunnel's local port on 127.0.0.1");
            }
            host = "127.0.0.1";
            port = 0;
        } else {
            host = requiredString(node, "host", path).trim();
            if (!HOST.matcher(host).matches()) {
                throw new ConfigException(path + ".host must be a host name or IP address, without scheme, port or "
                        + "path");
            }
            port = optInt(node, "port", path, driver.defaultPort(), 1, 65535);
        }
        String database = optString(node, "database", path, null);
        String user = requiredString(node, "user", path);

        SecretRef password;
        try {
            password = SecretRef.parse(optString(node, "password", path, null));
        } catch (IllegalArgumentException e) {
            throw new ConfigException(path + ".password: " + e.getMessage());
        }
        if (password instanceof SecretRef.Plain) {
            warnings.accept(path + ".password is plain text in the config file. That is fine for a local "
                    + "docker database; otherwise move it to its own file with `mysql-mcp-server setup`, or use ${env:NAME}, file:/path or "
                    + "cmd:<command>");
        }

        AccessLevel access;
        try {
            access = AccessLevel.parse(optString(node, "access", path, "read-only"));
        } catch (IllegalArgumentException e) {
            throw new ConfigException(path + ".access " + e.getMessage());
        }
        boolean allowDrop = optBool(node, "allowDrop", path, false);
        boolean allowCall = optBool(node, "allowCall", path, false);
        boolean confirmChanges = optBool(node, "confirmChanges", path, access.allowsWrites());
        // On for read-only connections unless switched off: the grants, not the SQL checks, are the boundary.
        boolean requireReadOnlyGrants = optBool(node, "requireReadOnlyGrants", path, access == AccessLevel.READ_ONLY);
        if (allowDrop && !access.allowsDdl()) {
            throw new ConfigException(path + ".allowDrop needs access: ddl");
        }
        if (allowCall && !access.allowsWrites()) {
            throw new ConfigException(path + ".allowCall needs access: read-write or ddl");
        }
        if (requireReadOnlyGrants && access != AccessLevel.READ_ONLY) {
            throw new ConfigException(path + ".requireReadOnlyGrants only applies to access: read-only");
        }

        SslMode sslMode;
        try {
            sslMode = SslMode.parse(optString(node, "sslMode", path, "PREFERRED"));
        } catch (IllegalArgumentException e) {
            throw new ConfigException(path + ".sslMode " + e.getMessage());
        }
        boolean allowPublicKeyRetrieval = optBool(node, "allowPublicKeyRetrieval", path, false);
        if (tunnel != null && sslMode == SslMode.VERIFY_IDENTITY) {
            warnings.accept(path + ".sslMode VERIFY_IDENTITY checks the certificate against 127.0.0.1, the tunnel's "
                    + "end, which it rarely names. Use VERIFY_CA with a tunnel.");
        }

        List<String> schemas = optStringList(node, "schemas", path);
        List<String> denyTables = optStringList(node, "denyTables", path);
        List<String> denyTableData = new ArrayList<>(optStringList(node, "denyTableData", path));
        List<String> maskColumns = optStringList(node, "maskColumns", path);
        if (node.has("maskSecrets")) {
            // There used to be a built-in list of secret-looking names. What to mask now comes from the agent's
            // privacy review of the schema, which the user approves, and lands in maskColumns.
            warnings.accept(path + ".maskSecrets is no longer used: only maskColumns are masked. Ask your agent to "
                    + "review the connection for secrets (prompt review_privacy), then remove maskSecrets.");
        }
        checkTablePatterns(denyTables, path + ".denyTables");
        checkTablePatterns(denyTableData, path + ".denyTableData");
        for (String mask : maskColumns) {
            // Masks match column names in every table, so "app_config.cfg_val" would match nothing at all.
            if (mask.contains(".")) {
                String column = mask.substring(mask.lastIndexOf('.') + 1);
                throw new ConfigException(path + ".maskColumns: '" + mask + "' names a table, but masks match column "
                        + "names in every table. Write " + (column.isEmpty() ? "the column name" : column)
                        + ", or block the table's rows with denyTableData.");
            }
        }
        if (!denyTables.isEmpty()) {
            // denyTables used to hide tables from search_objects and describe_table, which agents handled badly
            // (they guessed columns, or said the table did not exist) and which never hid the names anyway:
            // SHOW TABLES and information_schema list them. It now blocks the rows only, like denyTableData.
            warnings.accept(path + ".denyTables now works like denyTableData: the rows stay blocked, and the tables' "
                    + "structure is visible. Rename it to denyTableData.");
            for (String pattern : denyTables) {
                if (denyTableData.stream().noneMatch(pattern::equalsIgnoreCase)) {
                    denyTableData.add(pattern);
                }
            }
        }
        if (database != null && !schemas.isEmpty() && !schemas.contains(database)) {
            throw new ConfigException(path + ".database '" + database + "' must be one of its schemas " + schemas);
        }

        boolean privacyReviewed = optBool(node, "privacyReviewed", path, false);
        Limits limits = limits(node, path, defaults);
        int poolSize = optInt(node, "poolSize", path, 2, 1, 20);
        int connectTimeoutSeconds = optInt(node, "connectTimeoutSeconds", path, 10, 1, 120);

        return new ConnectionProfile(name, description, driver.type(), host, port, tunnel, database, user, password, access,
                allowDrop, allowCall, confirmChanges, sslMode, allowPublicKeyRetrieval, requireReadOnlyGrants, schemas,
                denyTableData, maskColumns, privacyReviewed, limits, poolSize,
                connectTimeoutSeconds);
    }

    private static void checkTablePatterns(List<String> patterns, String path) throws ConfigException {
        for (String pattern : patterns) {
            if (pattern.chars().filter(c -> c == '.').count() > 1) {
                throw new ConfigException(path + ": '" + pattern
                        + "' should look like schema.table or *.table (globs * and ? allowed)");
            }
        }
    }

    /** Reads limit keys from {@code node} (a defaults block or a profile), falling back to {@code base}. */
    private static Limits limits(JsonNode node, String path, Limits base) throws ConfigException {
        if (node == null || node.isNull()) {
            return base;
        }
        requireObject(node, path);
        if (path.equals("defaults")) {
            checkKeys(node, path, LIMIT_KEYS);
        }
        return new Limits(
                optInt(node, "maxRows", path, base.maxRows(), 1, 10_000),
                optInt(node, "maxCellChars", path, base.maxCellChars(), 10, 1_000_000),
                optInt(node, "maxResponseKb", path, base.maxResponseKb(), 1, 10_240),
                optInt(node, "queryTimeoutSeconds", path, base.queryTimeoutSeconds(), 1, 3_600),
                optInt(node, "lockWaitTimeoutSeconds", path, base.lockWaitTimeoutSeconds(), 1, 3_600),
                optInt(node, "maxAffectedRows", path, base.maxAffectedRows(), 1, 10_000_000),
                optInt(node, "maxApprovedQueryTimeoutSeconds", path, base.maxApprovedQueryTimeoutSeconds(), 0, 3_600));
    }

    private static AuditConfig audit(JsonNode node) throws ConfigException {
        AuditConfig defaults = AuditConfig.defaults();
        if (node == null || node.isNull()) {
            return defaults;
        }
        requireObject(node, "audit");
        checkKeys(node, "audit", AUDIT_KEYS);
        boolean enabled = optBool(node, "enabled", "audit", true);
        String file = optString(node, "file", "audit", null);
        boolean logSql = optBool(node, "logSql", "audit", true);
        return new AuditConfig(enabled, file == null ? defaults.file() : Paths.expandHome(file), logSql);
    }

    // ---- small typed accessors with path-aware messages ----

    private static SetupConfig setup(JsonNode node) throws ConfigException {
        if (node == null || node.isNull()) {
            return SetupConfig.defaults();
        }
        requireObject(node, "setup");
        checkKeys(node, "setup", SETUP_KEYS);
        return new SetupConfig(optBool(node, "agentProposals", "setup", true));
    }

    private static void requireObject(JsonNode node, String path) throws ConfigException {
        if (!node.isObject()) {
            throw new ConfigException(path + ": expected a mapping of keys to values");
        }
    }

    private static void checkKeys(JsonNode node, String path, Set<String> allowed) throws ConfigException {
        for (String key : node.propertyNames()) {
            if (!allowed.contains(key)) {
                throw new ConfigException(path + ": unknown key '" + key + "'. Known keys: "
                        + String.join(", ", new TreeSet<>(allowed)));
            }
        }
    }

    private static String requiredString(JsonNode node, String key, String path) throws ConfigException {
        String value = optString(node, key, path, null);
        if (value == null || value.isBlank()) {
            throw new ConfigException(path + "." + key + " is required");
        }
        return value;
    }

    private static String optString(JsonNode node, String key, String path, String fallback)
            throws ConfigException {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isValueNode()) {
            throw new ConfigException(path + "." + key + ": expected a single value");
        }
        return value.asString();
    }

    private static int optInt(JsonNode node, String key, String path, int fallback, int min, int max)
            throws ConfigException {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new ConfigException(path + "." + key + ": expected a whole number");
        }
        int v = value.intValue();
        if (v < min || v > max) {
            throw new ConfigException(path + "." + key + ": must be between " + min + " and " + max);
        }
        return v;
    }

    private static boolean optBool(JsonNode node, String key, String path, boolean fallback)
            throws ConfigException {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isBoolean()) {
            throw new ConfigException(path + "." + key + ": expected true or false");
        }
        return value.booleanValue();
    }

    private static List<String> optStringList(JsonNode node, String key, String path) throws ConfigException {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new ConfigException(path + "." + key + ": expected a list, for example [a, b]");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : value.values()) {
            if (!item.isValueNode() || item.isNull() || item.asString().isBlank()) {
                throw new ConfigException(path + "." + key + ": list items must be non-empty text");
            }
            out.add(item.asString().trim());
        }
        return out;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> s = new java.util.HashSet<>(a);
        s.addAll(b);
        return Set.copyOf(s);
    }
}
