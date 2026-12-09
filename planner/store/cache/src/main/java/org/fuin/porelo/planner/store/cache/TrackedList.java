package org.fuin.porelo.planner.store.cache;

import java.util.Objects;

/**
 * The tracker's change token of one repository's list of open issues off the board, as the read the
 * copy's list of that repository came from gave it; the planner hands it back unread.
 *
 * @param repository the project's repository
 * @param token the token, at most {@link BoardCopy#MOST_TOKEN} characters
 */
public record TrackedList(String repository, String token) {

    /** Requires both, and a token no longer than a copy keeps. */
    public TrackedList {
        Objects.requireNonNull(repository, "repository");
        Objects.requireNonNull(token, "token");
        if (token.length() > BoardCopy.MOST_TOKEN) {
            throw new IllegalArgumentException("A list's token is longer than a copy keeps");
        }
    }
}
