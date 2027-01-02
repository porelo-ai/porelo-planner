package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.fuin.porelo.contracts.planner.IssueReported;
import org.fuin.porelo.contracts.planner.IssueWork;
import org.fuin.porelo.contracts.planner.TaskReported;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.watch.LastSigns;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.watch.TaskSigns;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** A deputy's report over the tasks' socket, up to what the issue's work answers. */
class TaskReportsTest {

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

    private static final String DEPUTY = "33333333-3333-4333-8333-333333333333";

    /** A sound report of the first task as seen. */
    private static final String STALLED =
            "{\"finding\":\"STALLED\",\"reason\":\"No sign of work.\",\"seen\":\""
                    + OFFER_A
                    + ".0.0\"}";

    /** The role of the plan's deputy, which stands in no run. */
    private static final Role WATCHES =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    @TempDir private Path directory;

    private WorkRecord records;

    private final TaskSigns signs =
            new TaskSigns(Clock.fixed(NOW.minus(Duration.ofHours(3)), ZoneOffset.UTC));

    /** What Porelo's list says as it is read at a report. */
    private Runnable look = () -> {};

    private final List<String> stopped = new ArrayList<>();

    private final List<String> followed = new ArrayList<>();

    private TaskStops.Outcome outcome = new TaskStops.Outcome.Stopped();

