package io.github.culinablaz.safersqlmcp.approval;

import java.util.Locale;

/** How a question to the user about a change (or a longer run of a slow read) ended. */
public enum ChangeStatus {
    APPROVED,
    REJECTED,
    /** Nobody answered in time. */
    EXPIRED,
    /** The window or dialog was closed without an answer. */
    DISMISSED,
    /** The agent stopped waiting (the call was cancelled or the server stopped); it cannot be approved late. */
    WITHDRAWN,
    /** Another change was still waiting, so this one was not shown. */
    BUSY,
    /** There was no way to ask: no setup page and no editor dialog. */
    UNAVAILABLE;

    /** The spelling in tool results and the setup page's API. */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** What the agent hears: it stopped waiting itself, so a withdrawn change reads as expired. */
    public ChangeStatus asToldToAgent() {
        return this == WITHDRAWN ? EXPIRED : this;
    }
}
