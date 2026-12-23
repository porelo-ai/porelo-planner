package org.fuin.porelo.planner.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;

/**
 * What the planner traces with, from its start to its stop. Its stop sends what is left within
 * {@link #FLUSH} and leaves the rest: the SDK's own shutdown waits seconds for a collector that
 * does not answer, so nothing calls it.
 */
final class Telemetry implements AutoCloseable, ApplicationListener<ContextClosedEvent>, Ordered {

    /** How long the planner's stop waits for what is left to be sent. */
    static final Duration FLUSH = Duration.ofMillis(500);

    private final TelemetrySwitch sending;

    private final SdkTracerProvider spans;

    private final SdkLoggerProvider logs;

    private final SentMeasures measures;

    private final StepSpans steps;

    private @Nullable TemplateAppender appender;

    /**
     * Makes it, tracing nothing yet.
     *
     * @param sending whether what is traced is sent
     * @param spans makes the spans
     * @param logs takes the log lines
     * @param measures sends the measures
     * @param steps makes the spans of the planner's own steps
     */
    Telemetry(
            final TelemetrySwitch sending,
            final SdkTracerProvider spans,
            final SdkLoggerProvider logs,
            final SentMeasures measures,
            final StepSpans steps) {
        this.sending = sending;
        this.spans = spans;
        this.logs = logs;
        this.measures = measures;
        this.steps = steps;
    }

    /** Traces from now on. */
    synchronized void start() {
        Traces.tracedBy(steps);
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            final TemplateAppender lines = new TemplateAppender(logs, sending);
            lines.setContext(context);
            lines.setName("planner-telemetry");
            lines.start();
            context.getLogger(LogFile.LOGGER).addAppender(lines);
            appender = lines;
        }
        sending.start();
    }

    /** Has the last measures sent without a wait for their answer, before Spring sends them. */
    @Override
    public void onApplicationEvent(final ContextClosedEvent stop) {
        sending.stopping().complete(null);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** Sends what is left, for at most {@link #FLUSH}, and traces no more. */
    @Override
    public synchronized void close() {
        Traces.untraced(steps);
        final @Nullable TemplateAppender lines = appender;
        if (lines != null) {
            final Logger logger = (Logger) LoggerFactory.getLogger(LogFile.LOGGER);
            logger.detachAppender(lines);
            lines.stop();
            appender = null;
        }
        final CountDownLatch left = new CountDownLatch(3);
        spans.forceFlush().whenComplete(left::countDown);
        logs.forceFlush().whenComplete(left::countDown);
        // The registry sent its last ones as the stop began.
        measures.last().whenComplete((none, lost) -> left.countDown());
        try {
            left.await(FLUSH.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            sending.close();
        }
    }
}
