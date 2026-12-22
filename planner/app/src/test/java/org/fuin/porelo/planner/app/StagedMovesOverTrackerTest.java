package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.model.Version;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.MemoryTracker;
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
 * Issues moved through states in one call over a real tracker store, the board looked at again
 * between the steps: what each issue is answered and what the tracker then holds.
 */
class StagedMovesOverTrackerTest {

    private static final String FORGE = "https://github.com";

    private static final List<String> STATES =
            List.of("Idea", "In analysis", "Analyzed", "Finished", "Rejected");

    private static final int ISSUES = 5;

    /** The issue a person changes meanwhile. */
    private static final int PERSONS = 2;

    private final MemoryTracker memory =
            new MemoryTracker(STATES, new ScopeRef(FORGE + "/example-org/example-project"));

    private final List<IssueRef> refs = new ArrayList<>();

    /** Runs once after the next save the store answered, between two steps of a move. */
    private final AtomicReference<@Nullable Runnable> afterSave = new AtomicReference<>();

    /** Runs once after the tracker wrote, before the store has its answer. */
    private final AtomicReference<@Nullable Runnable> duringSave = new AtomicReference<>();

    /** Every batch sent to the tracker, refused ones too. */
    private final List<Batch> sent = new ArrayList<>();

    @TempDir Path directory;

    private PlanningStore store;

    private WorkRecord records;

    private ChangesRegistry changes;

    private Projects projects;

    private MockMvc mvc;

