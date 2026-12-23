package io.github.culinablaz.safersqlmcp.config;

import java.util.Locale;

/**
 * Connector/J {@code sslMode} values, each with how well it protects the login. {@link ConfigGuard} treats a
 * move to a lower strength as widening, so the strength is spelled out here rather than taken from the
 * order of the constants.
 */
public enum SslMode {
    DISABLED(0),
    PREFERRED(1),
    REQUIRED(2),
    VERIFY_CA(3),
    VERIFY_IDENTITY(4);

    private final int strength;

    SslMode(int strength) {
        this.strength = strength;
    }

    /** Whether this mode protects the connection less than {@code other}. */
    public boolean weakerThan(SslMode other) {
        return strength < other.strength;
    }

    public static SslMode parse(String value) {
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "must be one of DISABLED, PREFERRED, REQUIRED, VERIFY_CA, VERIFY_IDENTITY");
        }
    }
}
