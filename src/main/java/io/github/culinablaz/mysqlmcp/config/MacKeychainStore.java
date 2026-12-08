package io.github.culinablaz.mysqlmcp.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * The macOS Keychain, through Apple's {@code /usr/bin/security} tool.
 *
 * <p>Writes go through {@code security -i}, which reads its commands from stdin, and the password
 * travels hex-encoded ({@code -X}). It never appears in a process argument list, where other
 * users could see it. With "ask every time" the entry trusts no application ({@code -T ""}), so
 * macOS asks you before any program, this server included, can read it.
 */
public final class MacKeychainStore implements SecretStore {

    static final String SECURITY = "/usr/bin/security";
    /** {@code security} exits with 44 when an item does not exist. */
    private static final int NOT_FOUND = 44;
    private static final Duration TIMEOUT = Duration.ofSeconds(120);

    private final ProcessRunner runner;

    public MacKeychainStore(ProcessRunner runner) {
        this.runner = runner;
    }

    @Override
    public String name() {
        return "macOS Keychain";
    }

    @Override
    public boolean supportsAskEveryTime() {
        return true;
    }

    @Override
    public void store(String account, String secret, boolean askEveryTime) throws IOException {
        SecretStore.checkAccount(account);
        String hex = HexFormat.of().formatHex(secret.getBytes(StandardCharsets.UTF_8));
        // Delete first so the access setting is applied fresh; a missing item only prints an error.
        String commands = "delete-generic-password -s " + SERVICE + " -a " + account + "\n"
                + "add-generic-password -s " + SERVICE + " -a " + account + " -X " + hex
                + (askEveryTime ? " -T \"\"" : "") + "\n";
        runner.run(List.of(SECURITY, "-i"), commands.getBytes(StandardCharsets.UTF_8), TIMEOUT);
        // security -i does not report failures through its exit code: check the item instead.
        ProcessRunner.Result exists = runner.run(
                List.of(SECURITY, "find-generic-password", "-s", SERVICE, "-a", account), null, TIMEOUT);
        if (exists.exitCode() != 0) {
            throw new IOException("the macOS Keychain did not save the password (" + exists.firstErrorLine() + ")");
        }
        if (!askEveryTime && !secret.equals(read(account))) {
            throw new IOException("the macOS Keychain returned a different password than the one saved");
        }
    }

    @Override
    public String read(String account) throws IOException {
        SecretStore.checkAccount(account);
        // -g prints the password to stderr, as "password: "text"" or, for non-ASCII, "password: 0x<hex> ...".
        ProcessRunner.Result r = runner.run(
                List.of(SECURITY, "find-generic-password", "-s", SERVICE, "-a", account, "-g"), null, TIMEOUT);
        if (r.exitCode() == NOT_FOUND) {
            throw new NotFound(account);
        }
        if (r.exitCode() != 0) {
            throw new IOException("the macOS Keychain refused access (" + r.firstErrorLine() + ")");
        }
        return parsePasswordLine(r.stderr());
    }

    @Override
    public void delete(String account) throws IOException {
        SecretStore.checkAccount(account);
        ProcessRunner.Result r = runner.run(
                List.of(SECURITY, "delete-generic-password", "-s", SERVICE, "-a", account), null, TIMEOUT);
        if (r.exitCode() != 0 && r.exitCode() != NOT_FOUND) {
            throw new IOException("the macOS Keychain did not delete the entry (" + r.firstErrorLine() + ")");
        }
    }

    static String parsePasswordLine(String stderr) throws IOException {
        for (String line : stderr.split("\n")) {
            if (!line.startsWith("password:")) {
                continue;
            }
            String value = line.substring("password:".length()).strip();
            if (value.isEmpty()) {
                return "";
            }
            if (value.startsWith("0x")) {
                int end = value.indexOf(' ');
                String hex = end < 0 ? value.substring(2) : value.substring(2, end);
                return new String(HexFormat.of().parseHex(hex), StandardCharsets.UTF_8);
            }
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                return value.substring(1, value.length() - 1);
            }
            throw new IOException("unexpected output from the macOS Keychain");
        }
        throw new IOException("the macOS Keychain returned no password");
    }
}
