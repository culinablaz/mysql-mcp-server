package io.github.culinablaz.safersqlmcp.dialect;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A server's version as three numbers, for comparing against the ranges in a {@link QuirkTable}.
 *
 * @param major first number
 * @param minor second number
 * @param patch third number ({@code 0} when the server gives only two)
 */
public record ServerVersion(int major, int minor, int patch) implements Comparable<ServerVersion> {

    private static final Pattern NUMBERS = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?");

    /** The highest version, for a range with no upper end. */
    public static final ServerVersion MAX = new ServerVersion(Integer.MAX_VALUE, 0, 0);
    /** For a version string with no numbers: matches only ranges that start at 0. */
    public static final ServerVersion UNKNOWN = new ServerVersion(0, 0, 0);

    public static ServerVersion of(int major, int minor, int patch) {
        return new ServerVersion(major, minor, patch);
    }

    /** The first {@code a.b[.c]} in {@code text}, or {@link #UNKNOWN}. */
    public static ServerVersion parse(String text) {
        if (text == null) {
            return UNKNOWN;
        }
        Matcher m = NUMBERS.matcher(text);
        if (!m.find()) {
            return UNKNOWN;
        }
        try {
            return new ServerVersion(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    m.group(3) == null ? 0 : Integer.parseInt(m.group(3)));
        } catch (NumberFormatException e) {
            return UNKNOWN;
        }
    }

    public boolean atLeast(ServerVersion other) {
        return compareTo(other) >= 0;
    }

    @Override
    public int compareTo(ServerVersion o) {
        int c = Integer.compare(major, o.major);
        if (c == 0) {
            c = Integer.compare(minor, o.minor);
        }
        return c != 0 ? c : Integer.compare(patch, o.patch);
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
