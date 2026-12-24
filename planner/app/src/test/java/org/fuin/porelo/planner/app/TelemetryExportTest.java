package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.trace.v1.Span;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Traces;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/** What leaves the planner for its collector, and what never does. */
class TelemetryExportTest {

    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";

    private static final String PARENT = "b7ad6b7169203331";

    static final String ROUTE = "/projects/{project}/stories/{id}";

    static MockHttpServletRequest call(final PlannerSocket socket) {
        final MockHttpServletRequest call =
                new MockHttpServletRequest("GET", "/projects/alpha/stories/MARKPATH");
        call.setQueryString("q=MARKQUERY");
        call.setAttribute(PlannerSocket.ATTRIBUTE, socket);
        call.addHeader("traceparent", "00-" + TRACE + "-" + PARENT + "-01");
        call.addHeader("tracestate", "m=MARKSTATE");
        call.addHeader("baggage", "k=MARKBAGGAGE");
        call.addHeader("Authorization", "Bearer MARKTOKEN");
        return call;
    }

    static void answered(
            final TelemetryRig rig, final MockHttpServletRequest call, final FilterChain chain)
            throws Exception {
        rig.calls()
                .doFilter(
                        call,
                        new MockHttpServletResponse(),
                        (request, response) -> {
                            request.setAttribute(
                                    HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, ROUTE);
                            chain.doFilter(request, response);
                        });
    }

    static String hex(final com.google.protobuf.ByteString id) {
        return java.util.HexFormat.of().formatHex(id.toByteArray());
    }

    private static Map<String, String> said(final Span span) {
        final Map<String, String> said = new HashMap<>();
        span.getAttributesList().forEach(a -> said.put(a.getKey(), a.getValue().getStringValue()));
        return said;
    }

