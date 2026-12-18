package org.fuin.porelo.planner.app;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import org.fuin.porelo.planner.store.PlanningStore;

/**
 * Binds how each call waits for a board its store reads whole and holds none of yet: a read is told
 * after a short wait that the board loads, a write waits as long as a save waits for the store and
 * is then refused as busy.
 */
public final class BoardWaits implements Filter {

    /** The calls that change nothing yet are sent as a POST: the agents' questions. */
    private static final List<String> QUERIES = List.of("/query", "/query/plans");

    @Override
    public void doFilter(
            final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        final PlanningStore.BoardWait wait =
                request instanceof HttpServletRequest http
                        ? of(http)
                        : PlanningStore.BoardWait.READ;
        try {
            ScopedValue.where(PlanningStore.BOARD_WAIT, wait)
                    .call(
                            () -> {
                                chain.doFilter(request, response);
                                return null;
                            });
        } catch (final IOException | ServletException | RuntimeException e) {
            throw e;
        } catch (final Exception e) {
            // The chain throws nothing else; a checked failure of another kind is still told.
            throw new ServletException(e);
        }
    }

    /**
     * Tells how a call waits: a GET, a HEAD and the agents' questions read, every other call
     * writes.
     *
     * @param request the call
     * @return how it waits for the board
     */
    static PlanningStore.BoardWait of(final HttpServletRequest request) {
        final String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method)) {
            return PlanningStore.BoardWait.READ;
        }
        final String path = request.getRequestURI();
        return "POST".equals(method) && path != null && QUERIES.stream().anyMatch(path::endsWith)
                ? PlanningStore.BoardWait.READ
                : PlanningStore.BoardWait.WRITE;
    }
}
