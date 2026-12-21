package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.jspecify.annotations.Nullable;

/** Porelo's key stocks, as the planner's rules read and end them. */
public final class PoreloKeyStocks implements KeyStocks {

    /** How long a call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final PoreloCalls calls;

    /**
     * Reads and ends over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloKeyStocks(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public StockLeft left(final String project, final String purpose) {
        try {
            final Map<String, Object> answer =
                    calls.call("StockLeft", Map.of("project", project, "purpose", purpose), LIMIT);
            // The list is the answer: none named is none left, a missing list is no answer.
            if (!(answer.get("left") instanceof List<?> keys)) {
                return new StockLeft.NotReadable();
            }
            final List<KeyStocks.Release> released = new ArrayList<>();
            @Nullable Instant until = null;
            for (final Object key : keys) {
                if (!(key instanceof Map<?, ?> named)) {
                    return new StockLeft.NotReadable();
                }
                // The end of a key, which tells that a release was seen; one not readable tells
                // nothing of it.
                final Instant end = end(named.get("until"));
                if (end != null && (until == null || end.isAfter(until))) {
                    until = end;
                }
                // A key without a release fits every repository.
                final Object release = named.get("release");
                if (release != null) {
                    final KeyStocks.@Nullable Release read = release(release);
                    if (read == null) {
                        return new StockLeft.NotReadable();
                    }
                    released.add(read);
                }
            }
            return new StockLeft.Count(keys.size(), released, until);
        } catch (final TaskRecords.Unanswered unknown) {
            return new StockLeft.NotReadable();
        }
    }

    /** A key's end as Porelo names it, an ISO-8601 instant, or null where it cannot be read. */
    private static @Nullable Instant end(final @Nullable Object until) {
        if (!(until instanceof String text)) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (final DateTimeParseException notAnInstant) {
            return null;
        }
    }

    /** A key's release as Porelo names it, or null where it cannot be read. */
    private static KeyStocks.@Nullable Release release(final Object release) {
        if (!(release instanceof Map<?, ?> fields)
                || !(fields.get("repositories") instanceof List<?> names)
                || !(fields.get("wholeProject") instanceof Boolean whole)) {
            return null;
        }
        final Set<String> repositories = new HashSet<>();
        for (final Object name : names) {
            if (!(name instanceof String text) || text.isBlank()) {
                return null;
            }
            repositories.add(text);
        }
        return new KeyStocks.Release(repositories, whole);
    }

    @Override
    public EndStock end(final String project, final String purpose) {
        try {
            calls.call("EndStock", Map.of("project", project, "purpose", purpose), LIMIT);
            return new EndStock.Done();
        } catch (final PoreloCalls.Refusal refused) {
            // An error is an answer: a stock never certified has nothing to end, so no retry.
            return new EndStock.Done();
        } catch (final TaskRecords.Unanswered unknown) {
            return new EndStock.Failed(String.valueOf(unknown.getMessage()));
        }
    }
}
