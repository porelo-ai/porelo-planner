package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.jspecify.annotations.Nullable;

/**
 * The holds on the account's starts, read from Porelo's list. Only an empty list says none; an
 * answer that names no list, a list in another form or no answer at all is a hold.
 */
public final class StartsHoldsOverCalls implements StartsHolds {

    /** How long the list may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public StartsHoldsOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Held read() {
        final Map<String, Object> answer;
        try {
            answer = calls.call("List", Map.of(), LIMIT);
        } catch (final RuntimeException unread) {
            // Anything that breaks inside the call is no answer either, so the starter asks again.
            return new Held.NotReadable();
        }
        if (!(answer.get("startsHeld") instanceof List<?> listed)) {
            return new Held.NotReadable();
        }
        final List<Hold> holds = new ArrayList<>();
        for (final Object each : listed) {
            if (!(each instanceof Map<?, ?> hold)
                    || !(hold.get("kind") instanceof String kind)
                    || !(hold.get("id") instanceof String id)) {
                return new Held.NotReadable();
            }
            holds.add(
                    new Hold(
                            kind,
                            id,
                            instant(hold.get("since")),
                            hold.get("by") instanceof String by ? by : null));
        }
        return holds.isEmpty() ? new Held.None() : new Held.Standing(holds);
    }

    private static @Nullable Instant instant(final @Nullable Object value) {
        try {
            return Instant.parse(String.valueOf(value));
        } catch (final DateTimeParseException unread) {
            return null;
        }
    }
}
