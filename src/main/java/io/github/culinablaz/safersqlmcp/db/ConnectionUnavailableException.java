package io.github.culinablaz.safersqlmcp.db;

/** A connection name is unknown, or the profile has been disabled. The message is safe to show. */
public class ConnectionUnavailableException extends Exception {

    public ConnectionUnavailableException(String message) {
        super(message);
    }
}
