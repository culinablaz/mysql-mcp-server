package io.github.culinablaz.safersqlmcp.config;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The keys of config.yaml, in one place: the loader checks files against these lists, the setup page
 * reads and writes them, and the agent may propose the ones in {@link #PROPOSABLE}. A new setting is
 * added here first.
 */
public final class ConfigKeys {

    // Connection settings.
    public static final String DESCRIPTION = "description";
    public static final String TYPE = "type";
    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String TUNNEL = "tunnel";
    public static final String DATABASE = "database";
    public static final String USER = "user";
    public static final String PASSWORD = "password";
    public static final String ACCESS = "access";
    public static final String ALLOW_DROP = "allowDrop";
    public static final String ALLOW_CALL = "allowCall";
    public static final String CONFIRM_CHANGES = "confirmChanges";
    public static final String SSL_MODE = "sslMode";
    public static final String ALLOW_PUBLIC_KEY_RETRIEVAL = "allowPublicKeyRetrieval";
    public static final String REQUIRE_READ_ONLY_GRANTS = "requireReadOnlyGrants";
    public static final String SCHEMAS = "schemas";
    /** The older name of {@link #DENY_TABLE_DATA}; still read, never written. */
    public static final String DENY_TABLES = "denyTables";
    public static final String DENY_TABLE_DATA = "denyTableData";
    public static final String MASK_COLUMNS = "maskColumns";
    /** Replaced by {@link #MASK_COLUMNS}; the loader explains how. */
    public static final String MASK_SECRETS = "maskSecrets";
    public static final String PRIVACY_REVIEWED = "privacyReviewed";
    public static final String POOL_SIZE = "poolSize";
    public static final String CONNECT_TIMEOUT_SECONDS = "connectTimeoutSeconds";
    /** Two of the {@link #LIMITS} that {@code ConfigGuard} watches. */
    public static final String QUERY_TIMEOUT_SECONDS = "queryTimeoutSeconds";
    public static final String MAX_AFFECTED_ROWS = "maxAffectedRows";

    // Sections.
    public static final String DEFAULTS = "defaults";
    public static final String AUDIT = "audit";
    public static final String SETUP = "setup";
    public static final String CONNECTIONS = "connections";
    public static final String AGENT_PROPOSALS = "agentProposals";
    /** Where approvals of changes are asked first: {@code editor} (the default) or {@code window}. */
    public static final String APPROVE_IN = "approveIn";

    public static final Set<String> ROOT = Set.of(DEFAULTS, AUDIT, SETUP, CONNECTIONS);
    public static final Set<String> SETUP_KEYS = Set.of(AGENT_PROPOSALS, APPROVE_IN);
    public static final Set<String> AUDIT_KEYS = Set.of("enabled", "file", "logSql");

    /** The limits, under {@code defaults} or on a connection: the components of {@link Limits}, in order. */
    public static final List<String> LIMITS = Arrays.stream(Limits.class.getRecordComponents())
            .map(RecordComponent::getName).toList();

    /** The connection settings the agent may propose ({@code propose_connection}), in the order the review shows them. */
    public static final List<String> PROPOSABLE = List.of(DESCRIPTION, TYPE, HOST, PORT, TUNNEL, USER, DATABASE, ACCESS,
            SCHEMAS, DENY_TABLE_DATA, MASK_COLUMNS, SSL_MODE, ALLOW_PUBLIC_KEY_RETRIEVAL, PRIVACY_REVIEWED);

    /** The settings that decide where a connection's password goes: a server of another type is another server. */
    public static final Set<String> ADDRESS = Set.of(TYPE, HOST, PORT, TUNNEL, USER);

    /** Every key a connection may have. */
    public static final Set<String> PROFILE = profile();

    private ConfigKeys() {
    }

    private static Set<String> profile() {
        Set<String> keys = new LinkedHashSet<>(List.of(DESCRIPTION, TYPE, HOST, PORT, TUNNEL, DATABASE, USER, PASSWORD,
                ACCESS, ALLOW_DROP, ALLOW_CALL, CONFIRM_CHANGES, SSL_MODE, ALLOW_PUBLIC_KEY_RETRIEVAL,
                REQUIRE_READ_ONLY_GRANTS, SCHEMAS, DENY_TABLES, DENY_TABLE_DATA, MASK_COLUMNS, MASK_SECRETS,
                PRIVACY_REVIEWED, POOL_SIZE, CONNECT_TIMEOUT_SECONDS));
        keys.addAll(LIMITS);
        return Set.copyOf(keys);
    }
}
