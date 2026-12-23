package io.github.culinablaz.safersqlmcp.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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

    public SecretResolver() {
        this(System.getenv(), Duration.ofSeconds(60), LOG::warn);
    }

    public SecretResolver(Map<String, String> environment, Duration commandTimeout, Consumer<String> warnings) {
        this.environment = Map.copyOf(environment);
        this.commandTimeout = commandTimeout;
        this.warnings = warnings;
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
        Process process;
        try {
            // All three streams stay pipes: on stdio, inheriting stdin or stdout would let the
            // command read or corrupt the MCP protocol stream.
            process = new ProcessBuilder(argv).start();
        } catch (IOException e) {
            throw new ConfigException(where + ": cannot start the password command (" + e.getMessage() + ")");
        }
        try {
            process.getOutputStream().close();
            CompletableFuture<byte[]> stdout = readAsync(process.getInputStream(), MAX_SECRET_BYTES);
            CompletableFuture<byte[]> stderr = readAsync(process.getErrorStream(), 4096);
            if (!process.waitFor(commandTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new ConfigException(where + ": the password command did not finish within "
                        + commandTimeout.toSeconds() + " seconds");
            }
            byte[] out = stdout.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                String firstLine = new String(stderr.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8)
                        .lines().findFirst().orElse("").strip();
                throw new ConfigException(where + ": the password command exited with code " + process.exitValue()
                        + (firstLine.isEmpty() ? "" : " (" + truncate(firstLine, 200) + ")"));
            }
            String secret = stripTrailingNewlines(new String(out, StandardCharsets.UTF_8));
            if (secret.isEmpty()) {
                throw new ConfigException(where + ": the password command printed nothing");
            }
            return secret;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new ConfigException(where + ": interrupted while running the password command");
        } catch (ConfigException e) {
            throw e;
        } catch (Exception e) {
            process.destroyForcibly();
            throw new ConfigException(where + ": the password command failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static CompletableFuture<byte[]> readAsync(InputStream in, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            try (in) {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (buffer.size() < limit) {
                        buffer.write(chunk, 0, Math.min(n, limit - buffer.size()));
                    }
                }
            } catch (IOException e) {
                // The process exit status decides success; a broken pipe here only shortens the output.
            }
            return buffer.toByteArray();
        });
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
