package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.web.servlet.HandlerMapping;

/**
 * What a call is named by wherever it is told: its method and its route's template, never a path.
 */
final class CallRoute {

    /** What stands for a call no route answers, or a method none has. */
    static final String NONE = "unknown";

    private static final Set<String> METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS");

    private CallRoute() {}

    /**
     * Answers the call's method.
     *
     * @param request the call
     * @return the method, or {@value #NONE} for one no route has
     */
    static String method(final HttpServletRequest request) {
        final String method = request.getMethod();
        return METHODS.contains(method) ? method : NONE;
    }

    /**
     * Answers the template of the route that answered the call.
     *
     * @param request the call, answered
     * @return the template, or {@value #NONE} when none did
     */
    static String of(final HttpServletRequest request) {
        final Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        // The catch-all of the static resources matches what no operation answers.
        return route == null || "/**".equals(route) ? NONE : route.toString();
    }
}
