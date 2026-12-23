package org.fuin.porelo.planner.app;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.registry.otlp.ExemplarContextProvider;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import io.micrometer.tracing.otel.bridge.Slf4JEventListener;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.Ordered;

/**
 * What the planner traces with: Spring Boot's own support, with the parts of it that send replaced
 * by ones that send by the planner's switch and by the one list of keys and measures. No part is
 * closed by Spring, whose close waits seconds for a collector that does not answer; {@link
 * Telemetry} ends them all.
 */
@Configuration(proxyBeanMethods = false)
@ImportRuntimeHints(TelemetryHints.class)
class TelemetryConfiguration {

    /** How long one sending may take, before the factor {@code services}. */
    private static final Duration SENDING = Duration.ofSeconds(5);

    /** The most spans or lines that wait to be sent; the ones beyond are dropped. */
    private static final int MOST_WAITING = 2048;

    @Bean
    TelemetrySwitch telemetrySwitch(final ObjectProvider<LimitFactors> limits) {
        return TelemetrySwitch.of(
                System.getenv(), limits.getIfAvailable(() -> LimitFactors.DEFAULT));
    }

    /** Who sends: this planner, this version of it, this start of it. */
    @Bean
    Resource telemetryResource() {
        return Resource.getDefault().toBuilder()
                .put(AttributeKey.stringKey("service.name"), "porelo-planner")
                .put(
                        AttributeKey.stringKey("service.version"),
                        PlannerBuild.read(getClass().getClassLoader(), PlannerBuild.RESOURCE)
                                .version())
                .put(AttributeKey.stringKey("service.instance.id"), UUID.randomUUID().toString())
                .build();
    }

    /** Records a span only while spans are sent; its ids are made in any case, for the log. */
    @Bean
    Sampler telemetrySampler(final TelemetrySwitch sending) {
        return new SwitchedSampler(sending);
    }

    @Bean(destroyMethod = "")
    SdkTracerProvider spanProvider(
            final Resource resource,
            final Sampler sampler,
            final TelemetrySwitch sending,
            final ObjectProvider<LimitFactors> limits) {
        final Duration within = within(limits);
        return SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(sampler)
                .addSpanProcessor(
                        BatchSpanProcessor.builder(
                                        new ListedSpans(
                                                OtlpHttpSpanExporter.builder()
                                                        .setEndpoint(
                                                                sending.address(
                                                                        TelemetrySwitch.Signal
                                                                                .TRACES))
                                                        .setTimeout(within)
                                                        .setConnectTimeout(within)
                                                        .setRetryPolicy(null)
                                                        .build(),
                                                sending))
                                .setMaxQueueSize(MOST_WAITING)
                                .setExporterTimeout(within)
                                .build())
                .build();
    }

    @Bean(destroyMethod = "")
    SdkLoggerProvider lineProvider(
            final Resource resource,
            final TelemetrySwitch sending,
            final ObjectProvider<LimitFactors> limits) {
        final Duration within = within(limits);
        return SdkLoggerProvider.builder()
                .setResource(resource)
                .addLogRecordProcessor(
                        BatchLogRecordProcessor.builder(
                                        new ListedLogs(
                                                OtlpHttpLogRecordExporter.builder()
                                                        .setEndpoint(
                                                                sending.address(
                                                                        TelemetrySwitch.Signal
                                                                                .LOGS))
                                                        .setTimeout(within)
                                                        .setConnectTimeout(within)
                                                        .setRetryPolicy(null)
                                                        .build(),
                                                sending))
                                .setMaxQueueSize(MOST_WAITING)
                                .setExporterTimeout(within)
                                .build())
                .build();
    }

    private static Duration within(final ObjectProvider<LimitFactors> limits) {
        return limits.getIfAvailable(() -> LimitFactors.DEFAULT).services(SENDING);
    }

    @Bean(destroyMethod = "")
    OpenTelemetrySdk telemetrySdk(final SdkTracerProvider spans, final SdkLoggerProvider lines) {
        return OpenTelemetrySdk.builder()
                .setTracerProvider(spans)
                .setLoggerProvider(lines)
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                .build();
    }

    @Bean
    TelemetryMeasures telemetryMeasures() {
        return new TelemetryMeasures();
    }

    @Bean
    SentMeasures sentMeasures(
            final TelemetrySwitch sending, final ObjectProvider<LimitFactors> limits) {
        return new SentMeasures(sending, within(limits));
    }

    @Bean(destroyMethod = "")
    OtlpMeterRegistry measures(
            final TelemetrySwitch sending,
            final SentMeasures sender,
            final Resource resource,
            final ObjectProvider<ExemplarContextProvider> examples,
            @Value("${management.otlp.metrics.export.base-time-unit:milliseconds}")
                    final TimeUnit unit,
            @Value("${management.otlp.metrics.export.step:1m}") final Duration every) {
        final OtlpMeterRegistry.Builder registry =
                OtlpMeterRegistry.builder(
                                new MeasureExport(
                                        sending.address(TelemetrySwitch.Signal.METRICS),
                                        every,
                                        unit,
                                        resource))
                        .clock(Clock.SYSTEM)
                        .metricsSender(sender);
        examples.ifAvailable(registry::exemplarContextProvider);
        return registry.build();
    }

    @Bean
    Propagator socketPropagator(
            final io.opentelemetry.api.trace.Tracer otel,
            final io.micrometer.tracing.Tracer tracer) {
        return new SocketPropagator(otel, tracer);
    }

    /** Gives every log line the ids of the span it is written in. */
    @Bean
    Slf4JEventListener spanIdsInLines() {
        return new Slf4JEventListener(LogFile.TRACE_ID, LogFile.SPAN_ID);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    Telemetry telemetry(
            final TelemetrySwitch sending,
            final SdkTracerProvider spans,
            final SdkLoggerProvider lines,
            final MeterRegistry measures,
            final SentMeasures sender,
            final io.opentelemetry.api.trace.Tracer tracer) {
        return new Telemetry(
                sending, spans, lines, sender, new StepSpans(tracer, measures, sending::on));
    }

    /** Counts the commands held back in every open project's outbox. */
    @Bean
    SmartInitializingSingleton heldMeasure(
            final MeterRegistry measures, final ObjectProvider<TrackerProjects> projects) {
        return () ->
                projects.ifAvailable(
                        open ->
                                Gauge.builder(TelemetryMeasures.HELD, open, HeldCommands::of)
                                        .baseUnit("{command}")
                                        .register(measures));
    }

    /**
     * Observes each call, around the access check.
     *
     * @param observations what takes the observations
     * @param sending whether they are sent
     * @return its registration
     */
    @Bean
    FilterRegistrationBean<CallSpans> callSpans(
            final ObservationRegistry observations, final TelemetrySwitch sending) {
        final FilterRegistrationBean<CallSpans> registration =
                new FilterRegistrationBean<>(new CallSpans(observations, sending::on));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
