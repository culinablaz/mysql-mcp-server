package io.github.culinablaz.mysqlmcp.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Windows: DPAPI through the PowerShell that ships with Windows, so nothing extra is installed.
 * {@code ConvertFrom-SecureString} encrypts the password with a key tied to your Windows login;
 * only your account on this computer can decrypt it. The encrypted text is kept in
 * {@code <account>.dpapi} next to the config.
 *
 * <p>The password crosses into PowerShell only on stdin, base64-encoded so no console code page
 * can mangle it, and the scripts travel as {@code -EncodedCommand}, so nothing needs quoting.
 */
public final class WindowsDpapiStore implements SecretStore {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    /** stdin: base64 of the UTF-8 password; stdout: the DPAPI-encrypted string. */
    static final String ENCRYPT = """
            $ErrorActionPreference = 'Stop'
            $in = [Console]::In.ReadToEnd().Trim()
            $plain = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($in))
            ConvertTo-SecureString -String $plain -AsPlainText -Force | ConvertFrom-SecureString
            """;

    /** stdin: the DPAPI-encrypted string; stdout: base64 of the UTF-8 password. */
    static final String DECRYPT = """
            $ErrorActionPreference = 'Stop'
            $blob = [Console]::In.ReadToEnd().Trim()
            $secure = ConvertTo-SecureString -String $blob
            $plain = (New-Object System.Management.Automation.PSCredential('x', $secure)).GetNetworkCredential().Password
            [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($plain))
            """;

    private final ProcessRunner runner;
    private final String powershell;
    private final Path dir;

    public WindowsDpapiStore(ProcessRunner runner, String powershell, Path dir) {
        this.runner = runner;
        this.powershell = powershell;
        this.dir = dir;
    }

    /** Windows PowerShell 5.1 (always present on Windows 10 and 11), or PowerShell 7 on the PATH. */
    static Optional<String> find() {
        String root = System.getenv("SystemRoot");
        if (root != null) {
            Path builtIn = Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            if (Files.isRegularFile(builtIn)) {
                return Optional.of(builtIn.toString());
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String d : path.split(File.pathSeparator)) {
                for (String exe : List.of("powershell.exe", "pwsh.exe")) {
                    Path candidate = Path.of(d, exe);
                    if (Files.isRegularFile(candidate)) {
                        return Optional.of(candidate.toString());
                    }
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public String name() {
        return "Windows DPAPI";
    }

    @Override
    public boolean supportsAskEveryTime() {
        return false;
    }

    @Override
    public void store(String account, String secret, boolean askEveryTime) throws IOException {
        SecretStore.checkAccount(account);
        byte[] input = Base64.getEncoder().encode(secret.getBytes(StandardCharsets.UTF_8));
        ProcessRunner.Result r = runner.run(command(ENCRYPT), input, TIMEOUT);
        String blob = r.stdoutText().strip();
        if (r.exitCode() != 0 || blob.isEmpty()) {
            throw new IOException("PowerShell could not encrypt the password (" + r.firstErrorLine() + ")");
        }
        FilePermissions.createPrivateDirectories(dir);
        Path file = file(account);
        Files.deleteIfExists(file);
        Files.writeString(file, "");
        FilePermissions.restrictToOwner(file);
        Files.writeString(file, blob + System.lineSeparator(), StandardCharsets.US_ASCII);
        if (!secret.equals(read(account))) {
            throw new IOException("Windows DPAPI returned a different password than the one saved");
        }
    }

    @Override
    public String read(String account) throws IOException {
        SecretStore.checkAccount(account);
        Path file = file(account);
        if (!Files.isRegularFile(file)) {
            throw new NotFound(account);
        }
        byte[] blob = Files.readString(file, StandardCharsets.US_ASCII).strip().getBytes(StandardCharsets.US_ASCII);
        ProcessRunner.Result r = runner.run(command(DECRYPT), blob, TIMEOUT);
        if (r.exitCode() != 0) {
            throw new IOException("PowerShell could not decrypt the password (" + r.firstErrorLine() + "). DPAPI "
                    + "entries only open for the Windows user who saved them.");
        }
        try {
            return new String(Base64.getDecoder().decode(r.stdoutText().strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IOException("unexpected output from PowerShell");
        }
    }

    @Override
    public void delete(String account) throws IOException {
        SecretStore.checkAccount(account);
        Files.deleteIfExists(file(account));
    }

    private Path file(String account) {
        return dir.resolve(account + ".dpapi");
    }

    List<String> command(String script) {
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        return List.of(powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded);
    }
}
