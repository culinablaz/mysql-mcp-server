package io.github.culinablaz.mysqlmcp.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The Linux Secret Service (GNOME Keyring, KWallet) through {@code secret-tool} from libsecret.
 * The password is passed on stdin, never as an argument.
 */
public final class SecretToolStore implements SecretStore {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final ProcessRunner runner;
    private final String secretTool;

    public SecretToolStore(ProcessRunner runner, String secretTool) {
        this.runner = runner;
        this.secretTool = secretTool;
    }

    /** {@code secret-tool} on the PATH, if installed. */
    static Optional<String> find() {
        String path = System.getenv("PATH");
        if (path == null) {
            return Optional.empty();
        }
        for (String dir : path.split(File.pathSeparator)) {
            Path candidate = Path.of(dir, "secret-tool");
            if (Files.isExecutable(candidate)) {
                return Optional.of(candidate.toString());
            }
        }
        return Optional.empty();
    }

    @Override
    public String name() {
        return "Secret Service (secret-tool)";
    }

    @Override
    public boolean supportsAskEveryTime() {
        return false;
    }

    @Override
    public void store(String account, String secret, boolean askEveryTime) throws IOException {
        SecretStore.checkAccount(account);
        ProcessRunner.Result r = runner.run(List.of(secretTool, "store", "--label=" + SERVICE + " " + account,
                "service", SERVICE, "account", account), secret.getBytes(StandardCharsets.UTF_8), TIMEOUT);
        if (r.exitCode() != 0) {
            throw new IOException("secret-tool could not save the password (" + r.firstErrorLine() + ")");
        }
    }

    @Override
    public String read(String account) throws IOException {
        SecretStore.checkAccount(account);
        ProcessRunner.Result r = runner.run(List.of(secretTool, "lookup", "service", SERVICE, "account", account),
                null, TIMEOUT);
        if (r.exitCode() != 0 || r.stdout().length == 0) {
            if (r.firstErrorLine().isEmpty()) {
                throw new NotFound(account);
            }
            throw new IOException("secret-tool could not read the password (" + r.firstErrorLine() + ")");
        }
        return r.stdoutText();
    }

    @Override
    public void delete(String account) throws IOException {
        SecretStore.checkAccount(account);
        ProcessRunner.Result r = runner.run(List.of(secretTool, "clear", "service", SERVICE, "account", account),
                null, TIMEOUT);
        if (r.exitCode() != 0 && !r.firstErrorLine().isEmpty()) {
            throw new IOException("secret-tool could not delete the password (" + r.firstErrorLine() + ")");
        }
    }
}