    private PlanDeputyController served;

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return BOARD;
                }

                @Override
                public Optional<Revision> held() {
                    return Optional.of(BOARD.revision());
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

    @BeforeEach
    void twoPlansWorkOneIssueEachSilentForThreeHours() {
        opened();
        release("plan-a", "ST1", "AA1");
        release("plan-b", "ST2", "AA2");
        runs(run("plan-a", "ST1", "AA1", OFFER_A), run("plan-b", "ST2", "AA2", OFFER_B));
        signs.listed(
                List.of(
                        new TaskSigns.Row("box-AA1", OFFER_A, 0, 0, 0, false),
                        new TaskSigns.Row("box-AA2", OFFER_B, 0, 0, 0, false)));
    }

    /** What the project's plans decided at the last pass, null before the first. */
    private org.fuin.porelo.planner.core.porelo.PlacedOffers.@Nullable Decision placed =
            decided(false);

    private static org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision decided(
            final boolean held) {
        return new org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision(
                List.of(),
                List.of(),
                List.of(),
                new org.fuin.porelo.planner.core.porelo.PlanHolds.Reasons(List.of(), held),
                null,
                false,
                java.util.Set.of(),
                Map.of(),
                java.util.Set.of());
    }

    @Test
    void aReportWaitsForTheFirstPassAndAHeldPlanTakesNone() {
        // Harm: right after a restart a plan the person holds loses its tasks to its deputy.
        placed = null;
        assertThatThrownBy(() -> sent("task:one:deputy-a", "plan-a", "task-AA1", STALLED))
                .isInstanceOf(org.fuin.porelo.planner.store.StoreException.Busy.class);
        placed = decided(true);
        refused("PlanNotRunning", 409, "task:one:deputy-a", "plan-a", "task-AA1", STALLED);
        assertThat(stopped).isEmpty();
    }

    /** Opens the project as a start of the planner does. */
    private void opened() {
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        projects =
                TestProjects.of(
                        Openers.ruled(
                                () -> store, () -> new Work(Map.of("Building", RULE), List.of())),
                        records);
        projects.put("one", REPOSITORY, null);
        final PlanCallers callers =
                new PlanCallers(
                        (project, task) ->
                                switch (task) {
                                    case "task-AA1" -> OFFER_A;
                                    case "deputy-a" -> DEPUTY;
                                    default -> OFFER_B;
                                });
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final PlanWatchService watch =
                new PlanWatchService(
                        projects,
                        callers,
                        new LastSigns(
                                signs,
                                seenForThreeHours(),
                                (container, after) ->
                                        new org.fuin.porelo.planner.core.TaskReports.Page(
                                                List.of(), 0, false),
                                why -> {}),
                        CLOCK);
        served =
                new PlanDeputyController(
                        new PlanService(projects, changes),
                        watch,
                        new TaskReports(
                                projects,
                                changes,
                                callers,
                                watch,
                                new LiveDeputy(seenForThreeHours(), CLOCK),
                                () -> look.run(),
                                new RunStops(
                                        (project, key) ->
                                                new TaskLookup.Found.Task(
                                                        key.equals(OFFER_A) ? "box-AA1" : "box-AA2",
                                                        TaskLookup.State.RUNNING),
                                        (project, container) -> {
                                            stopped.add(container);
                                            return outcome;
                                        }),
                                project -> placed,
                                followed::add));
    }

    @AfterEach
    void theRecordIsClosed() {
        records.close();
    }

    @Test
    void aConfirmedReportStopsTheTaskAndTheIssueSaysWhatWasFoundAlsoAfterARestart() {
        // Harm: the person sees a stopped task and not why, or loses it with the planner's restart.
        final TaskReported answer = sent("task:one:deputy-a", "plan-a", "task-AA1", STALLED);

        assertThat(answer.task()).isEqualTo("task-AA1");
        assertThat(answer.outcome()).isEqualTo("STOPPED");
        assertThat(stopped).containsExactly("box-AA1");
        final IssueReported expected =
                new IssueReported(
                        "STALLED", "plan-a", 180L, 60L, null, "No sign of work.", "STOPPED");
        assertThat(work("AA1").reported()).isEqualTo(expected);
        assertThat(work("AA1").attention()).isEqualTo("STOPPED_ON_REPORT");
        assertThat(work("AA2").reported()).as("another issue").isNull();

        records.close();
        opened();
        assertThat(work("AA1").reported()).as("after a restart").isEqualTo(expected);
        assertThat(
                        Objects.requireNonNull(
                                        projects.work("one").snapshot().deputies().get("plan-a"))
                                .acts())
                .as("the deputy's act after a restart")
                .extracting(PlanDeputy.Act::issue, PlanDeputy.Act::finding, PlanDeputy.Act::outcome)
                .containsExactly(tuple("AA1", "STALLED", "STOPPED"));
        assertThat(sent("task:one:deputy-a", "plan-a", "task-AA1", STALLED))
                .as("the same report again")
                .isEqualTo(answer);
        assertThat(stopped).hasSize(1);
    }

    @Test
    void thePersonsSocketAnswersNotFoundWithAnEmptyBodyAndStopsNothing() throws Exception {
        // Harm: a program of the account stops tasks as if it were the plan's deputy.
        final var answer =
                org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(served)
                        .setMessageConverters(AnswerMvc.converters())
                        .build()
                        .perform(
                                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                        .post("/projects/one/plans/plan-a/tasks/task-AA1/report")
                                        .contentType("application/json")
                                        .requestAttr(
                                                Caller.ATTRIBUTE, new Caller("task:one:deputy-a"))
                                        .requestAttr(PlannerSocket.ATTRIBUTE, PlannerSocket.PLANNER)
                                        .content(STALLED))
                        .andReturn()
                        .getResponse();
        assertThat(answer.getStatus()).isEqualTo(404);
        assertThat(answer.getContentAsByteArray()).isEmpty();
        assertThat(stopped).isEmpty();
    }

    @Test
    void aTaskWithoutTheRightAnotherPlansTaskAndAnUnknownTaskAreRefusedByName() {
        // Harm: a builder stops the builder beside it, or one plan's deputy another plan's work.
        refused("NeedsRight", 403, "task:one:task-AA1", "plan-a", "task-AA1", STALLED);
        refused("NotThisPlan", 404, "task:one:deputy-a", "plan-b", "task-AA2", STALLED);
        refused("NoSuchTask", 404, "task:one:deputy-a", "plan-a", "task-AA2", STALLED);
        refused("NoSuchTask", 404, "task:one:deputy-a", "plan-a", "deputy-a", STALLED);
        assertThat(stopped).isEmpty();
    }

    @Test
    void aReportThatIsNotConfirmedOrMovedOnOrNotWholeIsRefusedByName() {
        // Harm: the deputy cannot tell a wrong report from one it may send again.
        refused(
                "ReportNotConfirmed",
                409,
                "task:one:deputy-a",
                "plan-a",
                "task-AA1",
                STALLED.replace("STALLED", "ROUNDS_EXCEEDED"));
        refused(
                "ItemMoved",
                409,
                "task:one:deputy-a",
                "plan-a",
                "task-AA1",
                STALLED.replace(".0.0", ".1.0"));
        for (final String wrong :
                List.of(
                        "{}",
                        STALLED.replace("STALLED", "TIRED"),
                        STALLED.replace("STALLED", "RULE_BROKEN"),
                        STALLED.replace("{", "{\"rule\":\"Building\","),
                        STALLED.replace("{", "{\"more\":1,"),
                        STALLED.replace("work.", "work.\\nMore."),
                        STALLED.replace("work.", "work.\\rMore."),
                        STALLED.replace("work.", "work.\\u001bMore."))) {
            refused("InvalidSettings", 400, "task:one:deputy-a", "plan-a", "task-AA1", wrong);
        }
        assertThat(stopped).isEmpty();
    }

    @Test
    void aReportIsJudgedByPorelosListReadAtTheReport() {
        // Harm: a task that began to wait for the person a second ago is stopped by an old list.
        look = () -> signs.listed(List.of(new TaskSigns.Row("box-AA1", OFFER_A, 0, 1, 0, true)));
        refused("ReportNotConfirmed", 409, "task:one:deputy-a", "plan-a", "task-AA1", STALLED);
        look =
                () -> {
                    throw new TaskRecords.Unanswered("echo marker");
                };
        refused("TasksUnreadable", 503, "task:one:deputy-a", "plan-a", "task-AA1", STALLED);
        assertThat(stopped).isEmpty();
    }

    @Test
    void aStopPoreloDoesNotAnswerIsFollowedAndAsksThePerson() {
        // Harm: a stop nobody confirmed is told as done, or is never asked for again.
        outcome = new TaskStops.Outcome.NoAnswer();
        final TaskReported answer = sent("task:one:deputy-a", "plan-a", "task-AA1", STALLED);
        assertThat(answer.outcome()).isEqualTo("PERSON_ASKED");
        assertThat(work("AA1").attention()).isEqualTo("STOP_HELD");
        assertThat(work("AA1").reported()).as("nothing was stopped").isNull();
        assertThat(followed).containsExactly("one");
    }

    private IssueWork work(final String issue) {
        return IssueWorks.of(BOARD, projects.work("one").snapshot(), issue);
    }

    private TaskReported sent(
            final String caller, final String plan, final String task, final String body) {
        final TaskReported answer =
                served.reportTask(
                        "one", plan, task, request(caller, body), new MockHttpServletResponse());
        assertThat(answer).isNotNull();
        return java.util.Objects.requireNonNull(answer);
    }

    private static MockHttpServletRequest request(final String caller, final String body) {
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(Caller.ATTRIBUTE, new Caller(caller));
        request.setAttribute(PlannerSocket.ATTRIBUTE, PlannerSocket.TASKS);
        request.setContentType("application/json");
        request.setContent(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return request;
    }

    @Test
    void aReportThatIsNotConfirmedIsLoggedWithWhatTheWatchSaw() {
        // Harm: a deputy that reports what is not so leaves no trace anybody could judge it by.
        final var log =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(TaskReports.class);
        final var lines =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        log.addAppender(lines);
        try {
            refused(
                    "ReportNotConfirmed",
                    409,
                    "task:one:deputy-a",
                    "plan-a",
                    "task-AA1",
                    STALLED.replace("STALLED", "ROUNDS_EXCEEDED"));
        } finally {
            log.detachAppender(lines);
        }
        assertThat(lines.list).hasSize(1);
        assertThat(lines.list.getFirst().getLevel()).isEqualTo(ch.qos.logback.classic.Level.INFO);
        assertThat(lines.list.getFirst().getFormattedMessage())
                .contains("plan-a", "task-AA1", "ROUNDS_EXCEEDED", "deputy-a")
                .contains("STALLED of AA1, 180 of 60");
    }

    private void refused(
            final String name,
            final int status,
            final String caller,
            final String plan,
            final String task,
            final String body) {
        assertThatThrownBy(
                        () ->
                                served.reportTask(
                                        "one",
                                        plan,
                                        task,
                                        request(caller, body),
                                        new MockHttpServletResponse()))
                .as("%s for %s of %s: %s", name, task, plan, body)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo(name);
                            assertThat(Refusal.work(refusal).status().value()).isEqualTo(status);
                        });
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
                            session.write(
                                    read.withRuns(read.generation() + 1, kept)
                                            .withDeputies(
                                                    Map.of(
                                                            "plan-a",
                                                            PlanDeputy.NONE
                                                                    .switched(true, Instant.EPOCH)
                                                                    .ordered(
                                                                            new PlanDeputy.Current(
                                                                                    DEPUTY, WATCHES,
                                                                                    NOW))
                                                                    .running("box-deputy", NOW)
                                                                    .called(NOW))));
                            return null;
                        });
    }

    private static Offer started(
            final String offer,
            final WorkRule rule,
            final String story,
            final List<String> issues,
            final String task,
            final String container) {
        return new Offer(
                offer,
                new WorkOrder.Task(
                        "alpha", issues, rule.role(), "codex", "model-a", null, "AGENT", "Build"),
                new NextStep.Binding(story, "alpha", issues, false, "Building", "AGENT", rule),
                "STARTED",
                task,
                container,
                "workstation",
                NOW.minus(Duration.ofHours(3)).toString(),
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Run run(
            final String plan, final String story, final String issue, final String offer) {
        return run(
                plan,
                story,
                started(offer, RULE, story, List.of(issue), "task-" + issue, "box-" + issue),
                Map.of(
                        issue,
                        new NextStep.Progress(
                                new ReadingCycle.Rounds(0, 3, false),
                                List.of(),
                                false,
                                "NONE",
                                "")));
    }

    private static Run run(
            final String plan,
            final String story,
            final Offer offer,
            final Map<String, NextStep.Progress> issues) {
        final String since = NOW.minus(Duration.ofHours(3)).toString();
        return new Run(
                offer.id().replace('4', '5'),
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
                List.of(offer),
                issues,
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
