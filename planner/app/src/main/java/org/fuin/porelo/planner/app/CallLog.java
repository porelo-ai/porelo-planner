package org.fuin.porelo.planner.app;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.LongSupplier;
import org.fuin.porelo.planner.store.CallPhases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs one line per HTTP call that proved itself: the operation's route and numbers alone, so it
 * names no item, text, token or address. An event stream is logged as it opens.
 *
 * <p>The requests in it are those of the call's own thread and of the threads it lends its work to.
 * What another thread reads, such as the one that loads a board, is not in the line; the wait for
 * it is its board wait. What ran before the call proved itself, as asking Porelo whose task it is,
 * lies before the line.
 */
final class CallLog implements Filter {

    private static final Logger LOG = LoggerFactory.getLogger(CallLog.class);

    /** Takes how long each part of a call took. */
    @FunctionalInterface
    interface Parts {

        /**
         * Takes one part of one call.
         *
         * @param route the call's route
         * @param part the part
         * @param nanos how long it took
         */
        void took(String route, CallPhases.Part part, long nanos);
    }

    private final LongSupplier nanos;

    private final Parts parts;

    /**
     * Makes the log.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    CallLog(final LongSupplier nanos) {
        this(nanos, (route, part, took) -> {});
    }

    /**
     * Makes the log.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     * @param parts takes how long each part of a call took
     */
    CallLog(final LongSupplier nanos, final Parts parts) {
        this.nanos = nanos;
        this.parts = parts;
    }

    @Override
    public void doFilter(
            final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest http)
                || request.getDispatcherType() != DispatcherType.REQUEST
                || request.getAttribute(Caller.ATTRIBUTE) == null) {
            chain.doFilter(request, response);
            return;
        }
        final CallPhases phases = CallPhases.open(nanos);
        boolean answered = false;
        try {
            chain.doFilter(request, response);
            answered = true;
        } finally {
            final String route = CallRoute.of(http);
            LOG.info(
                    "Call {} {} answered {}: {}",
                    CallRoute.method(http),
                    route,
                    answered ? ((HttpServletResponse) response).getStatus() : 500,
                    phases.end());
            phases.times().forEach((part, took) -> parts.took(route, part, took));
        }
    }
}
