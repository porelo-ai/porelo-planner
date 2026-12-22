package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.taskcertificates.EndStockRequest;
import org.fuin.porelo.contracts.daemon.taskcertificates.Operation;
import org.fuin.porelo.contracts.daemon.taskcertificates.StockLeftKey;
import org.fuin.porelo.contracts.daemon.taskcertificates.StockLeftRequest;
import org.fuin.porelo.contracts.daemon.taskcertificates.StockRelease;
import org.fuin.porelo.contracts.daemon.taskcertificates.TaskCertificatesClient;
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
            final StockLeftRequest request = new StockLeftRequest(project, purpose);
            // The list is the answer: none named is none left.
            final List<StockLeftKey> keys =
                    calls.call(
                                    Operation.STOCK_LEFT,
                                    LIMIT,
                                    (porelod, limits) ->
                                            new TaskCertificatesClient(porelod)
                                                    .stockLeft(request, limits))
                            .left();
            final List<KeyStocks.Release> released = new ArrayList<>();
            @Nullable Instant until = null;
            for (final StockLeftKey key : keys) {
                // The end of a key, which tells that a release was seen; one not readable tells
                // nothing of it.
                final Instant end = end(key.until());
                if (end != null && (until == null || end.isAfter(until))) {
                    until = end;
                }
                // A key without a release fits every repository.
                final StockRelease release = key.release();
                if (release != null) {
                    if (release.repositories().stream().anyMatch(String::isBlank)) {
                        return new StockLeft.NotReadable();
                    }
                    released.add(
                            new KeyStocks.Release(
                                    Set.copyOf(release.repositories()), release.wholeProject()));
                }
            }
            return new StockLeft.Count(keys.size(), released, until);
        } catch (final TaskRecords.Unanswered unknown) {
            return new StockLeft.NotReadable();
        }
    }

    /** A key's end as Porelo names it, an ISO-8601 instant, or null where it cannot be read. */
    private static @Nullable Instant end(final @Nullable String until) {
        if (until == null) {
            return null;
        }
        try {
            return Instant.parse(until);
        } catch (final DateTimeParseException notAnInstant) {
            return null;
        }
    }

    /** A key's release as Porelo names it, or null where it cannot be read. */
    @Override
    public EndStock end(final String project, final String purpose) {
        try {
            calls.call(
                    Operation.END_STOCK,
                    LIMIT,
                    (porelod, limits) ->
                            new TaskCertificatesClient(porelod)
                                    .endStock(new EndStockRequest(project, purpose), limits));
            return new EndStock.Done();
        } catch (final PoreloCalls.Refusal refused) {
            // An error is an answer: a stock never certified has nothing to end, so no retry.
            return new EndStock.Done();
        } catch (final TaskRecords.Unanswered unknown) {
            return new EndStock.Failed(String.valueOf(unknown.getMessage()));
        }
    }
}
