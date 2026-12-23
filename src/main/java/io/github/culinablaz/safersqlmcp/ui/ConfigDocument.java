package io.github.culinablaz.safersqlmcp.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.culinablaz.safersqlmcp.config.ConfigApproval;
import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConfigLoader;
import io.github.culinablaz.safersqlmcp.config.FilePermissions;
import io.github.culinablaz.safersqlmcp.config.ServerConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/**
 * The config file as the UI edits it: the raw YAML tree, so per-connection overrides and keys the
 * UI does not show are kept. Every save is validated by {@link ConfigLoader} first, recorded as
 * confirmed by the user ({@link ConfigApproval}), written to a temporary file readable only by the
 * owner, and moved into place, with the previous file kept as {@code config.yaml.bak}. Comments do
 * not survive a save.
 */
final class ConfigDocument {

    static final String HEADER = "# safer-sql-mcp config. Edited by `safer-sql-mcp setup`; you can also edit it by hand.\n"
            + "# Passwords are references (file:, ${env:}, cmd:), never the passwords themselves.\n";

    private static final YAMLMapper YAML = YAMLMapper.builder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .build();
    private static final TypeReference<LinkedHashMap<String, Object>> TREE = new TypeReference<>() {
    };

    private final Path path;
    private final ConfigApproval approval;
    private Map<String, Object> root;
    private String loadError;
    private List<String> warnings = List.of();
    /** The text the tree was read from, or {@code null} when there was no file. */
    private String loadedText;

    private ConfigDocument(Path path) {
        this.path = path;
        this.approval = new ConfigApproval(path);
    }

    /** Reads {@code path}; a missing file is an empty config. */
    static ConfigDocument load(Path path) {
        ConfigDocument doc = new ConfigDocument(path);
        doc.read();
        return doc;
    }

    /**
     * Reads the file again if it changed since it was read or saved here: another setup page, a
     * text editor, or the agent may have written it.
     */
    synchronized void refresh() {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            text = null;
        } catch (IOException e) {
            text = "";
        }
        if (!Objects.equals(text, loadedText)) {
            read();
        }
    }

    private void read() {
        root = new LinkedHashMap<>();
        loadError = null;
        warnings = List.of();
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            loadedText = null;
            return;
        } catch (IOException e) {
            loadedText = "";
            loadError = "Cannot read " + path + ": " + e.getMessage();
            return;
        }
        loadedText = text;
        try {
            Map<String, Object> tree = text.isBlank() ? new LinkedHashMap<>() : YAML.readValue(text, TREE);
            root = tree == null ? new LinkedHashMap<>() : tree;
            warnings = validate(root, path).warnings();
        } catch (JacksonException | ConfigException | ClassCastException e) {
            loadError = e instanceof ConfigException ? e.getMessage() : "config.yaml is not valid YAML";
        }
        if (root == null) {
            root = new LinkedHashMap<>();
        }
    }

    Path path() {
        return path;
    }

    boolean exists() {
        return Files.exists(path);
    }

    ConfigApproval approval() {
        return approval;
    }

    /** The file's text as last read or written here, or {@code null} when there is no file. */
    String text() {
        return loadedText;
    }

    /** Why the file could not be used, or {@code null}. The UI does not overwrite a broken file. */
    String loadError() {
        return loadError;
    }

    List<String> warnings() {
        return warnings;
    }

    /** A deep copy of the tree, safe to change. */
    Map<String, Object> copy() {
        return YAML.convertValue(root, TREE);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> connections() {
        Object c = root.get("connections");
        return c instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> section(String name) {
        Object c = root.get(name);
        return c instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** Validates {@code newRoot} and writes it. The document then holds the new tree. */
    synchronized ServerConfig save(Map<String, Object> newRoot) throws ConfigException, IOException {
        if (loadError != null) {
            throw new ConfigException("config.yaml could not be read (" + loadError + "). Fix it by hand first; "
                    + "the UI will not overwrite it.");
        }
        Validated v = validate(newRoot, path);
        // Confirmed first, so a running server never sees this text without the record.
        approval.approve(v.text());
        write(v.text());
        root = YAML.convertValue(newRoot, TREE);
        warnings = v.warnings();
        loadedText = v.text();
        return v.config();
    }

    /** Puts the last confirmed text back, undoing changes made outside the page. */
    synchronized void restore(String text) throws IOException {
        write(text);
        read();
    }

    private void write(String text) throws IOException {
        Path dir = path.toAbsolutePath().getParent();
        FilePermissions.createPrivateDirectories(dir);
        Path tmp = dir.resolve(path.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.writeString(tmp, "");
        FilePermissions.restrictToOwner(tmp);
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        if (Files.exists(path)) {
            Path backup = dir.resolve(path.getFileName() + ".bak");
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
            FilePermissions.restrictToOwner(backup);
        }
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    record Validated(String text, ServerConfig config, List<String> warnings) {
    }

    /**
     * Serializes {@code root}, checks that it reads back to the same tree, and runs it through the
     * server's own config loader, so the UI can never write a file the server would reject.
     */
    static Validated validate(Map<String, Object> root, Path source) throws ConfigException {
        String yaml;
        try {
            yaml = HEADER + YAML.writeValueAsString(root);
            Map<String, Object> back = YAML.readValue(yaml, TREE);
            if (!YAML.valueToTree(back).equals(YAML.valueToTree(root))) {
                throw new ConfigException("internal error: the config did not read back as written");
            }
        } catch (JacksonException e) {
            throw new ConfigException("internal error writing YAML: " + e.getOriginalMessage());
        }
        List<String> warnings = new ArrayList<>();
        ServerConfig config = new ConfigLoader(warnings::add).parse(yaml, source);
        return new Validated(yaml, config, warnings);
    }
}
