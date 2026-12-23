package io.github.culinablaz.safersqlmcp.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The last config the user saved or confirmed in the setup page, so a running server can tell those
 * changes from edits made anywhere else (a text editor, or an agent with file tools). It is kept
 * next to the passwords, readable only by the user: the text and an HMAC of it under a random key.
 * An agent that can only edit files cannot make an edit look confirmed: it would need the key and
 * a way to compute the HMAC.
 */
public final class ConfigApproval {

    static final String KEY_FILE = "approval.key";
    private static final String ALGORITHM = "HmacSHA256";
    private static final JsonMapper JSON = JsonMapper.shared();

    /** What the record says. */
    public enum State {
        /** Nothing confirmed yet: this version of the server has not run with this config before. */
        NONE,
        /** {@link Record#text()} is the confirmed config. */
        VALID,
        /** A record exists but does not check out (changed by hand, or the key is gone). */
        DAMAGED
    }

    public record Record(State state, String text) {
    }

    private final Path dir;
    private final String configName;
    private final Path recordFile;

    /**
     * For the config file at {@code configFile}. The record goes in its {@code secrets} folder, named
     * after the file ({@code config.yaml.approved}), so configs in one folder each have their own.
     * Connection names have no dots, so these names never clash with password files.
     */
    public ConfigApproval(Path configFile) {
        this.dir = configFile.toAbsolutePath().getParent().resolve("secrets");
        this.configName = configFile.getFileName().toString();
        this.recordFile = dir.resolve(configName + ".approved");
    }

    /** The record's file. */
    Path recordFile() {
        return recordFile;
    }

    /** Records {@code text} as confirmed by the user. */
    public synchronized void approve(String text) throws IOException {
        byte[] key = key();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("mac", Base64.getEncoder().encodeToString(mac(key, configName, text)));
        record.put("text", text);
        write(recordFile, JSON.writeValueAsString(record));
    }

    public synchronized Record read() {
        String json;
        try {
            json = Files.readString(recordFile, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return new Record(State.NONE, null);
        } catch (IOException e) {
            return new Record(State.DAMAGED, null);
        }
        try {
            JsonNode node = JSON.readTree(json);
            String text = node.get("text").asString();
            byte[] stored = Base64.getDecoder().decode(node.get("mac").asString());
            byte[] key = Base64.getDecoder().decode(Files.readString(dir.resolve(KEY_FILE)).strip());
            return MessageDigest.isEqual(stored, mac(key, configName, text)) ? new Record(State.VALID, text)
                    : new Record(State.DAMAGED, null);
        } catch (IOException | JacksonException | IllegalArgumentException | NullPointerException e) {
            return new Record(State.DAMAGED, null);
        }
    }

    /** Whether {@code text} is exactly the confirmed config. */
    public boolean isApproved(String text) {
        Record r = read();
        return r.state() == State.VALID && r.text().equals(text);
    }

    /** Changes whenever the record file does, so a watcher can notice a confirmation. */
    public String stamp() {
        try {
            return Files.readString(recordFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private byte[] key() throws IOException {
        Path file = dir.resolve(KEY_FILE);
        try {
            byte[] key = Base64.getDecoder().decode(Files.readString(file).strip());
            if (key.length >= 32) {
                return key;
            }
        } catch (NoSuchFileException e) {
            // First use.
        } catch (IllegalArgumentException e) {
            // Not a key; make a new one (the old record no longer checks out, as it should not).
        }
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        write(file, Base64.getEncoder().encodeToString(key));
        return key;
    }

    /** Over the file's name too, so the record of one config cannot stand in for another's. */
    private static byte[] mac(byte[] key, String configName, String text) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            mac.update(configName.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Owner-only, written to a temporary file and moved into place. */
    private void write(Path file, String content) throws IOException {
        FilePermissions.createPrivateDirectories(dir);
        Path tmp = dir.resolve(file.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.writeString(tmp, "");
        FilePermissions.restrictToOwner(tmp);
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
