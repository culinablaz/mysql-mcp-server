package io.github.culinablaz.safersqlmcp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathsTest {

    @TempDir
    Path base;

    @Test
    void aNewInstallUsesTheNewFolder() {
        assertThat(Paths.inFolder(base, "config.yaml")).isEqualTo(base.resolve("safer-sql-mcp/config.yaml"));
    }

    @Test
    void aFileInTheOldFolderKeepsBeingUsedThere() throws IOException {
        Path old = create("mysql-mcp-server/config.yaml");

        assertThat(Paths.inFolder(base, "config.yaml")).isEqualTo(old);
        assertThat(Paths.inFolder(base, "audit.jsonl")).isEqualTo(base.resolve("safer-sql-mcp/audit.jsonl"));
    }

    @Test
    void theNewFolderWinsWhenBothHaveTheFile() throws IOException {
        create("mysql-mcp-server/config.yaml");
        Path current = create("safer-sql-mcp/config.yaml");

        assertThat(Paths.inFolder(base, "config.yaml")).isEqualTo(current);
    }

    private Path create(String file) throws IOException {
        Path path = base.resolve(file);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "");
    }
}
