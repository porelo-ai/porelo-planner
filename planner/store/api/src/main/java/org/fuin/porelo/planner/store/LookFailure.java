package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Why the store's last look at its source failed, while the board it holds stands as it was, so a
 * person sees why the board is not confirmed.
 *
 * @param kind what kind of failure it was
 * @param message one sentence for a person, never a secret
 * @param retryAt when the source said it may be asked again, or null when it named no time
 */
public record LookFailure(Kind kind, String message, @Nullable Instant retryAt) {

    /** What kind of failure a look met. */
    public enum Kind {
        /** The source's rate limit was spent; it named when to ask again. */
        RATE_LIMITED,
        /** The source could not be reached. */
        UNREACHABLE,
        /** The source refused the look. */
        REFUSED
    }

    /** Checks what must be given. */
    public LookFailure {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(message, "message");
    }
}
