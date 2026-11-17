package io.github.culinablaz.mysqlmcp.config;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/** What a connection profile may do. Each level includes the ones before it. */
public enum AccessLevel {
    READ_ONLY("read-only"),
    READ_WRITE("read-write"),
    DDL("ddl");

    private final String configName;

    AccessLevel(String configName) {
        this.configName = configName;
    }

    /** The spelling used in the config file and shown to clients. */
    public String configName() {
        return configName;
    }

    public boolean allowsWrites() {
        return this != READ_ONLY;
    }

    public boolean allowsDdl() {
        return this == DDL;
    }

    public static AccessLevel parse(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        for (AccessLevel level : values()) {
            if (level.configName.equals(v)) {
                return level;
            }
        }
        throw new IllegalArgumentException("must be one of " + Arrays.stream(values())
                .map(AccessLevel::configName).collect(Collectors.joining(", ")));
    }

    @Override
    public String toString() {
        return configName;
    }
}