    @BeforeEach
    void serve() throws Exception {
        for (int i = 0; i < ISSUES; i++) {
            refs.add(memory.seed("Issue " + i, "Idea"));
        }
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        "example-org",
                        IssuesStoreOpener.KIND,
                        "7",
                        ProjectRepository.named(List.of("example-project")),
                        new Workflow(
                                STATES,
                                List.of(new Workflow.Phase("All", STATES)),
                                List.of("Finished", "Rejected")),
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.get(0),
                        "github",
                        FORGE + "/orgs/example-org/projects/7");
        final IssueTracker tracker =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        return memory.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        sent.addAll(batches);
                        final List<BatchResult> results = memory.execute(batches, within);
                        runOnce(duringSave);
                        return results;
                    }
                };
        store =
                looking(
                        new IssuesStoreOpener(
                                        new TokenHold(
                                                origin -> "invented-token-0123456789",
                                                Duration.ofMinutes(1)),
                                        (access, board) -> tracker,
                                        instance -> null,
                                        Duration.ofSeconds(2))
                                .labelling(Runnable::run)
                                .open(project, () -> project));
        store.board();
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> new Work(Map.of(), List.of())),
                        records,
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, projects::queue),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(
                projects,
                "alpha",
                "{\"repository\": \"git@example.org:example-org/example-project.git\"}");
    }

    @AfterEach
    void close() {
        changes.close();
        // Its worker ends first, as at the planner's stop, so it writes no file after the close.
        projects.forgetAll();
        records.close();
    }

    private static void runOnce(final AtomicReference<@Nullable Runnable> hook) {
        final Runnable run = hook.getAndSet(null);
        if (run != null) {
            run.run();
        }
    }

    /** The store given, with {@link #afterSave} run once a write of it was answered. */
    private PlanningStore looking(final PlanningStore inner) {
        return (PlanningStore)
                Proxy.newProxyInstance(
                        PlanningStore.class.getClassLoader(),
                        new Class<?>[] {PlanningStore.class},
                        (self, method, args) -> {
                            final Object answer;
                            try {
                                answer = method.invoke(inner, args);
                            } catch (final InvocationTargetException thrown) {
                                throw thrown.getCause();
                            }
                            if (method.getName().equals("write")) {
                                runOnce(afterSave);
                            }
                            return answer;
                        });
    }

    private String id(final int issue) {
        return "example-project#" + memory.copyOf(refs.get(issue)).number;
    }

    private List<MemoryTracker.Entry> asTheyStand() {
        return refs.stream().map(memory::copyOf).toList();
    }

    /** A look the tracker answers with the issues as they stood earlier. */
    private void lookShows(final List<MemoryTracker.Entry> earlier) {
        showsLate(earlier);
        assertThat(store.board().issue(id(0)).orElseThrow().state())
                .as("the state the late look shows")
                .isEqualTo("Idea");
    }

    private void showsLate(final List<MemoryTracker.Entry> earlier) {
        for (int i = 0; i < ISSUES; i++) {
            earlier.get(i).changedAt = memory.copyOf(refs.get(i)).changedAt;
        }
        memory.lagNextRead(earlier, View.ChangedSince.class);
        store.poll();
    }

    private void personMovesOneBack() {
        memory.asPerson(refs.get(PERSONS), entry -> entry.column = "Idea");
    }

    /** Moves every issue through In analysis to Analyzed and answers the items, in their order. */
    private JsonNode moved() throws Exception {
        final List<String> moves = new ArrayList<>();
        for (int i = 0; i < ISSUES; i++) {
            moves.add(
                    "{\"issue\": \""
                            + id(i)
                            + "\", \"to\": \"Analyzed\", \"through\": [\"In analysis\"]}");
        }
        return answered(moves);
    }

    /** Sends the moves in one call and answers the items, in their order. */
    private JsonNode answered(final List<String> moves) throws Exception {
        final String answer =
                mvc.perform(
                                post("/projects/alpha/states")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"moves\": [" + String.join(",", moves) + "]}"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return new JsonMapper().readTree(answer).path("items");
    }

    private void allStandAtTheirTarget(final JsonNode items) {
        for (int i = 0; i < ISSUES; i++) {
            assertThat(items.path(i).path("state").asString())
                    .as("the answer of issue %s: %s", i, items.path(i))
                    .isEqualTo("QUEUED");
            assertThat(memory.copyOf(refs.get(i)).column)
                    .as("issue %s at the tracker", i)
                    .isEqualTo("Analyzed");
        }
        nothingIsKept();
    }

    /** The person's issue is refused naming the step that stood, every other one is saved. */
    private void onlyThePersonsIsRefused(final JsonNode items, final String column) {
        for (int i = 0; i < ISSUES; i++) {
            assertThat(items.path(i).path("state").asString())
                    .as("the answer of issue %s: %s", i, items.path(i))
                    .isEqualTo(i == PERSONS ? "REFUSED" : "QUEUED");
            assertThat(memory.copyOf(refs.get(i)).column)
                    .as("issue %s at the tracker", i)
                    .isEqualTo(i == PERSONS ? column : "Analyzed");
        }
        final JsonNode refusal = items.path(PERSONS).path("refusal");
        assertThat(refusal.path("title").asString()).as("the refusal").isEqualTo("PartlySaved");
        assertThat(refusal.path("detail").asString())
                .as("the step that stood")
                .contains("In analysis");
        nothingIsKept();
    }

    private void nothingIsKept() {
        assertThat(((ProjectQueue) projects.queue("alpha", projects.store("alpha"))).pending())
                .as("saves kept beside the answer")
                .isEmpty();
    }

    @Test
    void issuesMovedThroughAStateEndAtTheirTargetThoughALookBetweenTheStepsShowsThemAsBefore()
            throws Exception {
        // Harm: a look the tracker answers late between two steps has every issue refused as
        // changed by someone else and left in a state it was only to pass.
        final List<MemoryTracker.Entry> before = asTheyStand();
        afterSave.set(() -> lookShows(before));

        allStandAtTheirTarget(moved());
    }

    @Test
    void issuesEndAtTheirTargetThoughALookDuringTheFirstStepKeepsItsAnswerOffTheBoard()
            throws Exception {
        // Harm: a late look that ends while the first step is written keeps the step's answer off
        // the board, and the next step is judged on that look's older version and refused.
        final List<MemoryTracker.Entry> older = asTheyStand();
        refs.forEach(ref -> memory.asPerson(ref, entry -> entry.title += ", renamed"));
        store.poll();
        duringSave.set(() -> lookShows(older));

        allStandAtTheirTarget(moved());
    }

    @Test
    void anIssueAPersonMovedBackBetweenTheStepsIsRefusedAloneNamingTheStepThatStood()
            throws Exception {
        // Harm: the second step is written over the state a person set meanwhile, one person's
        // move stops the others, or the issue is told as changed though its step stood.
        afterSave.set(
                () -> {
                    personMovesOneBack();
                    store.poll();
                });

        onlyThePersonsIsRefused(moved(), "Idea");
    }

    @Test
    void anIssueAPersonMovedBackUnseenByTheBoardIsRefusedAloneByTheTracker() throws Exception {
        // Harm: no look ran between the steps, so only the tracker knows of the person's move, and
        // its refusal stops every issue of the step or is judged again over that move.
        afterSave.set(this::personMovesOneBack);

        onlyThePersonsIsRefused(moved(), "Idea");
    }

    @Test
    void anIssueAPersonEditedBetweenTheStepsIsRefusedAlone() throws Exception {
        // Harm: a step judged before a person's edit is written on top of it unseen, or stops the
        // issues nobody touched.
        afterSave.set(
                () -> {
                    memory.asPerson(refs.get(PERSONS), entry -> entry.title = "Renamed");
                    store.poll();
                });

        onlyThePersonsIsRefused(moved(), "In analysis");
        assertThat(memory.copyOf(refs.get(PERSONS)).title).as("the edit").isEqualTo("Renamed");
    }

    @Test
    void anIssueAPersonMovedDuringTheFirstStepIsNotMovedOnFromWhereThePersonPutIt()
            throws Exception {
        // Harm: a look during the first step holds a person's newer move, and the next step takes
        // that move's version for its own and writes over it.
        duringSave.set(
                () -> {
                    memory.asPerson(refs.get(PERSONS), entry -> entry.column = "Rejected");
                    store.poll();
                });

        onlyThePersonsIsRefused(moved(), "Rejected");
    }

    private Version versionAtTheTracker(final int issue) {
        final IssueRef ref = refs.get(issue);
        return Objects.requireNonNull(
                        memory.read(new View.Issues(List.of(ref), Set.of()), Progress.NONE)
                                .issues()
                                .get(ref))
                .version();
    }

    @Test
    void whatATryRefusedForOneIssueWroteIsSavedThoughALateLookShowsItAsBefore() throws Exception {
        // Harm: the issues a step wrote before one of them was refused are sent again on the
        // versions a late look shows, so the tracker refuses writes it holds already. The refused
        // one, moved by a person to the step's own state, goes on from there.
        final List<MemoryTracker.Entry> before = new ArrayList<>(asTheyStand());
        memory.asPerson(refs.get(PERSONS), entry -> entry.column = "In analysis");
        before.set(PERSONS, memory.copyOf(refs.get(PERSONS)));
        afterSave.set(() -> lookShows(before));

        allStandAtTheirTarget(moved());
        assertThat(sent)
                .as("what was sent of an issue nobody else touched: one batch for each step")
                .filteredOn(
                        batch ->
                                batch.commands().stream()
                                        .anyMatch(
                                                command ->
                                                        command instanceof Command.OnIssue on
                                                                && on.issue().equals(refs.get(0))))
                .hasSize(2);
    }

    @Test
    void whatTheLastStepWroteBesideARefusedIssueIsSavedThoughALateLookShowsItAsBefore()
            throws Exception {
        // Harm: as above for the target itself: issues that stand there are told as moved in part.
        afterSave.set(
                () -> {
                    final List<MemoryTracker.Entry> older = new ArrayList<>(asTheyStand());
                    personMovesOneBack();
                    older.set(PERSONS, memory.copyOf(refs.get(PERSONS)));
                    afterSave.set(
                            () -> {
                                showsLate(older);
                                assertThat(store.board().issue(id(0)).orElseThrow().state())
                                        .as("the state the late look shows")
                                        .isEqualTo("In analysis");
                            });
                });

        onlyThePersonsIsRefused(moved(), "Idea");
    }

    @Test
    void anIssueAPersonMovedToTheTargetMeanwhileIsToldThatTheReasonIsNotKept() throws Exception {
        // Harm: a person's move to the same state passes for the planner's own, and the reason the
        // call gave for closing the issue is left out without a word.
        afterSave.set(
                () -> {
                    memory.asPerson(refs.get(0), entry -> entry.column = "Idea");
                    memory.asPerson(refs.get(1), entry -> entry.column = "Rejected");
                    store.poll();
                });

        final JsonNode items = answered(List.of(rejected(0, true), rejected(1, false)));

        assertThat(items.path(0).path("state").asString())
                .as("the issue moved back: %s", items.path(0))
                .isEqualTo("REFUSED");
        assertThat(items.path(1).path("state").asString())
                .as("the issue a person rejected: %s", items.path(1))
                .isEqualTo("REFUSED");
        assertThat(items.path(1).path("refusal").path("detail").asString())
                .as("why")
                .contains("a reason goes only with the move that closes it");
        nothingIsKept();
    }

    @Test
    void anIssueAPersonMovedOnToTheTargetBetweenTheStepsIsNotToldAsSaved() throws Exception {
        // Harm: the planner claims a person's move as its own, and nobody learns that the reason
        // of the call is not kept.
        afterSave.set(
                () -> {
                    memory.asPerson(refs.get(0), entry -> entry.column = "Idea");
                    memory.asPerson(refs.get(1), entry -> entry.column = "Rejected");
                    store.poll();
                });

        final JsonNode items = answered(List.of(rejected(0, true), rejected(1, true)));

        assertThat(items.path(1).path("state").asString())
                .as("the issue a person rejected: %s", items.path(1))
                .isEqualTo("REFUSED");
        assertThat(items.path(1).path("refusal").path("detail").asString())
                .as("the step that stood")
                .contains("In analysis");
        nothingIsKept();
    }

    private String rejected(final int issue, final boolean through) {
        return "{\"issue\": \""
                + id(issue)
                + "\", \"to\": \"Rejected\", \"reason\": \"Not worth it.\""
                + (through ? ", \"through\": [\"In analysis\"]}" : "}");
    }

    @Test
    void aStepAPersonTookBackExactlyIsNotTakenAgainThoughItsVersionCameBack() throws Exception {
        // Harm: a version made of the content, as GitHub's is, stands after the person's undo as it
        // did before the step, so the undo passes for a late look and is written over.
        final Version before = versionAtTheTracker(PERSONS);
        afterSave.set(
                () -> {
                    assertThat(versionAtTheTracker(PERSONS))
                            .as("the version the step left")
                            .isNotEqualTo(before);
                    personMovesOneBack();
                    assertThat(versionAtTheTracker(PERSONS))
                            .as("the version after the person took the step back")
                            .isEqualTo(before);
                    store.poll();
                });

        onlyThePersonsIsRefused(moved(), "Idea");
    }
}
