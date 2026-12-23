package org.fuin.porelo.planner.app;

import io.micrometer.tracing.Link;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.sdk.trace.IdGenerator;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Where a call's trace begins: a call over the person's socket goes on with the trace it names; one
 * over the tasks' socket begins a trace of its own that is only linked to the one it names, by its
 * two ids alone, since a task chooses what it sends. Neither socket's {@code baggage} is read.
 */
final class SocketPropagator implements Propagator {

    private static final String TRACE_PARENT = "traceparent";

    private final OtelPropagator goingOn;

    private final io.micrometer.tracing.Tracer tracer;

    /**
     * Makes the propagator.
     *
     * @param otel makes the spans that go on with a trace
     * @param tracer makes the spans that begin one
     */
    SocketPropagator(
            final io.opentelemetry.api.trace.Tracer otel,
            final io.micrometer.tracing.Tracer tracer) {
        this.goingOn =
                new OtelPropagator(
                        ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel);
        this.tracer = tracer;
    }

    @Override
    public List<String> fields() {
        return goingOn.fields();
    }

    @Override
    public <C> void inject(
            final TraceContext context, final @Nullable C carrier, final Setter<C> setter) {
        goingOn.inject(context, carrier, setter);
    }

    @Override
    public <C> Span.Builder extract(final @Nullable C carrier, final Getter<C> getter) {
        if (carrier instanceof HttpServletRequest request
                && PlannerSocket.of(request) == PlannerSocket.PLANNER) {
            return goingOn.extract(carrier, getter);
        }
        final Span.Builder own = tracer.spanBuilder().setNoParent();
        final @Nullable String named = carrier == null ? null : getter.get(carrier, TRACE_PARENT);
        if (named != null) {
            final SpanContext sent = read(named);
            if (sent.isValid()) {
                own.addLink(
                        new Link(
                                tracer.traceContextBuilder()
                                        .traceId(sent.getTraceId())
                                        .spanId(sent.getSpanId())
                                        .sampled(sent.isSampled())
                                        .build(),
                                Map.of()));
            }
        }
        return own;
    }

    /**
     * Answers where a call stands whose span is not sent: in the trace it names over the person's
     * socket and in one of its own otherwise, with a span id of its own.
     *
     * @param request the call
     * @return the context it is served in
     */
    static Context unsent(final HttpServletRequest request) {
        final @Nullable String named =
                PlannerSocket.of(request) == PlannerSocket.PLANNER
                        ? request.getHeader(TRACE_PARENT)
                        : null;
        final SpanContext sent = named == null ? SpanContext.getInvalid() : read(named);
        final IdGenerator ids = IdGenerator.random();
        return Context.root()
                .with(
                        io.opentelemetry.api.trace.Span.wrap(
                                SpanContext.create(
                                        sent.isValid() ? sent.getTraceId() : ids.generateTraceId(),
                                        ids.generateSpanId(),
                                        TraceFlags.getDefault(),
                                        TraceState.getDefault())));
    }

    private static SpanContext read(final String named) {
        return io.opentelemetry.api.trace.Span.fromContext(
                        W3CTraceContextPropagator.getInstance()
                                .extract(Context.root(), named, new OnlyParent()))
                .getSpanContext();
    }

    /** Hands the one header on and no other. */
    private static final class OnlyParent implements TextMapGetter<String> {

        @Override
        public Iterable<String> keys(final String carrier) {
            return List.of(TRACE_PARENT);
        }

        @Override
        public @Nullable String get(final @Nullable String carrier, final String key) {
            return TRACE_PARENT.equals(key) ? carrier : null;
        }
    }
}
