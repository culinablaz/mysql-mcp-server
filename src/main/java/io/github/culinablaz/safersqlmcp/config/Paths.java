package io.github.culinablaz.safersqlmcp.config;

import java.nio.file.Path;

/** Default file locations, following the XDG base directory conventions. */
public final class Paths {

    static final String FOLDER = "safer-sql-mcp";
    /** The folder's name before version 0.8.0; {@link ConfigFolder} moves the config out of it. */
    static final String OLD_FOLDER = "mysql-mcp-server";

    private Paths() {
    }

    /** Expands a leading {@code ~} or {@code ~/} to the user's home directory. */
    public static Path expandHome(String path) {
        if (path.equals("~")) {
            return home();
        }
        if (path.startsWith("~/") || path.startsWith("~\\")) {
            return home().resolve(path.substring(2));
        }
        return Path.of(path);
    }

    /** {@code $XDG_STATE_HOME/safer-sql-mcp/audit.jsonl}, or {@code ~/.local/state/...}. */
    public static Path defaultAuditFile() {
        return stateHome().resolve(FOLDER).resolve("audit.jsonl");
    }

    /** {@code $XDG_CONFIG_HOME}, or {@code ~/.config}: the config's folder is in it. */
    static Path configHome() {
        return xdg("XDG_CONFIG_HOME", ".config");
    }

    static Path stateHome() {
        return xdg("XDG_STATE_HOME", ".local/state");
    }

    private static Path xdg(String variable, String fallback) {
        String value = System.getenv(variable);
        if (value != null && !value.isBlank() && Path.of(value).isAbsolute()) {
            return Path.of(value);
        }
        return home().resolve(fallback);
    }

    static Path home() {
        return Path.of(System.getProperty("user.home"));
    }
}
