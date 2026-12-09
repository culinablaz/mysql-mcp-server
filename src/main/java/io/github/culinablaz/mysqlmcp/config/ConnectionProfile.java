package io.github.culinablaz.mysqlmcp.config;

import java.util.List;

/**
 * One named connection. The agent only ever sees {@link #name()}, {@link #description()},
 * {@link #access()} and {@link #database()}; host, port, user and password stay in the server.
 *
 * @param name profile name, used as the {@code connection} tool argument
 * @param description short text shown by {@code list_connections}
 * @param host MySQL host ({@code 127.0.0.1} when {@code tunnel} is set)
 * @param port MySQL port ({@code 0} when {@code tunnel} is set: the server picks the local port)
 * @param tunnel command that opens a tunnel to the database, with {@code {port}} for the local port, or
 *     {@code null}; see {@code TunnelCommand}
 * @param database default schema, or {@code null}
 * @param user MySQL account
 * @param password reference to the password
 * @param access which tool tiers this profile allows
 * @param allowDrop whether {@code execute_ddl} may DROP or TRUNCATE (needs {@code access: ddl})
 * @param allowCall whether {@code execute_write} may run CALL (needs {@code read-write} or {@code ddl})
 * @param confirmChanges whether every write and DDL statement waits for the user's approval, shown with
 *     what it would change (default: on when the access level allows changes)
 * @param sslMode Connector/J sslMode
 * @param allowPublicKeyRetrieval Connector/J allowPublicKeyRetrieval, for caching_sha2_password without TLS
 * @param requireReadOnlyGrants refuse the profile if its account can write (needs {@code read-only})
 * @param schemas schemas the agent may touch; empty means no restriction beyond the grants
 * @param denyTableData {@code schema.table} glob patterns whose structure the agent may see but whose rows it may not
 *     use (the config's older {@code denyTables} key means the same)
 * @param maskColumns column-name glob patterns whose values are masked in results and that statements may not use:
 *     the profile's own patterns, plus {@link SecretColumns#PATTERNS} when {@code maskSecrets} is on
 * @param maskSecrets whether the built-in patterns for columns that usually hold secrets apply
 * @param limits effective limits (defaults plus profile overrides)
 * @param poolSize maximum pooled connections
 * @param connectTimeoutSeconds TCP connect timeout
 */
public record ConnectionProfile(
        String name,
        String description,
        String host,
        int port,
        String tunnel,
        String database,
        String user,
        SecretRef password,
        AccessLevel access,
        boolean allowDrop,
        boolean allowCall,
        boolean confirmChanges,
        SslMode sslMode,
        boolean allowPublicKeyRetrieval,
        boolean requireReadOnlyGrants,
        List<String> schemas,
        List<String> denyTableData,
        List<String> maskColumns,
        boolean maskSecrets,
        Limits limits,
        int poolSize,
        int connectTimeoutSeconds) {

    public ConnectionProfile {
        schemas = List.copyOf(schemas);
        denyTableData = List.copyOf(denyTableData);
        maskColumns = List.copyOf(maskColumns);
    }

    /** Whether the connection goes through a tunnel command. */
    /** The masks the profile itself lists, without the secret-looking defaults. */
    public List<String> ownMaskColumns() {
        if (!maskSecrets) {
            return maskColumns;
        }
        List<String> defaults = SecretColumns.PATTERNS.stream().map(m -> m.toLowerCase(java.util.Locale.ROOT)).toList();
        return maskColumns.stream().filter(m -> !defaults.contains(m.toLowerCase(java.util.Locale.ROOT))).toList();
    }

    public boolean hasTunnel() {
        return tunnel != null;
    }

    /** Never prints host, user or password. */
    @Override
    public String toString() {
        return "ConnectionProfile[" + name + ", access=" + access + "]";
    }
}
