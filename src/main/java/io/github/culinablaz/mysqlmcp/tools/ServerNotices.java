package io.github.culinablaz.mysqlmcp.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * Problems with the server itself that the agent should pass on to the user, so they are not
 * silent: a changed config file that could not be loaded, is missing, or has changes that wait for
 * the user's confirmation. The text never names a host, user, table or path.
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

    private volatile boolean configNotLoaded;
    private volatile boolean configMissing;
    private volatile boolean changesWaiting;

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
        return out;
    }
}
