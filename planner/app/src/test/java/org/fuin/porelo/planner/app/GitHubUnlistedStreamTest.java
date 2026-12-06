package org.fuin.porelo.planner.app;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.assertj.core.api.Assertions;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.ChangeProbe;
import org.fuin.porelo.planner.store.tracker.Pace;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.ProjectRef;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** The issues outside a GitHub project on the board the window is streamed. */
class GitHubUnlistedStreamTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final String LOW =
            "GitHub's rate limit is low; the board is looked at less often";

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
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("porelo-store", "porelo-other")),
                    Map.of(),
                    Map.of(),
                    "PVT_7");

    /** A pace that says the rate limit is low, so every board served gains its fault. */
    private static final Pace SLOW =
            new Pace() {
                @Override
                public @Nullable String hold() {
                    return null;
                }

                @Override
                public List<String> faults() {
                    return List.of(LOW);
                }

                @Override
                public Duration delay(final Duration probed) {
                    return probed;
                }
            };

    @Test
    void aBoardServedWithTheRateLimitsWordsKeepsTheIssuesOutsideTheProject() throws Exception {
        // Harm: while GitHub's rate limit is low, the board the window is sent loses every issue
        // made by hand on the tracker, so they vanish from the screen until the limit recovers.
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(
                                        config ->
                                                new Snapshot(
                                                        new Board(
                                                                new Revision("r1"),
                                                                WORKFLOW,
                                                                List.of(),
                                                                List.of(),
                                                                config.work(),
                                                                config.repositories(),
                                                                List.of(),
                                                                "example-org",
                                                                List.of(
                                                                        new UnlistedIssue(
                                                                                "porelo-other#3",
                                                                                "porelo-other",
                                                                                "Made by hand",
                                                                                UnlistedIssue.Kind
                                                                                        .ISSUE,
                                                                                URI.create(
                                                                                        "https://github.com/example-org/porelo-other/issues/3")))),
                                                        Map.of(),
                                                        config),
                                        states -> null)
                                .probe(
                                        new ChangeProbe() {
                                            @Override
                                            public boolean unchanged(final Snapshot current) {
                                                return true;
                                            }

                                            @Override
                                            public Pace pace() {
                                                return SLOW;
                                            }
                                        }),
                        origin -> "github_pat_unlisted_0123456789",
                        Duration.ofMinutes(2));
        final Projects projects = new Projects((project, repository, branch) -> store);
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc =
                    MockMvcBuilders.standaloneSetup(
                                    new BoardController(projects, changes),
                                    new EventsController(
                                            changes, Duration.ofSeconds(15), new TaskHelds()))
                            .setControllerAdvice(new Problems(projects))
                            .build();
            mvc.perform(
                            put("/projects/alpha")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(SOURCE))
                    .andExpect(status().isNoContent());
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            final long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (firstBoard(events.getContentAsString()).isEmpty() && System.nanoTime() < end) {
                Thread.sleep(50);
            }

            final String board =
                    firstBoard(events.getContentAsString())
                            .orElseThrow(() -> new AssertionError("no board was streamed"));
            Assertions.assertThat(board)
                    .as("the issue outside the project with its version")
                    .containsPattern("\"unlisted\":\\[\\{\"version\":\"[0-9a-f]{64}\",");
            Assertions.assertThat(board.replaceAll("\"version\":\"[0-9a-f]{64}\",", ""))
                    .as("the board streamed")
                    .contains(LOW)
                    .contains(
                            "\"unlisted\":[{\"id\":\"porelo-other#3\",\"repository\":\"porelo-other\","
                                    + "\"title\":\"Made by hand\",\"kind\":\"issue\",\"link\":"
                                    + "\"https://github.com/example-org/porelo-other/issues/3\"}]");
        }
    }

    @Test
    void aBoardEventIsReadOnlyOnceItsDataEnded() {
        // Harm: the stream is read while the event is still being written, and a board that holds
        // every word is taken for one that lacks them.
        Assertions.assertThat(firstBoard(": open\n\nevent:board\ndata:"))
                .as("an event whose data is still being written")
                .isEmpty();
        Assertions.assertThat(firstBoard("event:board\ndata:{\"a\":1}\n\nevent:load\n"))
                .as("an event its blank line ended")
                .contains("data:{\"a\":1}");
    }

    /**
     * The data line of the first board event on the stream, once the blank line that ends an event
     * follows it; Spring writes an event's name, its data and its end apart.
     */
    private static Optional<String> firstBoard(final String stream) {
        final int start = stream.indexOf("event:board\n");
        if (start < 0) {
            return Optional.empty();
        }
        final int end = stream.indexOf("\n\n", start);
        if (end < 0) {
            return Optional.empty();
        }
        return stream.substring(start, end)
                .lines()
                .filter(line -> line.startsWith("data:"))
                .findFirst();
    }
}
