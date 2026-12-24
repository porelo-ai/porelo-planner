package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.CallTimes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/** Guards the one line a call writes: where its time went, and nothing a log may not hold. */
class CallLogTest {

    /** The whole of a line: a fixed set of words and numbers. */
    private static final String LINE =
            "Call [A-Za-z]+ (unknown|/[A-Za-z0-9{}/]*) answered \\d{3}: took \\d+ us"
                    + ", lock \\d+ in \\d+ us, board turn \\d+ in \\d+ us"
                    + ", board wait \\d+ in \\d+ us"
                    + ", token helper \\d+ in \\d+ us, files helper \\d+ in \\d+ us"
                    + ", porelod \\d+ in \\d+ us, reads before \\d+ in \\d+ us"
                    + ", writes \\d+ in \\d+ us, pace \\d+ in \\d+ us"
                    + ", reads after \\d+ in \\d+ us, tracker \\d+ calls \\d+ us"
                    + "(?: \\[[A-Za-z][A-Za-z0-9_]{0,63} \\d+ calls \\d+ us"
                    + "(?:, [A-Za-z][A-Za-z0-9_]{0,63} \\d+ calls \\d+ us){0,16}\\])?"
                    + ", not named \\d+ us";

    private static final String SECRET = "Zebra";

    @TempDir Path state;

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    private final AtomicLong nanos = new AtomicLong();

    @BeforeEach
    void readTheLog() {
        lines.start();
        ((Logger) LoggerFactory.getLogger(CallLog.class)).addAppender(lines);
    }

    @AfterEach
    void leaveTheLog() {
        ((Logger) LoggerFactory.getLogger(CallLog.class)).detachAppender(lines);
    }

    private List<String> written() {
        return lines.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** A write's one line explains its helper time and both tracker operations. */
    @Test
    void aWriteNamesItsFilesAndEachTrackerOperation() throws Exception {
        // Harm: a slow tracker write looks like planner work and its expensive call stays hidden.
        final MockHttpServletRequest request = request("PUT");
        request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);

        new CallLog(nanos::get)
                .doFilter(
                        request,
                        new MockHttpServletResponse(),
                        (asked, answered) -> {
                            nanos.addAndGet(2_000);
                            CallPhases.during(CallPhases.Part.FILES, () -> nanos.addAndGet(11_000));
                            nanos.addAndGet(7_000);
                            CallTimes.forge("Issues.Issues", 200, 7_000);
                            nanos.addAndGet(13_000);
                            CallTimes.forge("Issues.execute", 200, 13_000);
                        });

        assertThat(written())
                .as("one bounded line separates the helpers, tracker operations and planner work")
                .singleElement()
                .asString()
                .matches(LINE)
                .contains(
                        "took 33 us",
                        "files helper 1 in 11 us",
                        "reads before 1 in 7 us",
                        "writes 1 in 13 us",
                        "tracker 2 calls 20 us [Issues 1 calls 7 us, execute 1 calls 13 us]")
                .endsWith("not named 2 us");
    }

    @Test
    void aCallsLineNamesNoItemTitleTextTokenOrAddress() throws Exception {
        // Harm: a log that keeps what a person wrote, which item it was, or what opens GitHub.
        try (WritePathRig rig = new WritePathRig(state)) {
            final String id = WritePathRig.free(0);
            lines.list.clear();
            rig.call(
                    "PUT",
                    "/issues/{id}/text",
                    List.of(id),
                    "{\"title\":\""
                            + SECRET
                            + "\",\"whatMustBeTrue\":\""
                            + SECRET
                            + "\",\"seen\":"
                            + rig.seen(List.of(id))
                            + "}");
            rig.call("POST", "/issues/{id}/comments", List.of(id), "{\"text\":\"" + SECRET + "\"}");
            rig.send("PUT", "/issues/{id}/text", List.of(SECRET + "#1"), "{\"seen\":{}}", null);
            rig.send("GET", "/issues/{id}", List.of(id), "", null);
            rig.send("GET", "/search?words=" + SECRET, List.of(), "", null);
            rig.send("GET", "/nothing/" + SECRET, List.of(), "", null);
        }

        assertThat(written())
                .as("one line for each call, the refused ones among them")
                .hasSize(6)
                .allSatisfy(
                        line ->
                                assertThat(line)
                                        .matches(LINE)
                                        .doesNotContain(
                                                SECRET,
                                                WritePathRig.OWN,
                                                WritePathRig.PROJECT,
                                                "github_pat",
                                                "github.com",
                                                "example.org"));
        assertThat(written().get(0))
                .startsWith("Call PUT /projects/{project}/issues/{issue}/text answered 200: ");
        assertThat(written().get(2)).as("a refused call").doesNotContain("answered 200");
    }

