package org.fuin.porelo.planner.app.porelo;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.fuin.porelo.contracts.daemon.common.NoSuchTask;
import org.fuin.porelo.contracts.daemon.taskcontrol.NoResultNamed;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.ResultAnswer;
import org.fuin.porelo.contracts.daemon.taskcontrol.ResultRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.contracts.http.CallFailedException;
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
        final ResultAnswer answer;
        try {
            answer =
                    calls.call(
                            Operation.RESULT,
                            LIMIT,
                            (porelod, limits) ->
                                    new TaskControlClient(porelod)
                                            .result(new ResultRequest(container, null), limits));
        } catch (final PoreloCalls.Refusal refused) {
            return switch (refused.answer()) {
                case NoResultNamed none -> new Result.NoResultNamed();
                // Nothing was kept for the name: no result was ever taken.
                case NoSuchTask none -> new Result.Missing();
                // An error is an answer; asking again would never end.
                default -> new Result.Unreadable();
            };
        } catch (final TaskRecords.Unanswered unknown) {
            if (unknown.getCause() instanceof CallFailedException failed) {
                // An answer came; asking again would never end.
                if (failed.why() == CallFailedException.Why.UNREADABLE) {
                    return new Result.Unreadable();
                }
                if (failed.why() == CallFailedException.Why.TOO_LARGE) {
                    return new Result.TooLarge();
                }
            }
            return new Result.NoAnswer();
        }
        return switch (answer.state()) {
            case "handed" -> handed(answer.content());
            case "missing" -> new Result.Missing();
            case "too-large" -> new Result.TooLarge();
            default -> new Result.Unreadable();
        };
    }

    private static Result handed(final @Nullable String text) {
        if (text == null) {
            return new Result.Unreadable();
        }
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return bytes.length > MOST_BYTES ? new Result.TooLarge() : new Result.Handed(bytes);
    }
}
