package io.github.culinablaz.safersqlmcp.approval;

/** A tool argument is missing or has the wrong type or value. The message is shown to the model. */
public class InvalidArgumentException extends Exception {

    public InvalidArgumentException(String message) {
        super(message);
    }
}