    @Test
    void anEventStreamWritesItsLineAsItOpens() throws Exception {
        // Harm: a stream's line held back until the window closes, its time the stream's life.
        try (WritePathRig rig = new WritePathRig(state)) {
            lines.list.clear();

            rig.send("GET", "/events", List.of(), "", null);

            assertThat(written())
                    .as("one line at the opening")
                    .singleElement()
                    .asString()
                    .startsWith("Call GET /projects/{project}/events answered 200: ")
                    .matches(LINE);
        }
    }

    @Test
    void aQueryThatWaitsForTheBoardSaysSo() throws Exception {
        // Harm: a query that takes half a minute while another thread reads the board, its line
        // showing no request and its time as the planner's own work. The first read asks the
        // adapter.
        try (WritePathRig rig = new WritePathRig(state)) {
            rig.giveUnread();
            lines.list.clear();

            rig.send("POST", "/query", List.of(), "{\"text\":\"select id from issues\"}", null);
        }

        assertThat(written())
                .singleElement()
                .asString()
                .startsWith("Call POST /projects/{project}/query ")
                .matches(LINE)
                .containsPattern("board wait [1-9]\\d* in [1-9]\\d* us");
    }

    private MockHttpServletRequest request(final String method) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, "/projects/x");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/projects/{project}");
        return request;
    }

    @Test
    void aCallTheTokenCheckDidNotPassWritesNoLine() throws Exception {
        // Harm: a stranger on this computer fills the log by asking without the token.
        new CallLog(nanos::get)
                .doFilter(request("GET"), new MockHttpServletResponse(), new MockFilterChain());

        assertThat(written()).as("no proof, no line").isEmpty();
    }

    @Test
    void aMethodNoOperationHasIsNotRepeated() throws Exception {
        // Harm: a word of the caller's choice in the log.
        final MockHttpServletRequest request = request(SECRET);
        request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);

        new CallLog(nanos::get)
                .doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(written()).singleElement().asString().startsWith("Call unknown ").matches(LINE);
    }

    @Test
    void aCallThatFailsWritesItsLineAndLeavesNoPartOpen() {
        // Harm: a failed call without a line, or the next call on its thread counted into it.
        final MockHttpServletRequest request = request("POST");
        request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);
        try {
            new CallLog(nanos::get)
                    .doFilter(
                            request,
                            new MockHttpServletResponse(),
                            (asked, answered) -> {
                                nanos.addAndGet(5_000);
                                throw new IllegalStateException("A failure");
                            });
        } catch (final Exception failed) {
            assertThat(failed).hasMessage("A failure");
        }
        final Runnable task = () -> {};

        assertThat(CallTimes.carrying(task))
                .as("no part of the failed call stays open on its thread")
                .isSameAs(task);
        assertThat(written())
                .singleElement()
                .asString()
                .contains("answered 500", "took 5 us", "pace 0 in 0 us")
                .matches(LINE);
    }

    @Test
    void theLogThePlannerRunsMeasuresEachPartByItsRoute() throws Exception {
        // Harm: a slow call's log line names its part, and no dashboard shows it.
        final var measures = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        final MockHttpServletRequest request = request("PUT");
        request.setAttribute(Caller.ATTRIBUTE, Caller.WINDOW);

        new StoreConfiguration()
                .callLog(measures)
                .getFilter()
                .doFilter(
                        request,
                        new MockHttpServletResponse(),
                        (asked, answered) -> CallPhases.during(CallPhases.Part.FILES, () -> true));

        assertThat(
                        measures.find(TelemetryMeasures.PART)
                                .tag(TelemetryKeys.PART, CallPhases.Part.FILES.key())
                                .tagKeys(TelemetryKeys.ROUTE)
                                .timers())
                .as("the part's measure")
                .singleElement()
                .satisfies(part -> assertThat(part.count()).isEqualTo(1));
    }
}
