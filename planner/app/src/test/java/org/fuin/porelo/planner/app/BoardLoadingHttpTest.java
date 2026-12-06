package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.BoardReader;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.ProjectRef;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * A read call on a GitHub project while the planner reads its board whole and holds none, through
 * the planner's HTTP answers: it is answered at once that the board loads, with how far the read
 * has come, and after the read with the board.
 */
class BoardLoadingHttpTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    /** How long the test's whole read takes at most, released by the test itself before. */
    private static final Duration WHOLE_READ = Duration.ofSeconds(30);

    /** How long the read is held before the test lets it end, past the planner's bound. */
    private static final Duration HELD = Duration.ofSeconds(5);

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
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")),
                    Map.of(),
                    Map.of(),
                    "PVT_7");

    private static final ReadProgress TOLD =
            new ReadProgress(
                    Instant.parse("2026-11-30T08:54:00Z"), 400, 2322, "porelo-store#400", "GitHub");

    private final CountDownLatch inside = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    private ChangesRegistry changes;

    private MockMvc serve(final Duration lockWait) throws Exception {
        final BoardReader slow =
                new BoardReader() {
                    @Override
                    public Snapshot read(final ProjectConfig config) {
                        inside.countDown();
                        try {
                            release.await(WHOLE_READ.toMillis(), TimeUnit.MILLISECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new Snapshot(
                                new Board(
                                        new Revision("r1"),
                                        WORKFLOW,
                                        List.of(),
                                        List.of(),
                                        new Work(Map.of(), List.of()),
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
                        origin -> "github_pat_loading_0123456789",
                        lockWait);
        final Projects projects = new Projects((project, repository, branch) -> store);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final MockMvc mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                new AgentReadsController(projects))
                        .setControllerAdvice(new Problems(projects))
                        .addFilters(new BoardWaits())
                        .build();
        mvc.perform(put("/projects/alpha").contentType(MediaType.APPLICATION_JSON).content(SOURCE))
                .andExpect(status().isNoContent());
        return mvc;
    }

    @AfterEach
    void close() {
        release.countDown();
        if (changes != null) {
            changes.close();
        }
    }

    @Test
    void aReadDuringTheWholeReadIsAnsweredBoardLoadingAndTheBoardAfterIt() throws Exception {
        // Harm: an agent's read during a long first read waits for all of it and is answered that
        // the planner did not answer in time, never that the board loads and how far.
        final MockMvc mvc = serve(Duration.ofMinutes(2));
        final ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Problems.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        log.addAppender(lines);
        final Thread letGo = letGo();

        for (final String path : List.of("/projects/alpha/outline", "/projects/alpha/stories")) {
            final long asked = System.nanoTime();
            final MockHttpServletResponse answer = mvc.perform(get(path)).andReturn().getResponse();
            final Duration waited = Duration.ofNanos(System.nanoTime() - asked);

            assertThat(answer.getStatus())
                    .as("the answer of %s during the read", path)
                    .isEqualTo(503);
            assertThat(waited).as("the wait of %s", path).isLessThan(Duration.ofSeconds(3));
            assertThat(answer.getHeader("Retry-After")).as("when to ask again").isNotBlank();
            final JsonNode problem = new ObjectMapper().readTree(answer.getContentAsString());
            assertThat(problem.path("title").asText()).isEqualTo("BoardLoading");
            assertThat(problem.path("detail").asText())
                    .isEqualTo("Loading the planning from GitHub: 400 of 2,322 entries");
            final JsonNode parameters = problem.path("parameters");
            assertThat(parameters.path("project").asText()).isEqualTo("alpha");
            assertThat(parameters.path("read").asInt()).isEqualTo(400);
            assertThat(parameters.path("total").asInt()).isEqualTo(2322);
            assertThat(parameters.path("since").asText()).isEqualTo("2026-11-30T08:54:00Z");
            assertThat(parameters.path("from").asText()).isEqualTo("GitHub");
        }

        log.detachAppender(lines);
        // A board that loads is no fault: an agent asking every few seconds fills no log.
        assertThat(lines.list)
                .as("lines at INFO or above about the answers that the board loads")
                .noneMatch(
                        line ->
                                line.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.INFO)
                                        && line.getFormattedMessage().contains("BoardLoading"));
        letGo.join(WHOLE_READ);
        final long ended = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        int outline = 0;
        while (outline != 200 && System.nanoTime() < ended) {
            outline =
                    mvc.perform(get("/projects/alpha/outline"))
                            .andReturn()
                            .getResponse()
                            .getStatus();
        }
        assertThat(outline).as("the outline once the read ended").isEqualTo(200);
    }

    @Test
    void aSaveDuringTheWholeReadWaitsAsASaveDoesAndIsRefusedBusy() throws Exception {
        // Harm: a save during a long first read is answered that the board loads, so the window
        // and an agent take a write the store refused busy for a read to wait out.
        final Duration lockWait = Duration.ofSeconds(3);
        final MockMvc mvc = serve(lockWait);
        final Thread letGo = letGo();

        final long asked = System.nanoTime();
        final MockHttpServletResponse answer =
                mvc.perform(
                                put("/projects/alpha/stories/{story}/priority", "porelo-store#1")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"priority\": \"Low\", \"seen\":"
                                                        + " {\"porelo-store#1\": \""
                                                        + "a".repeat(64)
                                                        + "\"}}"))
                        .andReturn()
                        .getResponse();
        final Duration waited = Duration.ofNanos(System.nanoTime() - asked);
        letGo.join(WHOLE_READ);

        assertThat(answer.getStatus()).as("the save during the read").isEqualTo(503);
        final JsonNode problem = new ObjectMapper().readTree(answer.getContentAsString());
        assertThat(problem.path("title").asText()).as("its refusal").isEqualTo("Busy");
        assertThat(waited).as("the save's wait, its lock wait").isGreaterThanOrEqualTo(lockWait);
    }

    /** Lets the read end once it has been held past every bound the tests wait for. */
    private Thread letGo() {
        return Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                if (inside.await(WHOLE_READ.toMillis(), TimeUnit.MILLISECONDS)) {
                                    Thread.sleep(HELD);
                                }
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            release.countDown();
                        });
    }
}
