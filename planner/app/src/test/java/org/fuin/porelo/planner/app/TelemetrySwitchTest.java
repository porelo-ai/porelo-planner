package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** When the planner sends, when it is silent, and that no collector holds its stop up. */
class TelemetrySwitchTest {

    private static final Duration SHORT = Duration.ofMillis(50);

    /** Every line any logger wrote, so a library's own words are seen too. */
    private final List<ILoggingEvent> lines = new CopyOnWriteArrayList<>();

    private final AppenderBase<ILoggingEvent> kept =
            new AppenderBase<>() {
                @Override
                protected void append(final ILoggingEvent line) {
                    lines.add(line);
                }
            };

    @BeforeEach
    void listen() {
        kept.start();
        TelemetryRig.listening = kept;
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(kept);
    }

    @AfterEach
    void stopListening() {
        TelemetryRig.listening = null;
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(kept);
    }

    private static TelemetrySwitch rule(final TelemetrySwitch.Rule rule, final int port) {
        return new TelemetrySwitch(
                rule, URI.create("http://127.0.0.1:" + port), SHORT, Duration.ofSeconds(1));
    }

    private static int free() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private List<String> aboutTelemetry() {
        return lines.stream()
                .filter(line -> !line.getLoggerName().endsWith("Test"))
                .filter(
                        line ->
                                line.getLoggerName().contains("elemetry")
                                        || line.getLoggerName().contains("micrometer")
                                                && line.getLevel()
                                                        .isGreaterOrEqual(
                                                                ch.qos.logback.classic.Level.WARN))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void theEnvironmentSaysWhenAndWhereItIsSent() {
        // Harm: a person who switched the telemetry off is sent to a collector all the same, or
        // one named is not used.
        assertThat(address(Map.of())).isEqualTo("http://127.0.0.1:4318/v1/traces");
        assertThat(TelemetrySwitch.of(Map.of(), LimitFactors.DEFAULT).on())
                .as("with nothing said, not before a collector answers")
                .isFalse();
        final Map<String, String> named =
                Map.of(TelemetrySwitch.ENDPOINT, "https://collector.example:4318/otel/");
        assertThat(address(named)).isEqualTo("https://collector.example:4318/otel/v1/traces");
        assertThat(TelemetrySwitch.of(named, LimitFactors.DEFAULT).on()).as("named").isTrue();
        assertThat(
                        TelemetrySwitch.of(
                                        Map.of(TelemetrySwitch.DISABLED, "false"),
                                        LimitFactors.DEFAULT)
                                .on())
                .as("switched on")
                .isTrue();
        assertThat(
                        TelemetrySwitch.of(
                                        Map.of(
                                                TelemetrySwitch.DISABLED,
                                                "true",
                                                TelemetrySwitch.ENDPOINT,
                                                "http://127.0.0.1:4318"),
                                        LimitFactors.DEFAULT)
                                .on())
                .as("switched off with a collector named")
                .isFalse();
        for (final String none : List.of("no address", "ftp://h", "http://user:MARK@h:1", "x:")) {
            assertThat(
                            TelemetrySwitch.of(
                                            Map.of(TelemetrySwitch.ENDPOINT, none),
                                            LimitFactors.DEFAULT)
                                    .on())
                    .as("%s", none)
                    .isFalse();
        }
        assertThat(aboutTelemetry())
                .as("each said without repeating it")
                .hasSize(4)
                .allSatisfy(line -> assertThat(line).doesNotContain("MARK"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://MARK@127.0.0.1:%d",
                "http://user:MARK@127.0.0.1:%d",
                "http://127.0.0.1:%d?key=MARK",
                "http://127.0.0.1:%d?MARK",
                "http://127.0.0.1:%d#MARK",
                "http://127.0.0.1:0/MARK",
                "http://127.0.0.1:65536/MARK",
                "HTTP://127.0.0.1:%d/MARK"
            })
    @ExtendWith(OutputCaptureExtension.class)
    void anAddressThatMayHoldAKeyOrIsNoneIsUsedByNobodyAndNeverRepeated(
            final String address, final CapturedOutput printed) throws Exception {
        // Harm: a key in the address is sent, handed to an adapter or read in the log; or the
        // planner sends where its adapters refuse to, so their spans are missing.
        try (CollectorStandIn collector = CollectorStandIn.serve()) {
            final Map<String, String> settings =
                    Map.of(
                            TelemetrySwitch.ENDPOINT,
                            address.formatted(collector.address().getPort()));
            final TelemetrySwitch asked = TelemetrySwitch.of(settings, LimitFactors.DEFAULT);
            assertThat(asked.on()).as("sends").isFalse();
            try (TelemetryRig rig = TelemetryRig.with(asked)) {
                Traces.pass("a pass", () -> true);
                rig.measures().timer(TelemetryMeasures.POLL).record(1, TimeUnit.MILLISECONDS);
                rig.flush();
            }
            assertThat(collector.asked()).as("anything sent").isFalse();
            assertThat(CollectorRuleTest.found().collector(settings))
                    .as("what the adapters are handed")
                    .isNull();
        }
        assertThat(aboutTelemetry()).as("what it said").hasSize(1);
        assertThat(lines)
                .as("every line")
                .noneMatch(line -> line.getFormattedMessage().contains("MARK"));
        assertThat(printed.getAll())
                .as("what is printed")
                .contains(TelemetrySwitch.ENDPOINT)
                .doesNotContain("MARK");
    }

    private static String address(final Map<String, String> environment) {
        return TelemetrySwitch.of(environment, LimitFactors.DEFAULT)
                .address(TelemetrySwitch.Signal.TRACES);
    }

    @Test
    void withNothingSaidItIsSilentUntilACollectorComesUpAndThenSends() throws Exception {
        // Harm: a planner without a collector fills its log, or one started before its collector
        // is not traced until its next start.
        final int port = free();
        try (TelemetryRig rig = TelemetryRig.with(rule(TelemetrySwitch.Rule.ANSWERED, port))) {
            Traces.pass("before", () -> true);
            rig.flush();
            assertThat(aboutTelemetry()).as("what it said").isEmpty();
            try (CollectorStandIn collector = CollectorStandIn.at(port)) {
                for (int tries = 0; collector.spans("after").isEmpty() && tries < 500; tries++) {
                    Traces.pass("after", () -> true);
                    rig.flush();
                    Thread.sleep(10);
                }
                assertThat(collector.spans("after")).as("once it is up").isNotEmpty();
                assertThat(collector.spans("before")).as("nothing kept from before").isEmpty();
            }
        }
        assertThat(aboutTelemetry()).as("what it said").isEmpty();
    }

    @Test
    void aCallIsObservedOnceACollectorIsUpAndNotBeforeThroughTheSameFilter() throws Exception {
        // Harm: a planner started before its collector shows no call until its next start, or
        // every call pays for a collector that is not there.
        final int port = free();
        final TelemetrySwitch sending = rule(TelemetrySwitch.Rule.ANSWERED, port);
        try (TelemetryRig rig = TelemetryRig.with(sending)) {
            final List<String> observed = rig.observed();
            final String before = traceOfACall(rig);
            assertThat(before).as("its id before").matches("[0-9a-f]{32}");
            assertThat(observed).as("observed before").isEmpty();
            try (CollectorStandIn collector = CollectorStandIn.at(port)) {
                for (int tries = 0; !sending.on() && tries < 500; tries++) {
                    Thread.sleep(10);
                }
                final String after = traceOfACall(rig);
                rig.flush();
                assertThat(observed).as("observed after").containsExactly(TelemetryMeasures.CALL);
                assertThat(collector.spans("GET " + TelemetryExportTest.ROUTE))
                        .extracting(span -> TelemetryExportTest.hex(span.getTraceId()))
                        .as("the call after alone is sent, by the id of its lines")
                        .containsExactly(after)
                        .doesNotContain(before);
            }
        }
    }

    /** The trace id the lines of a task's call carry. */
    private static String traceOfACall(final TelemetryRig rig) throws Exception {
        final List<String> trace = new ArrayList<>();
        TelemetryExportTest.answered(
                rig,
                TelemetryExportTest.call(PlannerSocket.TASKS),
                (request, response) -> trace.add(String.valueOf(MDC.get(LogFile.TRACE_ID))));
        return trace.getFirst();
    }

    @Test
    void switchedOffItAsksNobodyAndSaysNothing() throws Exception {
        // Harm: a person who wants no telemetry finds connections or lines of it.
        try (CollectorStandIn collector = CollectorStandIn.serve()) {
            try (TelemetryRig rig =
                    TelemetryRig.with(
                            rule(TelemetrySwitch.Rule.OFF, collector.address().getPort()))) {
                Traces.pass("a pass", () -> true);
                rig.measures().timer(TelemetryMeasures.POLL).record(1, TimeUnit.MILLISECONDS);
                rig.flush();
                LoggerFactory.getLogger(TelemetrySwitchTest.class).info("a line heard");
            }
            assertThat(lines)
                    .as("the test hears lines")
                    .anyMatch(l -> l.getMessage().equals("a line heard"));
            assertThat(collector.asked()).as("anything sent").isFalse();
        }
        assertThat(aboutTelemetry()).as("what it said").isEmpty();
    }

    @Test
    void switchedOnWithoutACollectorItSaysSoOnceAndGoesOn() throws Exception {
        // Harm: a person who switched it on never learns that nothing takes it, or each minute.
        try (TelemetryRig rig =
                TelemetryRig.sendingTo(
                        URI.create("http://127.0.0.1:" + free()),
                        "management.otlp.metrics.export.step=200ms")) {
            for (int i = 0; i < 5; i++) {
                assertThat(Traces.<Boolean>pass("a pass", () -> true)).isTrue();
                rig.measures().timer(TelemetryMeasures.POLL).record(1, TimeUnit.MILLISECONDS);
                rig.flush();
                Thread.sleep(200);
            }
        }
        assertThat(aboutTelemetry()).as("one line for the whole start").hasSize(1);
    }

    @Test
    void aCollectorThatNeverAnswersHoldsNoStopUpAndIsSilent() throws Exception {
        // Harm: the planner's stop waits for a collector that hangs, so a restart takes seconds.
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            final List<Socket> held = new ArrayList<>();
            Thread.ofVirtual()
                    .start(
                            () -> {
                                try {
                                    while (true) {
                                        final Socket taken = silent.accept();
                                        synchronized (held) {
                                            held.add(taken);
                                        }
                                    }
                                } catch (final java.io.IOException closed) {
                                    // The test ended.
                                }
                            });
            final TelemetryRig rig =
                    TelemetryRig.sendingTo(
                            URI.create("http://127.0.0.1:" + silent.getLocalPort()),
                            "management.otlp.metrics.export.step=200ms");
            Traces.pass("a pass", () -> true);
            LoggerFactory.getLogger(TelemetrySwitchTest.class).info("a line");
            rig.measures().timer(TelemetryMeasures.POLL).record(1, TimeUnit.MILLISECONDS);
            // More than one publish step, one of them still waiting for its answer.
            Thread.sleep(700);
            final long before = System.nanoTime();
            rig.close();
            assertThat(Duration.ofNanos(System.nanoTime() - before))
                    .as("the stop")
                    .isLessThan(Duration.ofSeconds(1));
            synchronized (held) {
                assertThat(held).as("the collector was asked").isNotEmpty();
            }
        }
        assertThat(aboutTelemetry())
                .as("lines of a library's")
                .allMatch(l -> l.contains("does not take"));
    }
}
