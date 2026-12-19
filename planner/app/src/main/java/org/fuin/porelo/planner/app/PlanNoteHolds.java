package org.fuin.porelo.planner.app;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/**
 * Holds the reads of the tracker back from a project's running plan while a call that can save
 * writes to the project, so a read that finds the call's save before the call notes it never tells
 * the call's moves as made outside the planner; the held read is told once the call ends. The call
 * waits for none of it.
 */
public final class PlanNoteHolds implements Filter {

    private static final String PROJECTS = "/projects/";

    private final Projects projects;

    /**
     * Makes the filter.
     *
     * @param projects the planned projects
     */
    PlanNoteHolds(final Projects projects) {
        this.projects = projects;
    }

    @Override
    public void doFilter(
            final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        final @Nullable Runnable close =
                request instanceof HttpServletRequest http
                                && BoardWaits.of(http) == PlanningStore.BoardWait.WRITE
                        ? open(project(http))
                        : null;
        try {
            chain.doFilter(request, response);
        } finally {
            if (close != null) {
                close.run();
            }
        }
    }

    /** Opens the write in the plans of a project whose work is open, or nothing for any other. */
    private @Nullable Runnable open(final @Nullable String project) {
        return project == null ? null : projects.writing(project);
    }

    /** The project a call's path names, or null for a path outside the projects. */
    private static @Nullable String project(final HttpServletRequest request) {
        final String uri = request.getRequestURI();
        final String context = request.getContextPath();
        final String path =
                uri == null
                        ? ""
                        : context != null && uri.startsWith(context)
                                ? uri.substring(context.length())
                                : uri;
        if (!path.startsWith(PROJECTS)) {
            return null;
        }
        final int end = path.indexOf('/', PROJECTS.length());
        final String name =
                end < 0
                        ? path.substring(PROJECTS.length())
                        : path.substring(PROJECTS.length(), end);
        return name.isEmpty() ? null : name;
    }
}
