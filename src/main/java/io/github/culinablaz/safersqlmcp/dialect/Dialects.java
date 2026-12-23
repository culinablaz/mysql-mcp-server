package io.github.culinablaz.safersqlmcp.dialect;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.TreeSet;

import io.github.culinablaz.safersqlmcp.config.ConnectionProfile;

/** The drivers in the jar, by config {@code type} and alias. */
public final class Dialects {

    /** The {@code type} a connection has when the config names none. */
    public static final String DEFAULT_TYPE = "mysql";

    private static final List<DialectDriver> DRIVERS = ServiceLoader.load(DialectDriver.class,
            Dialects.class.getClassLoader()).stream().map(ServiceLoader.Provider::get).toList();
    private static final Map<String, DialectDriver> BY_NAME = byName();

    private Dialects() {
    }

    private static Map<String, DialectDriver> byName() {
        Map<String, DialectDriver> out = new LinkedHashMap<>();
        for (DialectDriver d : DRIVERS) {
            for (String name : names(d)) {
                DialectDriver previous = out.put(name, d);
                if (previous != null && previous != d) {
                    throw new IllegalStateException("two database drivers for type '" + name + "'");
                }
            }
        }
        if (!out.containsKey(DEFAULT_TYPE)) {
            throw new IllegalStateException("no driver for type '" + DEFAULT_TYPE + "' in META-INF/services");
        }
        return out;
    }

    private static List<String> names(DialectDriver d) {
        TreeSet<String> names = new TreeSet<>(d.aliases());
        names.add(d.type());
        return List.copyOf(names);
    }

    /** The driver for a config {@code type} or alias, case-insensitive. */
    public static Optional<DialectDriver> find(String type) {
        return Optional.ofNullable(type == null ? null : BY_NAME.get(type.toLowerCase(Locale.ROOT).strip()));
    }

    /** The driver for a loaded profile, whose type was checked when it loaded. */
    public static DialectDriver of(ConnectionProfile profile) {
        return find(profile.type()).orElseThrow(() -> new IllegalStateException("no driver for '" + profile.type() + "'"));
    }

    /** Every accepted {@code type} value, for error messages. */
    public static List<String> typeNames() {
        return List.copyOf(BY_NAME.keySet());
    }
}
