package io.github.culinablaz.safersqlmcp.approval;

import java.util.regex.Pattern;

/**
 * Invisible characters that change the direction of the text around them (U+202E and its kin). A statement
 * that holds one can look different from what the server runs.
 */
public final class TextDirection {

    private static final Pattern CONTROLS = Pattern.compile("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");

    private TextDirection() {
    }

    /** Whether {@code c} is one of them. */
    public static boolean isControl(char c) {
        return CONTROLS.matcher(String.valueOf(c)).matches();
    }

    /** The text with each of them written out, as {@code [U+202E]}. */
    public static String visible(String text) {
        return text == null ? null
                : CONTROLS.matcher(text).replaceAll(m -> String.format("[U+%04X]", (int) m.group().charAt(0)));
    }
}
