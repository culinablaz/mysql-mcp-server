package io.github.culinablaz.mysqlmcp.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The operating system's password store, used by {@code keyring:<name>} references:
 * <ul>
 *   <li>macOS: the Keychain. With "ask every time", macOS asks before any program can read the
 *       entry, which is the only option here that also stops other programs running as you.</li>
 *   <li>Windows: DPAPI through the built-in PowerShell. The password is encrypted with your Windows
 *       login and stored in a file only you can read.</li>
 *   <li>Linux: the Secret Service (GNOME Keyring, KWallet) through {@code secret-tool}, where
 *       installed.</li>
 * </ul>
 * All of them keep the password encrypted at rest, and none needs anything installed beyond the
 * OS. Where none is available, the setup UI uses an owner-only file instead.
 */
public interface SecretStore {

    String SERVICE = "mysql-mcp-server";
    Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    /** For messages, for example {@code macOS Keychain}. */
    String name();

    /** Whether entries can require the user's approval on every read (macOS only). */
    boolean supportsAskEveryTime();

    /** Saves or replaces the secret for {@code account}. */
    void store(String account, String secret, boolean askEveryTime) throws IOException;

    /**
     * Reads the secret for {@code account}.
     *
     * @throws NotFound when there is no entry
     */
    String read(String account) throws IOException;

    /** Removes the entry; does nothing when there is none. */
    void delete(String account) throws IOException;

    /** No entry for the account. */
    final class NotFound extends IOException {
        public NotFound(String account) {
            super("no entry for '" + account + "' in the password store");
        }
    }

    static void checkAccount(String account) {
        if (account == null || !ACCOUNT.matcher(account).matches()) {
            throw new IllegalArgumentException("keyring names may use letters, digits, '.', '-' and '_' (at most 64)");
        }
    }

    /** The store for this operating system, if one is available. */
    static Optional<SecretStore> detect() {
        return detect(System.getProperty("os.name", ""), ProcessRunner.system());
    }

    static Optional<SecretStore> detect(String osName, ProcessRunner runner) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("mac") && Files.isExecutable(Path.of(MacKeychainStore.SECURITY))) {
            return Optional.of(new MacKeychainStore(runner));
        }
        if (os.startsWith("windows")) {
            return WindowsDpapiStore.find().map(powershell -> new WindowsDpapiStore(runner, powershell,
                    Paths.defaultConfigFile().getParent().resolve("secrets")));
        }
        if (os.startsWith("linux")) {
            return SecretToolStore.find().map(path -> new SecretToolStore(runner, path));
        }
        return Optional.empty();
    }
}
