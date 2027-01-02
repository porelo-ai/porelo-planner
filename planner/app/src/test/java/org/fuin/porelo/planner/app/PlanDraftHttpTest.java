package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A plan is drafted from chosen issues, read with its checks, changed, deleted and released as a
 * running plan of its own over the person's socket, as the description answers it.
 */
class PlanDraftHttpTest {

    /** The project's work rules. */
    static final Work RULES =
            new Work(
                    Map.of(
                            "Building",
                            new WorkRule(
                                    List.of("Backlog"),
                                    "Review",
                                    null,
                                    null,
                                    WorkRule.Per.REPOSITORY,
                                    List.of("AGENT"),
                                    "Build {story}: {issues}; {tasks}",
                                    Map.of("codex", "model-a"),
                                    Roles.forRule(null, null))),
                    List.of());

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PLANS = "/projects/project/plans";
    private static final String CANDIDATES = "/projects/project/plan-candidates";
    private static final String ONE = "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"}]}";

    private MockMvc mvc;
    private Board board;
    private Projects projects;
    private PlanningStore store;

    /** This planner's host id, which a restart keeps. */
    private final String host = java.util.UUID.randomUUID().toString();

    /** The work rules the planner reads, which a test may change. */
    private Work rules = RULES;

    private final WorkRecord records = new WorkRecord(Map.of(), true);

    /** The plans' changes the work record tells, which the plans' stream follows. */
    private final PlanChanges planChanges = new PlanChanges();

    /** Runs once after the next write stands on the board, before its caller hears of it. */
    private @Nullable Runnable afterWrite;

    /** Runs once in place of the next write, as a tracker that refuses it. */
    private @Nullable Runnable insteadOfWrite;

    /** What the planner holds of the installation, and what Porelo answers when asked anew. */
    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.ready());

    private final AtomicReference<Installation.Fact> installationNow =
            new AtomicReference<>(Installation.Fact.ready());

    static Board startBoard() {
        return new Board(
                new Revision("board@1"),
                // The backlog is the state before the first measured one.
                new Workflow(
                                List.of("Backlog", "Building", "Review", "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Building"))
                        .marked(List.of("Building"), "Review"),
                List.of(
                        story("ST1", "AA1", "AA3"),
                        story("ST2", "AA2"),
                        story("ST3", "AA5"),
                        story("ST4", "AA4")),
                List.of(
                        issue("AA1", 60.0),
                        issue("AA2", 30.0),
                        issue("AA3", 45.0),
                        issue("AA4", null),
                        issue("AA5", 20.0),
                        issue("NS1", 15.0)),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")));
    }

    /** Whether the board has the text field Plan. */
    private boolean planField = true;

    @BeforeEach
    void serveAFakeBoardThroughTheRealControllersAndAdvice() {
        board = startBoard();
        store =
                new PlanningStore() {
                    /** The board keeps the field Plan, which a release marks. */
                    @Override
                    public boolean keepsPlanMarks() {
                        return planField;
                    }

                    @Override
                    public Board board() {
                        return board;
                    }

                    @Override
                    public java.util.Optional<org.fuin.porelo.planner.store.Revision> held() {
                        return java.util.Optional.of(board.revision());
                    }

                    @Override
                    public Board refresh() {
                        return board;
                    }

                    /** Writes the states and the field Plan, as the tracker does. */
                    @Override
                    public Board save(final Revision revision, final Writes writes) {
                        final Runnable instead = insteadOfWrite;
                        if (instead != null) {
                            insteadOfWrite = null;
                            instead.run();
                        }
                        board = written(board, writes);
                        final Runnable hook = afterWrite;
                        if (hook != null) {
                            afterWrite = null;
                            hook.run();
                        }
                        return board;
                    }

                    /** Writes the blockers of a release, as the tracker does. */
                    @Override
                    public Board setBlockedBy(
                            final Revision revision, final String issue, final List<String> by) {
                        board =
                                on(
                                        board,
                                        board.stories(),
                                        board.issues().stream()
                                                .map(
                                                        i ->
                                                                i.id().equals(issue)
                                                                        ? i.withBlockedBy(by)
                                                                        : i)
                                                .toList());
                        return board;
                    }
                };
        serve(records);
    }

    /** Serves the projects over a work record, as a start of the planner does. */
    private void serve(final WorkRecord record) {
        projects = opened(record);
        projects.put("project", "https://example.org/p/project.git", null);
        record.onPlanWritten(project -> planChanges.told());
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        java.time.Duration.ofHours(1),
                        java.util.concurrent.Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                RunOperations.over(projects, changes),
                                new PlanController(new PlanService(projects, changes)),
                                new PlanEventsController(
                                        new PlanListService(
                                                projects, (project, since) -> List.of()),
                                        planChanges,
                                        java.time.Duration.ofHours(1),
                                        java.time.Duration.ofMillis(100)))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(new AccessFilter(PlannerRun.random()))
                        .build();
    }

    /** The planner's projects over the fake board and the work record given. */
    private Projects opened(final WorkRecord record) {
        return TestProjects.of(
                Openers.ruled(() -> store, () -> rules),
                record,
                new RunnerQueues(),
                new Installation() {
                    @Override
                    public Fact read() {
                        return installation.get();
                    }

                    @Override
                    public Fact readForRelease() {
                        return installationNow.get();
                    }
                },
                host);
    }

    @Test
    void aPlanReleasedChangedOrDeletedInAnotherWindowIsEachToldOnThePlansStream() throws Exception {
        // Harm: the Plans page of a window shows a plan as it was before another window released
        // it, moved an issue of it or deleted it, until the person opens the page again.
        final MockHttpServletResponse events =
                mvc.perform(get("/plans/events").with(PersonCalls.mvc())).andReturn().getResponse();
        PlansStream.within(
                () -> PlansStream.numbers(events).size() == 1, "the first event", events);

        released(ONE);
        final int afterRelease = settled(events, 1, "an event after the release");

        // A move of the running plan's issue writes its event with the run's record.
        final MockHttpServletResponse moved =
                mvc.perform(
                                post("/projects/project/states")
                                        .contentType("application/json")
                                        .content(
                                                "{\"moves\":[{\"issue\":\"AA1\",\"to\":\"Review\"}]}")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        assertThat(moved.getStatus())
                .as("the move taken, with body %s", moved.getContentAsString())
                .isEqualTo(202);
        final int afterMove = settled(events, afterRelease, "an event after the move");

        final JsonNode made =
                json(create("{\"issues\":[{\"issue\":\"AA2\",\"story\":\"ST2\"}]}"), 200);
        final int afterDraft = settled(events, afterMove, "an event after the draft");
        assertThat(remove(made.path("id").asString(), made.path("revision").asLong()).getStatus())
                .as("the draft deleted")
                .isEqualTo(204);
        settled(events, afterDraft, "an event after the deletion");
    }

    /**
     * Waits for an event after the {@code before} ones, then for the stream to stay quiet for a
     * while, so the next change is told by an event of its own.
     */
    private static int settled(
            final MockHttpServletResponse events, final int before, final String what)
            throws Exception {
        PlansStream.within(() -> PlansStream.numbers(events).size() > before, what, events);
        Thread.sleep(400);
        return PlansStream.numbers(events).size();
    }

    @Test
    void theMarksOfAReleaseAStopCutOffAreClearedAfterTheNextStart() throws Exception {
        // Harm: a stop between a plan's marks and its release leaves marks nobody knows of, which
        // keep every planner off the issues until a person clears the field by hand.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        afterWrite =
                () -> {
                    throw new AssertionError("stopped");
                };
        final Plans draft = projects.work("project").plans(id);
        assertThatThrownBy(
                        () ->
                                projects.work("project")
                                        .releases()
                                        .release(
                                                java.util.Objects.requireNonNull(draft),
                                                made.path("revision").asLong(),
                                                new org.fuin.porelo.planner.core.plan.PlanDrafts
                                                        .Given(
                                                        java.time.Instant.parse(
                                                                "" + PlanEnds.END + ""),
                                                        org.fuin.porelo.planner.core.plan.PlanRules
                                                                .TOKENS),
                                                "project"))
                .as("the planner stops as the marks stand")
                .isInstanceOf(AssertionError.class);
        assertThat(board.issue("AA1").orElseThrow().plan())
                .as("the mark stands, the plan does not run")
                .isEqualTo(projects.host() + "/" + id);

        projects.work("project").clearEndedMarks();

        assertThat(board.issue("AA1").orElseThrow().plan()).as("the mark is cleared").isNull();
        assertThat(listed("DRAFT")).as("the draft is left as it was").containsExactly(id);
    }

    @Test
    void aRunningPlanKeepsItsMarksWhileTheInstallationIsNotKnown() throws Exception {
        // Harm: a running plan loses its hold on its issues because the planner could not tell for
        // a moment whether the homeserver is installed, and another planner starts them too.
        final String id = released(ONE);
        final org.fuin.porelo.planner.core.WorkRun.Record record =
                records.open("project", "https://example.org/p/project.git", null);
        record.locked(
                session -> {
                    session.write(
                            session.read()
                                    .withMarkings(
                                            session.read().generation() + 1,
                                            Map.of(
                                                    id,
                                                    new org.fuin.porelo.planner.core.work.Marking(
                                                            List.of(
                                                                    java.util
                                                                            .UUID
                                                                            .randomUUID()
                                                                            .toString()),
                                                            List.of("AA1")))));
                    return true;
                });
        for (final Installation.Fact fact :
                List.of(
                        Installation.Fact.unreadable("It did not answer."),
                        Installation.Fact.homeserverMissing())) {
            installation.set(fact);

            projects.work("project").clearEndedMarks();

            assertThat(board.issue("AA1").orElseThrow().plan())
                    .as("the mark of the running plan: %s", fact.kind())
                    .isEqualTo(projects.host() + "/" + id);
        }
    }

    @Test
    void aDraftIsMadeUnderAnIdOfItsOwnReadWithItsIssuesAndListedBesideTheRunningPlan()
            throws Exception {
        // Harm: a draft overwrites or joins the running plan, loses the person's choices, or is
        // not found again under its id.
        final String running = released("{\"issues\":[{\"issue\":\"AA5\",\"story\":\"ST3\"}]}");

        final JsonNode made =
                json(
                        create(
                                """
                                {"issues":[{"issue":"AA1","story":"ST1"},
                                {"issue":"AA2","story":"ST2"},{"issue":"NS1"}]}
                                """),
                        200);

        final String id = made.path("id").asString();
        assertThat(id).as("an id of its own").isNotEqualTo(running).matches("[a-z0-9-]{1,64}");
        assertThat(made.path("revision").asLong()).as("its first revision").isPositive();
        assertThat(made.path("checks")).as("nothing stands against it").isEmpty();
        final JsonNode read = json(read(PLANS + "/" + id + "/draft"), 200);
        assertThat(read.path("issues").toString())
                .as("the issues in the person's order, each with its story")
                .isEqualTo(
                        "[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                + "{\"issue\":\"AA2\",\"story\":\"ST2\"},"
                                + "{\"issue\":\"NS1\"}]");
        assertThat(listed("DRAFT")).as("listed as a draft").containsExactly(id);
        assertThat(listed("RUNNING")).as("the running plan as it was").containsExactly(running);
        assertThat(json(read(PLANS + "/" + running + "/draft"), 404).path("title").asString())
                .as("a running plan is no draft")
                .isEqualTo("NoPlan");
    }

    // Harm: the plan's own read of a draft names no measurement while the draft's read names the
    // measured one, so the window shows two factors for the same draft.
    @Test
    void aDraftReadAsAPlanNamesTheCalibrationItsReleaseWouldUseNow() throws Exception {
        PlanCalibrationTest.finish(
                records.open("project", "https://example.org/p/project.git", null), "measured", 3);
        final String id = json(create(ONE), 200).path("id").asString();

        final JsonNode plan = json(read(PLANS + "/" + id), 200).path("calibration");
        final JsonNode draft = json(read(PLANS + "/" + id + "/draft"), 200).path("plan");

        assertThat(plan.path("source").asString())
                .as("the plan's read names the measurement")
                .isEqualTo("MEASURED");
        assertThat(plan.path("factor").asDouble())
                .as("the factor of the three stories measured")
                .isEqualTo(0.25);
        assertThat(plan)
                .as("the same calibration as the draft's read")
                .isEqualTo(draft.path("calibration"));
    }

    @Test
    void aDraftIsAnsweredWithItsPlanPlacedEmptyOrNotAndEachChangeWithTheNewOne() throws Exception {
        // Harm: the window shows no picture of a draft, or the one of another revision, or shows a
        // time for an issue nobody estimated.
        final JsonNode empty = json(create("{\"issues\":[]}"), 200);

        final JsonNode none = empty.path("plan");
        assertThat(none.path("state").asString()).as("a draft's plan").isEqualTo("DRAFT");
        assertThat(none.path("stories").isArray()).as("stories named").isTrue();
        assertThat(none.path("stories")).as("no story").isEmpty();
        assertThat(none.path("placements").isArray()).as("placements always named").isTrue();
        assertThat(none.path("placements")).as("no placement").isEmpty();

        final String id = empty.path("id").asString();
        final JsonNode set =
                json(
                        putDraft(
                                id,
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA4\",\"story\":\"ST4\"}],"
                                        + "\"seen\":{\"revision\":"
                                        + empty.path("revision").asLong()
                                        + "}}"),
                        200);

        final JsonNode plan = set.path("plan");
        assertThat(plan.path("id").asString()).as("the draft's id").isEqualTo(id);
        assertThat(plan.path("revision").asLong())
                .as("the revision the change made")
                .isEqualTo(set.path("revision").asLong());
        assertThat(set.path("checks").get(0).path("kind").asString())
                .as("the open check stops no picture")
                .isEqualTo("NO_ESTIMATE");
        final Map<String, JsonNode> placed = new java.util.LinkedHashMap<>();
        // The steps beside each build are placements of their own kinds.
        plan.path("placements")
                .forEach(
                        each -> {
                            if (each.path("kind").asString().equals("GROUP")) {
                                placed.put(each.path("group").asString(), each);
                            }
                        });
        assertThat(placed.keySet())
                .as("both issues placed")
                .containsExactlyInAnyOrder("ST1:AA1", "ST4:AA4");
        assertThat(placed.get("ST1:AA1").path("title").asString())
                .as("with its title")
                .isEqualTo("Issue AA1");
        assertThat(placed.get("ST1:AA1").has("start")).as("with its time").isTrue();
        assertThat(placed.get("ST1:AA1").has("unestimated")).as("absent for AA1").isFalse();
        assertThat(placed.get("ST4:AA4").path("unestimated").asBoolean(false))
                .as("AA4 marked")
                .isTrue();
        final List<String> again = new java.util.ArrayList<>();
        json(read(PLANS + "/" + id + "/draft"), 200)
                .path("plan")
                .path("placements")
                .forEach(
                        each -> {
                            // The steps beside each build are placements of their own kinds.
                            if (each.path("kind").asString().equals("GROUP")) {
                                again.add(each.path("group").asString());
                            }
                        });
        assertThat(again).as("read again").hasSize(2);
        final JsonNode brief = json(read(PLANS + "/" + id + "/draft?placements=false"), 200);
        assertThat(brief.path("plan").has("placements")).as("left out when asked").isFalse();
        assertThat(brief.path("checks")).as("its checks stay").hasSize(1);
        assertThat(kinds(id)).as("no event but the two changes").hasSize(2);
    }

    @Test
    void aDraftNamesAnIssueARunningPlanHoldsAndHowItIsSettled() throws Exception {
        // Harm: a released plan takes an issue another plan works, so two tasks build it.
        final String running = released(ONE);

        final JsonNode made = json(create(ONE), 200);

        final JsonNode check = made.path("checks").get(0);
        assertThat(check.path("kind").asString()).as("the check").isEqualTo("HELD_BY_PLAN");
        assertThat(check.path("issue").asString()).as("its issue").isEqualTo("AA1");
        assertThat(check.path("names").asString()).as("the plan holding it").isEqualTo(running);
        assertThat(check.path("settles").toString()).as("how").isEqualTo("[\"LEAVE_OUT\"]");
    }

    @Test
    void aReleaseWhoseMarkAnotherPlannerSetFirstNamesThatPlanAndOverwritesNothing()
            throws Exception {
        // Harm: the person is told only that the issue changed, and opens the draft again to learn
        // that another plan took it; or the release writes its mark over the other plan's.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        insteadOfWrite =
                () -> {
                    board = written(board, Writes.plans(Map.of("AA1", "other-host/plan-9")));
                    throw new StoreException.Changed(List.of("AA1"));
                };

        final JsonNode refused = json(release(id, made.path("revision").asLong()), 409);

        assertThat(refused.path("title").asString()).as("the refusal").isEqualTo("DraftNotReady");
        final JsonNode check = refused.path("parameters").path("checks").get(0);
        assertThat(check.path("kind").asString()).as("the check").isEqualTo("HELD_BY_PLAN");
        assertThat(check.path("issue").asString()).as("its issue").isEqualTo("AA1");
        assertThat(check.path("names").asString()).as("the plan holding it").isEqualTo("plan-9");
        assertThat(listed("RUNNING")).as("no plan runs").isEmpty();
        assertThat(listed("DRAFT")).as("the draft stays").containsExactly(id);
    }

    @Test
    void aReleaseWhoseIssueChangedOtherwiseIsStillToldAsChanged() throws Exception {
        // Harm: a change that leaves no check open is hidden behind a refusal that names nothing.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        insteadOfWrite =
                () -> {
                    throw new StoreException.Changed(List.of("AA1"));
                };

        final JsonNode refused = json(release(id, made.path("revision").asLong()), 409);

        assertThat(refused.path("title").asString()).as("the refusal").isEqualTo("ItemChanged");
        assertThat(board.issue("AA1").orElseThrow().plan()).as("no mark written").isNull();
        assertThat(listed("RUNNING")).as("no plan runs").isEmpty();
    }

    @Test
    void aReleaseWhileACheckIsOpenIsRefusedNamingItAndChangesNothingThenGoesOnceSettled()
            throws Exception {
        // Harm: work starts on an issue nobody estimated, or a refused release leaves half a plan.
        final JsonNode made =
                json(
                        create(
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA4\",\"story\":\"ST4\"}]}"),
                        200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();
        assertThat(made.path("checks").get(0).path("kind").asString())
                .as("the open check")
                .isEqualTo("NO_ESTIMATE");

        final JsonNode refused = json(release(id, seen), 409);

        assertThat(refused.path("title").asString()).as("the refusal").isEqualTo("DraftNotReady");
        final JsonNode check = refused.path("parameters").path("checks").get(0);
        assertThat(check.path("kind").asString()).as("the check named").isEqualTo("NO_ESTIMATE");
        assertThat(check.path("issue").asString()).as("its issue").isEqualTo("AA4");
        assertThat(json(read(PLANS + "/" + id + "/draft"), 200).path("revision").asLong())
                .as("the draft unchanged")
                .isEqualTo(seen);
        assertThat(listed("RUNNING")).as("no plan runs").isEmpty();
        assertThat(projects.work("project").work("ST1")).as("no story ordered").isNull();

        final JsonNode settled =
                json(
                        putDraft(
                                id,
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"}],"
                                        + "\"seen\":{\"revision\":"
                                        + seen
                                        + "}}"),
                        200);
        assertThat(settled.path("checks")).as("settled by leaving it out").isEmpty();
        final JsonNode released = json(release(id, settled.path("revision").asLong()), 200);
        assertThat(released.path("plan").path("state").asString())
                .as("released")
                .isEqualTo("RUNNING");
    }

    @Test
    void aReleaseWhoseRoleNamesAToolNotReleasedIsRefusedAndChangesNothingThenGoesOnceItIs()
            throws Exception {
        // Harm: a plan runs whose tasks Porelo refuses one by one, or a refused release leaves a
        // mark or half a plan behind.
        rules = Roles.withTools(RULES, "Building", "planner");
        final java.util.concurrent.atomic.AtomicReference<
                        org.fuin.porelo.planner.core.porelo.ToolReleases.Answer>
                answer =
                        new java.util.concurrent.atomic.AtomicReference<>(
                                new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer
                                        .NotReleased("planner", "access read"));
        projects.tools(
                new org.fuin.porelo.planner.core.ToolCheck((project, tools) -> answer.get()));
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();
        final Board before = board;

        refusedAndUnchanged(id, seen, 409, "ToolNotReleased", kinds(id), before);
        assertThat(json(release(id, seen), 409).path("parameters").path("entry").asString())
                .as("the entry")
                .isEqualTo("access read");
        assertThat(json(release(id, seen + 1), 409).path("title").asString())
                .as("a draft changed since is told as that")
                .isEqualTo("PlanChanged");

        answer.set(new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer.Released());
        json(release(id, seen), 200);
        assertThat(listed("RUNNING")).as("released").containsExactly(id);
    }

    @Test
    void aReleaseWhileTheHomeserverIsBeingRemovedIsRefusedAndChangesNothingThenGoesOnceItIsBack()
            throws Exception {
        // Harm: a plan starts whose agents lose the homeserver they write to each other over, or
        // a refused release leaves a mark, an order or half a plan behind.
        final String running = released("{\"issues\":[{\"issue\":\"AA5\",\"story\":\"ST3\"}]}");
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();
        final List<String> kinds = kinds(id);
        final Board before = board;

        // The answer kept from before still says it is there.
        installationNow.set(Installation.Fact.homeserverRemoving());
        refusedAndUnchanged(id, seen, 409, "HomeserverBeingRemoved", kinds, before);

        installation.set(Installation.Fact.homeserverRemoving());
        refusedAndUnchanged(id, seen, 409, "HomeserverBeingRemoved", kinds, before);
        assertThat(listed("RUNNING")).as("what runs goes on").containsExactly(running);
        final JsonNode changed =
                json(
                        putDraft(
                                id,
                                "{\"issues\":[{\"issue\":\"AA2\",\"story\":\"ST2\"}],"
                                        + "\"seen\":{\"revision\":"
                                        + seen
                                        + "}}"),
                        200);

        installationNow.set(Installation.Fact.unreadable("The installation answer is missing."));
        refusedAndUnchanged(
                id,
                changed.path("revision").asLong(),
                503,
                "InstallationUnreadable",
                kinds(id),
                before);
        installationNow.set(Installation.Fact.homeserverMissing());
        refusedAndUnchanged(
                id,
                changed.path("revision").asLong(),
                403,
                "PlansNeedHomeserver",
                kinds(id),
                before);

        installation.set(Installation.Fact.ready());
        installationNow.set(Installation.Fact.ready());
        json(release(id, changed.path("revision").asLong()), 200);
        assertThat(listed("RUNNING")).as("released once it is back").contains(id);
    }

    private void refusedAndUnchanged(
            final String id,
            final long seen,
            final int status,
            final String name,
            final List<String> kinds,
            final Board before)
            throws Exception {
        assertThat(json(release(id, seen), status).path("title").asString())
                .as("the refusal")
                .isEqualTo(name);
        assertThat(listed("DRAFT")).as("still a draft").containsExactly(id);
        assertThat(kinds(id)).as("no event written").isEqualTo(kinds);
        assertThat(board).as("no issue marked").isEqualTo(before);
        assertThat(projects.work("project").work("ST1")).as("no order made").isNull();
    }

    @Test
    void aReleaseStartsAPlanOfItsOwnBesideTheRunningOneAndOrdersEachStoryByItself()
            throws Exception {
        // Harm: a release joins the running plan, changes its scope, orders a story's other
        // issues, or one refused order stops the rest.
        final String running = released("{\"issues\":[{\"issue\":\"AA5\",\"story\":\"ST3\"}]}");
        final List<String> before = kinds(running);
        final JsonNode made =
                json(
                        create(
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA2\",\"story\":\"ST2\"},"
                                        + "{\"issue\":\"NS1\"}]}"),
                        200);
        final String id = made.path("id").asString();

        final JsonNode released = json(release(id, made.path("revision").asLong()), 200);

        final JsonNode plan = released.path("plan");
        assertThat(plan.path("id").asString()).as("the draft's own id").isEqualTo(id);
        assertThat(plan.path("state").asString()).as("it runs").isEqualTo("RUNNING");
        final List<String> owners = new ArrayList<>();
        plan.path("stories")
                .forEach(
                        each ->
                                owners.add(
                                        each.has("story")
                                                ? each.path("story").asString()
                                                : each.path("issue").asString()));
        assertThat(owners).as("exactly the draft's").containsExactly("ST1", "ST2", "NS1");
        final JsonNode orders = released.path("orders");
        assertThat(orders).as("one order per story and issue of no story").hasSize(3);
        for (final int at : List.of(0, 1)) {
            assertThat(orders.get(at).path("offers")).as("%s ordered", at).isNotEmpty();
            assertThat(orders.get(at).has("refused")).as("%s not refused", at).isFalse();
        }
        assertThat(orders.get(0).path("issues").toString())
                .as("the story's chosen issue alone, not its other one")
                .isEqualTo("[\"AA1\"]");
        assertThat(orders.get(2).path("run").asString()).as("the issue").isEqualTo("NS1");
        assertThat(orders.get(2).path("refused").asString())
                .as("named, the others run")
                .isEqualTo("IssueOfNoStory");
        assertThat(projects.work("project").work("ST1").plan())
                .as("the story's run in the released plan")
                .isEqualTo(id);
        assertThat(projects.work("project").work("ST3").plan())
                .as("the running plan's run where it was")
                .isEqualTo(running);
        assertThat(listed("RUNNING")).as("both run").containsExactlyInAnyOrder(running, id);
        assertThat(kinds(running))
                .as("the running plan's log as it was")
                .startsWith(before.toArray(String[]::new));
        assertThat(since(running, before))
                .as("the running plan's log takes no scope of the release")
                .doesNotContain("SCOPE_CHANGED", "RUN_ORDERED");
        assertThat(kinds(id))
                .as("started once, then each order told")
                .startsWith("DRAFT_CHANGED", "PLAN_STARTED")
                .containsSubsequence("RUN_ORDERED", "RUN_ORDERED", "RUN_ORDERED");
    }

    @Test
    void aStoryARunningPlanHoldsIsNamedHeldAndNeitherJoinedNorReleasedInAnotherPlan()
            throws Exception {
        // Harm: a story's further issue released on its own lands in the plan its run is in, or
        // starts in a second plan beside the plan that holds the story.
        final String running = released(ONE);
        final List<String> before = kinds(running);
        final JsonNode made =
                json(create("{\"issues\":[{\"issue\":\"AA3\",\"story\":\"ST1\"}]}"), 200);
        assertThat(made.path("checks").toString())
                .as("the further issue's story is held by the running plan")
                .contains("\"kind\":\"STORY_HELD\"", "\"issue\":\"AA3\"", running);
        final String id = made.path("id").asString();

        assertThat(json(release(id, made.path("revision").asLong()), 409).path("title").asString())
                .as("refused while the check is open")
                .isEqualTo("DraftNotReady");

        assertThat(since(running, before))
                .as("the running plan takes nothing of it")
                .doesNotContain("SCOPE_CHANGED", "RUN_ORDERED");
        assertThat(listed("RUNNING"))
                .as("only the plan that holds it runs")
                .containsExactly(running);
    }

    @Test
    void aStartOfNoPlanOnAStoryARunningPlanHoldsIsRefusedNamingThePlan() throws Exception {
        // Harm: the person's start from the board joins or replaces the running plan's run of the
        // story, or is refused without the plan that holds it named.
        final String running = released(ONE);
        final List<String> before = kinds(running);

        final JsonNode proposal =
                json(
                        mvc.perform(
                                        post("/projects/project/stories/ST1/proposal")
                                                .contentType("application/json")
                                                .content("{\"to\":\"Building\"}")
                                                .with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse(),
                        409);
        final JsonNode refused =
                json(
                        mvc.perform(
                                        post("/projects/project/stories/ST1/work")
                                                .contentType("application/json")
                                                .content(
                                                        "{\"project\":\"project\",\"story\":\"ST1\","
                                                                + "\"to\":\"Building\",\"mode\":\"AGENT\","
                                                                + "\"seen\":"
                                                                + Seens.of(board)
                                                                + "}")
                                                .with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse(),
                        409);

        assertThat(proposal.path("title").asString())
                .as("the proposal refused")
                .isEqualTo("PlanRunning");
        assertThat(refused.path("title").asString())
                .as("the Start refused")
                .isEqualTo("PlanRunning");
        assertThat(refused.toString()).as("the plan named").contains(running);
        assertThat(since(running, before)).as("the plan's log as it was").isEmpty();
        assertThat(projects.work("project").snapshot().runs().keySet())
                .as("the plan's run alone")
                .containsExactly("ST1@" + running);
    }

    @Test
    void aDeletedDraftIsAnsweredByNoPathAndAStaleOrUnknownDraftIsRefused() throws Exception {
        // Harm: a deleted draft comes back, or a change made on what another window replaced.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();

        assertThat(
                        json(
                                        putDraft(
                                                id,
                                                "{\"issues\":[],\"seen\":{\"revision\":"
                                                        + (seen + 1)
                                                        + "}}"),
                                        409)
                                .path("title")
                                .asString())
                .as("a stale change")
                .isEqualTo("PlanChanged");
        assertThat(json(release(id, seen + 1), 409).path("title").asString())
                .as("a stale release")
                .isEqualTo("PlanChanged");
        assertThat(remove(id, seen + 1).getStatus()).as("a stale delete").isEqualTo(409);
        assertThat(json(read(PLANS + "/no-such-plan/draft"), 404).path("title").asString())
                .as("an unknown draft")
                .isEqualTo("NoPlan");

        assertThat(remove(id, seen).getStatus()).as("deleted").isEqualTo(204);

        assertThat(listed("DRAFT")).as("no longer listed").isEmpty();
        assertThat(listed("ENDED")).as("nor as ended").isEmpty();
        for (final MockHttpServletResponse after :
                List.of(
                        read(PLANS + "/" + id + "/draft"),
                        read(PLANS + "/" + id),
                        release(id, seen + 1),
                        remove(id, seen + 1))) {
            assertThat(json(after, 404).path("title").asString())
                    .as("no path answers it")
                    .isEqualTo("NoPlan");
        }
    }

    @Test
    void aReleaseWithoutItsEndAndTokensOrWithTokensOutOfRangeIsRefusedMarkingNothing()
            throws Exception {
        // Harm: an older screen's release, or 600 typed for 600 million, starts a plan the person
        // never read.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();
        final String revision = "{\"seen\":{\"revision\":" + seen + "}";
        for (final String body :
                List.of(
                        revision + "}",
                        revision + ",\"end\":\"" + PlanEnds.END + "\"}",
                        revision
                                + ",\"end\":\""
                                + PlanEnds.END
                                + "\",\"tokens\":999999,\"deputy\":false}",
                        revision
                                + ",\"end\":\""
                                + PlanEnds.END
                                + "\",\"tokens\":100000000001,\"deputy\":false}",
                        revision
                                + ",\"end\":\"2000-01-01T00:00:00Z\",\"tokens\":600000000,\"deputy\":false}",
                        revision
                                + ",\"end\":\"tomorrow\",\"tokens\":600000000,\"deputy\":false}")) {
            assertThat(json(release(id, body), 400).path("title").asString())
                    .as("%s", body)
                    .isEqualTo("InvalidSettings");
        }
        assertThat(board.issue("AA1").orElseThrow().plan()).as("no issue marked").isNull();
        assertThat(listed("DRAFT")).as("still a draft").containsExactly(id);

        final JsonNode released =
                json(
                        release(
                                id,
                                revision
                                        + ",\"end\":\""
                                        + PlanEnds.END
                                        + "\","
                                        + "\"tokens\":100000000000,\"deputy\":false}"),
                        200);

        assertThat(released.path("plan").path("bounds").path("end").asString())
                .as("the end of the sentence")
                .isEqualTo(PlanEnds.END.toString());
        assertThat(released.path("plan").path("bounds").path("tokens").asLong())
                .as("the most tokens taken")
                .isEqualTo(100_000_000_000L);
    }

    @Test
    void aWrongEndIsRefusedBeforeTheDraftIsLookedForAndMarksNothing() throws Exception {
        // Harm: the person looks for a plan that is gone while the end they sent was the fault, or
        // a plan runs for weeks on one release.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final String seen =
                "{\"seen\":{\"revision\":" + made.path("revision").asLong() + "},\"end\":\"";
        final String tokens = "\",\"tokens\":600000000,\"deputy\":false}";
        final java.time.Instant tooLate =
                java.time.Instant.now().plus(java.time.Duration.ofDays(8));
        for (final String end : List.of(tooLate.toString(), "2000-01-01T00:00:00Z")) {
            for (final String plan : List.of(id, "no-such-plan")) {
                assertThat(json(release(plan, seen + end + tokens), 400).path("title").asString())
                        .as("the end %s for %s", end, plan)
                        .isEqualTo("InvalidSettings");
            }
        }
        assertThat(
                        json(release("no-such-plan", seen + PlanEnds.END + tokens), 404)
                                .path("title")
                                .asString())
                .as("an end that can be taken, of no plan")
                .isEqualTo("NoPlan");
        assertThat(board.issue("AA1").orElseThrow().plan()).as("no issue marked").isNull();
        assertThat(listed("DRAFT")).as("still a draft").containsExactly(id);
    }

    @Test
    void aDraftNamesWhatItsReleaseHasToName() throws Exception {
        final JsonNode made = json(create(ONE), 200);

        final JsonNode release = made.path("release");
        assertThat(release.isObject()).as("a release named in %s", made).isTrue();
        assertThat(release.path("byPerson").isArray()).as("the issues a person works").isTrue();
        assertThat(release.path("firstTasks").isInt()).as("its first tasks").isTrue();
        assertThat(release.path("laterTasks").isInt()).as("its later tasks").isTrue();
        assertThat(release.path("deputyStarts").isInt()).as("its deputy's starts").isTrue();
        assertThat(release.path("assistantStarts").isInt()).as("its assistant's starts").isTrue();
    }

    @Test
    void aDraftOfAnotherShapeIsRefusedAndMakesNoPlan() throws Exception {
        // Harm: an issue named twice or a member a draft does not know reaches the plan's log.
        for (final String body :
                List.of(
                        "{\"issues\":[{\"issue\":\"AA1\"},{\"issue\":\"AA1\"}]}",
                        "{\"issues\":[{\"issue\":\"AA1\",\"wait\":30}]}",
                        "{\"issues\":[{\"issue\":\"AA1\",\"owner\":\"x\"}]}",
                        "{\"issues\":[{\"issue\":\"not an id\"}]}",
                        "{\"issues\":[],\"seen\":{\"revision\":1}}",
                        "{\"issues\":{}}")) {
            assertThat(json(create(body), 400).path("title").asString())
                    .as("%s", body)
                    .isEqualTo("InvalidSettings");
        }
        assertThat(json(read(PLANS), 200).path("plans")).as("no plan made").isEmpty();
    }

    /** The project's work rules with a building rule that offers AGENT and UNATTENDED. */
    private static Work twoModes() {
        final WorkRule building = RULES.rules().get("Building");
        return new Work(
                Map.of(
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                List.of("AGENT", "UNATTENDED"),
                                building.order(),
                                building.models(),
                                building.role())),
                List.of());
    }

    @Test
    void aDraftAnswersEachStorysModesWithTheDefaultShownAsChosenAndKeepsTheOneChosen()
            throws Exception {
        // Harm: the person cannot see which modes a story may take, or a choice is lost.
        rules = twoModes();
        final JsonNode made =
                json(
                        create(
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA2\",\"story\":\"ST2\"}]}"),
                        200);
        final String id = made.path("id").asString();
        assertThat(made.path("modes").toString())
                .as("each story's modes, the plan's default shown as chosen")
                .isEqualTo(
                        "[{\"run\":\"ST1\",\"offered\":[\"AGENT\",\"UNATTENDED\"],"
                                + "\"chosen\":\"UNATTENDED\",\"picked\":false},"
                                + "{\"run\":\"ST2\",\"offered\":[\"AGENT\",\"UNATTENDED\"],"
                                + "\"chosen\":\"UNATTENDED\",\"picked\":false}]");

        final JsonNode chosen =
                json(
                        putDraft(
                                id,
                                "{\"issues\":"
                                        + made.path("issues")
                                        + ",\"modes\":[{\"run\":\"ST1\",\"mode\":\"AGENT\"}]"
                                        + ",\"seen\":{\"revision\":"
                                        + made.path("revision").asLong()
                                        + "}}"),
                        200);

        assertThat(chosen.path("modes").path(0).path("chosen").asString())
                .as("the choice")
                .isEqualTo("AGENT");
        assertThat(
                        List.of(
                                chosen.path("modes").path(0).path("picked").asBoolean(),
                                chosen.path("modes").path(1).path("picked").asBoolean()))
                .as("the choice told from the default")
                .containsExactly(true, false);
        assertThat(chosen.path("modes").path(1).path("chosen").asString())
                .as("the other story's default")
                .isEqualTo("UNATTENDED");
        assertThat(json(read(PLANS + "/" + id + "/draft"), 200).path("modes"))
                .as("read again")
                .isEqualTo(chosen.path("modes"));
    }

    @Test
    void aStoryIsOrderedInTheModeChosenInItsDraftAlsoAfterARestartBetweenTheReleaseAndItsOrder(
            @org.junit.jupiter.api.io.TempDir final java.nio.file.Path state) {
        // Harm: a stop right after the release orders the story in another mode than the person
        // chose, unseen.
        rules = twoModes();
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", state.toString());
        final String id;
        try (WorkRecord before = new WorkRecord(environment, false)) {
            final Projects first = opened(before);
            first.put("project", "https://example.org/p/project.git", null);
            final org.fuin.porelo.planner.core.WorkRun work = first.work("project");
            final PlanReleases.Draft made =
                    work.releases()
                            .create(
                                    new org.fuin.porelo.planner.core.plan.Scope(
                                            List.of(
                                                    new org.fuin.porelo.planner.core.plan.Scope
                                                            .Entry("AA1", "ST1"),
                                                    new org.fuin.porelo.planner.core.plan.Scope
                                                            .Entry("AA2", "ST2"))),
                                    "project");
            id = made.plan().id();
            final Plans plans = java.util.Objects.requireNonNull(work.plans(id), "the draft");
            final PlanReleases.Draft chosen =
                    work.releases()
                            .set(
                                    plans,
                                    made.plan().revision(),
                                    made.plan().scope(),
                                    Map.of("ST1", "AGENT"),
                                    "project");
            // The release's marks and its own write stand, and the planner stopped before any
            // order.
            final String mark = host + "/" + id;
            board = written(board, Writes.plans(Map.of("AA1", mark, "AA2", mark)));
            plans.release(
                    chosen.plan().revision(),
                    new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                            PlanEnds.END, org.fuin.porelo.planner.core.plan.PlanRules.TOKENS),
                    board,
                    "project",
                    java.util.Map::of);
            assertThat(work.work("ST1")).as("nothing ordered yet").isNull();
            first.forgetAll();
        }

        try (WorkRecord after = new WorkRecord(environment, false)) {
            final Projects restarted = opened(after);
            // Opening the project orders what the release left, as a start does.
            restarted.put("project", "https://example.org/p/project.git", null);
            final org.fuin.porelo.planner.core.WorkRun work = restarted.work("project");

            assertThat(List.of(work.work("ST1").mode(), work.work("ST2").mode()))
                    .as("each story's run in its mode, ordered after the restart")
                    .containsExactly("AGENT", "UNATTENDED");
            assertThat(work.work("ST1").plan()).as("into the released plan").isEqualTo(id);
            restarted.forgetAll();
        }
    }

    @Test
    void doneWorkIsAnsweredWithThePlacementsOfItsRunningPlanAloneAndStaysOverARestart(
            @org.junit.jupiter.api.io.TempDir final java.nio.file.Path state) throws Exception {
        // Harm: an issue that is done leaves the chart at the next start of the planner, or stands
        // in the answer of a draft, an ended plan or a caller that asked for no placements.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", state.toString());
        final java.time.Instant started = java.time.Instant.parse("2026-01-01T08:00:00Z");
        final java.time.Instant ended = started.plusSeconds(1800);
        final String id;
        try (WorkRecord record = new WorkRecord(environment, false)) {
            serve(record);
            id =
                    json(
                                    create(
                                            "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                                    + "{\"issue\":\"AA2\",\"story\":\"ST2\"}]}"),
                                    200)
                            .path("id")
                            .asString();
            final JsonNode draft = json(read(PLANS + "/" + id + "/draft"), 200);
            assertThat(json(read(PLANS + "/" + id + "?placements=true"), 200).has("done"))
                    .as("none of a draft")
                    .isFalse();
            json(release(id, draft.path("revision").asLong()), 200);
            assertThat(json(read(PLANS + "/" + id + "?placements=true"), 200).path("done"))
                    .as("nothing done yet")
                    .isEmpty();
            final org.fuin.porelo.planner.core.WorkRun work = projects.work("project");
            final String offer =
                    java.util.Objects.requireNonNull(work.work("ST1")).offers().getFirst().id();
            work.report(
                    "task",
                    new org.fuin.porelo.planner.core.work.Report(
                            offer,
                            org.fuin.porelo.planner.core.work.Event.STARTED,
                            "box",
                            "workstation",
                            null,
                            List.of(),
                            null,
                            started));
            work.report(
                    "task",
                    new org.fuin.porelo.planner.core.work.Report(
                            offer,
                            org.fuin.porelo.planner.core.work.Event.ENDED,
                            "box",
                            "workstation",
                            new org.fuin.porelo.planner.core.work.Ended(
                                    ended.toString(),
                                    true,
                                    "",
                                    "Built\nFindings: none",
                                    0,
                                    List.of(
                                            new org.fuin.porelo.planner.core.NextStep.Landing(
                                                    "main",
                                                    "refs/landed/task/main",
                                                    "origin/landed/task/main",
                                                    "0123456789abcdef0123456789abcdef01234567")))));
            projects.forgetAll();
        }
        try (WorkRecord record = new WorkRecord(environment, false)) {
            serve(record);
            final JsonNode plan = json(read(PLANS + "/" + id + "?placements=true"), 200);
            assertThat(plan.path("state").asString()).as("it runs on").isEqualTo("RUNNING");
            assertThat(plan.path("done")).as("the done work after a restart").hasSize(1);
            final JsonNode done = plan.path("done").get(0);
            assertThat(
                            List.of(
                                    done.path("group").asString(),
                                    done.path("issue").asString(),
                                    done.path("lane").asString(),
                                    done.path("repository").asString(),
                                    done.path("start").asString(),
                                    done.path("end").asString()))
                    .as("its issue, where and when it was built")
                    .containsExactly(
                            "ST1:AA1",
                            "AA1",
                            "alpha",
                            "alpha",
                            started.toString(),
                            ended.toString());
            assertThat(done.path("title").asString())
                    .as("as the board names it")
                    .isEqualTo(board.issue("AA1").orElseThrow().title());
            assertThat(done.has("subLane")).as("on the agent's own row").isFalse();
            assertThat(json(read(PLANS + "/" + id), 200).has("done"))
                    .as("none without the placements")
                    .isFalse();
            json(
                    mvc.perform(
                                    post(PLANS + "/" + id + "/end")
                                            .contentType("application/json")
                                            .content(
                                                    "{\"seen\":{\"revision\":"
                                                            + plan.path("revision").asLong()
                                                            + "}}")
                                            .with(PersonCalls.mvc()))
                            .andReturn()
                            .getResponse(),
                    200);
            assertThat(json(read(PLANS + "/" + id + "?placements=true"), 200).has("done"))
                    .as("none of an ended plan")
                    .isFalse();
            projects.forgetAll();
        }
    }

    @Test
    void aDraftsModesOfAnotherShapeOrNoneItsRulesOfferAreRefusedAndChangeNothing()
            throws Exception {
        // Harm: a mode named twice, of another shape, too long, too many or one no rule allows
        // reaches the plan's log.
        rules = twoModes();
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final long seen = made.path("revision").asLong();
        final String many =
                java.util.stream.IntStream.range(0, 501)
                        .mapToObj(i -> "{\"run\":\"R" + i + "\",\"mode\":\"AGENT\"}")
                        .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        for (final String modes :
                List.of(
                        "null",
                        many,
                        "[{\"run\":\"" + "S".repeat(257) + "\",\"mode\":\"AGENT\"}]",
                        "[{\"run\":\"ST1\",\"mode\":\"" + "A".repeat(129) + "\"}]",
                        "{}",
                        "[{\"run\":\"ST1\"}]",
                        "[{\"run\":\"ST1\",\"mode\":\"AGENT\",\"owner\":\"x\"}]",
                        "[{\"run\":\"ST1\",\"mode\":1}]",
                        "[{\"run\":\"ST1\",\"mode\":\"AGENT\"},{\"run\":\"ST1\",\"mode\":\"AGENT\"}]",
                        "[{\"run\":\"ST1\",\"mode\":\"SHELL\"}]",
                        "[{\"run\":\"ST2\",\"mode\":\"AGENT\"}]")) {
            final String body =
                    "{\"issues\":"
                            + made.path("issues")
                            + ",\"modes\":"
                            + modes
                            + ",\"seen\":{\"revision\":"
                            + seen
                            + "}}";
            assertThat(json(putDraft(id, body), 400).path("title").asString())
                    .as("%s", modes.length() > 80 ? modes.substring(0, 80) : modes)
                    .isEqualTo("InvalidSettings");
        }
        assertThat(json(read(PLANS + "/" + id + "/draft"), 200).path("revision").asLong())
                .as("nothing written")
                .isEqualTo(seen);
    }

    @Test
    void afterAStopBetweenTheReleaseAndItsOrdersEachStoryLeftIsOrderedOnce() throws Exception {
        // Harm: a stop right after the release leaves a running plan whose stories never start,
        // or orders one twice.
        final JsonNode made =
                json(
                        create(
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA2\",\"story\":\"ST2\"},"
                                        + "{\"issue\":\"NS1\"}]}"),
                        200);
        final String id = made.path("id").asString();
        // The release's marks and its own write stand, and the planner stopped before any order.
        final Plans draft =
                projects.work("project").allPlans().stream()
                        .filter(each -> each.id().equals(id))
                        .findFirst()
                        .orElseThrow();
        final String mark = projects.host() + "/" + id;
        board = written(board, Writes.plans(Map.of("AA1", mark, "AA2", mark, "NS1", mark)));
        draft.release(
                made.path("revision").asLong(),
                new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                        PlanEnds.END, org.fuin.porelo.planner.core.plan.PlanRules.TOKENS),
                board,
                "project",
                java.util.Map::of);
        assertThat(projects.work("project").work("ST1")).as("nothing ordered yet").isNull();

        final List<PlanReleases.Ordered> resumed =
                projects.work("project").releases().resume("project");

        assertThat(resumed.stream().map(PlanReleases.Ordered::run).toList())
                .as("each story and issue the release left")
                .containsExactly("ST1", "ST2", "NS1");
        assertThat(resumed.get(0).order()).as("ST1 ordered").isNotNull();
        assertThat(resumed.get(1).order()).as("ST2 ordered").isNotNull();
        assertThat(resumed.get(2).refused()).as("NS1 refused").isNotNull();
        assertThat(projects.work("project").work("ST1").plan())
                .as("into the released plan")
                .isEqualTo(id);
        final String first = projects.work("project").work("ST1").id();

        assertThat(projects.work("project").releases().resume("project"))
                .as("a second look orders nothing again")
                .isEmpty();
        assertThat(projects.work("project").work("ST1").id())
                .as("the run ordered once")
                .isEqualTo(first);
    }

    @Test
    void aDraftChangedLaterKeepsTheTimeItWasMadeInItsAnswerAndInTheList() throws Exception {
        // Harm: a draft is named by the time it was made, so its name changes under the person at
        // each change, and two windows call one draft by two names.
        final JsonNode created = json(create(ONE), 200);
        final String made = created.path("made").asString();
        final String id = created.path("id").asString();
        Thread.sleep(20);

        final JsonNode changed =
                json(
                        putDraft(
                                id,
                                "{\"issues\":[{\"issue\":\"AA2\",\"story\":\"ST2\"}],"
                                        + "\"seen\":{\"revision\":"
                                        + created.path("revision").asLong()
                                        + "}}"),
                        200);

        assertThat(made).as("answered as it is made").isNotBlank();
        assertThat(changed.path("made").asString()).as("after a change").isEqualTo(made);
        assertThat(json(read(PLANS + "/" + id + "/draft"), 200).path("made").asString())
                .as("read again")
                .isEqualTo(made);
        final var listed =
                new PlanListService(projects, (project, since) -> List.of())
                        .list().plans().stream()
                                .filter(each -> each.id().equals(id))
                                .findFirst()
                                .orElseThrow();
        assertThat(listed.made()).as("in the list").isEqualTo(made);
        assertThat(listed.started()).as("a draft has not started").isNull();
    }

    // The ids are as long as those of the longest repository names of a real board.

    private static String longIssue(final int at) {
        return "porelo-message-matrix#" + (1000 + at);
    }

    private static String longStory(final int at) {
        return "porelo-project#" + (1000 + at);
    }

    /** A board of the issues given in number, each in the backlog, so many of them in a story. */
    private static Board largeBoard(final int issues, final int each) {
        return on(
                startBoard(),
                java.util.stream.IntStream.range(0, issues / each)
                        .mapToObj(
                                at ->
                                        story(
                                                longStory(at),
                                                java.util.stream.IntStream.range(
                                                                at * each, (at + 1) * each)
                                                        .mapToObj(PlanDraftHttpTest::longIssue)
                                                        .toArray(String[]::new)))
                        .toList(),
                java.util.stream.IntStream.range(0, issues)
                        .mapToObj(at -> issue(longIssue(at), 30.0))
                        .toList());
    }

    /** The revision after a board's, counted up: a revision is a short text however many writes. */
    private static Revision next(final Board board) {
        final String[] parts = board.revision().value().split("\\+");
        final int writes = parts.length == 1 ? 0 : Integer.parseInt(parts[1]);
        return new Revision(parts[0] + "+" + (writes + 1));
    }

    /** A board with other stories and issues, at a revision of its own. */
    private static Board on(
            final Board board, final List<Story> stories, final List<Issue> issues) {
        return new Board(next(board), board.workflow(), stories, issues, board.repositories());
    }

    @Test
    void aDraftOfTheMostIssuesIsMadeChangedOrderedReleasedAndReadBackAfterARestart(
            @org.junit.jupiter.api.io.TempDir final java.nio.file.Path state) throws Exception {
        // Harm: a person's large draft fails with an unexpected error, is lost with the next
        // restart, or can be made but never released.
        final int most = PlanController.MOST_DRAFT;
        rules = twoModes();
        // Each order places every issue anew, so the stories are few and the issues are many.
        final int each = 50;
        final int stories = most / each;
        board = largeBoard(most, each);
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", state.toString());
        final List<Scope.Entry> entries = new ArrayList<>();
        final List<Map<String, String>> issues = new ArrayList<>();
        final List<Map<String, String>> modes = new ArrayList<>();
        final Map<String, List<String>> blockers = new java.util.LinkedHashMap<>();
        for (int at = 0; at < most; at++) {
            entries.add(new Scope.Entry(longIssue(at), longStory(at / each)));
            issues.add(Map.of("issue", longIssue(at), "story", longStory(at / each)));
            // Each waits for the two before it in the analysis's order, the reverse.
            if (at < most - 1) {
                blockers.put(
                        longIssue(at),
                        java.util.stream.IntStream.rangeClosed(at + 1, Math.min(at + 2, most - 1))
                                .mapToObj(PlanDraftHttpTest::longIssue)
                                .toList());
            }
        }
        for (int at = 0; at < stories; at++) {
            modes.add(Map.of("run", longStory(at), "mode", "AGENT"));
        }
        final List<String> ordered = entries.reversed().stream().map(Scope.Entry::issue).toList();
        final String id;
        final long revision;
        try (WorkRecord record = new WorkRecord(environment, false)) {
            serve(record);
            final JsonNode made =
                    json(create(JSON.writeValueAsString(Map.of("issues", issues))), 200);
            id = made.path("id").asString();
            final JsonNode changed =
                    json(
                            putDraft(
                                    id,
                                    JSON.writeValueAsString(
                                            Map.of(
                                                    "issues",
                                                    issues,
                                                    "modes",
                                                    modes,
                                                    "seen",
                                                    Map.of(
                                                            "revision",
                                                            made.path("revision").asLong())))),
                            200);
            assertThat(
                            java.util.Objects.requireNonNull(projects.work("project").plans(id))
                                    .orderDraft(
                                            "analysis-1",
                                            1,
                                            changed.path("revision").asLong(),
                                            "analyst",
                                            new Scope(entries.reversed()),
                                            blockers,
                                            Map.of()))
                    .as("ordered by its analysis")
                    .isTrue();
            projects.forgetAll();
        }
        try (WorkRecord record = new WorkRecord(environment, false)) {
            serve(record);
            final JsonNode draft = json(read(PLANS + "/" + id + "/draft"), 200);
            assertThat(draft.path("issues").findValuesAsString("issue"))
                    .as("the draft after a restart, in its analysis's order")
                    .isEqualTo(ordered);
            assertThat(draft.path("checks")).as("nothing stands against it").isEmpty();
            final JsonNode released = json(release(id, draft.path("revision").asLong()), 200);
            assertThat(released.path("orders")).as("each story's order").hasSize(stories);
            assertThat(released.path("orders").findValues("refused")).as("none refused").isEmpty();
            revision = json(read(PLANS + "/" + id), 200).path("revision").asLong();
            projects.forgetAll();
        }
        try (WorkRecord record = new WorkRecord(environment, false)) {
            serve(record);
            final org.fuin.porelo.planner.core.plan.Plan plan =
                    java.util.Objects.requireNonNull(
                            java.util.Objects.requireNonNull(projects.work("project").plans(id))
                                    .plan());
            assertThat(plan.running()).as("it runs after a restart").isTrue();
            assertThat(plan.scope().ids()).as("with every issue").isEqualTo(ordered);
            assertThat(plan.modes()).as("with every mode").hasSize(stories);
            assertThat(plan.inputs().blockers()).as("with every blocker").isEqualTo(blockers);

            // An event larger than a page is a page of its own, and the next goes on after it.
            final List<Long> read = new ArrayList<>();
            int larger = 0;
            long since = 1;
            while (since > 0) {
                final MockHttpServletResponse answer =
                        read(PLANS + "/" + id + "/events?since=" + since);
                final JsonNode page = json(answer, 200);
                page.path("events").forEach(event -> read.add(event.path("revision").asLong()));
                if (answer.getContentAsString().length() >= PlanService.MOST_PAGE) {
                    larger++;
                    assertThat(page.path("events")).as("a page over its size").hasSize(1);
                }
                since = page.path("next").asLong(0);
            }
            assertThat(larger).as("events larger than a page").isPositive();
            assertThat(read)
                    .as("every event once, in order")
                    .startsWith(1L, 2L, 3L, 4L)
                    .contains(revision)
                    .isSorted()
                    .doesNotHaveDuplicates()
                    .hasSize(read.getLast().intValue());
            projects.forgetAll();
        }
    }

    @Test
    void anOrderOfADraftOverTheSizeOfOneChangeIsRefusedInWordsAndWritesNothing() throws Exception {
        // Harm: a draft's change fails with an unexpected error nobody can act on.
        final int issues = 200;
        board = largeBoard(issues, 1);
        final List<Scope.Entry> entries = new ArrayList<>();
        final Map<String, List<String>> blockers = new java.util.LinkedHashMap<>();
        for (int at = 0; at < issues; at++) {
            blockers.put(longIssue(at), entries.stream().map(Scope.Entry::issue).toList());
            entries.add(new Scope.Entry(longIssue(at), longStory(at)));
        }
        final Scope scope = new Scope(entries);
        final var made = projects.work("project").releases().create(scope, "project").plan();
        final Plans plans =
                java.util.Objects.requireNonNull(projects.work("project").plans(made.id()));

        assertThatThrownBy(
                        () ->
                                plans.orderDraft(
                                        "analysis-1",
                                        1,
                                        made.revision(),
                                        "analyst",
                                        scope,
                                        blockers,
                                        Map.of()))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.core.WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
        assertThat(plans.kept()).as("the draft's one event").hasSize(1);
        assertThat(java.util.Objects.requireNonNull(plans.plan()).inputs().blockers())
                .as("the draft as it was")
                .isEmpty();
    }

    @Test
    void theCandidatesNameWhatStandsAgainstEachIssueAndTheRunningPlanThatHoldsIt()
            throws Exception {
        // Harm: the person picks an issue another plan works, or cannot tell which plan holds it.
        final String running = released(ONE);

        final JsonNode answer = json(read(CANDIDATES), 200);

        assertThat(answer.path("revision").asString())
                .as("the board judged")
                .isEqualTo(board.revision().value());
        assertThat(answer.path("planField").asBoolean()).as("the field Plan").isTrue();
        final Map<String, JsonNode> by = new java.util.LinkedHashMap<>();
        answer.path("candidates").forEach(each -> by.put(each.path("issue").asString(), each));
        assertThat(by.keySet())
                .as("every issue, those of no story too")
                .containsExactly("AA1", "AA2", "AA3", "AA4", "AA5", "NS1");
        assertThat(by.get("AA1").path("reasons").toString())
                .as("held by its mark and with its story")
                .isEqualTo(
                        "[{\"kind\":\"HELD_BY_PLAN\",\"names\":\"%s\"},{\"kind\":\"STORY_HELD\",\"names\":\"%s\"}]"
                                .formatted(running, running));
        assertThat(by.get("AA3").path("reasons").toString())
                .as("held with its story")
                .isEqualTo("[{\"kind\":\"STORY_HELD\",\"names\":\"%s\"}]".formatted(running));
        assertThat(by.get("AA4").path("reasons").toString())
                .isEqualTo("[{\"kind\":\"NO_ESTIMATE\"}]");
        assertThat(by.get("AA4").has("estimate")).as("none to answer").isFalse();
        assertThat(by.get("AA2").path("estimate").asDouble()).isEqualTo(30.0);
        assertThat(
                        by.values().stream()
                                .filter(each -> each.path("ready").asBoolean())
                                .map(each -> each.path("issue").asString()))
                .as("what a draft can release")
                .containsExactly("AA2", "AA5", "NS1");
    }

    @Test
    void theCandidatesSayWhereTheBoardHasNoFieldPlan() throws Exception {
        // Harm: the person fills a draft that no release can ever take, and is not told before.
        planField = false;

        final JsonNode answer = json(read(CANDIDATES), 200);

        assertThat(answer.path("planField").asBoolean(true)).as("the field Plan").isFalse();
        assertThat(answer.path("candidates").findValuesAsString("kind"))
                .as("it is said once, of no issue")
                .doesNotContain("NO_PLAN_FIELD");
    }

    @Test
    void aSearchOfTheCandidatesAnswersOnlyWhatItFindsAndRefusesATextItCannotTake()
            throws Exception {
        // Harm: a search that is not understood answers every issue as if each were found.
        final List<String> found = new ArrayList<>();
        json(search(" st2\u2003ISSUE "), 200)
                .path("candidates")
                .forEach(each -> found.add(each.path("issue").asString()));
        assertThat(found).as("both parts, one in the story").containsExactly("AA2");
        assertThat(json(search("x".repeat(1000)), 200).path("candidates")).isEmpty();

        for (final String refused : List.of("", " \u2003", "x".repeat(1001))) {
            final JsonNode problem = json(search(refused), 400);
            assertThat(problem.path("title").asString()).isEqualTo("InvalidName");
            assertThat(problem.path("parameters").path("project").asString()).isEqualTo("project");
        }
        assertThat(json(search("one", "two"), 400).path("title").asString())
                .as("two texts")
                .isEqualTo("InvalidName");
    }

    private MockHttpServletResponse search(final String... text) throws Exception {
        return mvc.perform(get(CANDIDATES).param("text", text).with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    static Story story(final String id, final String... issues) {
        return new Story(
                id, "Story " + id, "Backlog", "High", null, List.of(issues), "Description", null);
    }

    static Issue issue(final String id, final Double estimate) {
        return issue(id, "alpha", estimate);
    }

    static Issue issue(final String id, final String repository, final Double estimate) {
        return new Issue(
                id,
                repository,
                "Issue " + id,
                "Backlog",
                null,
                List.of(),
                null,
                null,
                "",
                org.fuin.porelo.planner.store.Worker.AGENT,
                org.fuin.porelo.planner.store.Risk.ORDINARY,
                estimate,
                null);
    }

    /**
     * Drafts the issues given and releases the draft, as the person makes a running plan; the
     * release writes the plan's mark on each of its issues.
     *
     * @return the running plan's id
     */
    private String released(final String body) throws Exception {
        final JsonNode made = json(create(body), 200);
        assertThat(made.path("checks")).as("the draft %s may be released", body).isEmpty();
        final String id = made.path("id").asString();
        json(release(id, made.path("revision").asLong()), 200);
        assertThat(listed("RUNNING")).as("it runs").contains(id);
        for (final JsonNode each : JSON.readTree(body).path("issues")) {
            assertThat(board.issue(each.path("issue").asString()).orElseThrow().plan())
                    .as("the release marked %s", each.path("issue").asString())
                    .isEqualTo(projects.host() + "/" + id);
        }
        return id;
    }

    /** The board after the writes: their states, and their field Plan, an empty one cleared. */
    static Board written(final Board board, final Writes writes) {
        return new Board(
                next(board),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i -> {
                                    final String state =
                                            writes.issues().getOrDefault(i.id(), i.state());
                                    final @Nullable String text = writes.plans().get(i.id());
                                    final Issue moved =
                                            state.equals(i.state()) ? i : i.withState(state);
                                    return text == null
                                            ? moved
                                            : moved.withPlan(text.isEmpty() ? null : text);
                                })
                        .toList(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The kinds of a plan's events written after those given. */
    private List<String> since(final String id, final List<String> before) throws Exception {
        final List<String> kinds = kinds(id);
        return kinds.subList(before.size(), kinds.size());
    }

    /** The ids of the project's plans in a state, in the order they are listed. */
    private List<String> listed(final String state) throws Exception {
        final List<String> ids = new ArrayList<>();
        json(read(PLANS), 200)
                .path("plans")
                .forEach(
                        each -> {
                            if (each.path("state").asString().equals(state)) {
                                ids.add(each.path("id").asString());
                            }
                        });
        return ids;
    }

    /** The kinds of a plan's events, in revision order. */
    private List<String> kinds(final String id) throws Exception {
        final List<String> kinds = new ArrayList<>();
        json(read(PLANS + "/" + id + "/events?since=1"), 200)
                .path("events")
                .forEach(event -> kinds.add(event.path("kind").asString()));
        return kinds;
    }

    private MockHttpServletResponse read(final String path) throws Exception {
        return mvc.perform(get(path).with(PersonCalls.mvc())).andReturn().getResponse();
    }

    private MockHttpServletResponse create(final String body) throws Exception {
        return mvc.perform(
                        post(PLANS)
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse putDraft(final String id, final String body) throws Exception {
        return mvc.perform(
                        put(PLANS + "/" + id + "/draft")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse remove(final String id, final long seen) throws Exception {
        return mvc.perform(delete(PLANS + "/" + id + "/draft?seen=" + seen).with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse release(final String id, final long seen) throws Exception {
        return release(
                id,
                "{\"seen\":{\"revision\":"
                        + seen
                        + "},\"end\":\""
                        + PlanEnds.END
                        + "\",\"tokens\":600000000,\"deputy\":false}");
    }

    private MockHttpServletResponse release(final String id, final String body) throws Exception {
        return mvc.perform(
                        post(PLANS + "/" + id + "/release")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(final MockHttpServletResponse response, final int status)
            throws Exception {
        assertThat(response.getStatus())
                .as("HTTP status with body %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /** The work rules with a role of a plan's deputy, whose tools nobody judges here. */
    private static Work withDeputy() {
        final Map<String, org.fuin.porelo.planner.core.Role> roles =
                new java.util.LinkedHashMap<>(RULES.roles());
        roles.put(
                "deputy",
                new org.fuin.porelo.planner.core.Role(
                        "deputy",
                        org.fuin.porelo.planner.core.Role.End.HANDS_BACK_RESULT,
                        org.fuin.porelo.planner.core.Role.Workspace.NONE,
                        false,
                        true,
                        List.of(
                                org.fuin.porelo.planner.core.Role.Right.REPORT,
                                org.fuin.porelo.planner.core.Role.Right.DECIDE)));
        return new Work(RULES.rules(), RULES.faults(), roles);
    }

    @Test
    void theStoriesOfAPlanStandInTheOrderThePersonSetInItAndInAPreview() throws Exception {
        // Harm: a person moves a story up, and nothing is seen to move.
        final JsonNode made =
                json(
                        create(
                                "{\"issues\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                        + "{\"issue\":\"AA2\",\"story\":\"ST2\"}]}"),
                        200);
        final String path = PLANS + "/" + made.path("id").asString();
        json(
                release(
                        made.path("id").asString(),
                        releasing(made.path("revision").asLong(), false)),
                200);
        final JsonNode before = json(read(path), 200);
        assertThat(before.path("stories").findValuesAsString("story"))
                .as("as they joined")
                .containsExactly("ST1", "ST2");
        final String order = "{\"issueOrder\":[\"AA2\",\"AA1\"]";
        final String seen = ",\"seen\":{\"revision\":" + before.path("revision").asLong() + "}}";

        final JsonNode preview =
                json(
                        mvc.perform(
                                        post(path + "/preview")
                                                .contentType("application/json")
                                                .content("{\"inputs\":" + order + "}" + seen)
                                                .with(PersonCalls.mvc()))
                                .andReturn()
                                .getResponse(),
                        200);
        json(
                mvc.perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .patch(path + "/inputs")
                                        .contentType("application/json")
                                        .content(order + seen)
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse(),
                200);

        assertThat(
                        List.of(
                                json(read(path), 200).path("stories").findValuesAsString("story"),
                                preview.path("ends").findValuesAsString("story")))
                .as("the plan and its preview")
                .containsOnly(List.of("ST2", "ST1"));
    }

    private static String releasing(final long seen, final boolean deputy) {
        return "{\"seen\":{\"revision\":"
                + seen
                + "},\"end\":\""
                + PlanEnds.END
                + "\",\"tokens\":600000000,\"deputy\":"
                + deputy
                + "}";
    }

    private org.fuin.porelo.planner.core.work.PlanDeputy deputyOf(final String id) {
        return projects.work("project")
                .snapshot()
                .deputies()
                .getOrDefault(id, org.fuin.porelo.planner.core.work.PlanDeputy.NONE);
    }

    private List<String> kindsOf(final String id) {
        return projects.work("project").allPlans().stream()
                .filter(each -> each.id().equals(id))
                .flatMap(each -> each.kept().stream())
                .map(each -> each.kind().name())
                .toList();
    }

    private MockHttpServletResponse switched(final String id, final String body) throws Exception {
        return mvc.perform(
                        put(PLANS + "/" + id + "/deputy")
                                .contentType("application/json")
                                .content(body)
                                .with(PersonCalls.mvc()))
                .andReturn()
                .getResponse();
    }

    @Test
    void aPlanReleasedWithItsDeputyRunsAndIsSwitchedOnByOneWrite() throws Exception {
        // Harm: a planner stopped in between leaves a plan that runs without the deputy the person
        // asked for, or one nobody asked for.
        rules = withDeputy();
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final JsonNode counted = made.path("release");
        assertThat(counted.path("deputyStarts").asInt())
                .as("one for each four hours and the last one's place")
                .isEqualTo(4);
        assertThat(counted.path("assistantStarts").asInt(-1)).as("no such role").isZero();
        final List<Boolean> running = new java.util.concurrent.CopyOnWriteArrayList<>();
        records.onPlanWritten(
                project -> {
                    if (kindsOf(id).contains("PLAN_STARTED")) {
                        running.add(deputyOf(id).on());
                    }
                });
        final JsonNode released =
                json(release(id, releasing(made.path("revision").asLong(), true)), 200);

        assertThat(running)
                .as("on at each write since the plan runs")
                .isNotEmpty()
                .doesNotContain(false);
        final List<String> kinds = kindsOf(id);
        assertThat(kinds.subList(kinds.indexOf("PLAN_STARTED"), kinds.size()))
                .as("its event right after the start")
                .startsWith("PLAN_STARTED", "DEPUTY_SWITCHED_ON");
        assertThat(released.path("plan").path("revision").asLong())
                .as("the revision answered is one of the log")
                .isBetween(2L, (long) kinds.size());

        final JsonNode other =
                json(create("{\"issues\":[{\"issue\":\"AA2\",\"story\":\"ST2\"}]}"), 200);
        final String plain = other.path("id").asString();
        json(release(plain, releasing(other.path("revision").asLong(), false)), 200);
        assertThat(deputyOf(plain).on()).as("released without").isFalse();
        assertThat(kindsOf(plain)).doesNotContain("DEPUTY_SWITCHED_ON");
    }

    @Test
    void aDeputyWithoutARoleIsRefusedAtTheReleaseBeforeAnythingIsWritten() throws Exception {
        // Harm: issues are marked for a plan that is then refused, or the switch does nothing.
        final JsonNode made = json(create(ONE), 200);
        final String id = made.path("id").asString();
        final JsonNode refused =
                json(release(id, releasing(made.path("revision").asLong(), true)), 400);

        assertThat(refused.path("title").asString()).isEqualTo("InvalidSettings");
        assertThat(board.issue("AA1").orElseThrow().plan()).as("no issue marked").isNull();
        assertThat(listed("DRAFT")).as("still a draft").containsExactly(id);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aDraftDeletedOrChangedWhileItIsReleasedNeverRunsNorIsSwitchedOn(final boolean deleted)
            throws Exception {
        // Harm: a plan the person deleted in another window runs unattended.
        rules = withDeputy();
        for (final boolean deputy : List.of(true, false)) {
            final JsonNode made = json(create(ONE), 200);
            final String id = made.path("id").asString();
            final long seen = made.path("revision").asLong();
            afterWrite =
                    () -> {
                        final var work = projects.work("project");
                        final Plans draft = java.util.Objects.requireNonNull(work.plans(id));
                        if (deleted) {
                            work.releases().delete(draft, seen, "project");
                        } else {
                            work.releases()
                                    .set(
                                            draft,
                                            seen,
                                            new org.fuin.porelo.planner.core.plan.Scope(
                                                    List.of(
                                                            new org.fuin.porelo.planner.core.plan
                                                                    .Scope.Entry("AA2", "ST2"))),
                                            Map.of(),
                                            "project");
                        }
                    };
            final MockHttpServletResponse answer = release(id, releasing(seen, deputy));

            assertThat(answer.getStatus())
                    .as("the release with deputy %s: %s", deputy, answer.getContentAsString())
                    .isBetween(400, 499);
            assertThat(kindsOf(id)).as("the log").doesNotContain("PLAN_STARTED");
            assertThat(deputyOf(id).on()).as("switched on").isFalse();
        }
    }

    @Test
    void theSwitchIsRefusedForAPlanThatDoesNotRunBeforeAMissingRoleAndForABodyOfAnotherForm()
            throws Exception {
        // Harm: a switch that did nothing reads as taken.
        final JsonNode draft = json(create(ONE), 200);
        final String id = draft.path("id").asString();
        assertThat(json(switched(id, "{\"on\":true}"), 404).path("title").asString())
                .as("a draft, though no role is named either")
                .isEqualTo("NoPlan");
        json(release(id, releasing(draft.path("revision").asLong(), false)), 200);
        for (final String value : List.of("true", "false")) {
            assertThat(json(switched(id, "{\"on\":" + value + "}"), 400).path("title").asString())
                    .as("without a role, to %s", value)
                    .isEqualTo("InvalidSettings");
        }
        rules = withDeputy();
        for (final String body : List.of("{}", "{\"on\":null}", "{\"on\":true,\"seen\":1}")) {
            json(switched(id, body), 400);
        }
        assertThat(deputyOf(id))
                .as("nothing was written")
                .isEqualTo(org.fuin.porelo.planner.core.work.PlanDeputy.NONE);
        final JsonNode on = json(switched(id, "{\"on\":true}"), 200);
        assertThat(on.path("deputy").path("switches")).as("the switch answered").hasSize(1);
        assertThat(on.has("placements")).isFalse();
        final var ended =
                mvc.perform(
                                post(PLANS + "/" + id + "/end")
                                        .contentType("application/json")
                                        .content(
                                                "{\"seen\":{\"revision\":"
                                                        + on.path("revision").asLong()
                                                        + "}}")
                                        .with(PersonCalls.mvc()))
                        .andReturn()
                        .getResponse();
        json(ended, 200);
        assertThat(json(switched(id, "{\"on\":false}"), 404).path("title").asString())
                .as("an ended plan")
                .isEqualTo("NoPlan");
    }
}
