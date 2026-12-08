package io.github.culinablaz.mysqlmcp.config;

import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a password comes from. The config file holds a reference, and the value is only
 * read when the server starts. {@link #toString()} never includes a secret value.
 */
public sealed interface SecretRef {

    Pattern ENV_REF = Pattern.compile("^\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}$");

    /** No password configured. */
    record None() implements SecretRef {
        @Override
        public String toString() {
            return "<none>";
        }
    }

    /** A password written directly in the config file. Allowed, but warned about. */
    record Plain(String value) implements SecretRef {
        @Override
        public String toString() {
            return "<plain text>";
        }
    }

    /** {@code ${env:NAME}}: read from an environment variable. */
    record Env(String name) implements SecretRef {
        @Override
        public String toString() {
            return "${env:" + name + "}";
        }
    }

    /** {@code file:/path}: read from a file, trailing newlines removed. */
    record File(Path path) implements SecretRef {
        @Override
        public String toString() {
            return "file:" + path;
        }
    }

    /**
     * {@code keyring:<name>}: the operating system's password store (macOS Keychain, Windows DPAPI,
     * Linux Secret Service).
     */
    record Keyring(String account) implements SecretRef {
        @Override
        public String toString() {
            return "keyring:" + account;
        }
    }

    /** {@code cmd:<command>}: run a command and use what it prints. */
    record Command(String command) implements SecretRef {
        @Override
        public String toString() {
            return "cmd:<command>";
        }
    }

    /** Parses the config value of a {@code password} field. */
    static SecretRef parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new None();
        }
        Matcher env = ENV_REF.matcher(raw.trim());
        if (env.matches()) {
            return new Env(env.group(1));
        }
        if (raw.startsWith("${env:")) {
            throw new IllegalArgumentException("environment reference must look like ${env:NAME}");
        }
        if (raw.startsWith("file:")) {
            String path = raw.substring("file:".length()).trim();
            if (path.isEmpty()) {
                throw new IllegalArgumentException("file: needs a path, for example file:/run/secrets/mysql");
            }
            return new File(Paths.expandHome(path));
        }
        if (raw.startsWith("keyring:")) {
            String account = raw.substring("keyring:".length()).trim();
            SecretStore.checkAccount(account);
            return new Keyring(account);
        }
        if (raw.startsWith("cmd:")) {
            String command = raw.substring("cmd:".length()).trim();
            if (command.isEmpty()) {
                throw new IllegalArgumentException("cmd: needs a command that prints the password");
            }
            return new Command(command);
        }
        return new Plain(raw);
    }
}
