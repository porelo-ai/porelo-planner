package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.Map;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.KeyStocks;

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
            return answer.get("left") instanceof java.util.List<?> keys
                    ? new StockLeft.Count(keys.size())
                    : new StockLeft.NotReadable();
        } catch (final TaskRecords.Unanswered unknown) {
            return new StockLeft.NotReadable();
        }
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
