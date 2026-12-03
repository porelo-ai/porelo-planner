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
import java.util.Set;
import java.util.function.LongSupplier;
import org.fuin.porelo.planner.store.CallPhases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerMapping;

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

    /** What stands for a call no route answers, or a method none has. */
    private static final String NONE = "unknown";

    private static final Set<String> METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS");

    private final LongSupplier nanos;

    /**
     * Makes the log.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    CallLog(final LongSupplier nanos) {
        this.nanos = nanos;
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
            final String method = http.getMethod();
            final Object route = http.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            LOG.info(
                    "Call {} {} answered {}: {}",
                    METHODS.contains(method) ? method : NONE,
                    // The catch-all of the static resources matches what no operation answers.
                    route == null || "/**".equals(route) ? NONE : route,
                    answered ? ((HttpServletResponse) response).getStatus() : 500,
                    phases.end());
        }
    }
}
