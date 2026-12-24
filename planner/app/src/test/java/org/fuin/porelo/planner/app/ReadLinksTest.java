package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import io.opentelemetry.proto.trace.v1.Span;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The link from who waited for a read of the board to that read, as the collector gets it. */
class ReadLinksTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    private static final List<ProjectRepository> REPOSITORIES =
            ProjectRepository.named(List.of("porelo-store"));

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    "example-org",
                    "c0ffee0",
                    WORKFLOW,
                    REPOSITORIES,
                    Map.of(),
                    Map.of(),
                    "PVT_7");

    private final CountDownLatch inside = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    /** A store whose whole read lasts until the test lets it end. */
    private final TrackerStore store =
            new TrackerStore(
                    CONFIG,
                    () -> CONFIG,
                    TrackerStore.Parts.reading(config -> read(), states -> null),
                    origin -> "github_pat_links_0123456789",
                    LONG);

    private Snapshot read() {
        inside.countDown();
        try {
            release.await(LONG.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new Snapshot(
                new Board(new Revision("r1"), WORKFLOW, List.of(), List.of(), REPOSITORIES),
                Map.of(),
                CONFIG);
    }

    @AfterEach
    void letGo() {
        release.countDown();
    }

    /** Has a step wait on a thread of its own for the read, and ends it while the read runs. */
    private Thread answeredBefore(final Runnable wait) {
        return Traces.pass(
                "a waiter",
                () -> {
                    final Thread waits = Thread.ofPlatform().start(Traces.carrying(wait));
                    final long end = System.nanoTime() + LONG.toNanos();
                    while (waits.getState() != Thread.State.WAITING && System.nanoTime() < end) {
                        Thread.onSpinWait();
                    }
                    assertThat(readRuns()).as("the read runs").isTrue();
                    assertThat(waits.getState()).as("it waits").isEqualTo(Thread.State.WAITING);
                    return waits;
                });
    }

    private boolean readRuns() {
        try {
            return inside.await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void linked(
            final CollectorStandIn collector, final String waiter, final String read) {
        assertThat(collector.spans(waiter).getFirst().getLinksList())
                .as("what %s waited for", waiter)
                .extracting(Span.Link::getSpanId)
                .containsExactly(collector.spans(read).getFirst().getSpanId());
    }

    @Test
    void whoAnsweredBeforeTheFirstBoardWasReadIsLinkedToItsRead() throws Exception {
        // Harm: the one trace of a click falls into two where its read lasts longest.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final Thread waits = answeredBefore(store::board);
            release.countDown();
            waits.join(LONG);
            Traces.pass("who came after it", store::board);
            rig.flush();

            linked(collector, "a waiter", "planner.first_board");
            assertThat(collector.spans("who came after it").getFirst().getLinksList())
                    .as("the links of one that waited for nothing")
                    .isEmpty();
        }
    }

    @Test
    void whoAnsweredBeforeTheReadItJoinedEndedIsLinkedToIt() throws Exception {
        // Harm: a reload that joined another's read shows nothing of it once its call was answered.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final Thread leads =
                    Thread.ofPlatform().start(Traces.passing("who leads it", store::refresh));
            assertThat(readRuns()).as("the read runs").isTrue();
            final Thread joins = answeredBefore(store::refresh);
            release.countDown();
            leads.join(LONG);
            joins.join(LONG);
            rig.flush();

            linked(collector, "a waiter", "planner.whole_read");
            assertThat(collector.spans("who leads it").getFirst().getLinksList())
                    .as("the links of the one whose own read it is")
                    .isEmpty();
        }
    }

    @Test
    void anEventsCallAnsweredWhileTheFirstBoardIsReadIsLinkedToThatRead() throws Exception {
        // Harm: after a restart the window's trace ends at the call that opens its stream, and
        // nothing leads from it to the read the person waits for.
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address());
                ChangesRegistry changes =
                        new ChangesRegistry(
                                projects.tracker(),
                                Duration.ofHours(1),
                                Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc =
                    MockMvcBuilders.standaloneSetup(
                                    new EventsController(
                                            projects,
                                            changes,
                                            Duration.ofSeconds(15),
                                            new TaskHelds()))
                            .addFilters(rig.calls())
                            .build();
            GivenInTests.give(
                    projects, "alpha", "{\"repository\": \"git@example.org:a/porelo-store.git\"}");

            final var answer =
                    mvc.perform(
                                    get("/projects/alpha/events")
                                            .requestAttr(
                                                    PlannerSocket.ATTRIBUTE, PlannerSocket.PLANNER))
                            .andReturn();

            assertThat(answer.getResponse().getStatus()).as("the stream began").isEqualTo(200);
            assertThat(release.getCount()).as("before the read ended").isEqualTo(1);
            release.countDown();
            final long end = System.nanoTime() + LONG.toNanos();
            while (store.held().isEmpty() && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            do {
                rig.flush();
            } while (collector.spans("planner.first_board").isEmpty() && System.nanoTime() < end);
            linked(collector, "GET /projects/{project}/events", "planner.first_board");
        }
    }
}
