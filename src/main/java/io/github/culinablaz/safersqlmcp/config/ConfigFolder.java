package io.github.culinablaz.safersqlmcp.config;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds the config file, and moves the folder it is in from the name it had before version 0.8.0
 * ({@code mysql-mcp-server}) to {@code safer-sql-mcp} the first time a newer version starts:
 * <ul>
 * <li>the whole folder is renamed in one step, passwords and the record of the confirmed config included,
 * so nothing is copied and nothing is ever half there;
 * <li>paths into the old folder that the config names (its password files) then get the new name, in the
 * confirmed record too, so nothing waits for the user to confirm it again. A start that was cut off before
 * this is finished by the next one;
 * <li>editors keep passing the old path until the user updates them; it stands for the new one;
 * <li>when the folder cannot be moved, it keeps being used where it is.
 * </ul>
 * Once the new folder is in use the old one is never read again, so a file put there later (by an agent, say)
 * cannot stand in for the config the user confirmed.
 */
public final class ConfigFolder {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigFolder.class);
    private static final String CONFIG = "config.yaml";
    private static final String SECRETS = "secrets";

    /** Runs before the folder is renamed; when it fails, the folder stays where it is. */
    @FunctionalInterface
    public interface BeforeMove {
        void run(Path oldFolder, Path newFolder) throws IOException;
    }

    private final Path oldDir;
    private final Path newDir;
    private final BeforeMove beforeMove;
    /** Old folders as a config may spell them, with their new names. */
    private final Map<String, String> renames = new LinkedHashMap<>();

    ConfigFolder(Path home, Path configHome, Path stateHome, BeforeMove beforeMove) {
        this.oldDir = configHome.resolve(Paths.OLD_FOLDER);
        this.newDir = configHome.resolve(Paths.FOLDER);
        this.beforeMove = beforeMove;
        for (Path base : new Path[] {configHome, stateHome}) {
            rename(base.toString());
            if (base.startsWith(home)) {
                rename("~/" + home.relativize(base).toString().replace('\\', '/'));
            }
        }
    }

    private void rename(String base) {
        // As it is, with forward slashes, and as a double-quoted YAML string escapes it (Windows).
        for (String b : new String[] {base, base.replace('\\', '/'), base.replace("\\", "\\\\")}) {
            String slash = b.contains("\\\\") ? "\\\\" : b.contains("\\") ? "\\" : "/";
            renames.put(b + slash + Paths.OLD_FOLDER, b + slash + Paths.FOLDER);
        }
    }

    /** The config file to use for {@code --config option}, or for no option ({@code null}). */
    public static Path configFile(String option, BeforeMove beforeMove) {
        return new ConfigFolder(Paths.home(), Paths.configHome(), Paths.stateHome(), beforeMove)
                .locate(option == null ? null : Paths.expandHome(option));
    }

    Path locate(Path option) {
        Path file = option == null ? newDir.resolve(CONFIG) : option.toAbsolutePath().normalize();
        boolean old = file.startsWith(oldDir);
        if (!old && !file.startsWith(newDir)) {
            return elsewhere(option, file);
        }
        Path inside = (old ? oldDir : newDir).relativize(file);
        Path newFile = newDir.resolve(inside);
        Path oldFile = oldDir.resolve(inside);
        if (!inUse(newDir, newFile) && inUse(oldDir, oldFile)) {
            move();
        }
        if (!inUse(newDir, newFile) && inUse(oldDir, oldFile)) {
            return oldFile;
        }
        if (Files.notExists(oldDir)) {
            updatePaths();
        }
        return newFile;
    }

    /** A folder other than the default one is not moved, but it may have been the default of another start. */
    private static Path elsewhere(Path option, Path file) {
        Path dir = file.getParent();
        if (Files.notExists(file) && dir != null && dir.endsWith(Paths.OLD_FOLDER)) {
            Path moved = dir.resolveSibling(Paths.FOLDER).resolve(file.getFileName());
            if (Files.exists(moved)) {
                return moved;
            }
        }
        return option;
    }

    private static boolean inUse(Path dir, Path file) {
        return Files.exists(file) || Files.exists(dir.resolve(CONFIG)) || Files.exists(dir.resolve(SECRETS));
    }

    private void move() {
        try {
            beforeMove.run(oldDir, newDir);
            // An empty folder is in nobody's way.
            if (Files.isDirectory(newDir, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(newDir);
            }
            Files.move(oldDir, newDir, StandardCopyOption.ATOMIC_MOVE);
            LOG.info("Moved your connections and passwords from {} to {}, the server's new name.", oldDir, newDir);
        } catch (NoSuchFileException e) {
            LOG.debug("Another start moved {} first", oldDir);
        } catch (DirectoryNotEmptyException e) {
            if (!inUse(newDir, newDir.resolve(CONFIG))) {
                LOG.warn("{} holds other files, so your connections stay in {}.", newDir, oldDir);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not move {} to {}; it is used where it is: {}", oldDir, newDir, e.toString());
        }
    }

    /** Gives the paths in every config of the new folder their new names, where one still has the old. */
    private void updatePaths() {
        if (!Files.isDirectory(newDir)) {
            return;
        }
        try (DirectoryStream<Path> configs = Files.newDirectoryStream(newDir, "*.{yaml,yml}")) {
            for (Path config : configs) {
                if (Files.isRegularFile(config) && namesOldFolder(config)) {
                    updatePaths(config);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not update the paths in {}; a password file it names may not be found: {}", newDir,
                    e.toString());
        }
    }

    private boolean namesOldFolder(Path config) throws IOException {
        String text = Files.readString(config, StandardCharsets.UTF_8);
        return !renamed(text).equals(text);
    }

    private void updatePaths(Path config) throws IOException {
        // Several editors may start the server at once; the one that waits then finds nothing left to do.
        try (FileChannel channel = FileChannel.open(newDir.resolve(".moving"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE); var lock = channel.lock()) {
            String text = Files.readString(config, StandardCharsets.UTF_8);
            String updated = renamed(text);
            if (updated.equals(text)) {
                return;
            }
            // The record first, as a save does, so a running server never sees the new text without it. A change
            // that was waiting for the user still differs from the record in the same way, and still waits.
            ConfigApproval approval = new ConfigApproval(config);
            ConfigApproval.Record record = approval.read();
            if (record.state() == ConfigApproval.State.VALID) {
                approval.approve(renamed(record.text()));
            }
            Path target = config.toRealPath();
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.deleteIfExists(tmp);
            Files.writeString(tmp, "");
            FilePermissions.restrictToOwner(tmp);
            Files.writeString(tmp, updated, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    String renamed(String text) {
        String out = text;
        for (Map.Entry<String, String> e : renames.entrySet()) {
            // Not a longer name that only starts the same, such as mysql-mcp-server-work.
            out = Pattern.compile(Pattern.quote(e.getKey()) + "(?![A-Za-z0-9_.-])").matcher(out)
                    .replaceAll(Matcher.quoteReplacement(e.getValue()));
        }
        return out;
    }
}