    @Test
    void aCallOverThePersonsSocketGoesOnWithTheTraceItNames() throws Exception {
        // Harm: a window's click and the planner's call it made stand in two traces.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            answered(rig, call(PlannerSocket.PLANNER), (request, response) -> {});
            rig.flush();

            final Span span = collector.spans("GET " + ROUTE).getFirst();
            assertThat(hex(span.getTraceId())).as("the caller's trace").isEqualTo(TRACE);
            assertThat(hex(span.getParentSpanId())).as("the caller's span").isEqualTo(PARENT);
            assertThat(span.getKind()).as("its kind").isEqualTo(Span.SpanKind.SPAN_KIND_SERVER);
            assertThat(said(span))
                    .as("what is said of it")
                    .isEqualTo(
                            Map.of(
                                    "http.route", ROUTE,
                                    "http.request.method", "GET",
                                    "http.response.status_code", "200",
                                    "porelo.call.outcome", "ok"));
        }
    }

    @Test
    void aTasksCallBeginsATraceOfItsOwnAndOnlyLinksTheOneItNames() throws Exception {
        // Harm: a task hangs its calls into a person's trace, or leaves words of its choosing in
        // it.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            answered(rig, call(PlannerSocket.TASKS), (request, response) -> {});
            rig.flush();

            final Span span = collector.spans("GET " + ROUTE).getFirst();
            assertThat(hex(span.getTraceId())).as("a trace of its own").isNotEqualTo(TRACE);
            assertThat(span.getParentSpanId().isEmpty()).as("no parent").isTrue();
            final Span.Link link = span.getLinksList().getFirst();
            assertThat(hex(link.getTraceId())).as("the trace linked").isEqualTo(TRACE);
            assertThat(hex(link.getSpanId())).as("the span linked").isEqualTo(PARENT);
            assertThat(link.getTraceState()).as("the link's trace state").isEmpty();
            assertThat(link.getAttributesList()).as("the link's attributes").isEmpty();
            assertThat(collector.holds("MARK")).as("a word of the task's in any byte").isFalse();
        }
    }

    @Test
    void nothingOfARequestLeavesOverThePersonsSocketEither() throws Exception {
        // Harm: a title in a path, a query, a token or a caller's state lies in the collector.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            answered(rig, call(PlannerSocket.PLANNER), (request, response) -> {});
            rig.flush();
            assertThat(collector.spans()).as("the span came").isNotEmpty();
            assertThat(collector.holds("MARK")).as("a word of the call's in any byte").isFalse();
        }
    }

    @Test
    void aMalformedTraceBeginsATraceOfItsOwnAndRefusesNothing() throws Exception {
        // Harm: a call is refused, or its span lost, for a header no answer depends on.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            for (final PlannerSocket socket : PlannerSocket.values()) {
                final MockHttpServletRequest call = new MockHttpServletRequest("GET", "/x");
                call.setAttribute(PlannerSocket.ATTRIBUTE, socket);
                call.addHeader("traceparent", "00-" + "0".repeat(32) + "-MARK-01");
                answered(rig, call, (request, response) -> {});
            }
            rig.flush();
            assertThat(collector.spans("GET " + ROUTE))
                    .as("both calls' spans")
                    .hasSize(2)
                    .allSatisfy(
                            span -> {
                                assertThat(span.getParentSpanId().isEmpty()).isTrue();
                                assertThat(span.getLinksList()).isEmpty();
                            });
        }
    }

    @Test
    void aFailuresWordsAndALinksAttributesNeverLeave() throws Exception {
        // Harm: an exception's words, which may repeat a title or an address, lie in the collector.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            assertThatThrownBy(
                            () ->
                                    answered(
                                            rig,
                                            call(PlannerSocket.PLANNER),
                                            (request, response) -> {
                                                throw new IOException("MARKERROR");
                                            }))
                    .isInstanceOf(IOException.class);
            final var linked = rig.tracer().spanBuilder("linked").startSpan();
            linked.addLink(
                    linked.getSpanContext(),
                    io.opentelemetry.api.common.Attributes.of(
                            io.opentelemetry.api.common.AttributeKey.stringKey("http.route"),
                            "MARKLINK"));
            linked.recordException(new IOException("MARKEVENT"));
            linked.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "MARKSTATUS");
            linked.setAttribute("other.key", "MARKKEY");
            linked.end();
            rig.flush();

            final Span failed = collector.spans("GET " + ROUTE).getFirst();
            assertThat(failed.getStatus().getCode())
                    .as("the span is marked failed")
                    .isEqualTo(io.opentelemetry.proto.trace.v1.Status.StatusCode.STATUS_CODE_ERROR);
            assertThat(said(failed))
                    .as("and names its failure")
                    .containsEntry("error.type", "IOException")
                    .containsEntry("http.response.status_code", "500");
            assertThat(collector.spans("linked")).as("the second span came").hasSize(1);
            assertThat(collector.holds("MARK")).as("a word of a failure in any byte").isFalse();
        }
    }

    @Test
    void aTrackersFailureLeavesAsItsLinesTemplateAlone() throws Exception {
        // Harm: a tracker's words, which repeat an issue's title or an address, leave in a line.
        final String words = "MARKTITLE at https://host/owner/repo?x=MARK";
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final var log = LoggerFactory.getLogger(ChangesRegistry.class);
            Traces.pass(
                    "a pass",
                    () -> {
                        log.warn("Fetching project {} failed: {}", "alpha", words);
                        log.warn("It threw", new IllegalStateException(words));
                        return true;
                    });
            rig.flush();

            assertThat(collector.lines())
                    .extracting(line -> line.getBody().getStringValue())
                    .as("the lines")
                    .containsSubsequence("Fetching project {} failed: {}", "It threw");
            final Span pass = collector.spans("a pass").getFirst();
            final LogRecord line =
                    collector.lines().stream()
                            .filter(l -> l.getBody().getStringValue().startsWith("Fetching"))
                            .findFirst()
                            .orElseThrow();
            assertThat(line.getTraceId()).as("the line's trace").isEqualTo(pass.getTraceId());
            assertThat(line.getSpanId()).as("the line's span").isEqualTo(pass.getSpanId());
            assertThat(collector.holds("MARK")).as("the tracker's words in any byte").isFalse();
        }
    }

    @Test
    void everyLineOfASpanCarriesItsIdsAndNoneAfterIt() throws Exception {
        // Harm: a line of the log file cannot be found beside its span, or names a stranger's.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final String[] ids =
                    Traces.pass(
                            "outer",
                            () -> {
                                Traces.pass("inner", () -> true);
                                return new String[] {
                                    MDC.get(LogFile.TRACE_ID), MDC.get(LogFile.SPAN_ID)
                                };
                            });
            assertThat(MDC.get(LogFile.TRACE_ID)).as("after the span").isNull();
            rig.flush();
            final Span outer = collector.spans("outer").getFirst();
            assertThat(ids)
                    .as("the ids of the outer span, once the inner one ended")
                    .containsExactly(hex(outer.getTraceId()), hex(outer.getSpanId()));
        }
    }

    @Test
    void aCallIsNotObservedWhileNothingIsSentAndItsLinesHaveIdsAllTheSame() throws Exception {
        // Harm: every call of a planner without a collector is slower for what nobody takes, or
        // its lines in the log file belong to no trace.
        try (TelemetryRig rig =
                TelemetryRig.with(
                        new TelemetrySwitch(
                                TelemetrySwitch.Rule.OFF,
                                TelemetrySwitch.LOCAL,
                                Duration.ofSeconds(60),
                                Duration.ofSeconds(1)))) {
            final List<String> observed = rig.observed();
            final Map<PlannerSocket, String> traces = new EnumMap<>(PlannerSocket.class);
            final List<String> spans = new ArrayList<>();
            for (final PlannerSocket socket : PlannerSocket.values()) {
                answered(
                        rig,
                        call(socket),
                        (request, response) -> {
                            traces.put(socket, String.valueOf(MDC.get(LogFile.TRACE_ID)));
                            spans.add(String.valueOf(MDC.get(LogFile.SPAN_ID)));
                        });
                assertThat(MDC.get(LogFile.TRACE_ID)).as("after the call").isNull();
            }

            assertThat(traces.get(PlannerSocket.PLANNER)).as("the person's trace").isEqualTo(TRACE);
            assertThat(traces.get(PlannerSocket.TASKS))
                    .as("a task's own trace")
                    .matches("[0-9a-f]{32}")
                    .isNotEqualTo(TRACE);
            assertThat(spans)
                    .as("a span of each call's own")
                    .doesNotHaveDuplicates()
                    .doesNotContain(PARENT)
                    .allMatch(span -> span.matches("[0-9a-f]{16}"));
            assertThat(observed).as("observations").isEmpty();
        }
    }

    @Test
    void aDurationLeavesInSecondsInTheBucketsOfAll() throws Exception {
        // Harm: the dashboards, which read seconds, show a call a thousand times as long.
        try (CollectorStandIn collector = CollectorStandIn.serve()) {
            try (TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
                new PartMeasures(rig.measures())
                        .took(ROUTE, CallPhases.Part.BOARD, TimeUnit.MILLISECONDS.toNanos(1500));
            }
            final Metric part =
                    collector.measures().stream()
                            .filter(measure -> measure.getName().equals(TelemetryMeasures.PART))
                            .findFirst()
                            .orElseThrow();
            assertThat(part.getUnit()).as("the unit").isEqualTo("s");
            final var point = part.getHistogram().getDataPointsList().getFirst();
            assertThat(point.getSum()).as("one and a half seconds").isEqualTo(1.5);
            assertThat(point.getExplicitBoundsList())
                    .as("the buckets' bounds")
                    .containsExactly(
                            0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0,
                            7.5, 10.0, 30.0, 60.0, 300.0);
        }
    }

    @Test
    void aPollOfFortyOneSecondsIsNotShownAsOneOfTen() throws Exception {
        // Harm: a poll that takes most of a minute looks like one of ten seconds.
        try (CollectorStandIn collector = CollectorStandIn.serve()) {
            try (TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
                rig.measures().timer(TelemetryMeasures.POLL).record(41, TimeUnit.SECONDS);
            }
            final var point =
                    collector.measures().stream()
                            .filter(measure -> measure.getName().equals(TelemetryMeasures.POLL))
                            .findFirst()
                            .orElseThrow()
                            .getHistogram()
                            .getDataPointsList()
                            .stream()
                            .filter(each -> each.getSum() == 41)
                            .findFirst()
                            .orElseThrow();
            final int bucket = point.getBucketCountsList().indexOf(1L);
            assertThat(
                            point.getExplicitBoundsList()
                                    .subList(
                                            bucket - 1,
                                            Math.min(bucket + 1, point.getExplicitBoundsCount())))
                    .as("the bounds it falls between")
                    .containsExactly(30.0, 60.0);
        }
    }

    @Test
    void onlyWhatTheOneListNamesLeaves() throws Exception {
        // Harm: a key or measure the collector drops without a word, so a dashboard stays empty.
        try (CollectorStandIn collector = CollectorStandIn.serve()) {
            try (TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
                answered(
                        rig,
                        call(PlannerSocket.PLANNER),
                        (request, response) -> {
                            CallOutcome.refused("NoSuchIssue");
                            ((HttpServletResponse) response).setStatus(404);
                        });
                everyStep();
                new PartMeasures(rig.measures()).took(ROUTE, CallPhases.Part.LOCK, 1);
                io.micrometer.core.instrument.Gauge.builder(TelemetryMeasures.HELD, () -> 1)
                        .baseUnit("{command}")
                        .register(rig.measures());
                rig.measures().counter("not.listed").increment();
                rig.measures()
                        .timer(TelemetryMeasures.POLL, "other.key", "x")
                        .record(1, TimeUnit.MILLISECONDS);
                rig.flush();
            }
            assertThat(collector.keys())
                    .as("every key sent")
                    .isNotEmpty()
                    .isSubsetOf(lines("attribute-keys.txt"));
            final Map<String, String> listed = new HashMap<>();
            for (final String line : lines("metric-names.txt")) {
                listed.put(line.substring(0, line.indexOf(' ')), line);
            }
            assertThat(collector.measures())
                    .as("each measure by the list's name, unit and kind")
                    .allSatisfy(
                            measure ->
                                    assertThat(
                                                    measure.getName()
                                                            + " "
                                                            + measure.getUnit()
                                                            + " "
                                                            + kind(measure))
                                            .isEqualTo(listed.get(measure.getName())));
            assertThat(collector.measures())
                    .extracting(Metric::getName)
                    .as("every measure of the planner's")
                    .containsAll(TelemetryMeasures.LISTED);
        }
    }

    /** One step of each kind that has a measure or says something, one of them failing. */
    private static void everyStep() {
        Traces.poll(() -> Traces.polled(Traces.Branch.WHOLE));
        for (final Traces.Kind kind : Traces.Kind.values()) {
            Traces.during(
                    kind,
                    "a step",
                    step -> {
                        for (final Traces.Fact fact : Traces.Fact.values()) {
                            step.says(fact, "x");
                        }
                        step.failed(Failure.RateLimited.class.getSimpleName());
                        return true;
                    });
        }
    }

    private static String kind(final Metric measure) {
        return switch (measure.getDataCase()) {
            case HISTOGRAM -> "histogram";
            case SUM -> "counter";
            case GAUGE -> "gauge";
            default -> measure.getDataCase().name();
        };
    }

    private static Set<String> lines(final String list) throws IOException {
        try (InputStream in = TelemetryExportTest.class.getResourceAsStream("/telemetry/" + list)) {
            return Set.copyOf(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList());
        }
    }

    @Test
    void aPassBeginsATraceOfItsOwnWhateverRunsAroundIt() throws Exception {
        // Harm: a loop's pass hangs in the trace of the call that woke it, or all passes in one.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            answered(
                    rig,
                    call(PlannerSocket.PLANNER),
                    (request, response) -> {
                        for (int i = 0; i < 2; i++) {
                            Traces.pass(
                                    "a pass",
                                    () -> Traces.during(Traces.Kind.PORELOD, "asked", s -> true));
                        }
                    });
            rig.flush();
            final List<Span> passes = collector.spans("a pass");
            assertThat(passes)
                    .as("the two passes")
                    .hasSize(2)
                    .allSatisfy(
                            pass -> {
                                assertThat(hex(pass.getTraceId())).isNotEqualTo(TRACE);
                                assertThat(pass.getParentSpanId().isEmpty()).isTrue();
                            });
            assertThat(passes.get(0).getTraceId())
                    .as("each in a trace of its own")
                    .isNotEqualTo(passes.get(1).getTraceId());
            assertThat(collector.spans("asked"))
                    .extracting(Span::getParentSpanId)
                    .as("what each pass asked, under it")
                    .containsExactly(passes.get(0).getSpanId(), passes.get(1).getSpanId());
        }
    }

    @Test
    void whatACallWaitsForStandsUnderItAndASaveWrittenLaterIsOnlyLinked() throws Exception {
        // Harm: a call's own adapter calls are lost to another trace, or a save written later
        // hangs in a call that ended long before.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final SaveSteps saves = new SaveSteps();
            answered(
                    rig,
                    call(PlannerSocket.PLANNER),
                    (request, response) -> {
                        final Thread lane =
                                Thread.ofVirtual()
                                        .start(
                                                Traces.carrying(
                                                        () ->
                                                                Traces.during(
                                                                        Traces.Kind.ADAPTER,
                                                                        "waited",
                                                                        s -> true)));
                        join(lane);
                        saves.queued("group");
                        join(
                                Thread.ofVirtual()
                                        .start(
                                                () ->
                                                        saves.written(
                                                                "group",
                                                                () ->
                                                                        new org.fuin.porelo.planner
                                                                                .store
                                                                                .CommandOutcome
                                                                                .Done(
                                                                                null, Map.of()))));
                    });
            rig.flush();
            final Span call = collector.spans("GET " + ROUTE).getFirst();
            assertThat(collector.spans("waited").getFirst().getParentSpanId())
                    .as("the lane's call under the call")
                    .isEqualTo(call.getSpanId());
            final Span save = collector.spans("planner.save").getFirst();
            assertThat(save.getParentSpanId().isEmpty()).as("the save's own trace").isTrue();
            assertThat(save.getLinksList().getFirst().getSpanId())
                    .as("linked to the call that queued it")
                    .isEqualTo(call.getSpanId());
        }
    }

    private static void join(final Thread thread) {
        try {
            thread.join();
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aProgramStartedGoesOnWithTheTraceOnlyWhileItIsSent() throws Exception {
        // Harm: git's helper and the token's cannot be found under the call that ran them.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final String given =
                    Traces.pass("a pass", () -> Traces.environment().get("TRACEPARENT"));
            rig.flush();
            final Span pass = collector.spans("a pass").getFirst();
            assertThat(given)
                    .as("the variable's value")
                    .matches(
                            "00-"
                                    + hex(pass.getTraceId())
                                    + "-"
                                    + hex(pass.getSpanId())
                                    + "-0[13]");
            assertThat(Traces.environment()).as("outside every span").isEmpty();
        }
    }

    private static void step(final Traces.Kind kind, final Map<Traces.Fact, String> facts) {
        Traces.during(
                kind,
                "a step",
                step -> {
                    facts.forEach(step::says);
                    return true;
                });
    }

    @Test
    void eachMeasureIsCountedUnderWhatItsStepSaid() throws Exception {
        // Harm: nobody sees why the board is read whole, or which view of a tracker is slow.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            step(Traces.Kind.WHOLE_READ, Map.of(Traces.Fact.REASON, "first"));
            step(Traces.Kind.WHOLE_READ, Map.of());
            step(Traces.Kind.ADAPTER, Map.of(Traces.Fact.VIEW, "WholeBoard"));
            step(Traces.Kind.SAVE, Map.of());
            Traces.poll(() -> Traces.polled(Traces.Branch.LOOK));

            final var softly = new org.assertj.core.api.SoftAssertions();
            for (final var labels :
                    Map.of(
                                    TelemetryMeasures.WHOLE_READ,
                                    Map.of("porelo.planner.reason", "first"),
                                    TelemetryMeasures.ADAPTER,
                                    Map.of(
                                            "porelo.planner.view", "WholeBoard",
                                            "porelo.call.outcome", "ok"),
                                    TelemetryMeasures.SAVE,
                                    Map.of("porelo.call.outcome", "ok"),
                                    TelemetryMeasures.POLL,
                                    Map.of("porelo.planner.branch", "look"))
                            .entrySet()) {
                softly.assertThat(
                                rig.measures().find(labels.getKey()).meters().stream()
                                        .map(meter -> tags(meter)))
                        .as("the labels of %s", labels.getKey())
                        .contains(labels.getValue());
            }
            softly.assertThat(
                            rig.measures().find(TelemetryMeasures.WHOLE_READ).meters().stream()
                                    .map(meter -> tags(meter)))
                    .as("a read whose reason nobody said")
                    .contains(Map.of("porelo.planner.reason", "unknown"));
            softly.assertAll();
        }
    }

    private static Map<String, String> tags(final io.micrometer.core.instrument.Meter meter) {
        final Map<String, String> tags = new HashMap<>();
        meter.getId().getTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
        return tags;
    }

    @Test
    void whoWaitedForAnothersReadIsLinkedToIt() throws Exception {
        // Harm: a call that waited half a minute shows nothing of what it waited for.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final Traces.Awaited read = new Traces.Awaited();
            final Runnable reading =
                    Traces.passing(
                            "a read",
                            () -> {
                                read.begins();
                                read.waits();
                            });
            // One waits before the read begins and one after, each asking for it twice.
            Traces.pass(
                    "a waiter",
                    () -> {
                        read.waits();
                        read.waits();
                        reading.run();
                        return true;
                    });
            Traces.passing(
                            "a later waiter",
                            () -> {
                                read.waits();
                                read.waits();
                            })
                    .run();
            rig.flush();
            final Span waited = collector.spans("a read").getFirst();
            for (final String waiter : List.of("a waiter", "a later waiter")) {
                assertThat(collector.spans(waiter).getFirst().getLinksList())
                        .extracting(Span.Link::getSpanId)
                        .as("the read %s waited for, once", waiter)
                        .containsExactly(waited.getSpanId());
            }
            assertThat(waited.getLinksList()).as("the read's links to itself").isEmpty();
        }
    }
}
