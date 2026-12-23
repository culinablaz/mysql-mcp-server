package io.github.culinablaz.safersqlmcp.config;

/** A problem with the config file or a secret it references. The message is safe to print. */
public class ConfigException extends Exception {

    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
