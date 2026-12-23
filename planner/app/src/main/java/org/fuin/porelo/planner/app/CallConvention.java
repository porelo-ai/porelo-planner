package org.fuin.porelo.planner.app;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationConvention;

/**
 * What is said of a call to the planner: its method, its route's template, its status and how it
 * ended, and nothing Spring's own convention adds, such as its address.
 */
final class CallConvention implements ServerRequestObservationConvention {

    private static final String OK = "ok";

    private static final int REFUSED = 400;

    private static final int FAILED = 500;

    /**
     * How the call ended, kept with the observation.
     *
     * @param name the name it was refused by, or null for none
     * @param thrown whether it threw, so its status is not the one it is answered with
     */
    record Ended(@Nullable String name, boolean thrown) {}

    @Override
    public String getName() {
        return TelemetryMeasures.CALL;
    }

    @Override
    public String getContextualName(final ServerRequestObservationContext context) {
        final HttpServletRequest request = Objects.requireNonNull(context.getCarrier(), "the call");
        return CallRoute.method(request) + " " + CallRoute.of(request);
    }

    @Override
    public KeyValues getLowCardinalityKeyValues(final ServerRequestObservationContext context) {
        final HttpServletRequest request = Objects.requireNonNull(context.getCarrier(), "the call");
        final @Nullable Ended ended = context.get(Ended.class);
        final HttpServletResponse answer = context.getResponse();
        final int status =
                answer == null || ended != null && ended.thrown() && !answer.isCommitted()
                        ? FAILED
                        : answer.getStatus();
        final KeyValues said =
                KeyValues.of(
                        KeyValue.of(TelemetryKeys.METHOD, CallRoute.method(request)),
                        KeyValue.of(TelemetryKeys.ROUTE, CallRoute.of(request)),
                        KeyValue.of(TelemetryKeys.STATUS, Integer.toString(status)));
        if (status < REFUSED) {
            return said.and(KeyValue.of(TelemetryKeys.OUTCOME, OK));
        }
        // A refusal without a name is told by its status, as the conventions name an error.
        final String name =
                ended == null || ended.name() == null ? Integer.toString(status) : ended.name();
        return said.and(
                KeyValue.of(TelemetryKeys.OUTCOME, name), KeyValue.of(TelemetryKeys.ERROR, name));
    }
}
