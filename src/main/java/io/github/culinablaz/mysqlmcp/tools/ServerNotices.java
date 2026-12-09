package io.github.culinablaz.mysqlmcp.tools;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Problems with the server itself that the agent should pass on to the user, so they are not
 * silent: a changed config file that could not be loaded, is missing, or has changes that wait for
 * the user's confirmation, and a jar replaced on disk while this process still runs the old one. The
 * text never names a host, user, table or path.
 */
public final class ServerNotices {

    static final String CONFIG_NOT_LOADED = "The config file was changed but could not be loaded, so these are "
            + "the connections from before the change. Ask the user to fix it in the setup page (open_setup); the "
            + "server's log says what is wrong.";
    static final String CONFIG_MISSING = "The config file is missing or empty, so the server keeps the connections "
            + "it had. Ask the user to check it in the setup page (open_setup).";
    static final String CHANGES_WAITING = "The config file has changes made outside the setup page that would give "
            + "you more access or connect somewhere new. They wait for the user to confirm them in the setup page "
            + "(open_setup); until then those settings stay as they were. Do not edit the file to get around this.";
    static final String JAR_REPLACED = "This server still runs the version it started with: its jar file has been "
            + "replaced since. Ask the user to restart the MySQL MCP server in their editor to use the new version.";

    private final Path jar;
    private final FileTime jarTime;
    private final long jarSize;
    private volatile boolean configNotLoaded;
    private volatile boolean configMissing;
    private volatile boolean changesWaiting;

    /** Watches nothing but the config file's state. */
    public ServerNotices() {
        this(null);
    }

    /** Also notices when {@code jar} changes on disk; {@code null} to skip that. */
    public ServerNotices(Path jar) {
        FileTime time = null;
        long size = -1;
        if (jar != null) {
            try {
                time = Files.getLastModifiedTime(jar);
                size = Files.size(jar);
            } catch (IOException e) {
                jar = null;
            }
        }
        this.jar = jar;
        this.jarTime = time;
        this.jarSize = size;
    }

    /** For the jar this class was loaded from, if it was loaded from a jar. */
    public static ServerNotices forRunningJar() {
        try {
            Path location = Path.of(ServerNotices.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return new ServerNotices(Files.isRegularFile(location) && location.toString().endsWith(".jar")
                    ? location : null);
        } catch (URISyntaxException | RuntimeException e) {
            return new ServerNotices();
        }
    }

    /** Called after each attempt to apply the config file. */
    public void configLoaded(boolean loaded) {
        configNotLoaded = !loaded;
        if (!loaded) {
            configMissing = false;
        }
    }

    /** Whether the file is gone or empty while the server keeps its last connections. */
    public void configMissing(boolean missing) {
        configMissing = missing;
    }

    /** Whether some changes in the file wait for the user's confirmation. */
    public void changesWaiting(boolean waiting) {
        changesWaiting = waiting;
    }

    public List<String> current() {
        List<String> out = new ArrayList<>();
        if (configNotLoaded) {
            out.add(CONFIG_NOT_LOADED);
        }
        if (configMissing) {
            out.add(CONFIG_MISSING);
        }
        if (changesWaiting) {
            out.add(CHANGES_WAITING);
        }
        if (jarReplaced()) {
            out.add(JAR_REPLACED);
        }
        return out;
    }

    private boolean jarReplaced() {
        if (jar == null) {
            return false;
        }
        try {
            return !Files.getLastModifiedTime(jar).equals(jarTime) || Files.size(jar) != jarSize;
        } catch (IOException e) {
            return false; // Moved away for the moment; nothing useful to say.
        }
    }
}
