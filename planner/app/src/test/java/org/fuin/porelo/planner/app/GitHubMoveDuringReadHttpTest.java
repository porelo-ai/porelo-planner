package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * A move on a GitHub board of a large project's size while a whole read of it runs, measured
 * through the planner's HTTP answers and its stream: the move is answered at once, and written and
 * shown right after the read.
 */
class GitHubMoveDuringReadHttpTest {

    private static final String SOURCE = "{\"repository\": \"" + StandInBoard.CLONE + "\"}";

    /** How long a whole read takes here; the large board's took about 50 s. */
    private static final Duration WHOLE_READ = Duration.ofSeconds(8);

    /**
     * How long the move's answer may take and how long after the whole read its frame on the stream
     * is awaited, at the machines factor 1; both follow the run's factor, the whole read's stand-in
     * does not, so an answer that waits for the whole read still fails.
     */
    private static final Duration ANSWER = Duration.ofSeconds(2);

    private static final Duration STREAM = Duration.ofSeconds(5);

    /** The issue moved: one in no story, in Backlog. */
    private static final String MOVED = StandInBoard.free(1);

    @TempDir Path state;

    private final AtomicInteger wholeReads = new AtomicInteger();

    private final CountDownLatch reading = new CountDownLatch(2);

    /** Each call of execute, by what it sends. */
    private final List<StandInTracker.Request> executed = new CopyOnWriteArrayList<>();

    private ChangesRegistry changes;

    private Projects projects;

    private WorkRecord records;

    private MockMvc serve() throws Exception {
        final StandInTracker tracker =
                new StandInTracker(new RealClock(0), StandInBoard.WORKFLOW.states(), () -> false);
        StandInBoard.fill(tracker);
        tracker.gate(
                request -> {
                    if (request.write()) {
                        executed.add(request);
                    } else if (request.kind().equals("WholeBoard")
                            || request.kind().equals("Reload")) {
                        wholeReads.incrementAndGet();
                        reading.countDown();
                        try {
                            Thread.sleep(WHOLE_READ);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
        final TrackedProject project = StandInBoard.project();
        final PlanningStore store =
                StoreConfiguration.adapters(
                                new TokenHold(
                                        origin -> "github_pat_measure_0123456789",
                                        Duration.ofSeconds(30)),
                                adapter -> (access, board) -> tracker,
                                Duration.ofMinutes(2))
                        .open(StandInBoard.PROJECT, project, () -> project);
        // Durable records, as the planner keeps them: a tracked board's saves go through the
        // outbox.
        records = new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
        projects = TestProjects.of((name, repository, branch) -> store, records);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final MockMvc mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        // The outbox's queues, as the planner writes a tracked
                                        // board's saves.
                                        new StoreConfiguration().commandQueues(projects.tracker())))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, StandInBoard.PROJECT, SOURCE);
        return mvc;
    }

    @AfterEach
    void close() {
        if (changes != null) {
            changes.close();
        }
        if (records != null) {
            // Its worker ends first, as at the planner's stop, so it writes no file after the
            // close.
            projects.forgetAll();
            records.close();
        }
    }

    @Test
    void aMoveDuringAWholeReadIsAnsweredAtOnceAndShownRightAfterItWithNoOtherWholeRead()
            throws Exception {
        // Harm: the move's call waits for the whole read, or the move starts another one, so the
        // board cannot be worked on. The adapter answers one call of a board at a time, so the
        // write itself goes out right after the read under way.
        final LimitFactors limits = TestLimits.given();
        final Duration answerLimit = limits.machines(ANSWER);
        final Duration streamLimit = WHOLE_READ.plus(limits.machines(STREAM));
        final MockMvc mvc = serve();
        final Changes.Subscription stream = changes.subscribe(StandInBoard.PROJECT);
        // The subscription's first poll reads whole: the stand-in for a read under way.
        final Thread reload = Thread.ofVirtual().start(() -> changes.refresh(StandInBoard.PROJECT));
        assertThat(reading.await(30, TimeUnit.SECONDS)).as("a whole read under way").isTrue();
        final int readsBefore = wholeReads.get();
        final String revision = stream.firstFrame().board().revision().value();
        final String body = "{\"moves\": [{\"issue\": \"" + MOVED + "\", \"to\": \"Analyzed\"}]}";

        final long start = System.nanoTime();
        final String preview =
                mvc.perform(
                                post("/projects/" + StandInBoard.PROJECT + "/moves/preview")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        mvc.perform(
                        post("/projects/" + StandInBoard.PROJECT + "/moves")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(Previewed.moves(body, preview)))
                .andExpect(status().isAccepted());
        final Duration answered = Duration.ofNanos(System.nanoTime() - start);
        Optional<Board> shown = Optional.empty();
        while (shown.isEmpty() && System.nanoTime() - start < streamLimit.toNanos()) {
            shown =
                    stream.next(Duration.ofMillis(200))
                            .filter(b -> b.issue(MOVED).orElseThrow().state().equals("Analyzed"));
        }
        final Duration toStream = Duration.ofNanos(System.nanoTime() - start);
        reload.join(WHOLE_READ.multipliedBy(3));
        System.out.println(
                "MEASURED move answered in "
                        + answered.toMillis()
                        + " ms, shown on the stream in "
                        + toStream.toMillis()
                        + " ms, a whole read taking "
                        + WHOLE_READ.toMillis()
                        + " ms of "
                        + StandInBoard.ITEMS
                        + " issues; whole reads after the move: "
                        + (wholeReads.get() - readsBefore)
                        + "; first revision "
                        + revision);

        assertThat(executed)
                .as("the move sent in one execute")
                .singleElement()
                .matches(StandInTracker.Request::writesBoard, "writes the board");
        assertThat(answered)
                .as("the move's answer, at the machines factor %s", limits.machines())
                .isLessThan(answerLimit);
        assertThat(shown)
                .as(
                        "the move on the stream within %d ms, at the machines factor %s",
                        streamLimit.toMillis(), limits.machines())
                .isPresent();
        assertThat(wholeReads.get() - readsBefore).as("whole reads after the move").isZero();
    }
}
