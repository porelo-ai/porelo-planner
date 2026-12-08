package org.fuin.porelo.planner.app.porelo;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskResults;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * The file a task handed back, as Porelo's Result answers it. An error Porelo answered, a state
 * this version does not know, an answer with no state and a handed file with no text, or one larger
 * than the planner takes, are each a result that cannot be read or is too large; only a call Porelo
 * did not answer is asked again.
 */
public final class PoreloTaskResults implements TaskResults {

    /** The most bytes of a result the planner takes. */
    private static final int MOST_BYTES = 1_048_576;

    /** How long one answer may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final PoreloCalls calls;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public PoreloTaskResults(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public Result of(final String project, final String container) {
        // Checked before porelod is asked: no name Porelo does not take is sent.
        try {
            Ids.task(container);
        } catch (final IllegalArgumentException refused) {
            return new Result.Unreadable();
        }
        final Map<String, Object> answer;
        try {
            answer = calls.call("Result", Map.of("task", container), LIMIT);
        } catch (final PoreloCalls.Refusal refused) {
            return switch (refused.error()) {
                case "NoResultNamed" -> new Result.NoResultNamed();
                // Nothing was kept for the name: no result was ever taken.
                case "NoSuchTask" -> new Result.Missing();
                // An error is an answer; asking again would never end.
                default -> new Result.Unreadable();
            };
        } catch (final TaskRecords.Unanswered unknown) {
            return new Result.NoAnswer();
        }
        if (!(answer.get("state") instanceof String state)) {
            return new Result.Unreadable();
        }
        return switch (state) {
            case "handed" -> handed(answer.get("content"));
            case "missing" -> new Result.Missing();
            case "too-large" -> new Result.TooLarge();
            default -> new Result.Unreadable();
        };
    }

    private static Result handed(final @Nullable Object content) {
        if (!(content instanceof String text)) {
            return new Result.Unreadable();
        }
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return bytes.length > MOST_BYTES ? new Result.TooLarge() : new Result.Handed(bytes);
    }
}
