package io.github.culinablaz.safersqlmcp.ui;

/** An error with an HTTP status and a message for the user. */
final class ApiException extends Exception {
    final int status;
    /** Refused because of edits made outside the page; the page then shows them. */
    final boolean unconfirmed;

    ApiException(int status, String message) {
        this(status, message, false);
    }

    ApiException(int status, String message, boolean unconfirmed) {
        super(message);
        this.status = status;
        this.unconfirmed = unconfirmed;
    }
}
