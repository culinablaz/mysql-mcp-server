package io.github.culinablaz.safersqlmcp.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;

import io.github.culinablaz.safersqlmcp.config.ConfigException;
import io.github.culinablaz.safersqlmcp.config.ConfigKeys;
import io.github.culinablaz.safersqlmcp.config.FilePermissions;
import io.github.culinablaz.safersqlmcp.config.SecretRef;
import io.github.culinablaz.safersqlmcp.config.SecretResolver;

/**
 * The password files the setup page keeps: one per connection in {@code secrets/} next to the config,
 * readable only by the owner (the way ~/.pgpass or ~/.aws/credentials work), referred to from
 * config.yaml with {@code file:}.
 */
final class PasswordFiles {

    private final Path dir;
    private final SecretResolver resolver;

    PasswordFiles(Path configFile, SecretResolver resolver) {
        this.dir = configFile.toAbsolutePath().normalize().getParent().resolve("secrets");
        this.resolver = resolver;
    }

    Path dir() {
        return dir;
    }

    /** The reference the page writes for connection {@code name}'s saved password. */
    String refFor(String name) {
        return "file:" + dir.resolve(name);
    }

    /** Whether {@code ref} is the file this page keeps for connection {@code name}. */
    boolean isManaged(String name, Object ref) {
        Path file = fileOf(ref == null ? null : String.valueOf(ref));
        return file != null && file.equals(dir.resolve(name).toAbsolutePath().normalize());
    }

    /** The saved password, when it can be moved to its own file without retyping it. */
    String movable(String previousRef) throws ApiException {
        SecretRef ref;
        try {
            ref = previousRef == null ? new SecretRef.None() : SecretRef.parse(previousRef);
        } catch (IllegalArgumentException e) {
            ref = new SecretRef.None();
        }
        if (!(ref instanceof SecretRef.Plain || ref instanceof SecretRef.File)) {
            throw new ApiException(400, "Enter the password to save it.");
        }
        try {
            return resolver.resolve(ref, "the saved password");
        } catch (ConfigException e) {
            throw new ApiException(400, "Could not read the saved password to move it (" + e.getMessage()
                    + "). Enter it again.");
        }
    }

    /** Writes connection {@code name}'s password file, private to the owner before the password goes in. */
    void write(String name, String secret) throws ApiException {
        try {
            FilePermissions.createPrivateDirectories(dir);
            Path file = dir.resolve(name);
            Files.deleteIfExists(file);
            Files.writeString(file, "");
            FilePermissions.restrictToOwner(file);
            Files.writeString(file, secret, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ApiException(500, "Could not write the password file: " + e.getMessage());
        }
    }

    /** Removes a password file this page wrote once none of {@code profiles} refers to it any more. */
    void forgetIfUnused(String ref, Collection<Object> profiles) {
        Path file = fileOf(ref);
        for (Object profile : profiles) {
            Object other = profile instanceof Map<?, ?> m ? m.get(ConfigKeys.PASSWORD) : null;
            String otherRef = String.valueOf(other);
            if (ref.equals(otherRef) || (file != null && file.equals(fileOf(otherRef)))) {
                return;
            }
        }
        if (file != null && file.startsWith(dir)) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                // Leftovers are harmless; the config no longer points at them.
            }
        }
    }

    /** The file a {@code file:} reference points to ({@code ~} expanded), or {@code null}. */
    private static Path fileOf(String ref) {
        try {
            return ref != null && SecretRef.parse(ref) instanceof SecretRef.File f ? f.path().toAbsolutePath().normalize()
                    : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
