package org.fuin.porelo.planner.app;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.Nullable;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Observes each call around everything else, the access check too, so a refused call has its span
 * and its duration. Spring's own filter is not used: it holds an event stream's span open for as
 * long as the stream is, where this one ends it once the stream is open.
 */
final class CallSpans implements Filter {

    private static final int FAILED = 500;

    private static final CallConvention CONVENTION = new CallConvention();

    private final ObservationRegistry observations;

    /**
     * Makes the filter.
     *
     * @param observations what takes the observations
     */
    CallSpans(final ObservationRegistry observations) {
        this.observations = observations;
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
