package org.fuin.porelo.planner.app.porelo;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.TaskResults;
import org.fuin.porelo.planner.store.Ids;

/**
 * The file a task handed back, as Porelo's Result answers it. A state this version does not know is
 * an unreadable result; an answer that is none, or a handed file with no text, is no answer and is
 * asked again.
 */
public final class PoreloTaskResults implements TaskResults {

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
        Ids.task(container);
        final Map<String, Object> answer;
        try {
            answer = calls.call("Result", Map.of("task", container), LIMIT);
        } catch (final PoreloCalls.Refusal refused) {
            return switch (refused.error()) {
                case "NoResultNamed" -> new Result.NoResultNamed();
                // Nothing was kept for the name: no result was ever taken.
                case "NoSuchTask" -> new Result.Missing();
                default -> new Result.NoAnswer();
            };
        } catch (final TaskRecords.Unanswered unknown) {
            return new Result.NoAnswer();
        }
        if (!(answer.get("state") instanceof String state)) {
            return new Result.NoAnswer();
        }
        return switch (state) {
            case "handed" ->
                    answer.get("content") instanceof String content
                            ? new Result.Handed(content.getBytes(StandardCharsets.UTF_8))
                            : new Result.NoAnswer();
            case "missing" -> new Result.Missing();
            case "too-large" -> new Result.TooLarge();
            default -> new Result.Unreadable();
        };
    }
}
