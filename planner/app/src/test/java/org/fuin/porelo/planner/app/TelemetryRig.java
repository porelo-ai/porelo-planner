package org.fuin.porelo.planner.app;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** The planner's own telemetry as Spring wires it, without the rest of the planner. */
final class TelemetryRig implements AutoCloseable {

    private final ConfigurableApplicationContext context;

    /** The telemetry alone, with the settings the planner ships. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(TelemetryConfiguration.class)
    static class Alone {}

    /** Hears every line from the start on; the start itself takes every other listener off. */
    static volatile ch.qos.logback.core.@org.jspecify.annotations.Nullable Appender<
                    ch.qos.logback.classic.spi.ILoggingEvent>
            listening;

    private TelemetryRig(final TelemetrySwitch sending, final String... settings) {
        context =
                new SpringApplicationBuilder(Alone.class)
                        .web(WebApplicationType.NONE)
                        .properties("spring.main.allow-bean-definition-overriding=true")
                        .properties(settings)
                        .initializers(
                                (org.springframework.context.support.GenericApplicationContext
                                                of) -> {
                                    final var hears = listening;
                                    if (hears != null) {
                                        // The start's reset stopped it and took its context.
                                        final var root =
                                                (ch.qos.logback.classic.Logger)
                                                        org.slf4j.LoggerFactory.getLogger("ROOT");
                                        hears.setContext(root.getLoggerContext());
                                        hears.start();
                                        root.addAppender(hears);
                                    }
                                    of.addBeanFactoryPostProcessor(
                                            factory -> {
                                                final var registry =
                                                        (org.springframework.beans.factory.support
                                                                        .DefaultListableBeanFactory)
                                                                factory;
                                                registry.registerBeanDefinition(
                                                        "telemetrySwitch",
                                                        new org.springframework.beans.factory
                                                                .support.RootBeanDefinition(
                                                                TelemetrySwitch.class,
                                                                () -> sending));
                                            });
                                })
                        .run();
    }

    /** Sends to a collector from the start. */
    static TelemetryRig sendingTo(final URI collector, final String... settings) {
        return new TelemetryRig(
                new TelemetrySwitch(
                        TelemetrySwitch.Rule.ON,
                        collector,
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(1)),
                settings);
    }

    static TelemetryRig with(final TelemetrySwitch sending) {
        return new TelemetryRig(sending);
    }

    ObservationRegistry observations() {
        return context.getBean(ObservationRegistry.class);
    }

    /** The filter the planner puts around its calls. */
    CallSpans calls() {
        return (CallSpans)
                Objects.requireNonNull(
                        context.getBean("callSpans", FilterRegistrationBean.class).getFilter());
    }

    /** The names of the observations begun from now on. */
    List<String> observed() {
        final List<String> observed = new CopyOnWriteArrayList<>();
        observations()
                .observationConfig()
                .observationHandler(
                        new ObservationHandler<Observation.Context>() {
                            @Override
                            public void onStart(final Observation.Context context) {
                                observed.add(context.getName());
                            }

                            @Override
                            public boolean supportsContext(final Observation.Context context) {
                                return true;
                            }
                        });
        return observed;
    }

    MeterRegistry measures() {
        return context.getBean(MeterRegistry.class);
    }

    io.opentelemetry.api.trace.Tracer tracer() {
        return context.getBean(io.opentelemetry.api.trace.Tracer.class);
    }

    /** Sends the spans and lines made so far; the measures leave at the close. */
    void flush() {
        context.getBean(SdkTracerProvider.class).forceFlush().join(10, TimeUnit.SECONDS);
        context.getBean(SdkLoggerProvider.class).forceFlush().join(10, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        context.close();
    }
}
