package io.github.culinablaz.mysqlmcp.config;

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
 * @param connections profiles by name, in file order
 */
public record ServerConfig(Path source, Limits defaults, AuditConfig audit, Map<String, ConnectionProfile> connections) {

    public ServerConfig {
        connections = Collections.unmodifiableMap(new LinkedHashMap<>(connections));
    }

    public boolean anyAllowsWrites() {
        return connections.values().stream().anyMatch(p -> p.access().allowsWrites());
    }

    public boolean anyAllowsDdl() {
        return connections.values().stream().anyMatch(p -> p.access().allowsDdl());
    }
}
