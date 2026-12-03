package org.fuin.porelo.planner.app;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.function.LongSupplier;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.PlanningStore;

/**
 * Opens a {@link CallHold} around each call that can save, so its saves take what is held across
 * calls and ask once for what is not; a call that only reads opens none.
 */
public final class SaveHolds implements Filter {

    private final LongSupplier nanos;

    /**
     * Makes the filter.
     *
     * @param nanos a monotonic clock in nanoseconds, as {@link System#nanoTime()}
     */
    SaveHolds(final LongSupplier nanos) {
        this.nanos = nanos;
    }

    @Override
    public void doFilter(
            final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        final CallHold hold =
                request instanceof HttpServletRequest http
                                && BoardWaits.of(http) == PlanningStore.BoardWait.WRITE
                        ? CallHold.open(nanos)
                        : null;
        try {
            chain.doFilter(request, response);
        } finally {
            if (hold != null) {
                hold.close();
            }
        }
    }
}
