package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class SecretResolverTest {

    private final List<String> warnings = new ArrayList<>();
    private final SecretResolver resolver = new SecretResolver(Map.of("DB_PASSWORD", "from-env"),
            Duration.ofSeconds(5), warnings::add);

    @Test
    void parsesReferenceForms() {
        assertThat(SecretRef.parse("${env:DB_PASSWORD}")).isEqualTo(new SecretRef.Env("DB_PASSWORD"));
        assertThat(SecretRef.parse("file:/run/secrets/db")).isEqualTo(new SecretRef.File(Path.of("/run/secrets/db")));
        assertThat(SecretRef.parse("cmd:pass show db")).isEqualTo(new SecretRef.Command("pass show db"));
        assertThat(SecretRef.parse("hunter2")).isEqualTo(new SecretRef.Plain("hunter2"));
        assertThat(SecretRef.parse(null)).isInstanceOf(SecretRef.None.class);
        assertThat(SecretRef.parse("file:~/db.secret"))
                .isEqualTo(new SecretRef.File(Path.of(System.getProperty("user.home"), "db.secret")));
    }

    @Test
    void resolvesEnvironmentVariables() throws Exception {
        assertThat(resolver.resolve(new SecretRef.Env("DB_PASSWORD"), "x")).isEqualTo("from-env");
        assertThatThrownBy(() -> resolver.resolve(new SecretRef.Env("MISSING"), "connections.a.password"))
                .isInstanceOf(ConfigException.class)
                .hasMessage("connections.a.password: environment variable MISSING is not set");
    }

    @Test
    void readsFilesAndStripsTrailingNewlines(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("secret");
        Files.writeString(file, "s3cret\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertThat(resolver.resolve(new SecretRef.File(file), "x")).isEqualTo("s3cret");
        assertThat(warnings).isEmpty();

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        resolver.resolve(new SecretRef.File(file), "x");
        assertThat(warnings).singleElement().asString().contains("can be read by other users");

        assertThatThrownBy(() -> resolver.resolve(new SecretRef.File(dir.resolve("missing")), "x"))
                .hasMessageContaining("does not exist");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void runsCommandsAndUsesTheirOutput() throws Exception {
        assertThat(resolver.resolve(new SecretRef.Command("printf 'from-cmd\\n'"), "x")).isEqualTo("from-cmd");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void commandFailuresDoNotLeakOutput() {
        assertThatThrownBy(() -> resolver.resolve(new SecretRef.Command("echo leaked-secret; echo nope >&2; exit 3"),
                "connections.a.password"))
                .isInstanceOf(ConfigException.class)
                .hasMessageContaining("exited with code 3")
                .hasMessageContaining("nope")
                .hasMessageNotContaining("leaked-secret");
        assertThatThrownBy(() -> resolver.resolve(new SecretRef.Command("true"), "x"))
                .hasMessageContaining("printed nothing");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void commandsTimeOut() {
        SecretResolver quick = new SecretResolver(Map.of(), Duration.ofMillis(300), warnings::add);
        assertThatThrownBy(() -> quick.resolve(new SecretRef.Command("sleep 5"), "x"))
                .hasMessageContaining("did not finish");
    }

    @Test
    void stripsOnlyTrailingLineBreaks() {
        assertThat(SecretResolver.stripTrailingNewlines("a b\r\n\n")).isEqualTo("a b");
        assertThat(SecretResolver.stripTrailingNewlines(" pad ")).isEqualTo(" pad ");
    }
}
