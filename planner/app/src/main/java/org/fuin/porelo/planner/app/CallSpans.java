package org.fuin.porelo.planner.app;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.Scope;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Observes each call around everything else, the access check too, so a refused call has its span
 * and its duration. Spring's own filter is not used: it holds an event stream's span open for as
 * long as the stream is, where this one ends it once the stream is open.
 *
 * <p>While nothing is sent a call is given its trace and span id alone, for its log lines: an
 * observation nobody takes costs every call time.
 */
final class CallSpans implements Filter {

    private static final int FAILED = 500;

    private static final CallConvention CONVENTION = new CallConvention();

    private final ObservationRegistry observations;

    private final BooleanSupplier sending;

    /**
     * Makes the filter.
     *
     * @param observations what takes the observations
     * @param sending whether what is observed is sent
     */
    CallSpans(final ObservationRegistry observations, final BooleanSupplier sending) {
        this.observations = observations;
        this.sending = sending;
    }

    @Override
    public void doFilter(
            final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest call)
                || !(response instanceof HttpServletResponse answer)
                || request.getDispatcherType() != DispatcherType.REQUEST) {
            chain.doFilter(request, response);
            return;
        }
        if (!sending.getAsBoolean()) {
            try (Scope named = SocketPropagator.unsent(call).makeCurrent()) {
                chain.doFilter(request, response);
            }
            return;
        }
        final ServerRequestObservationContext context =
                new ServerRequestObservationContext(call, answer);
        final Observation observed =
                Observation.createNotStarted(CONVENTION, () -> context, observations).start();
        CallOutcome.taken();
        boolean thrown = true;
        try (Observation.Scope scope = observed.openScope()) {
            chain.doFilter(request, response);
            thrown = false;
        } catch (final IOException | ServletException | RuntimeException | Error failed) {
            CallOutcome.refused(failed.getClass().getSimpleName());
            observed.error(failed);
            throw failed;
        } finally {
            final @Nullable String refused = CallOutcome.taken();
            context.put(CallConvention.Ended.class, new CallConvention.Ended(refused, thrown));
            if (!thrown && answer.getStatus() >= FAILED) {
                // A fault that was answered: the span is marked failed, by its name alone.
                observed.error(new IllegalStateException("answered as failed"));
            }
            observed.stop();
        }
    }
}
