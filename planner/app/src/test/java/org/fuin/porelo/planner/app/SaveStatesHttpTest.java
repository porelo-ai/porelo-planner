package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.contracts.planner.HeldSave;
import org.fuin.porelo.contracts.planner.PendingSave;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A queued save's state as an agent reads it through getSave, and as a window sees it in the
 * board's pending and held saves, over a project whose saves go through the outbox and its worker.
 */
class SaveStatesHttpTest {

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, String> states = new LinkedHashMap<>();

    private int revision = 1;

    private volatile Board current;

    /** Whether the next save waits for {@link #release}. */
    private volatile boolean gated;

    private final CountDownLatch entered = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    /** The issue another writer changes right before the next save of it; empty: none. */
    private volatile String changedUnder = "";

    private final List<Writes> saved = new ArrayList<>();

    @TempDir java.nio.file.Path directory;

    private WorkRecord records;

    private ChangesRegistry changes;

    private Projects projects;

    private MockMvc mvc;

    SaveStatesHttpTest() {
        states.put("AB1", "Backlog");
        states.put("AB4", "Backlog");
        current = board();
    }

    private Board board() {
        final List<Issue> issues = new ArrayList<>();
        states.forEach(
                (id, state) ->
                        issues.add(
                                new Issue(
                                        id,
                                        "porelo-store",
                                        "An issue",
                                        state,
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        org.fuin.porelo.planner.store.Worker.AGENT,
                                        org.fuin.porelo.planner.store.Risk.ORDINARY,
                                        null,
                                        null,
                                        null,
                                        List.of(),
                                        List.of())));
        return new Board(
                new Revision("r" + revision),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Backlog",
                                        "Building",
                                        "Review",
                                        "Finished",
                                        "Rejected"),
                                List.of(),
                                List.of("Finished", "Rejected"))
                        .marked(List.of("Building"), "Review"),
                List.of(),
                issues);
    }

    @BeforeEach
    void serve() throws Exception {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public Board save(final Revision seen, final Writes writes) {
                        if (gated) {
                            gated = false;
                            entered.countDown();
                            try {
                                if (!release.await(30, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("never released");
                                }
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                        }
                        final String under = changedUnder;
                        if (!under.isEmpty() && writes.issues().containsKey(under)) {
                            // Another writer changed the issue since the save was judged.
                            changedUnder = "";
                            synchronized (SaveStatesHttpTest.this) {
                                states.put(under, "Idea");
                                revision++;
                                current = SaveStatesHttpTest.this.board();
                            }
                            throw new StoreException.Changed(List.of(under));
                        }
                        synchronized (SaveStatesHttpTest.this) {
                            saved.add(writes);
                            states.putAll(writes.issues());
                            revision++;
                            current = SaveStatesHttpTest.this.board();
                            return current;
                        }
                    }

                    @Override
                    public org.fuin.porelo.planner.store.Tracker tracker() {
                        return org.fuin.porelo.planner.store.Tracker.adapter("github", "GitHub");
                    }
                };
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        projects =
                TestProjects.of(
                        (project, repository, branch) -> store, records, new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        Duration.ofHours(1),
                        projects.tracker()::held);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(
                                        projects.tracker(),
                                        changes,
                                        new StoreConfiguration().commandQueues(projects.tracker())),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
    }

    @AfterEach
    void close() {
        release.countDown();
        changes.close();
        // Its worker ends first, as at the planner's stop, so it writes no file after the close.
        projects.forgetAll();
        records.close();
    }

    private String move(final String issue, final String to) throws Exception {
        return mvc.perform(
                        post("/projects/alpha/states")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"moves\": [{\"issue\": \""
                                                + issue
                                                + "\", \"to\": \""
                                                + to
                                                + "\"}]}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.items[0].state").value("QUEUED"))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    /**
     * Queues both moves while a save of every issue stands before them, so the worker takes neither
     * before both wait.
     */
    private List<String> queuedTogether(final List<String> first, final List<String> second)
            throws Exception {
        final List<String> saves = new ArrayList<>();
        whileTheirTurnIsTaken(
                () -> {
                    try {
                        saves.add(saveOf(move(first.get(0), first.get(1))));
                        saves.add(saveOf(move(second.get(0), second.get(1))));
                        for (final String save : saves) {
                            assertThat(state(save).path("state").asString())
                                    .as("a save the worker has not taken")
                                    .isEqualTo("QUEUED");
                        }
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return true;
                });
        return saves;
    }

    /** Runs a step while a save of every issue has its turn, behind which later saves wait. */
    private void whileTheirTurnIsTaken(final java.util.function.Supplier<Boolean> step) {
        projects.given("alpha")
                .work()
                .itemSaves()
                .inTurn(
                        board ->
                                SaveNames.items(
                                        board,
                                        board.issues().stream()
                                                .map(org.fuin.porelo.planner.store.Issue::id)
                                                .toList()),
                        gate -> gate.free(step));
    }

    private static String saveOf(final String answer) {
        return JSON.readTree(answer).path("save").asString();
    }

    private JsonNode state(final String save) throws Exception {
        return JSON.readTree(
                mvc.perform(get("/projects/alpha/saves/" + save))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString());
    }

    @Test
    void aSaveIsQueuedThenSavingThenSavedWithItsRevision() throws Exception {
        // Harm: an agent that follows no stream cannot tell a save still waiting from one being
        // written or one that stood, so it moves the same issue again or works on a stale board.
        gated = true;
        final List<String> saves =
                queuedTogether(List.of("AB1", "Building"), List.of("AB1", "Review"));
        final String first = saves.get(0);
        final String second = saves.get(1);
        assertThat(entered.await(10, TimeUnit.SECONDS)).as("the first save at the store").isTrue();

        final JsonNode saving = state(first);
        assertThat(saving.path("state").asString()).as("the save at the store").isEqualTo("SAVING");
        assertThat(saving.path("items").toString()).isEqualTo("[\"AB1\"]");
        assertThat(saving.has("revision")).as("no revision before it stands").isFalse();
        assertThat(state(second).path("state").asString())
                .as("the save behind it")
                .isEqualTo("QUEUED");

        release.countDown();
        final JsonNode written = SaveEnds.ended(mvc, "alpha", first);
        assertThat(written.path("state").asString()).isEqualTo("SAVED");
        assertThat(written.path("revision").asString())
                .as("the revision the save left")
                .isEqualTo("r2");
        assertThat(SaveEnds.ended(mvc, "alpha", second).path("state").asString())
                .isEqualTo("SAVED");
        assertThat(states).containsEntry("AB1", "Review").containsEntry("AB4", "Backlog");
    }

    @Test
    void aPersonsMoveIsJudgedOnWhatTheirPendingSaveLeaves() throws Exception {
        // Harm: a person's second move of an item judged on the state the tracker held before
        // their own first move, so it is queued again or refused for a state the board no
        // longer shows.
        final List<String> answers = new ArrayList<>();
        // Both posted while an earlier save stands, so the first one is still queued.
        whileTheirTurnIsTaken(
                () -> {
                    try {
                        answers.add(move("AB1", "Building"));
                        answers.add(states("AB1", "Building"));
                        answers.add(states("AB1", "Review"));
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return true;
                });

        final JsonNode again = JSON.readTree(answers.get(1));
        assertThat(again.has("save")).as("a move to where the pending save leaves it").isFalse();
        assertThat(again.path("items").get(0).path("state").asString()).isEqualTo("UNCHANGED");
        final JsonNode on = JSON.readTree(answers.get(2));
        assertThat(on.path("items").get(0).path("state").asString())
                .as("a move on from where the pending save leaves it")
                .isEqualTo("QUEUED");
        assertThat(SaveEnds.ended(mvc, "alpha", saveOf(answers.get(0))).path("state").asString())
                .isEqualTo("SAVED");
        assertThat(SaveEnds.ended(mvc, "alpha", saveOf(answers.get(2))).path("state").asString())
                .isEqualTo("SAVED");
        assertThat(states).containsEntry("AB1", "Review");
    }

    /** Posts one move of an issue and answers the body, whatever it queued. */
    private String states(final String issue, final String to) throws Exception {
        return mvc.perform(
                        post("/projects/alpha/states")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"moves\": [{\"issue\": \""
                                                + issue
                                                + "\", \"to\": \""
                                                + to
                                                + "\"}]}"))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    @Test
    void aSaveAnotherWriterChangedUnderEndsHeldWithItsReason() throws Exception {
        // Harm: a refused queued save told as saved, or held without the words the person and the
        // agent act on.
        changedUnder = "AB1";

        final JsonNode held = SaveEnds.ended(mvc, "alpha", saveOf(move("AB1", "Review")));

        assertThat(held.path("state").asString()).isEqualTo("HELD");
        assertThat(held.path("reason").asString())
                .isEqualTo("AB1 was changed elsewhere since it was read.");
        assertThat(held.has("revision")).as("no revision of a save that did not stand").isFalse();
        assertThat(held.path("items").toString()).isEqualTo("[\"AB1\"]");
        assertThat(saved).as("nothing written over the change").isEmpty();
    }

    @Test
    void aSaveNoLongerKeptOrOfAnUnknownProjectIsNotFound() throws Exception {
        // Harm: an unknown save answered as one that waits, so an agent polls it for ever; or an
        // unknown project's save answered with another project's.
        mvc.perform(get("/projects/alpha/saves/a0000000-0000-4000-8000-000000000009"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NeverTaken"));
        mvc.perform(get("/projects/beta/saves/a0000000-0000-4000-8000-000000000009"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("urn:porelo-planner:NoSuchProject"));
    }

    /** The pending saves a frame carries, by id, each with its state. */
    private static Map<String, String> pending(final Changes.Frame frame) {
        final Map<String, String> of = new LinkedHashMap<>();
        frame.held().stream()
                .filter(PendingSave.class::isInstance)
                .map(PendingSave.class::cast)
                .forEach(save -> of.put(save.id(), save.state()));
        return of;
    }

    /** The held saves a frame carries, by id. */
    private static List<String> held(final Changes.Frame frame) {
        return frame.held().stream()
                .filter(HeldSave.class::isInstance)
                .map(HeldSave.class::cast)
                .map(HeldSave::id)
                .toList();
    }

    /** Reads frames until one satisfies the check, or fails after the longest wait. */
    private static Changes.Frame until(
            final Changes.Subscription stream,
            final java.util.function.Predicate<Changes.Frame> check,
            final String what)
            throws Exception {
        final long end = System.nanoTime() + SaveEnds.LONGEST.toNanos();
        Changes.@Nullable Frame last = null;
        while (System.nanoTime() - end < 0) {
            final Optional<Changes.Frame> next = stream.nextFrame(Duration.ofMillis(100));
            if (next.isPresent()) {
                last = next.get();
                if (check.test(last)) {
                    return last;
                }
            }
        }
        throw new AssertionError(
                "No frame " + what + "; the last: " + (last == null ? "none" : last.held()));
    }

    @Test
    void theBoardShowsASaveQueuedThenSavingAndDropsItOnceWritten() throws Exception {
        // Harm: the window's card shows nothing while its move waits or is written, or keeps
        // showing it as saving after it stood.
        final Changes.Subscription stream = changes.subscribe("alpha");
        assertThat(pending(stream.firstFrame())).as("nothing pending at first").isEmpty();
        gated = true;
        final List<String> saves =
                queuedTogether(List.of("AB1", "Building"), List.of("AB1", "Review"));
        final String first = saves.get(0);
        final String second = saves.get(1);
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        final Changes.Frame both =
                until(
                        stream,
                        frame ->
                                "SAVING".equals(pending(frame).get(first))
                                        && "QUEUED".equals(pending(frame).get(second)),
                        "with the first saving and the second queued");
        assertThat(pending(both).keySet()).as("oldest first").containsExactly(first, second);
        final PendingSave line =
                both.held().stream()
                        .filter(PendingSave.class::isInstance)
                        .map(PendingSave.class::cast)
                        .filter(save -> save.id().equals(first))
                        .findFirst()
                        .orElseThrow();
        assertThat(line.changes()).as("the move it writes").isNotEmpty();
        assertThat(line.changes().getFirst().target()).isEqualTo("AB1");

        release.countDown();
        until(stream, frame -> pending(frame).isEmpty(), "with nothing pending");
        assertThat(states).containsEntry("AB1", "Review").containsEntry("AB4", "Backlog");
    }

    @Test
    void aRefusedQueuedSaveMovesFromPendingToHeld() throws Exception {
        // Harm: a refused save vanishes from the board, so the person never learns the move did
        // not stand, or stays shown as saving.
        final Changes.Subscription stream = changes.subscribe("alpha");
        stream.firstFrame();
        changedUnder = "AB1";

        final String save = saveOf(move("AB1", "Review"));

        final Changes.Frame frame =
                until(stream, each -> held(each).contains(save), "with the refused save held");
        assertThat(pending(frame)).as("no longer pending").doesNotContainKey(save);
    }
}
