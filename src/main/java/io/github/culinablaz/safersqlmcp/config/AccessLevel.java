package io.github.culinablaz.safersqlmcp.config;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * What a connection profile may do. Each level includes the ones below it; {@link ConfigGuard} treats a
 * move to a higher rank as widening, so the rank is spelled out here rather than taken from the order of
 * the constants.
 */
public enum AccessLevel {
    READ_ONLY("read-only", 0),
    READ_WRITE("read-write", 1),
    DDL("ddl", 2);

    private final String configName;
    private final int rank;

    AccessLevel(String configName, int rank) {
        this.configName = configName;
        this.rank = rank;
    }

    /** Whether this level lets the agent do more than {@code other}. */
    public boolean allowsMoreThan(AccessLevel other) {
        return rank > other.rank;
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
