package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The move of the config folder from mysql-mcp-server to safer-sql-mcp on the first start of a newer version. */
class ConfigFolderTest {

    @TempDir
    Path home;

    private Path old;
    private Path now;

    @BeforeEach
    void folders() {
        old = home.resolve(".config/mysql-mcp-server");
        now = home.resolve(".config/safer-sql-mcp");
    }

    private ConfigFolder folder(ConfigFolder.BeforeMove beforeMove) {
        return new ConfigFolder(home, home.resolve(".config"), home.resolve(".local/state"), beforeMove);
    }

    private Path locate(Path option) {
        return folder((from, to) -> { }).locate(option);
    }

    private String config(Path passwords) {
        return """
                # mine
                audit:
                  file: ~/.local/state/mysql-mcp-server/audit.jsonl
                connections:
                  a: {host: h, user: u, password: "file:%s/secrets/a"}
                  b: {host: h, user: u, password: "file:~/.config/mysql-mcp-server/secrets/b"}
                  c: {host: h, user: u, password: "file:~/.config/mysql-mcp-server-work/c"}
                """.formatted(passwords);
    }

    /** What version 0.7.0 leaves behind: the config, its password files and the record of the confirmed config. */
    private String install(String name) throws Exception {
        String text = config(old);
        write(old.resolve(name), text);
        write(old.resolve("secrets/a"), "pw-a");
        write(old.resolve("secrets/b"), "pw-b");
        new ConfigApproval(old.resolve(name)).approve(text);
        return text;
    }

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private void works(Path file) throws Exception {
        String text = Files.readString(file);
        assertThat(new ConfigApproval(file).isApproved(text)).as("still the confirmed config").isTrue();
        ServerConfig config = new ConfigLoader(w -> { }).parse(text, file);
        SecretResolver secrets = new SecretResolver(Map.of(), Duration.ofSeconds(5), w -> { });
        assertThat(secrets.resolve(config.connections().get("a").password(), "a")).isEqualTo("pw-a");
        assertThat(text).contains("# mine", "file:~/.config/safer-sql-mcp/secrets/b",
                "file:~/.config/mysql-mcp-server-work/c", "~/.local/state/safer-sql-mcp/audit.jsonl");
    }

    @Test
    void aNewInstallUsesTheNewFolder() {
        assertThat(locate(null)).isEqualTo(now.resolve("config.yaml"));
        assertThat(now).doesNotExist();
    }

    @Test
    void theOldFolderIsMovedAndItsConfigStaysConfirmed() throws Exception {
        install("config.yaml");

        assertThat(locate(null)).isEqualTo(now.resolve("config.yaml"));

        assertThat(old).doesNotExist();
        works(now.resolve("config.yaml"));
        assertThat(now.resolve(".moving")).doesNotExist();
        FilePermissions.warnIfOthersCanRead(now.resolve("config.yaml"), "config", w -> assertThat(w).isNull());
        String after = Files.readString(now.resolve("config.yaml"));
        assertThat(locate(null)).isEqualTo(now.resolve("config.yaml"));
        assertThat(Files.readString(now.resolve("config.yaml"))).isEqualTo(after);
    }

    @Test
    void anEditorThatPassesTheOldPathGetsTheNewFile() throws Exception {
        install("work.yaml");

        for (int start = 0; start < 2; start++) {
            assertThat(locate(old.resolve("work.yaml"))).isEqualTo(now.resolve("work.yaml"));
            works(now.resolve("work.yaml"));
        }
    }

    @Test
    void aChangeThatWaitedForTheUserStillWaits() throws Exception {
        String text = install("config.yaml");
        write(old.resolve("config.yaml"), text + "  extra: {host: other, user: u, password: x}\n");

        Path file = locate(null);

        String now = Files.readString(file);
        ServerConfig next = new ConfigLoader(w -> { }).parse(now, file);
        ConfigGuard.Result guarded = ConfigGuard.guard(now, next, null, new ConfigApproval(file));
        assertThat(guarded.waiting()).containsExactly("extra: new connection");
        assertThat(guarded.config().connections()).containsOnlyKeys("a", "b", "c");
    }

