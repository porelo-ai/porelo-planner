package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.BoardReader;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.ProjectRef;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * The window's stream of a GitHub board the planner reads whole after its start and holds none of
 * yet, through the planner's HTTP answers with its read calls' wait bound as in the app.
 */
class GitHubFirstReadStreamTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")),
                    Map.of(),
                    Map.of(),
                    "PVT_7");

    private static final ReadProgress TOLD =
            new ReadProgress(
                    Instant.parse("2026-11-30T08:54:00Z"), 400, 2322, "porelo-store#400", "GitHub");

    private final CountDownLatch inside = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    @Test
    void theStreamOfABoardStillReadAfterTheStartTellsTheReadAndThenTheBoard() throws Exception {
        // Harm: after a restart the window's stream of a large board is refused as loading
        // before it starts, so the screen shows a failure in place of the read's progress.
        final BoardReader slow =
                new BoardReader() {
                    @Override
                    public Snapshot read(final ProjectConfig config) {
                        inside.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new Snapshot(
                                new Board(
                                        new Revision("r1"),
                                        WORKFLOW,
                                        List.of(),
                                        List.of(),
                                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                                List.of("porelo-store"))),
                                Map.of(),
                                CONFIG);
                    }

                    @Override
                    public Optional<ReadProgress> progress() {
                        return release.getCount() > 0 && inside.getCount() == 0
                                ? Optional.of(TOLD)
                                : Optional.empty();
                    }
                };
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(slow, states -> null),
                        origin -> "github_pat_first_0123456789",
                        Duration.ofMinutes(2));
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry changes =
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
                            .setMessageConverters(AnswerMvc.converters())
                            .setControllerAdvice(new Problems(projects.tracker()))
                            .addFilters(new BoardWaits())
                            .build();
            GivenInTests.give(projects, "alpha", SOURCE);

            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();

            assertThat(events.getStatus()).as("the stream started during the read").isEqualTo(200);
            within(() -> text(events).contains("\"read\":400"), "the read's progress", events);
            assertThat(text(events))
                    .as("the read told, no board yet")
                    .contains("event:load", "\"state\":\"reading\"", "\"total\":2322")
                    .doesNotContain("event:board");

            release.countDown();
            within(() -> text(events).contains("event:board"), "the board after the read", events);
        } finally {
            release.countDown();
        }
    }

    private static String text(final MockHttpServletResponse events) {
        try {
            return events.getContentAsString();
        } catch (final java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void within(
            final java.util.function.BooleanSupplier condition,
            final String what,
            final MockHttpServletResponse events)
            throws InterruptedException {
        final long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() < end)
                    .as("%s within 30 s; the stream so far:%n%s", what, text(events))
                    .isTrue();
            Thread.sleep(50);
        }
    }
}
