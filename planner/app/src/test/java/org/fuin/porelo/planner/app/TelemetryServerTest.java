package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The spans of calls made over the planner's two sockets, through its server. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.main.allow-bean-definition-overriding=true")
// Closed with this class: kept for later ones, it would go on sending to a collector that is gone,
// and its warning would stand among their lines.
@DirtiesContext
class TelemetryServerTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static final PlannerClient.Header PARENT =
            new PlannerClient.Header("traceparent", "00-" + TRACE + "-00f067aa0ba902b7-01");

    private static final Path RUNTIME = create();

    private static final CollectorStandIn COLLECTOR = collector();

    /** Sends to the stand-in in place of what the environment says. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Sending {

        @Bean
        @Primary
        TelemetrySwitch telemetrySwitch() {
            return new TelemetrySwitch(
                    TelemetrySwitch.Rule.ON,
                    COLLECTOR.address(),
                    Duration.ofSeconds(60),
                    Duration.ofSeconds(1));
        }
    }

    @Autowired private SdkTracerProvider spans;

    @Autowired private MeterRegistry measures;

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static CollectorStandIn collector() {
        try {
            return CollectorStandIn.serve();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void runtimeDirectory(final DynamicPropertyRegistry registry) {
        registry.add("planner.runtime-directory", RUNTIME::toString);
        registry.add("planner.log.base", RUNTIME::toString);
    }

    @AfterAll
    static void end() throws IOException {
        COLLECTOR.close();
        RuntimeDirectories.delete(RUNTIME);
    }

    private List<Span> served(final String name) {
        // The answer reaches the caller before the call's span has ended.
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            spans.forceFlush().join(10, TimeUnit.SECONDS);
        } while (COLLECTOR.spans(name).isEmpty() && System.nanoTime() < end);
        return COLLECTOR.spans(name);
    }

    private static String hex(final com.google.protobuf.ByteString id) {
        return HexFormat.of().formatHex(id.toByteArray());
    }

    @Test
    void aCallOverThePersonsSocketGoesOnWithItsTrace() throws Exception {
        // Harm: what the window did and what the planner did for it stand in two traces.
        assertThat(Sockets.person(RUNTIME, "GET", "/health", null, null, PARENT).status())
                .isEqualTo(200);

        assertThat(served("GET /health"))
                .singleElement()
                .satisfies(span -> assertThat(hex(span.getTraceId())).isEqualTo(TRACE));
    }

    @Test
    void aCallOverTheTasksSocketIsOnlyLinkedToTheTraceItNames() throws Exception {
        // Harm: a task writes itself into a person's trace.
        assertThat(Sockets.tasks(RUNTIME, "GET", "/run", null, null, PARENT).status())
                .isEqualTo(200);

        assertThat(served("GET /run"))
                .singleElement()
                .satisfies(
                        span -> {
                            assertThat(hex(span.getTraceId())).isNotEqualTo(TRACE);
                            assertThat(span.getLinksList())
                                    .singleElement()
                                    .satisfies(
                                            link ->
                                                    assertThat(hex(link.getTraceId()))
                                                            .isEqualTo(TRACE));
                        });
    }

    private static String said(final Span span, final String key) {
        return span.getAttributesList().stream()
                .filter(a -> a.getKey().equals(key))
                .map(a -> a.getValue().getStringValue())
                .findFirst()
                .orElse("");
    }

    @Test
    void aCallTheAccessCheckRefusesHasASpanAndADuration() throws Exception {
        // Harm: whoever tries the planner's doors, and what a refusal costs, is seen nowhere.
        final String trace = "4bf92f3577b34da6a3ce929d0e0e4737";
        final int status =
                Sockets.tasks(
                                RUNTIME,
                                "GET",
                                "/projects/alpha/stories",
                                null,
                                null,
                                new PlannerClient.Header(
                                        "traceparent", "00-" + trace + "-00f067aa0ba902b7-01"))
                        .status();
        assertThat(status).as("the call is refused").isEqualTo(401);

        List<Span> refused = List.of();
        Timer took = null;
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((refused.isEmpty() || took == null) && System.nanoTime() < end) {
            spans.forceFlush().join(10, TimeUnit.SECONDS);
            refused =
                    COLLECTOR.spans().stream()
                            .filter(
                                    span ->
                                            span.getLinksList().stream()
                                                    .anyMatch(
                                                            link ->
                                                                    hex(link.getTraceId())
                                                                            .equals(trace)))
                            .toList();
            took =
                    measures.find(TelemetryMeasures.CALL)
                            .tag(TelemetryKeys.STATUS, Integer.toString(status))
                            .timer();
        }
        assertThat(refused)
                .as("its span")
                .singleElement()
                .satisfies(
                        span -> {
                            assertThat(said(span, TelemetryKeys.STATUS)).isEqualTo("401");
                            assertThat(said(span, TelemetryKeys.OUTCOME)).isNotEmpty();
                        });
        assertThat(took).as("its duration").isNotNull();
        assertThat(took.getId().getTag(TelemetryKeys.OUTCOME))
                .as("the outcome it is counted under")
                .isEqualTo(said(refused.getFirst(), TelemetryKeys.OUTCOME));
    }
}
