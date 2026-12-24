package org.fuin.porelo.planner.app;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;

/** Makes a span of each step of the planner's work, and the measure of those that have one. */
final class StepSpans implements Traces.Tracer {

    private static final String OK = "ok";

    /** What stands for a fact no step said, so a measure's series all have the same labels. */
    private static final String UNKNOWN = "unknown";

    private static final String SYSTEM = "porelo";

    private final Tracer tracer;

    private final MeterRegistry measures;

    private final BooleanSupplier sending;

    /**
     * Makes the tracer.
     *
     * @param tracer makes the spans
     * @param measures takes the durations
     * @param sending whether what is traced is sent
     */
    StepSpans(final Tracer tracer, final MeterRegistry measures, final BooleanSupplier sending) {
        this.tracer = tracer;
        this.measures = measures;
        this.sending = sending;
    }

    @Override
    public Traces.Step begin(final Traces.Kind kind, final String name, final boolean alone) {
        final Context under = alone ? Context.root() : Context.current();
        if (kind == Traces.Kind.PART && !Span.fromContext(under).getSpanContext().isValid()) {
            return Traces.none();
        }
        final Span span =
                tracer.spanBuilder(name).setParent(under).setSpanKind(side(kind)).startSpan();
        return new Under(kind, span, under.with(span).makeCurrent());
    }

    private static SpanKind side(final Traces.Kind kind) {
        return switch (kind) {
            case ADAPTER, PORELOD, GIT, TOKEN -> SpanKind.CLIENT;
            default -> SpanKind.INTERNAL;
        };
    }

    @Override
    public void took(final String name, final long nanos) {
        final Context under = Context.current();
        if (Span.fromContext(under).getSpanContext().isValid()) {
            final Instant now = Instant.now();
            tracer.spanBuilder(name)
                    .setParent(under)
                    .setStartTimestamp(now.minusNanos(nanos))
                    .setAttribute(Traces.Fact.PART.key(), name)
                    .startSpan()
                    .end(now);
        }
    }

    @Override
    public @Nullable Object here() {
        final SpanContext here = Span.current().getSpanContext();
        return here.isValid() ? here : null;
    }

    @Override
    public @Nullable Object waiting() {
        final Span here = Span.current();
        return here.isRecording() ? here : null;
    }

    @Override
    public void waits(final Object waiting, final Object place) {
        if (waiting instanceof Span from) {
            link(from, place);
        }
    }

    private static void link(final Span from, final @Nullable Object place) {
        if (place instanceof SpanContext to
                && !to.getSpanId().equals(from.getSpanContext().getSpanId())) {
            from.addLink(to);
        }
    }

    @Override
    public Runnable carrying(final Runnable task) {
        final Context under = Context.current();
        return under == Context.root() ? task : under.wrap(task);
    }

    @Override
    public Map<String, String> environment() {
        final SpanContext here = Span.current().getSpanContext();
        return here.isValid() && sending.getAsBoolean()
                ? Map.of(
                        "TRACEPARENT",
                        "00-"
                                + here.getTraceId()
                                + "-"
                                + here.getSpanId()
                                + "-"
                                + here.getTraceFlags().asHex())
                : Map.of();
    }

    /** A step with its span, current on the thread that began it. */
    private final class Under implements Traces.Step {

        private final Traces.Kind kind;

        private final Span span;

        private final Scope scope;

        private final long began = System.nanoTime();

        /** What was said, for the measure's labels. */
        private final Map<Traces.Fact, String> said = new EnumMap<>(Traces.Fact.class);

        private @Nullable String failure;

        Under(final Traces.Kind kind, final Span span, final Scope scope) {
            this.kind = kind;
            this.span = span;
            this.scope = scope;
            if (kind == Traces.Kind.ADAPTER || kind == Traces.Kind.PORELOD) {
                span.setAttribute(TelemetryKeys.SYSTEM, SYSTEM);
            }
        }

        @Override
        public void says(final Traces.Fact fact, final String value) {
            said.put(fact, value);
            span.setAttribute(fact.key(), value);
        }

        @Override
        public void says(final Traces.Fact fact, final long value) {
            span.setAttribute(fact.key(), value);
        }

        @Override
        public void failed(final String name) {
            if (failure == null) {
                failure = name;
                span.setAttribute(TelemetryKeys.ERROR, name);
                span.setStatus(StatusCode.ERROR);
            }
        }

        @Override
        public void linked(final @Nullable Object place) {
            link(span, place);
        }

        @Override
        public void close() {
            if (kind == Traces.Kind.ADAPTER
                    || kind == Traces.Kind.PORELOD
                    || kind == Traces.Kind.SAVE) {
                says(Traces.Fact.OUTCOME, failure == null ? OK : failure);
            }
            // Before the span is left, so the measure's example names it.
            measured(Duration.ofNanos(System.nanoTime() - began));
            scope.close();
            span.end();
        }

        private void measured(final Duration took) {
            switch (kind) {
                case ADAPTER -> {
                    // The adapter's own description reads nothing of a tracker.
                    if (said.containsKey(Traces.Fact.VIEW)) {
                        timer(TelemetryMeasures.ADAPTER, Traces.Fact.VIEW, Traces.Fact.OUTCOME)
                                .record(took);
                    }
                }
                case POLL -> timer(TelemetryMeasures.POLL, Traces.Fact.BRANCH).record(took);
                case SAVE -> timer(TelemetryMeasures.SAVE, Traces.Fact.OUTCOME).record(took);
                case WHOLE_READ ->
                        Counter.builder(TelemetryMeasures.WHOLE_READ)
                                .baseUnit("{read}")
                                .tag(Traces.Fact.REASON.key(), value(Traces.Fact.REASON))
                                .register(measures)
                                .increment();
                default -> {}
            }
        }

        private Timer timer(final String name, final Traces.Fact... labels) {
            final Timer.Builder timer = Timer.builder(name);
            for (final Traces.Fact label : labels) {
                timer.tag(label.key(), value(label));
            }
            return timer.register(measures);
        }

        private String value(final Traces.Fact fact) {
            return said.getOrDefault(fact, UNKNOWN);
        }
    }
}
