package io.github.culinablaz.safersqlmcp.config;

import java.nio.file.Files;
import java.nio.file.Path;

/** Default file locations, following the XDG base directory conventions. */
public final class Paths {

    private static final String FOLDER = "safer-sql-mcp";
    /**
     * The folder's name before version 0.8.0. A file already there keeps being used where it is: editors
     * hold its path, and the config names its password files by theirs.
     */
    private static final String OLD_FOLDER = "mysql-mcp-server";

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

    /** {@code $XDG_CONFIG_HOME/safer-sql-mcp/config.yaml}, or {@code ~/.config/...}; see {@link #inFolder}. */
    public static Path defaultConfigFile() {
        return inFolder(xdg("XDG_CONFIG_HOME", ".config"), "config.yaml");
    }

    /** {@code $XDG_STATE_HOME/safer-sql-mcp/audit.jsonl}, or {@code ~/.local/state/...}; see {@link #inFolder}. */
    public static Path defaultAuditFile() {
        return inFolder(xdg("XDG_STATE_HOME", ".local/state"), "audit.jsonl");
    }

    /** The file in this server's folder under {@code base}, or in the old folder if only that one has it. */
    static Path inFolder(Path base, String file) {
        Path current = base.resolve(FOLDER).resolve(file);
        Path old = base.resolve(OLD_FOLDER).resolve(file);
        return Files.notExists(current) && Files.exists(old) ? old : current;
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
