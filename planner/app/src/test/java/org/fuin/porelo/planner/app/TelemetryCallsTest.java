package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import io.opentelemetry.proto.trace.v1.Span;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.daemon.machine.LimitsRequest;
import org.fuin.porelo.contracts.daemon.machine.MachineClient;
import org.fuin.porelo.contracts.daemon.taskcertificates.Operation;
import org.fuin.porelo.contracts.http.ClientCall;
import org.fuin.porelo.contracts.http.ClientTracer;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;

/** The spans of calls through the planner's own filters and controllers. */
class TelemetryCallsTest {

    private static String said(final Span span, final String key) {
        return span.getAttributesList().stream()
                .filter(a -> a.getKey().equals(key))
                .map(a -> a.getValue().getStringValue())
                .findFirst()
                .orElse("");
    }

    @Test
    void aTasksCallPoreloDoesNotCertifyHasOneSpanWithPorelosCheckUnderIt() throws Exception {
        // Harm: a refused task's call is seen nowhere, nor what Porelo's check of it cost.
        final JsonNode vector = TaskVectors.vector();
        final JsonNode sent = vector.get("request");
        final MockHttpServletRequest call =
                new MockHttpServletRequest(
                        sent.get("method").asString(), sent.get("target").asString());
        call.addHeader("Host", sent.get("host").asString());
        call.addHeader("Content-Type", sent.get("contentType").asString());
        call.setContent(sent.get("body").asString().getBytes(StandardCharsets.UTF_8));
        final String header = vector.get("header").asString();
        call.addHeader(TaskSignature.HEADER, header.substring(header.indexOf(": ") + 2));
        call.setAttribute(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS);
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final AccessFilter access =
                    new AccessFilter(
                            TaskVectors.run(vector.get("runHex").asString()),
                            Clock.fixed(
                                    Instant.ofEpochSecond(
                                            Long.parseLong(sent.get("time").asString())),
                                    ZoneOffset.UTC),
                            (project, form, signature, operation) ->
                                    ClientSpans.porelod(
                                            Operation.VERIFY_SIGNATURE,
                                            step -> new TaskVerifier.Refused("MARKREASON")),
                            AgentOperations.described());
            final MockHttpServletResponse answer = new MockHttpServletResponse();
            new CallSpans(rig.observations())
                    .doFilter(
                            call,
                            answer,
                            (request, response) ->
                                    access.doFilter(request, response, (r, a) -> {}));
            assertThat(answer.getStatus()).as("the call is refused").isEqualTo(401);
            rig.flush();

            final List<Span> calls =
                    collector.spans().stream()
                            .filter(span -> span.getKind() == Span.SpanKind.SPAN_KIND_SERVER)
                            .toList();
            assertThat(calls).as("one span of the call").hasSize(1);
            assertThat(said(calls.getFirst(), "porelo.call.outcome")).isEqualTo("NotCertified");
            assertThat(said(calls.getFirst(), "error.type")).isEqualTo("NotCertified");
            final Span check =
                    collector
                            .spans(
                                    Operation.VERIFY_SIGNATURE.contract()
                                            + "/"
                                            + Operation.VERIFY_SIGNATURE.call())
                            .getFirst();
            assertThat(check.getKind()).isEqualTo(Span.SpanKind.SPAN_KIND_CLIENT);
            assertThat(check.getParentSpanId())
                    .as("Porelo's check under it")
                    .isEqualTo(calls.getFirst().getSpanId());
            assertThat(said(check, "rpc.method")).isEqualTo(Operation.VERIFY_SIGNATURE.call());
            assertThat(collector.holds("MARKREASON")).as("Porelo's reason").isFalse();
        }
    }

    @Test
    void anEventStreamsSpanHasEndedWhileTheStreamIsOpen(@TempDir final Path dir) throws Exception {
        // Harm: a stream open for a day has no span for a day, and its duration spoils the calls'.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address());
                FixtureProject project = FixtureProject.serve(dir);
                EventsStreamTest.Followed followed = EventsStreamTest.Followed.of(project)) {
            GivenInTests.give(followed.projects(), "alpha", project.source());
            final var stream =
                    MockMvcBuilders.standaloneSetup(
                                    new EventsController(
                                            followed.projects(),
                                            followed.changes(),
                                            Duration.ofSeconds(2),
                                            new TaskHelds()))
                            .setMessageConverters(AnswerMvc.converters())
                            .addFilters(new CallSpans(rig.observations()))
                            .build()
                            .perform(get("/projects/alpha/events"))
                            .andReturn();
            assertThat(stream.getRequest().isAsyncStarted()).as("the stream is open").isTrue();
            rig.flush();
            assertThat(collector.spans("GET /projects/{project}/events"))
                    .as("its span, ended")
                    .hasSize(1);
            stream.getRequest().getAsyncContext().complete();
        }
    }

    @Test
    void aRefusedCallOfPorelodIsNamedByItsErrorAndAStreamEndsWithItsFirstAnswer()
            throws IOException {
        // Harm: porelod's refusals all look alike, or a list followed for hours is told once.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final var watch = org.fuin.porelo.contracts.daemon.taskcontrol.Operation.WATCH;
            final FirstAnswer first = new FirstAnswer(ClientSpans.following(watch));
            first.came();
            first.failed("Later");
            new FirstAnswer(ClientSpans.following(watch)).failed("NoSuchTask");
            rig.flush();
            assertThat(collector.spans(watch.contract() + "/" + watch.call()))
                    .extracting(span -> said(span, "porelo.call.outcome"))
                    .as("the two streams")
                    .isEqualTo(List.of("ok", "NoSuchTask"));
        }
    }

    @Test
    void porelodIsToldTheSpanOfItsCall() throws IOException {
        // Harm: porelod's part of a call begins a trace of its own, and nobody finds it.
        final Path runtime = RuntimeDirectories.create();
        final Path directory =
                Files.createDirectory(
                        runtime.resolve("porelo"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        try (HttpStandIn porelod = HttpStandIn.at(directory.resolve("porelod.sock"));
                CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final var limits = org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS;
            porelod.on(
                    limits,
                    (asked, answering) ->
                            answering.document(ScriptedPorelo.whole(limits, Map.of("line", ""))));
            new PoreloConnection(runtime, PrivateFiles.ofSystem(), LimitFactors.DEFAULT)
                    .call(
                            limits,
                            Duration.ofSeconds(5),
                            (client, within) ->
                                    new MachineClient(client).limits(new LimitsRequest(), within));
            rig.flush();

            final Span call = collector.spans(limits.contract() + "/" + limits.call()).getFirst();
            assertThat(porelod.received().getFirst().header("traceparent"))
                    .matches(
                            "00-"
                                    + HexFormat.of().formatHex(call.getTraceId().toByteArray())
                                    + "-"
                                    + HexFormat.of().formatHex(call.getSpanId().toByteArray())
                                    + "-0[13]");
        } finally {
            RuntimeDirectories.delete(runtime);
        }
    }

    @Test
    void anAdaptersDescriptionHasASpanAndItsIssuesCallsHaveNoSecondOne() throws IOException {
        // Harm: each call of a tracker is told twice, or the adapter's start not at all.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final ClientTracer tracer = ClientSpans.adapter();
            final ClientCall read =
                    tracer.begin(org.fuin.porelo.contracts.adapter.issues.Operation.LABELS);
            assertThat(read.trace()).as("no step is under way").isNull();
            read.ended(null);
            final var describe = org.fuin.porelo.contracts.adapter.adapter.Operation.DESCRIBE;
            final ClientCall described = tracer.begin(describe);
            assertThat(described.trace()).as("where the adapter goes on").isNotNull();
            described.ended("NotInstalled");
            rig.flush();

            // Another planner of this JVM may follow porelod meanwhile; it has no adapter.
            final var adapters =
                    Set.of(
                            describe.contract(),
                            org.fuin.porelo.contracts.adapter.issues.Operation.LABELS.contract());
            assertThat(collector.spans())
                    .filteredOn(span -> adapters.contains(said(span, "rpc.service")))
                    .extracting(Span::getName, span -> said(span, "error.type"))
                    .containsExactly(
                            tuple(describe.contract() + "/" + describe.call(), "NotInstalled"));
        }
    }

    @Test
    void anErrorsNameTheOtherSideChoseLeavesOnlyAsAWord() throws IOException {
        // Harm: an adapter or porelod answers a sentence as its error, with a title or a token.
        final String words = "MARK of issue 7";
        final Path runtime = RuntimeDirectories.create();
        final Path directory =
                Files.createDirectory(
                        runtime.resolve("porelo"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        final var limits = org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS;
        final var watch = org.fuin.porelo.contracts.daemon.taskcontrol.Operation.WATCH;
        final var describe = org.fuin.porelo.contracts.adapter.adapter.Operation.DESCRIBE;
        try (HttpStandIn porelod = HttpStandIn.at(directory.resolve("porelod.sock"));
                CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            porelod.on(limits, (asked, answering) -> answering.error(words, 409, Map.of()));
            porelod.on(watch, (asked, answering) -> answering.error(words, 409, Map.of()));
            final PoreloConnection connection =
                    new PoreloConnection(runtime, PrivateFiles.ofSystem(), LimitFactors.DEFAULT);
            assertThatThrownBy(
                            () ->
                                    connection.call(
                                            limits,
                                            Duration.ofSeconds(5),
                                            (client, within) ->
                                                    new MachineClient(client)
                                                            .limits(new LimitsRequest(), within)))
                    .isInstanceOf(PoreloCalls.Refusal.class);
            assertThatThrownBy(
                            () ->
                                    connection
                                            .<org.fuin.porelo.contracts.daemon.taskcontrol
                                                            .WatchAnswer>
                                                    follow(
                                                            watch,
                                                            (client, within, more) ->
                                                                    new org.fuin.porelo.contracts
                                                                                    .daemon
                                                                                    .taskcontrol
                                                                                    .TaskControlClient(
                                                                                    client)
                                                                            .watch(
                                                                                    new org.fuin
                                                                                            .porelo
                                                                                            .contracts
                                                                                            .daemon
                                                                                            .taskcontrol
                                                                                            .WatchRequest(),
                                                                                    within,
                                                                                    more),
                                                            answer -> true))
                    .isInstanceOf(PoreloCalls.Refusal.class);
            final ClientTracer adapter = ClientSpans.adapter();
            for (final String name : List.of(words, "Later2", "a".repeat(65), "a".repeat(64))) {
                adapter.begin(describe).ended(name);
            }
            rig.flush();

            for (final var asked : List.of(limits, watch)) {
                assertThat(collector.spans(asked.contract() + "/" + asked.call()))
                        .extracting(
                                span -> said(span, "error.type"),
                                span -> said(span, "porelo.call.outcome"))
                        .as("the refused %s", asked.call())
                        .contains(tuple("_OTHER", "_OTHER"));
            }
            assertThat(collector.spans(describe.contract() + "/" + describe.call()))
                    .extracting(
                            span -> said(span, "error.type"),
                            span -> said(span, "porelo.call.outcome"))
                    .as("the adapter's errors")
                    .containsExactly(
                            tuple("_OTHER", "_OTHER"),
                            tuple("_OTHER", "_OTHER"),
                            tuple("_OTHER", "_OTHER"),
                            tuple("a".repeat(64), "a".repeat(64)));
            assertThat(collector.holds("MARK")).as("the words in any byte").isFalse();
        } finally {
            RuntimeDirectories.delete(runtime);
        }
    }
}
