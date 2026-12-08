package io.github.culinablaz.mysqlmcp.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a {@link SecretRef} into the password. Error messages name the reference, never the
 * value.
 */
public final class SecretResolver {

    private static final Logger LOG = LoggerFactory.getLogger(SecretResolver.class);
    private static final int MAX_SECRET_BYTES = 64 * 1024;

    private final Map<String, String> environment;
    private final Duration commandTimeout;
    private final Consumer<String> warnings;
    private final ProcessRunner runner;
    private final Optional<SecretStore> secretStore;

    public SecretResolver() {
        this(System.getenv(), Duration.ofSeconds(60), LOG::warn, ProcessRunner.system(), SecretStore.detect());
    }

    public SecretResolver(Map<String, String> environment, Duration commandTimeout, Consumer<String> warnings) {
        this(environment, commandTimeout, warnings, ProcessRunner.system(), Optional.empty());
    }

    public SecretResolver(Map<String, String> environment, Duration commandTimeout, Consumer<String> warnings,
            ProcessRunner runner, Optional<SecretStore> secretStore) {
        this.environment = Map.copyOf(environment);
        this.commandTimeout = commandTimeout;
        this.warnings = warnings;
        this.runner = runner;
        this.secretStore = secretStore;
    }

    /**
     * Resolves {@code ref}. {@code where} names the config field for messages, for example
     * {@code connections.staging.password}.
     */
    public String resolve(SecretRef ref, String where) throws ConfigException {
        return switch (ref) {
            case SecretRef.None none -> "";
            case SecretRef.Plain plain -> plain.value();
            case SecretRef.Env env -> {
                String value = environment.get(env.name());
                if (value == null) {
                    throw new ConfigException(where + ": environment variable " + env.name() + " is not set");
                }
                yield value;
            }
            case SecretRef.File file -> readFile(file, where);
            case SecretRef.Command command -> runCommand(command, where);
            case SecretRef.Keyring keyring -> readKeyring(keyring, where);
        };
    }

    private String readFile(SecretRef.File ref, String where) throws ConfigException {
        try {
            if (Files.size(ref.path()) > MAX_SECRET_BYTES) {
                throw new ConfigException(where + ": secret file " + ref.path() + " is larger than 64 KB");
            }
            FilePermissions.warnIfOthersCanRead(ref.path(), "secret file", warnings);
            return stripTrailingNewlines(Files.readString(ref.path(), StandardCharsets.UTF_8));
        } catch (NoSuchFileException e) {
            throw new ConfigException(where + ": secret file " + ref.path() + " does not exist");
        } catch (IOException e) {
            throw new ConfigException(where + ": cannot read secret file " + ref.path() + " (" + e.getMessage() + ")");
        }
    }

    private String runCommand(SecretRef.Command ref, String where) throws ConfigException {
        List<String> argv = isWindows()
                ? List.of("cmd.exe", "/c", ref.command())
                : List.of("/bin/sh", "-c", ref.command());
        ProcessRunner.Result result;
        try {
            result = runner.run(argv, null, commandTimeout);
        } catch (IOException e) {
            throw new ConfigException(where + ": the password command failed (" + e.getMessage() + ")");
        }
        if (result.exitCode() != 0) {
            String firstLine = result.firstErrorLine();
            throw new ConfigException(where + ": the password command exited with code " + result.exitCode()
                    + (firstLine.isEmpty() ? "" : " (" + truncate(firstLine, 200) + ")"));
        }
        String secret = stripTrailingNewlines(result.stdoutText());
        if (secret.isEmpty()) {
            throw new ConfigException(where + ": the password command printed nothing");
        }
        return secret;
    }

    private String readKeyring(SecretRef.Keyring ref, String where) throws ConfigException {
        SecretStore store = secretStore.orElseThrow(() -> new ConfigException(where + ": keyring: references need the "
                + "OS password store (macOS Keychain, Windows PowerShell, or secret-tool on Linux), and none is "
                + "available here"));
        try {
            return store.read(ref.account());
        } catch (SecretStore.NotFound e) {
            throw new ConfigException(where + ": there is no '" + ref.account() + "' entry in the " + store.name()
                    + " (save the password again with --ui)");
        } catch (IOException e) {
            throw new ConfigException(where + ": " + e.getMessage());
        }
    }

    static String stripTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
