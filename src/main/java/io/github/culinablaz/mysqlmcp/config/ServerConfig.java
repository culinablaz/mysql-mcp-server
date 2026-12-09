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
 * @param connections profiles by name, in file order; empty until the first one is added
 */
public record ServerConfig(Path source, Limits defaults, AuditConfig audit,
        Map<String, ConnectionProfile> connections) {

    public ServerConfig {
        connections = Collections.unmodifiableMap(new LinkedHashMap<>(connections));
    }

    /** The config of a server that has no config file yet. */
    public static ServerConfig empty(Path source) {
        return new ServerConfig(source, Limits.BUILT_IN, AuditConfig.defaults(), Map.of());
    }
}