    @Test
    void aDamagedRecordStaysDamaged() throws Exception {
        install("config.yaml");
        write(old.resolve("secrets/config.yaml.approved"), "{}");

        assertThat(new ConfigApproval(locate(null)).read().state()).isEqualTo(ConfigApproval.State.DAMAGED);
    }

    @Test
    void aMoveThatWasCutOffIsFinishedByTheNextStart() throws Exception {
        install("config.yaml");
        Files.move(old, now);

        works(locate(old.resolve("config.yaml")));
    }

    /** Otherwise an agent that can write files could swap the confirmed config for one of its own. */
    @Test
    void aFileInTheOldFolderNeverStandsInForTheNewOne() throws Exception {
        install("config.yaml");
        locate(null);
        write(old.resolve("config.yaml"), "connections: {}");
        assertThat(locate(null)).isEqualTo(now.resolve("config.yaml"));
        works(now.resolve("config.yaml"));

        Files.delete(now.resolve("config.yaml"));
        assertThat(locate(null)).isEqualTo(now.resolve("config.yaml"));
        assertThat(locate(old.resolve("config.yaml"))).isEqualTo(now.resolve("config.yaml"));
    }

    @Test
    void aFolderThatCannotBeMovedIsUsedWhereItIs() throws Exception {
        String text = install("config.yaml");
        ConfigFolder refused = folder((from, to) -> {
            throw new IOException("no");
        });
        assertThat(refused.locate(null)).isEqualTo(old.resolve("config.yaml"));
        assertThat(refused.locate(now.resolve("config.yaml"))).isEqualTo(old.resolve("config.yaml"));

        write(now.resolve("notes.txt"), "someone else's");
        assertThat(locate(null)).isEqualTo(old.resolve("config.yaml"));
        assertThat(Files.readString(old.resolve("config.yaml"))).isEqualTo(text);

        Files.delete(now.resolve("notes.txt"));
        assertThat(locate(null)).as("an empty folder is no obstacle").isEqualTo(now.resolve("config.yaml"));
        works(now.resolve("config.yaml"));
    }

    @Test
    void foldersElsewhereAreNotMoved() throws Exception {
        Path clone = write(home.resolve("src/mysql-mcp-server/config.yaml"), "connections: {}");
        assertThat(locate(clone)).isEqualTo(clone);
        assertThat(clone).exists();

        // Moved by a start that saw another XDG_CONFIG_HOME than an editor started from the Dock does.
        Path moved = write(home.resolve("xdg/safer-sql-mcp/config.yaml"), "connections: {}");
        assertThat(locate(home.resolve("xdg/mysql-mcp-server/config.yaml"))).isEqualTo(moved);
        Path missing = home.resolve("nowhere/mysql-mcp-server/config.yaml");
        assertThat(locate(missing)).isEqualTo(missing);
    }

    @Test
    void windowsPathsAreRenamedInEverySpelling() {
        ConfigFolder windows = new ConfigFolder(Path.of("/h"), Path.of("C:\\Users\\me\\.config"), Path.of("/s"),
                (from, to) -> { });
        assertThat(windows.renamed("file:C:\\Users\\me\\.config\\mysql-mcp-server\\secrets\\a"))
                .isEqualTo("file:C:\\Users\\me\\.config\\safer-sql-mcp\\secrets\\a");
        assertThat(windows.renamed("\"file:C:\\\\Users\\\\me\\\\.config\\\\mysql-mcp-server\\\\secrets\""))
                .isEqualTo("\"file:C:\\\\Users\\\\me\\\\.config\\\\safer-sql-mcp\\\\secrets\"");
        assertThat(windows.renamed("file:C:/Users/me/.config/mysql-mcp-server/secrets/a"))
                .isEqualTo("file:C:/Users/me/.config/safer-sql-mcp/secrets/a");
    }
}
