package io.github.culinablaz.safersqlmcp.config;

import java.util.List;

/**
 * One named connection. The agent only ever sees {@link #name()}, {@link #description()},
 * {@link #access()} and {@link #database()}; host, port, user and password stay in the server.
 *
 * @param name profile name, used as the {@code connection} tool argument
 * @param description short text shown by {@code list_connections}
 * @param type which database driver connects ({@code mysql}, the default, also covers MariaDB)
 * @param host database host ({@code 127.0.0.1} when {@code tunnel} is set)
 * @param port database port ({@code 0} when {@code tunnel} is set: the server picks the local port)
 * @param tunnel command that opens a tunnel to the database, with {@code {port}} for the local port, or
 *     {@code null}; see {@code TunnelCommand}
 * @param database default schema, or {@code null}
 * @param user database account
 * @param password reference to the password
 * @param access which tool tiers this profile allows
 * @param allowDrop whether {@code execute_ddl} may DROP or TRUNCATE (needs {@code access: ddl})
 * @param allowCall whether {@code execute_write} may run CALL (needs {@code read-write} or {@code ddl})
 * @param confirmChanges whether every write and DDL statement waits for the user's approval, shown with
 *     what it would change (default: on when the access level allows changes)
 * @param sslMode Connector/J sslMode
 * @param allowPublicKeyRetrieval Connector/J allowPublicKeyRetrieval, for caching_sha2_password without TLS
 * @param requireReadOnlyGrants refuse the profile if its account can write (needs {@code read-only}); without it
 *     such an account only gets a warning
 * @param schemas schemas the agent may touch; empty means no restriction beyond the grants
 * @param denyTableData {@code schema.table} glob patterns whose structure the agent may see but whose rows it may not
 *     use (the config's older {@code denyTables} key means the same)
 * @param maskColumns column-name glob patterns whose values are masked in results and that statements may not use
 *     (the agent's privacy review suggests them; there are no built-in ones)
 * @param privacyReviewed the user has answered the offer of a privacy review, so {@code list_connections} stops
 *     telling the agent to offer one while nothing is masked or blocked
 * @param limits effective limits (defaults plus profile overrides)
 * @param poolSize maximum pooled connections
 * @param connectTimeoutSeconds TCP connect timeout
 */
public record ConnectionProfile(
        String name,
        String description,
        String type,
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
        boolean privacyReviewed,
        Limits limits,
        int poolSize,
        int connectTimeoutSeconds) {

    public ConnectionProfile {
        schemas = List.copyOf(schemas);
        denyTableData = List.copyOf(denyTableData);
        maskColumns = List.copyOf(maskColumns);
    }

    /** Whether the connection goes through a tunnel command. */
    public boolean hasTunnel() {
        return tunnel != null;
    }

    /** Never prints host, user or password. */
    @Override
    public String toString() {
        return "ConnectionProfile[" + name + ", access=" + access + "]";
    }
}
