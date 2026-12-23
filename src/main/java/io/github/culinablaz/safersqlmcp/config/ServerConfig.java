package io.github.culinablaz.safersqlmcp.config;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The whole config file.
 *
 * @param source the file it was read from
 * @param defaults limits applied to every connection unless the profile overrides them
 * @param audit audit log settings
 * @param setup how agents may take part in setup
 * @param connections profiles by name, in file order; empty until the first one is added
 */
public record ServerConfig(Path source, Limits defaults, AuditConfig audit, SetupConfig setup,
        Map<String, ConnectionProfile> connections) {

    public ServerConfig {
        setup = setup == null ? SetupConfig.defaults() : setup;
        connections = Collections.unmodifiableMap(new LinkedHashMap<>(connections));
    }

    /** The config of a server that has no config file yet. */
    public static ServerConfig empty(Path source) {
        return new ServerConfig(source, Limits.BUILT_IN, AuditConfig.defaults(), SetupConfig.defaults(), Map.of());
    }

    public boolean anyAllowsWrites() {
        return connections.values().stream().anyMatch(p -> p.access().allowsWrites());
    }

    public boolean anyAllowsDdl() {
        return connections.values().stream().anyMatch(p -> p.access().allowsDdl());
    }
}
