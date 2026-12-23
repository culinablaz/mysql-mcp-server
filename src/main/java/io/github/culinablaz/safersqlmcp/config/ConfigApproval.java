package io.github.culinablaz.safersqlmcp.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * A copy of the config the user last saved or confirmed in the setup page, so a running server can tell
 * those changes from edits made anywhere else (a text editor, or an agent with file tools). It catches
 * ordinary edits, not forgery: a program that can write this file can also confirm for the user.
 */
public final class ConfigApproval {

    private final Path dir;
    private final Path recordFile;
    /** Where versions up to 0.8 kept the text, as JSON with a signature. */
    private final Path oldRecordFile;

    /**
     * For the config file at {@code configFile}. The copy goes in its {@code secrets} folder, named
     * after the file ({@code config.yaml.confirmed}), so configs in one folder each have their own.
     * Connection names have no dots, so these names never clash with password files.
     */
    public ConfigApproval(Path configFile) {
        this.dir = configFile.toAbsolutePath().getParent().resolve("secrets");
        this.recordFile = dir.resolve(configFile.getFileName() + ".confirmed");
        this.oldRecordFile = dir.resolve(configFile.getFileName() + ".approved");
    }

    /**
     * The confirmed text: {@code null} when nothing was confirmed yet, empty when there was no config, or
     * the copy cannot be read.
     */
    public String read() {
        try {
            return Files.readString(recordFile, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return readOld();
        } catch (IOException e) {
            return "";
        }
    }

    private String readOld() {
        try {
            return JsonMapper.shared().readTree(Files.readString(oldRecordFile, StandardCharsets.UTF_8))
                    .path("text").asString("");
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException | JacksonException e) {
            return "";
        }
    }

    /** Records {@code text} as confirmed: owner-only, written to a temporary file and moved into place. */
    public synchronized void approve(String text) throws IOException {
        FilePermissions.createPrivateDirectories(dir);
        Path tmp = dir.resolve(recordFile.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.writeString(tmp, "");
        FilePermissions.restrictToOwner(tmp);
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, recordFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, recordFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
