package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.fuin.porelo.contracts.planner.WatchFinding;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskReports;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.watch.LastSigns;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.watch.PlanWatch;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** The watch of a plan, read by the person and by the plan's own tasks alone. */
class PlanWatchServiceTest {

    private static final String REPOSITORY = "https://example.org/p/one.git";

    private static final String OFFER_A = "11111111-1111-4111-8111-111111111111";

    private static final String OFFER_B = "22222222-2222-4222-8222-222222222222";

    /** The system's time, by which the planner ends a plan whose end passed. */
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static final WorkRule RULE =
            new WorkRule(
                    List.of("Backlog"),
                    "Review",
                    null,
                    null,
                    WorkRule.Per.STORY,
                    List.of("AGENT"),
                    "Build {story}: {issues}; {tasks}",
                    Map.of("codex", "model-a"),
                    Roles.forRule(null, null));

    private final WorkRecord records = new WorkRecord(Map.of(), true);

    private boolean boardHeld = true;

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return BOARD;
                }

                @Override
                public Optional<Revision> held() {
                    return boardHeld ? Optional.of(BOARD.revision()) : Optional.empty();
                }

                @Override
                public Board refresh() {
                    return BOARD;
                }
            };

    private static final Board BOARD =
            new Board(
                    new Revision("board@1"),
                    new Workflow(
                                    List.of("Backlog", "Building", "Review"),
                                    List.of(),
                                    List.of(),
                                    List.of("Building", "Review"))
                            .marked(List.of("Building"), "Review"),
                    List.of(story("ST1", "AA1"), story("ST2", "AA2")),
                    List.of(issue("AA1", 20.0), issue("AA2", 20.0)),
                    ProjectRepository.named(List.of("project", "alpha")));

    private Projects projects;

    private PlanWatchService service;

    @BeforeEach
    void twoPlansWorkOneIssueEachSilentForThreeHours() {
        projects =
                TestProjects.of(
                        Openers.ruled(
                                () -> store, () -> new Work(Map.of("Building", RULE), List.of())),
                        records);
        projects.put("one", REPOSITORY, null);
        release("plan-a", "ST1", "AA1");
        release("plan-b", "ST2", "AA2");
        runs(run("plan-a", "ST1", "AA1", OFFER_A), run("plan-b", "ST2", "AA2", OFFER_B));
        final TaskSigns signs =
                new TaskSigns(Clock.fixed(NOW.minus(Duration.ofHours(3)), ZoneOffset.UTC));
        signs.listed(
                List.of(
                        new TaskSigns.Row("box-AA1", OFFER_A, 0, 0, 0, false),
                        new TaskSigns.Row("box-AA2", OFFER_B, 0, 0, 0, false)));
        service =
                new PlanWatchService(
                        projects,
                        new PlanCallers(
                                (project, task) -> task.equals("task-AA1") ? OFFER_A : OFFER_B),
                        new LastSigns(
                                signs,
                                seenForThreeHours(),
                                (container, after) -> new TaskReports.Page(List.of(), 0, false),
                                why -> {}),
                        CLOCK);
    }

    @Test
    void eachOfTwoPlansAnswersItsOwnTasksFindingsAndTheReadChangesNothing() {
        // Harm: the deputy of one plan stops a task of the other, or a read of the watch writes.
        final Snapshot before = projects.work("one").snapshot();
        for (final Map.Entry<String, String> plan :
                Map.of("plan-a", "AA1", "plan-b", "AA2").entrySet()) {
            final PlanWatch seen = service.watch("one", plan.getKey(), Caller.WINDOW);
            assertThat(seen.at()).isEqualTo(NOW);
            assertThat(seen.tasks()).singleElement().satisfies(this::hasAnEstimate);
            assertThat(seen.findings())
                    .containsExactly(
                            new PlanWatch.Finding(
                                    PlanWatch.Kind.STALLED,
                                    plan.getValue(),
                                    "task-" + plan.getValue(),
                                    180,
                                    60));
        }
        assertThat(projects.work("one").snapshot()).as("the work record").isEqualTo(before);
    }

    @Test
    void theOperationAnswersThePlansWatchAsDescribedAndJudgesTheTaskThatCalls() {
        // Harm: a deputy reads a finding without its bound, or a task's call is taken for the
        // person's and shows it another plan.
        final PlanDeputyController served =
                new PlanDeputyController(new PlanService(projects, changes()), service, reports());
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(Caller.ATTRIBUTE, new Caller("task:one:task-AA1"));
        final var answer = served.getPlanWatch("one", "plan-a", request);
        assertThat(answer.at()).isEqualTo(NOW.toString());
        assertThat(answer.tasks())
                .singleElement()
                .satisfies(
                        task -> {
                            assertThat(task.task()).isEqualTo("task-AA1");
                            assertThat(task.issues()).containsExactly("AA1");
                            assertThat(task.lastSign())
                                    .isEqualTo(NOW.minus(Duration.ofHours(3)).toString());
                            assertThat(task.noEstimate()).isFalse();
                            assertThat(task.mark()).isNotBlank();
                        });
        assertThat(answer.findings())
                .containsExactly(new WatchFinding("STALLED", "AA1", "task-AA1", 180, 60));

        assertThatThrownBy(() -> served.getPlanWatch("one", "plan-b", request))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("NotThisPlan"));
    }

    @Test
    void aTaskReadsItsOwnPlansWatchAloneWithoutAnyRight() {
        // Harm: a task learns what another plan's tasks do.
        assertThat(service.watch("one", "plan-a", new Caller("task:one:task-AA1")).tasks())
                .hasSize(1);
        refused("NotThisPlan", "plan-a", new Caller("task:one:task-AA2"));
    }

    @Test
    void anEndedPlanAnswersEmptyListsAndADraftOrAnUnknownPlanIsNone() {
        // Harm: a plan that ended is watched on, or a mistyped name reads as a plan at rest.
        commit(
                new PlanEvent(
                        0,
                        NOW,
                        EventKind.PLAN_ENDED,
                        Maker.PERSON,
                        PlanReasons.ENDED_BY_PERSON,
                        null,
                        "plan-a",
                        Map.of()));
        final PlanWatch ended = service.watch("one", "plan-a", Caller.WINDOW);
        assertThat(ended.tasks()).isEmpty();
        assertThat(ended.findings()).isEmpty();

        commit(drafted("plan-c", "ST1", "AA1"));
        refused("NoPlan", "plan-c", Caller.WINDOW);
        refused("NoPlan", "plan-z", Caller.WINDOW);
    }

    @Test
    void withoutAReadBoardNoTaskIsStalled() {
        // Harm: a task is stopped by a bound nobody knows.
        boardHeld = false;
        final PlanWatch seen = service.watch("one", "plan-a", Caller.WINDOW);
        assertThat(seen.findings()).isEmpty();
        assertThat(seen.tasks()).singleElement().matches(PlanWatch.Task::noEstimate);
    }

    private ChangesRegistry changes() {
        return new ChangesRegistry(
                projects.tracker(),
                Duration.ofHours(1),
                Executors.newSingleThreadScheduledExecutor());
    }

    private org.fuin.porelo.planner.app.TaskReports reports() {
        return new org.fuin.porelo.planner.app.TaskReports(
                projects,
                changes(),
                new PlanCallers((project, task) -> null),
                service,
                new org.fuin.porelo.planner.core.deputy.LiveDeputy(
                        new org.fuin.porelo.planner.core.watch.ObservedTime(
                                java.time.Clock.systemUTC()),
                        java.time.Clock.systemUTC()),
                () -> {},
                org.fuin.porelo.planner.core.RunStops.unavailable(),
                project -> null,
                project -> {});
    }

    private void hasAnEstimate(final PlanWatch.Task task) {
        assertThat(task.noEstimate()).isFalse();
    }

    private void refused(final String name, final String plan, final Caller caller) {
        assertThatThrownBy(() -> service.watch("one", plan, caller))
                .as("%s for %s", name, plan)
                .isInstanceOfSatisfying(
                        WorkRefusal.class, refusal -> assertThat(refusal.name()).isEqualTo(name));
    }

    /** The time seen without a gap from three hours ago until now. */
    private static ObservedTime seenForThreeHours() {
        final Instant[] at = {NOW.minus(Duration.ofHours(3))};
        final ObservedTime observed =
                new ObservedTime(
                        new Clock() {
                            @Override
                            public java.time.ZoneId getZone() {
                                return ZoneOffset.UTC;
                            }

                            @Override
                            public Clock withZone(final java.time.ZoneId zone) {
                                return this;
                            }

                            @Override
                            public Instant instant() {
                                return at[0];
                            }
                        });
        while (at[0].isBefore(NOW)) {
            at[0] = at[0].plus(Duration.ofMinutes(1));
            observed.seen();
        }
        return observed;
    }

    private void release(final String plan, final String story, final String issue) {
        final PlanEvent drafted = drafted(plan, story, issue);
        commit(drafted);
        commit(
                new PlanEvent(
                        0,
                        NOW,
                        EventKind.PLAN_STARTED,
                        Maker.PERSON,
                        PlanReasons.RELEASED,
                        null,
                        plan,
                        drafted.change()));
    }

    private static PlanEvent drafted(final String plan, final String story, final String issue) {
        return PlanDrafts.drafted(
                plan,
                new Scope(List.of(new Scope.Entry(issue, story))),
                PlanRules.DEFAULT,
                Maker.PERSON,
                null,
                NOW);
    }

    private void commit(final PlanEvent event) {
        final PlanFileCodec codec = new PlanFileCodec();
        records.open("one", REPOSITORY, null)
                .commitPlan(event.subject(), revision -> codec.line(event.withRevision(revision)));
    }

    private void runs(final Run... runs) {
        records.open("one", REPOSITORY, null)
                .locked(
                        session -> {
                            final Snapshot read = session.read();
                            final Map<String, Run> kept = new HashMap<>(read.runs());
                            for (final Run run : runs) {
                                kept.put(RunKeys.of(run), run);
                            }
                            session.write(read.withRuns(read.generation() + 1, kept));
                            return null;
                        });
    }

    private static Run run(
            final String plan, final String story, final String issue, final String offer) {
        final String since = NOW.minus(Duration.ofHours(3)).toString();
        final Role role = RULE.role();
        final Offer started =
                new Offer(
                        offer,
                        new WorkOrder.Task(
                                "alpha",
                                List.of(issue),
                                role,
                                "codex",
                                "model-a",
                                null,
                                "AGENT",
                                "Build"),
                        new NextStep.Binding(
                                story, "alpha", List.of(issue), false, "Building", "AGENT", RULE),
                        "STARTED",
                        "task-" + issue,
                        "box-" + issue,
                        "workstation",
                        since,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null);
        return new Run(
                offer.replace('4', '5'),
                plan,
                story,
                "Building",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                since,
                List.of(started),
                Map.of(
                        issue,
                        new NextStep.Progress(
                                new ReadingCycle.Rounds(0, 3, false),
                                List.of(),
                                false,
                                "NONE",
                                "")),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    private static Story story(final String id, final String issue) {
        return new Story(id, "Story", "Backlog", "High", null, List.of(issue), "Description", null);
    }

    private static Issue issue(final String id, final double estimate) {
        return new Issue(
                id,
                "alpha",
                "Issue",
                "Building",
                null,
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null);
    }
}
