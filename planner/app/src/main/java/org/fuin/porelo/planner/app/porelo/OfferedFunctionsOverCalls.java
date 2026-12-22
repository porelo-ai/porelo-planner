package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.taskcontrol.DescribeRequest;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.daemon.taskcontrol.TaskControlClient;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.OfferedFunctions;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The functions this machine's Porelo offers, as its {@code Describe} answers them. No answer, or
 * one that cannot be read, says nothing of them, so it holds and refuses nothing: Porelo itself
 * refuses what it cannot carry.
 */
public final class OfferedFunctionsOverCalls implements OfferedFunctions {

    /**
     * How long the call may take, before the factor {@code services}: longer than the 10 s Porelo
     * gives the probes its answer names too, and shorter than the list each pass reads may take.
     */
    static final Duration LIMIT = Duration.ofSeconds(15);

    private static final Logger LOG = LoggerFactory.getLogger(OfferedFunctionsOverCalls.class);

    private final PoreloCalls calls;

    /** Why the last call said nothing, or null after an answer, so a failure is told once. */
    private volatile @Nullable String failed;

    /**
     * Reads over porelod's socket.
     *
     * @param calls the calls to porelod
     */
    public OfferedFunctionsOverCalls(final PoreloCalls calls) {
        this.calls = calls;
    }

    @Override
    public @Nullable Set<String> read() {
        try {
            final Set<String> offered =
                    Set.copyOf(
                            calls.call(
                                            Operation.DESCRIBE,
                                            LIMIT,
                                            (porelod, limits) ->
                                                    new TaskControlClient(porelod)
                                                            .describe(
                                                                    new DescribeRequest(), limits))
                                    .functions());
            failed = null;
            return offered;
        } catch (final RuntimeException unsaid) {
            // Whatever broke inside the call, nothing was said of a function.
            final String why = unsaid.toString();
            if (!why.equals(failed)) {
                failed = why;
                LOG.warn(
                        "Porelo did not say which functions it offers, so none is taken as missing:"
                                + " {}",
                        LogText.of(why));
            }
            return null;
        }
    }
}
