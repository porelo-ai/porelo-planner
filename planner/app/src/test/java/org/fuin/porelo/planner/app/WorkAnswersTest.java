package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.RepositoryKeys;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.core.work.Started;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

class WorkAnswersTest {

    private static final WorkViews.Beside BESIDE =
            new WorkViews.Beside(
                    TaskHelds.Counts.NONE, new Work(Map.of("Building", build()), List.of()));

    // Harm: the window shows a start that waits for a sign-in as one that starts now.
    @Test
    void aStartThatWaitsForASignInIsAnsweredAsWaitingForIt() {
        final org.fuin.porelo.contracts.planner.StartedTask answer =
                WorkAnswers.startedTask(
                        "k1",
                        org.fuin.porelo.planner.core.porelo.StartResult.Waiting.forSignIn(
                                "claude"));

        assertThat(answer.state()).isEqualTo("waiting");
        assertThat(answer.waitsOn()).isEqualTo("signInNeeded");
        assertThat(answer.signInAgent()).isEqualTo("claude");
        assertThat(answer.functions()).as("no function is missing").isNull();
        assertThat(answer.refusal()).as("nothing was refused for good").isNull();
    }

    // Harm: an order whose first pass ran past its bound answers an offer the plan has not placed
    // yet as a task that starts now, and the window shows it as started.
    @Test
    void anOfferThePlansLastPassHasNotPlacedYetIsAnsweredAsWaitingNotAsATask() {
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("AA1"),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "UNATTENDED",
                        "Build.");
        final org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision earlier =
                new org.fuin.porelo.planner.core.porelo.PlacedOffers.Decision(
                        List.of(),
                        List.of(),
                        List.of(),
                        new org.fuin.porelo.planner.core.porelo.PlanHolds.Reasons(List.of(), false),
                        null,
                        false,
                        java.util.Set.of(),
                        Map.of(),
                        java.util.Set.of());

        final org.fuin.porelo.contracts.planner.StoryWorkOrder answer =
                WorkAnswers.order(
                        "ST1",
                        new org.fuin.porelo.planner.core.work.Order(
                                "r1", List.of(new Offered("o-1", task))),
                        java.util.Map.of(),
                        earlier,
                        org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME);

        assertThat(answer.tasks()).as("no task starts now").isEmpty();
        assertThat(answer.starts()).as("so no start is told").isEmpty();
        assertThat(answer.held())
                .as("the offer waits until the plan places it")
                .singleElement()
                .satisfies(
                        group -> {
                            assertThat(group.group()).as("its group").isEqualTo("ST1:AA1");
                            assertThat(group.reason())
                                    .as("not placed yet")
                                    .isEqualTo(
                                            org.fuin.porelo.planner.core.porelo.PlacedOffers
                                                    .NOT_PLACED);
                        });
    }

    // Harm: the planner starts a tracked project's stage without the tracker's issues and phase, so
    // Porelo's Start records the task for no issue, or for one of the several it owns.
    @Test
    void aStartHandsTheWindowEveryIssueTheTaskOwnsAndItsPhaseAsParameters() {
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                                "alpha",
                                List.of("alpha#2", "alpha#4"),
                                Roles.AUTHOR,
                                "codex",
                                "model",
                                null,
                                "AGENT",
                                "Build.")
                        .working(
                                java.util.Map.of(
                                        "ISSUE",
                                        List.of("Example-Org/alpha#2", "Example-Org/alpha#4"),
                                        "PHASE",
                                        List.of("build")));
        final List<org.fuin.porelo.contracts.planner.PlanningStartTask> starts =
                WorkAnswers.starts(
                        List.of(
                                new Offered("o-1", task),
                                new Offered("o-2", task.working(java.util.Map.of()))),
                        java.util.Map.of(),
                        java.util.Map.of(),
                        org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME);
        assertThat(starts)
                .as("the tracker's parameters, or none")
                .extracting(org.fuin.porelo.contracts.planner.PlanningStartTask::parameters)
                .containsExactly(
                        new org.fuin.porelo.contracts.planner.PlanningStartParameters(
                                List.of("Example-Org/alpha#2", "Example-Org/alpha#4"),
                                List.of("build")),
                        null);
        assertThat(java.util.Objects.requireNonNull(starts.getFirst().parameters()).ISSUE())
                .as("the issues in the task's order")
                .containsExactly("Example-Org/alpha#2", "Example-Org/alpha#4");
    }

    // Harm: Start leaves screening to its default, or the window learns of the switch only for a
    // task that has files, so one without files is started on another footing.
    @Test
    void everyStartAsksForScreeningWhetherItGivesFilesOrNone() {
        final org.fuin.porelo.planner.core.WorkOrder.Task plain =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("alpha#2"),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Build.");
        final org.fuin.porelo.planner.core.WorkOrder.Task given =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("alpha#2"),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Build.",
                        List.of(),
                        "",
                        null,
                        "analysis.json",
                        List.of(
                                new org.fuin.porelo.planner.core.WorkOrder.Given(
                                        "alpha-2.md", "Text.")),
                        java.util.Map.of());
        final List<org.fuin.porelo.contracts.planner.PlanningStartTask> starts =
                WorkAnswers.starts(
                        List.of(new Offered("o-1", plain), new Offered("o-2", given)),
                        java.util.Map.of(),
                        java.util.Map.of(),
                        org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME);
        assertThat(starts)
                .as("an order with no file and one with a file")
                .extracting(
                        start -> start.given() == null ? 0 : start.given().size(),
                        org.fuin.porelo.contracts.planner.PlanningStartTask::screenGiven)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(0, true),
                        org.assertj.core.groups.Tuple.tuple(1, true));
    }

    // Harm: the planner hands Start no place, or one the offer did not name, so a run works at
    // the wrong place; an offer without one must name none, so Start takes its default.
    @Test
    void aStartHandsTheWindowThePlaceOnlyWhereTheOfferNamesIt() throws Exception {
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("alpha#2"),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Build.");
        final List<org.fuin.porelo.contracts.planner.PlanningStartTask> starts =
                WorkAnswers.starts(
                        List.of(
                                new Offered("o-1", task),
                                new Offered(
                                        "o-2",
                                        task.again(
                                                org.fuin.porelo.planner.core.RunPlace.gate(
                                                        "docs", "cart"))),
                                new Offered(
                                        "o-3",
                                        Roles.as(
                                                task,
                                                Roles.REVIEWER,
                                                new org.fuin.porelo.planner.core.RunPlace(
                                                        null,
                                                        "https://github.com/owner/shop/pull/7",
                                                        null)))),
                        java.util.Map.of(),
                        java.util.Map.of(),
                        org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME);
        assertThat((AnswerMvc.tree(starts.get(0))).has("place"))
                .as("no place written where the offer names none")
                .isFalse();
        assertThat((AnswerMvc.tree(starts.get(1))).get("place").toString())
                .as("the gate push alone, with its repository")
                .isEqualTo("{\"gatePush\":{\"repository\":\"docs\",\"name\":\"cart\"}}");
        assertThat(starts.get(1).role().name())
                .as("the role by its name beside the place")
                .isEqualTo("author");
        assertThat((AnswerMvc.tree(starts.get(2))).get("place").toString())
                .as("the pull request alone")
                .isEqualTo("{\"pullRequest\":\"https://github.com/owner/shop/pull/7\"}");
        assertThat(
                        (AnswerMvc.tree(
                                        WorkAnswers.place(
                                                org.fuin.porelo.planner.core.RunPlace.gate(
                                                        null, "cart"))))
                                .toString())
                .as("a gate push of the task's own repository names none")
                .isEqualTo("{\"gatePush\":{\"name\":\"cart\"}}");
        assertThat(
                        AnswerJson.write(
                                WorkAnswers.place(
                                        new org.fuin.porelo.planner.core.RunPlace(
                                                null, null, true))))
                .isEqualTo("{\"ownPullRequest\":true}");
        assertThat(starts.get(2).role().name()).isEqualTo("reviewer");
    }

    @Test
    void aFreedIssuesStartIsServedOnlyWhileTheBoardStillLetsItBeBuilt() {
        // Harm: the window is told that a freed issue's work starts without the person while the
        // board no longer lets it be built.
        final WorkRule rule = build();
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                                "alpha",
                                List.of("AA1"),
                                rule.role(),
                                "codex",
                                "model",
                                null,
                                "AGENT",
                                "Build.")
                        .again(null);
        final Offer freed =
                new Offer(
                        "00000000-0000-0000-0000-000000000003",
                        task,
                        new NextStep.Binding(
                                "ST1", "alpha", List.of("AA1"), false, "Building", "AGENT", rule),
                        "OFFERED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null);
        final Run run =
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        1,
                        List.of(),
                        List.of(),
                        "2026-01-01T00:00:00Z",
                        List.of(freed),
                        Map.of(),
                        false,
                        false,
                        null,
                        Map.of(),
                        List.of(freed.id()),
                        List.of());
        assertThat(WorkRun.freedOffer(run, freed)).as("a freed issue's offer").isTrue();
        assertThat(WorkAnswers.knownWork(run, id -> false).starts())
                .as("counted in the bound of the answer's size")
                .hasSize(1);
        assertThat(WorkAnswers.knownWork(board(), run, BESIDE).starts())
                .as("not served on a board whose workflow tells no backlog state")
                .isEmpty();
    }

    // Harm: the window shows an issue as standing in its state since a time its store never gave,
    // or loses the time it did.
    @Test
    void anIssueAnswerCarriesSinceWhenItStandsInItsStateAsTextAndNullWhenNotKnown() {
        final Issue dated = AGENTS.withStateSince(java.time.Instant.parse("2026-11-01T10:00:00Z"));

        assertThat(BoardViews.issue(dated, Map.of()).stateSince())
                .isEqualTo("2026-11-01T10:00:00Z");
        assertThat(BoardViews.issue(MANUAL, Map.of()).stateSince()).isNull();
    }

    private static Offer started(
            final String id,
            final String task,
            final org.fuin.porelo.planner.core.WorkOrder.Task arguments) {
        final var rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("codex", "model"),
                        java.util.Objects.requireNonNull(arguments.role()));
        return new Offer(
                id,
                arguments,
                new NextStep.Binding(
                        "ST1", "alpha", List.of(), arguments.lead(), "Building", "AGENT", rule),
                "STARTED",
                task,
                "box-" + task,
                "workstation",
                "2026-01-01T00:00:00Z",
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    // Harm: a task started again without its gate stands in the plan as protected, since the start
    // before it was.
    @Test
    void aTaskThatRanTwiceStandsInThePlanWithItsLastStart() {
        final TaskHelds.Counts read =
                new TaskHelds.Counts() {
                    @Override
                    public Integer of(final String task) {
                        return null;
                    }

                    @Override
                    public org.fuin.porelo.planner.core.TaskProtection protection(
                            final String offer) {
                        return new org.fuin.porelo.planner.core.TaskProtection(
                                offer.equals("again"), "runtime of " + offer, List.of());
                    }
                };

        assertThat(
                        PlanService.tasks(
                                List.of(
                                        startedAt("again", "2026-01-01T02:00:00Z"),
                                        startedAt("first", "2026-01-01T00:00:00Z")),
                                read))
                .isEqualTo(
                        Map.of(
                                "AA1",
                                Map.of(
                                        "task",
                                        new org.fuin.porelo.contracts.planner.PlanPlacementTask(
                                                "task", true, "runtime of again", List.of()))));
    }

    /** An offer whose task, always the same one, started for the issue AA1 at a time. */
    private static Offer startedAt(final String id, final String since) {
        final Offer offer =
                started(
                        id,
                        "task",
                        new org.fuin.porelo.planner.core.WorkOrder.Task(
                                "alpha",
                                List.of("AA1"),
                                Roles.AUTHOR,
                                "codex",
                                "model",
                                null,
                                "AGENT",
                                "Build."));
        return new Offer(
                id,
                offer.arguments(),
                new NextStep.Binding(
                        "ST1",
                        "alpha",
                        List.of("AA1"),
                        true,
                        "Building",
                        "AGENT",
                        offer.binding().rule()),
                "STARTED",
                "task",
                "box-task",
                "workstation",
                since,
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Run runOf(final Offer... offers) {
        return new Run(
                "00000000-0000-0000-0000-000000000001",
                "ST1",
                "Building",
                "AGENT",
                "",
                "START",
                1,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(offers),
                Map.of(),
                false,
                false,
                null);
    }

    /** The issue AA1 with the progress given, its offer still offered under the refusal given. */
    private static Run refusedOn(final NextStep.Progress progress, final StartRefusal refusal) {
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("AA1"),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Build.");
        final Offer offered = started("a", "task", task);
        final Offer refused =
                new Offer(
                        offered.id(),
                        task,
                        new NextStep.Binding(
                                "ST1",
                                "alpha",
                                List.of("AA1"),
                                true,
                                "Building",
                                "AGENT",
                                offered.binding().rule()),
                        "OFFERED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null,
                        false,
                        "",
                        null,
                        refusal);
        return new Run(
                "00000000-0000-0000-0000-000000000001",
                "ST1",
                "Building",
                "AGENT",
                "",
                "START",
                1,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(refused),
                Map.of("AA1", progress),
                false,
                false,
                null);
    }

    // Harm: a refusal shown on an issue that asks for another reason, or on one moved on since,
    // names a cause that is not why the issue asks, or asks nothing any more.
    @Test
    void aStartRefusalIsServedOnlyWhileTheIssueAsksBecauseOfIt() {
        final StartRefusal refusal = new StartRefusal("UnknownForge", Map.of(), "Porelo's words.");
        final java.util.function.Function<NextStep.Progress, Object> served =
                progress ->
                        String.valueOf(
                                WorkAnswers.knownWork(refusedOn(progress, refusal), id -> false)
                                        .issues()
                                        .getFirst()
                                        .startRefusal());

        assertThat(
                        List.of(
                                new NextStep.Progress(
                                        rounds(), List.of(), true, WorkRun.START_REFUSED, ""),
                                new NextStep.Progress(
                                        rounds(), List.of(), true, WorkRun.PLACE_CHANGED, "")))
                .as("served while the refusal's reason stands")
                .allSatisfy(progress -> assertThat(served.apply(progress)).isNotEqualTo("null"));
        assertThat(
                        List.of(
                                new NextStep.Progress(rounds(), List.of(), false, "NONE", ""),
                                new NextStep.Progress(
                                        rounds(), List.of(), true, "NEXT_STEP_UNAVAILABLE", ""),
                                new NextStep.Progress(
                                        rounds(), List.of(), false, WorkRun.START_REFUSED, "")))
                .as("none once the issue moved on, or asks for another reason")
                .allSatisfy(progress -> assertThat(served.apply(progress)).isEqualTo("null"));
    }

    // Harm: a start that was not made asks the person without a word of why.
    @Test
    void whyAStartWasNotMadeIsServedWithTheAskOfItsVoidedOffer() {
        final StartRefusal why =
                new StartRefusal("NotStartedByPlanner", Map.of(), "AA1 left the story.");
        final Run run =
                refusedOn(
                        new NextStep.Progress(
                                rounds(), List.of(), true, "NEXT_STEP_UNAVAILABLE", ""),
                        why);
        final Offer offer = run.offers().getFirst();
        final Offer voided =
                new Offer(
                        offer.id(),
                        offer.arguments(),
                        offer.binding(),
                        "VOID",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null,
                        false,
                        "",
                        null,
                        why);
        final java.util.function.Function<List<Offer>, Object> served =
                offers ->
                        WorkAnswers.knownWork(with(run, offers), id -> false)
                                .issues()
                                .getFirst()
                                .startRefusal();

        assertThat(served.apply(List.of(voided)))
                .as("the planner's words")
                .extracting("name", "detail")
                .containsExactly("NotStartedByPlanner", "AA1 left the story.");
        assertThat(served.apply(List.of(voided, offer)))
                .as("none once a later offer of the issue stands")
                .isNull();
    }

    private static Run with(final Run run, final List<Offer> offers) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending());
    }

    // Harm: a start the message filter stopped for a given file is shown as started, or with words
    // the planner made up or a file's text, so the person cannot tell which file to change.
    @Test
    void aGivenFileTheFilterRefusedIsServedAsPoreloNamedItAndNothingMore() {
        final StartRefusal refusal =
                new StartRefusal(
                        "GivenFileRefused",
                        Map.of("file", "issue-AA1.md"),
                        "The message filter refused the given file issue-AA1.md.");

        final Object served =
                WorkAnswers.knownWork(
                                refusedOn(
                                        new NextStep.Progress(
                                                rounds(),
                                                List.of(),
                                                true,
                                                WorkRun.START_REFUSED,
                                                ""),
                                        refusal),
                                id -> false)
                        .issues()
                        .getFirst()
                        .startRefusal();

        assertThat(served)
                .as(
                        "the refusal reaches the person with Porelo's name, the file and its words only")
                .extracting("name", "parameters", "detail")
                .containsExactly(
                        "GivenFileRefused",
                        Map.of("file", "issue-AA1.md"),
                        "The message filter refused the given file issue-AA1.md.");
    }

    // Harm: a reviewer's card is shown as an author's, or a task shows the place or the held items
    // of another task, so the person reads the wrong run.
    @Test
    void eachStartedTaskAnswersItsOwnRolePlaceAndHeldItems() {
        final org.fuin.porelo.planner.core.WorkOrder.Task base =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of(),
                        Roles.AUTHOR,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Build.");
        final Offer author = started("a", "task-author", base);
        final Offer reviewer =
                started(
                        "b",
                        "task-reviewer",
                        Roles.as(
                                base,
                                Roles.REVIEWER,
                                new org.fuin.porelo.planner.core.RunPlace(
                                        null, "https://github.com/owner/shop/pull/7", null)));
        final Offer resumed =
                started(
                        "c",
                        "task-resumed",
                        base.again(org.fuin.porelo.planner.core.RunPlace.gate("docs", "cart")));
        final TaskHelds helds = new TaskHelds();
        helds.read(
                "project",
                List.of(
                        record("task-reviewer", 3),
                        record("task-author", null),
                        record("task-other", 9),
                        record("task-reviewer", 4)
                                .withCallerKey("b")
                                .withProtection(
                                        new org.fuin.porelo.planner.core.TaskProtection(
                                                true, "gvisor", List.of("gate")))),
                List.of(
                        new Started("task-reviewer", null, true, null, "b"),
                        new Started("task-author", null, true, null, "a"),
                        new Started("task-other", null, true)));
        helds.read(
                "other",
                List.of(record("task-resumed", 7)),
                List.of(new Started("task-resumed", null, true)));

        final List<org.fuin.porelo.contracts.planner.PlanWorkTask> tasks =
                WorkAnswers.knownWork(
                                runOf(author, reviewer, resumed),
                                issue -> false,
                                helds.in("project"))
                        .tasks();

        assertThat(tasks)
                .extracting(
                        org.fuin.porelo.contracts.planner.PlanWorkTask::task,
                        t -> t.role().name(),
                        org.fuin.porelo.contracts.planner.PlanWorkTask::place,
                        org.fuin.porelo.contracts.planner.PlanWorkTask::held)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("task-author", "author", null, null),
                        org.assertj.core.groups.Tuple.tuple(
                                "task-reviewer",
                                "reviewer",
                                WorkAnswers.place(reviewer.arguments().place()),
                                4L),
                        org.assertj.core.groups.Tuple.tuple(
                                "task-resumed",
                                "author",
                                WorkAnswers.place(resumed.arguments().place()),
                                null));
        assertThat(tasks)
                .as("each task's own protection, absent where no record said it")
                .extracting(
                        org.fuin.porelo.contracts.planner.PlanWorkTask::weaker,
                        org.fuin.porelo.contracts.planner.PlanWorkTask::runtime,
                        org.fuin.porelo.contracts.planner.PlanWorkTask::lacks)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(null, null, null),
                        org.assertj.core.groups.Tuple.tuple(true, "gvisor", List.of("gate")),
                        org.assertj.core.groups.Tuple.tuple(null, null, null));
        assertThat(tasks.get(1).place().pullRequest())
                .as("the pull request as offered")
                .isEqualTo("https://github.com/owner/shop/pull/7");
    }

    private static org.fuin.porelo.planner.core.TaskRecord record(
            final String task, final Integer held) {
        return new org.fuin.porelo.planner.core.TaskRecord(
                task,
                task,
                "project",
                "alpha",
                List.of(),
                java.time.Instant.EPOCH,
                null,
                null,
                List.of(),
                null,
                null,
                held,
                null);
    }

    // Harm: a value the core can give that the contract does not name reaches a reader that knows
    // no such word.
    @Test
    void everyValueOfTheCoresEnumsIsOneTheContractNames() throws Exception {
        final List<String> reasons =
                words(org.fuin.porelo.contracts.planner.PlanWorkIssue.ReasonWords.class);
        final List<String> attention =
                words(org.fuin.porelo.contracts.planner.IssueWork.AttentionWords.class);
        final List<String> given =
                new java.util.ArrayList<>(
                        java.util.Arrays.stream(
                                        org.fuin.porelo.planner.core.WorkEnds.Reason.values())
                                .map(Enum::name)
                                .toList());
        // A read naming another place than the one kept stops the issue for the first of these, one
        // where its work waits at the gate for the others.
        given.addAll(
                List.of(
                        org.fuin.porelo.planner.core.WorkRun.PLACE_CHANGED,
                        org.fuin.porelo.planner.core.WorkRun.REJECTED_WITHOUT_POINTS,
                        org.fuin.porelo.planner.core.WorkRun.REVIEW_ROUNDS_USED,
                        org.fuin.porelo.planner.core.WorkRun.PLACE_UNREADABLE,
                        org.fuin.porelo.planner.core.WorkRun.PLACE_CLOSED,
                        org.fuin.porelo.planner.core.WorkRun.MERGED_OTHER_HEAD));
        assertThat(reasons).as("the run's reasons").containsAll(given);
        assertThat(attention).as("the issue's attention").containsAll(given);
        assertThat(words(org.fuin.porelo.contracts.planner.Finding.SeverityWords.class))
                .as("the severities")
                .containsAll(
                        java.util.Arrays.stream(
                                        org.fuin.porelo.planner.core.WorkEnds.Severity.values())
                                .map(Enum::name)
                                .toList());
        for (final org.fuin.porelo.planner.core.WorkEnds.Declared declared :
                org.fuin.porelo.planner.core.WorkEnds.Declared.values()) {
            assertThat(org.fuin.porelo.contracts.planner.TaskOutcome.of(declared.name()).text())
                    .as("the declared outcome %s", declared)
                    .isEqualTo(declared.name());
        }
        for (final Worker worker : Worker.values()) {
            assertThat(org.fuin.porelo.contracts.planner.Worker.of(worker.name()).text())
                    .as("the worker %s", worker)
                    .isEqualTo(worker.name());
        }
    }

    /** The words a contract's list of words names. */
    private static List<String> words(final Class<?> list) throws IllegalAccessException {
        final List<String> words = new java.util.ArrayList<>();
        for (final java.lang.reflect.Field word : list.getFields()) {
            words.add((String) word.get(null));
        }
        return words;
    }

    private static final Issue AGENTS =
            new Issue("AA1", "alpha", "An agent's", "Building", null, List.of(), null, null, "");

    private static final Issue MANUAL =
            new Issue(
                    "AA2",
                    "alpha",
                    "A person's",
                    "Building",
                    null,
                    List.of(),
                    null,
                    null,
                    "",
                    Worker.MANUAL,
                    Risk.ORDINARY);

    private static final Snapshot NO_RUN = new Snapshot(0, Map.of());

    private static org.fuin.porelo.contracts.planner.IssueWork ofIssue(
            final Board board, final Issue issue, final Snapshot snapshot) {
        return IssueWorks.of(board, snapshot, issue.id());
    }

    @Test
    void anAgentsIssueInAWorkingStateWithNoRunHereIsShownAndNotRaised() {
        // Work started elsewhere raised as needing the person buries the rows that really do.
        final org.fuin.porelo.contracts.planner.IssueWork answered =
                ofIssue(board(), AGENTS, NO_RUN);

        assertThat(answered.needsYou())
                .as("an issue with no run here asks the person for nothing")
                .isFalse();
        assertThat(answered.noRunHere())
                .as("the board says the issue is worked outside this planner")
                .isTrue();
        assertThat(answered.attention()).as("no reason is given for it").isEqualTo("NONE");
    }

    @Test
    void aPersonsIssueInAWorkingStateIsNeitherRaisedNorWorkedOutsideThePlanner() {
        // A person's own issue counted as work outside this planner would warn of work that is
        // theirs.
        final org.fuin.porelo.contracts.planner.IssueWork answered =
                ofIssue(board(), MANUAL, NO_RUN);

        assertThat(answered.needsYou()).as("a person's issue is not raised").isFalse();
        assertThat(answered.noRunHere()).as("a person's issue has no run by design").isFalse();
    }

    @Test
    void aRaisedIssueNamesItsRunsReasonAndAnUnraisedOneNone() {
        // A raised row without its reason cannot offer the action that answers it.
        final org.fuin.porelo.contracts.planner.IssueWork stopped =
                ofIssue(
                        board(),
                        AGENTS,
                        run(new NextStep.Progress(rounds(), List.of(), true, "STOPPED", "")));
        final org.fuin.porelo.contracts.planner.IssueWork quiet =
                ofIssue(
                        board(),
                        AGENTS,
                        run(new NextStep.Progress(rounds(), List.of(), false, "NONE", "")));

        assertThat(stopped.needsYou()).as("a stopped run raises its issue").isTrue();
        assertThat(stopped.attention()).as("the raised issue names why").isEqualTo("STOPPED");
        assertThat(stopped.noRunHere()).as("the issue has a run here").isFalse();
        assertThat(quiet.attention()).as("an issue not raised names no reason").isEqualTo("NONE");
    }

    // Harm: an issue moved by hand beside a run that ended shown as that run's work, not as work
    // started elsewhere.
    @Test
    void anIssueBesideARunThatHoldsNothingNowReadsAsWorkStartedElsewhere() {
        final org.fuin.porelo.contracts.planner.IssueWork answered =
                ofIssue(
                        board(),
                        AGENTS,
                        run(new NextStep.Progress(rounds(), List.of(), false, "NONE", "")));

        assertThat(answered.noRunHere())
                .as("the story's run has no task offered or started")
                .isTrue();
        assertThat(
                        ofIssue(
                                        board(),
                                        AGENTS,
                                        run(
                                                new NextStep.Progress(
                                                        rounds(), List.of(), false, "NONE", ""),
                                                List.of(offer("STARTED"))))
                                .noRunHere())
                .as("a task of the story's run is at work")
                .isFalse();
    }

    // Harm: the reason an ended task's work never lands stays in the record, and the window shows
    // the offer as waiting for a landing for ever.
    @Test
    void anEndedTasksReasonItsWorkNeverLandsIsServedAndAbsentWhileItMayLand() {
        final Offer base = offer("ENDED");
        for (final String reason : java.util.Arrays.asList("its task ended failed", null)) {
            final Offer ended =
                    new Offer(
                            base.id(),
                            base.arguments(),
                            base.binding(),
                            "ENDED",
                            "task",
                            "box",
                            "workstation",
                            null,
                            new Ended(
                                    "2026-01-01T00:00:00Z",
                                    true,
                                    "",
                                    "Built",
                                    0,
                                    List.of(),
                                    null,
                                    reason,
                                    false),
                            "",
                            List.of(),
                            List.of(),
                            null);
            final var work =
                    WorkAnswers.knownWork(
                            run(
                                            new NextStep.Progress(
                                                    rounds(), List.of(), false, "NONE", ""),
                                            List.of(ended))
                                    .runs()
                                    .get("ST1"),
                            issue -> false);

            assertThat(work.tasks().getFirst().ended().neverLands())
                    .as("the reason, or none")
                    .isEqualTo(reason);
        }
    }

    // Harm: a run the person started by hand in the author's task after a Reject, working at the
    // place the issue waits at, reads as nobody at work.
    @Test
    void aRunStartedByHandAtTheKeptPlaceOfItsTaskIsAtWork() {
        final Offer ended = offer("ENDED");
        final Offer author =
                new Offer(
                        ended.id(),
                        ended.arguments(),
                        new NextStep.Binding(
                                "ST1",
                                "alpha",
                                List.of("AA1"),
                                true,
                                "Building",
                                "AGENT",
                                ended.binding().rule()),
                        "ENDED",
                        "task",
                        "box",
                        "workstation",
                        null,
                        new Ended("2026-01-01T00:00:00Z", true, "", "Built", 0, List.of()),
                        "",
                        List.of(),
                        List.of(),
                        null);
        final org.fuin.porelo.planner.core.IssuePlace place =
                org.fuin.porelo.planner.core.IssuePlace.atGate("task", author.id());

        assertThat(ofIssue(inReview(), REVIEWED, kept(author, place)).atWork())
                .as("nobody works while the place only waits")
                .isFalse();
        final Snapshot again = kept(author, place.runAgain("2026-01-01T01:00:00Z"));
        assertThat(ofIssue(inReview(), REVIEWED, again).atWork())
                .as("the issue is at work")
                .isTrue();
        assertThat(ofIssue(board(), AGENTS, again).atWork())
                .as("not once it was moved away from where its author left it")
                .isFalse();
        final var work = WorkAnswers.knownWork(again.runs().get("ST1"), issue -> false);
        assertThat(work.atWork()).as("the story's work is at work").isTrue();
        assertThat(work.tasks().getFirst().atWork()).as("in the author's task").isTrue();
    }

    @Test
    void onlyTheIssueWhosePlaceARunStartedByHandWorksAtIsAtWork() {
        // Harm: an offer of two issues serves both as at work while the person's own run works at
        // the place of only one of them.
        final Offer ended = offer("ENDED");
        final Offer author =
                new Offer(
                        ended.id(),
                        ended.arguments(),
                        new NextStep.Binding(
                                "ST1",
                                "alpha",
                                List.of("AA1", "AA2"),
                                true,
                                "Building",
                                "AGENT",
                                ended.binding().rule()),
                        "ENDED",
                        "task",
                        "box",
                        "workstation",
                        null,
                        new Ended("2026-01-01T00:00:00Z", true, "", "Built", 0, List.of()),
                        "",
                        List.of(),
                        List.of(),
                        null);
        final org.fuin.porelo.planner.core.IssuePlace place =
                org.fuin.porelo.planner.core.IssuePlace.atGate("task", author.id());
        final Snapshot again =
                kept(author, Map.of("AA1", place.runAgain("2026-01-01T01:00:00Z"), "AA2", place));
        final Board board = inReview();
        assertThat(
                        List.of(
                                ofIssue(board, REVIEWED, again).atWork(),
                                ofIssue(board, REVIEWED_TOO, again).atWork()))
                .as("the issue worked at, not the other")
                .containsExactly(true, false);
        assertThat(
                        WorkAnswers.knownWork(board, again.runs().get("ST1"), BESIDE)
                                .issues()
                                .stream()
                                .map(i -> i.atWork())
                                .toList())
                .as("the run's issues alike")
                .containsExactly(true, false);
    }

    private static final Issue REVIEWED =
            new Issue("AA1", "alpha", "An agent's", "Review", null, List.of(), null, null, "");

    private static final Issue REVIEWED_TOO =
            new Issue("AA2", "alpha", "Another's", "Review", null, List.of(), null, null, "");

    /** The board with both issues where their author's end left them. */
    private static Board inReview() {
        final Board board = board();
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                List.of(REVIEWED, REVIEWED_TOO),
                board.repositories());
    }

    /** A running run whose ended author's offer given left AA1 at the place given. */
    private static Snapshot kept(
            final Offer author, final org.fuin.porelo.planner.core.IssuePlace place) {
        return kept(author, Map.of("AA1", place));
    }

    /** A running run whose ended author's offer given left its issues at the places given. */
    private static Snapshot kept(
            final Offer author, final Map<String, org.fuin.porelo.planner.core.IssuePlace> places) {
        final Map<String, NextStep.Progress> issues = new java.util.TreeMap<>();
        places.keySet()
                .forEach(
                        id ->
                                issues.put(
                                        id,
                                        new NextStep.Progress(
                                                rounds(), List.of(), false, "NONE", "")));
        return new Snapshot(
                1,
                Map.of(
                        "ST1",
                        new Run(
                                "run",
                                "ST1",
                                "Building",
                                "AGENT",
                                "",
                                "",
                                2,
                                List.of(),
                                List.of(),
                                "2026-01-01T00:00:00Z",
                                List.of(author),
                                issues,
                                false,
                                false,
                                null,
                                places)));
    }

    private static Offer offer(final String status) {
        final WorkRule rule = build();
        return new Offer(
                "00000000-0000-0000-0000-000000000002",
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of(),
                        rule.role(),
                        "codex",
                        "careful",
                        "max",
                        "AGENT",
                        "Build"),
                new NextStep.Binding("ST1", "alpha", List.of(), true, "Building", "AGENT", rule),
                status,
                "task",
                "box",
                null,
                null,
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static ReadingCycle.Rounds rounds() {
        return new ReadingCycle.Rounds(0, 2, false);
    }

    private static Snapshot run(final NextStep.Progress progress) {
        return run(progress, List.of());
    }

    private static Snapshot run(final NextStep.Progress progress, final List<Offer> offers) {
        return new Snapshot(
                1,
                Map.of(
                        "ST1",
                        new Run(
                                "run",
                                "ST1",
                                "Building",
                                "AGENT",
                                "",
                                "",
                                2,
                                List.of(),
                                List.of(),
                                "2026-01-01T00:00:00Z",
                                offers,
                                Map.of("AA1", progress),
                                true,
                                false,
                                null)));
    }

    // Harm: the window takes a state whose rule makes an analysis for one that starts tasks, since
    // it can go by the state's name alone, which a project chooses.
    @Test
    void aWorkRuleSaysWhichResultItsWorkMakesAndNothingWhereItNamesNone() {
        final Role analyst =
                new Role(
                        "analyst",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.READ_ONLY,
                        false,
                        false,
                        List.of());
        for (final WorkRule.Result result : WorkRule.Result.values()) {
            final WorkRule build = build();
            assertThat(
                            WorkViews.rule(
                                            "Digging",
                                            new WorkRule(
                                                    build.from(),
                                                    build.done(),
                                                    build.then(),
                                                    build.blocked(),
                                                    build.per(),
                                                    build.modes(),
                                                    build.order(),
                                                    build.models(),
                                                    build.risks(),
                                                    result,
                                                    analyst,
                                                    build.repository()))
                                    .result())
                    .isEqualTo(result.name());
        }
        assertThat(WorkViews.rule("Building", build()).result()).isNull();
    }

    private static WorkRule build() {
        return new WorkRule(
                List.of("Backlog"),
                "Review",
                null,
                null,
                WorkRule.Per.REPOSITORY,
                List.of("AGENT"),
                "Build {story} {issues}",
                Map.of("codex", "model"),
                Roles.forRule(null, null));
    }

    private static Board board() {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Backlog", "Building", "Review"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Building",
                                "High",
                                null,
                                List.of("AA1", "AA2"),
                                "",
                                null)),
                List.of(AGENTS, MANUAL),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));
    }

    @Test
    void theWorkAnswersAReadsReworkInStartsAndNoOrdersOwnOffer() {
        // Harm: the window is not told of a rework that starts without the person, or is told of an
        // order's own offer as one.
        final org.fuin.porelo.planner.core.work.Run sample =
                SerializationCheck.workRecord().runs().get("ST1@plan-1");
        final org.fuin.porelo.planner.core.work.Offer rework = sample.offers().getFirst();
        final org.fuin.porelo.planner.core.work.Offer author =
                new org.fuin.porelo.planner.core.work.Offer(
                        "00000000-0000-0000-0000-000000000002",
                        rework.arguments().standing(false, false, null),
                        rework.binding(),
                        "ENDED",
                        "task",
                        "box",
                        "workstation",
                        "2026-01-01T00:00:00Z",
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null);
        final org.fuin.porelo.planner.core.work.Offer order =
                new org.fuin.porelo.planner.core.work.Offer(
                        "00000000-0000-0000-0000-000000000006",
                        rework.arguments(),
                        rework.binding(),
                        "OFFERED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null);
        final org.fuin.porelo.planner.core.work.Run run =
                new org.fuin.porelo.planner.core.work.Run(
                        sample.id(),
                        sample.story(),
                        sample.to(),
                        sample.mode(),
                        sample.comment(),
                        sample.coordinator(),
                        sample.readingRounds(),
                        sample.issueReadingRounds(),
                        sample.repositories(),
                        sample.since(),
                        List.of(author, rework, order),
                        sample.issues(),
                        false,
                        false,
                        null,
                        sample.places(),
                        sample.placeOffers());
        final var starts = WorkAnswers.knownWork(run, issue -> false).starts();
        assertThat(starts.stream().map(s -> s.offer()).toList())
                .as("the rework alone")
                .containsExactly(rework.id());
        assertThat(
                        starts.getFirst().role().name()
                                + " "
                                + starts.getFirst().task()
                                + " "
                                + starts.getFirst().place())
                .as("with its role, the task it runs again and its place")
                .contains("author", "task");
        final String forge = rework.arguments().repository();
        final Board renamed =
                new Board(
                        board().revision(),
                        board().workflow(),
                        board().stories(),
                        board().issues(),
                        List.of(
                                new org.fuin.porelo.planner.store.ProjectRepository(
                                        "alpha", "alpha"),
                                new org.fuin.porelo.planner.store.ProjectRepository(
                                        forge, "core")));
        assertThat(WorkAnswers.knownWork(renamed, run, BESIDE).starts())
                .as("named to the window as Porelo names its repository")
                .extracting(s -> s.repository() + " " + s.repositoryKey())
                .containsExactly(forge + " core");
    }

    @Test
    void aStartNamesItsRepositoryAsPoreloDoesBesideTheForgesName() throws Exception {
        // Harm: the window releases a key for the forge's name, so Porelo refuses the start, or
        // for another repository Porelo knows by that name.
        final List<Offered> offers =
                java.util.stream.Stream.of("porelo", "porelo-project", "gone")
                        .map(
                                name ->
                                        new Offered(
                                                "o-" + name,
                                                new org.fuin.porelo.planner.core.WorkOrder.Task(
                                                        name,
                                                        List.of("ISS1"),
                                                        Roles.AUTHOR,
                                                        "claude",
                                                        "a-model",
                                                        null,
                                                        "AGENT",
                                                        "Build.")))
                        .toList();
        final var order =
                WorkAnswers.order(
                        "ST1",
                        new org.fuin.porelo.planner.core.work.Order("r1", offers),
                        java.util.Map.of(),
                        null,
                        RenamedRepositories.KEYS);

        final List<String> named = new java.util.ArrayList<>();
        for (final var start : order.tasks()) {
            final tools.jackson.databind.JsonNode told = AnswerMvc.tree(start);
            named.add(
                    told.path("repository").asString()
                            + " "
                            + (told.has("repositoryKey")
                                    ? told.path("repositoryKey").asString()
                                    : "none"));
        }
        assertThat(named)
                .as(
                        "the forge's name and Porelo's, none where project.yml names no such repository")
                .containsExactly("porelo core", "porelo-project porelo", "gone none");
    }

    /** The served start orders of the tasks given, one offer each, in their order. */
    private static List<tools.jackson.databind.JsonNode> served(
            final Map<String, org.fuin.porelo.planner.core.IssuePlace> places,
            final org.fuin.porelo.planner.core.WorkOrder.Task... tasks)
            throws Exception {
        final List<Offered> offers = new java.util.ArrayList<>();
        for (final org.fuin.porelo.planner.core.WorkOrder.Task task : tasks) {
            offers.add(new Offered("o-" + offers.size(), task));
        }
        final List<tools.jackson.databind.JsonNode> served = new java.util.ArrayList<>();
        for (final var start :
                WorkAnswers.starts(
                        offers,
                        places,
                        java.util.Map.of(),
                        org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME)) {
            served.add((AnswerMvc.tree(start)));
        }
        return served;
    }

    private static org.fuin.porelo.planner.core.WorkOrder.Task task(
            final org.fuin.porelo.planner.core.Role role, final String mode) {
        return new org.fuin.porelo.planner.core.WorkOrder.Task(
                "alpha", List.of("AA1"), role, "codex", "model", null, mode, "Work.");
    }

    private static final org.fuin.porelo.planner.core.RunPlace PULL_REQUEST =
            new org.fuin.porelo.planner.core.RunPlace(
                    null, "https://github.com/owner/shop/pull/7", null);

    // Harm: an offer or a task of a role the project adds is refused, or served without what its
    // task may do, so the person starts it blind or not at all.
    @Test
    void anOfferAndATaskOfAProjectsOwnRoleAreServedWithItsNameAndParts() throws Exception {
        final org.fuin.porelo.planner.core.WorkProposal proposal =
                new org.fuin.porelo.planner.core.WorkProposal(
                        List.of("AGENT"),
                        List.of(
                                new org.fuin.porelo.planner.core.WorkProposal.Repository(
                                        "alpha",
                                        List.of("AA1"),
                                        new org.fuin.porelo.planner.core.WorkProposal.Main(
                                                "main", Roles.TESTER, "codex", "model", "Test."))),
                        "START",
                        "",
                        1,
                        List.of(),
                        new Revision("r1"),
                        List.of());
        final String tester =
                "{\"name\":\"tester\",\"endKind\":\"REPORTS_FINDINGS\",\"workspace\":\"foreign\","
                        + "\"readLanded\":false,\"projectServices\":false,"
                        + "\"rights\":[\"openThreads\",\"report\"]}";

        assertThat(
                        AnswerJson.write(
                                WorkAnswers.proposal(
                                                new org.fuin.porelo.planner.core.WorkRun.Proposed(
                                                        proposal,
                                                        org.fuin.porelo.planner.core.porelo
                                                                .ReleaseRepositories.NONE,
                                                        null),
                                                Map.of(),
                                                java.util.Set.of(),
                                                RepositoryKeys.SAME)
                                        .repositories()
                                        .getFirst()
                                        .main()
                                        .role()))
                .as("the offer's role by its name and parts")
                .isEqualTo(tester);
        final Offer started =
                started(
                        "a",
                        "task-tester",
                        Roles.as(task(Roles.TESTER, "AGENT"), Roles.TESTER, PULL_REQUEST));
        assertThat(
                        AnswerJson.write(
                                WorkAnswers.knownWork(runOf(started), issue -> false)
                                        .tasks()
                                        .getFirst()
                                        .role()))
                .as("the started task's role alike")
                .isEqualTo(tester);
    }

    // Harm: a stage's task is started without the rights, the landed work or the services its
    // role names, so Porelo's defaults decide what it may do.
    @Test
    void aStartOrderOfARoleThatHandsBackAResultNamesEveryMemberStartTakesFromIt() throws Exception {
        final org.fuin.porelo.planner.core.WorkOrder.Task stage =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "alpha",
                        List.of("AA1"),
                        Roles.ANALYST,
                        "codex",
                        "model",
                        null,
                        "UNATTENDED",
                        "Analyze.",
                        List.of(),
                        "",
                        null,
                        "analysis.json",
                        List.of(),
                        java.util.Map.of());

        final tools.jackson.databind.JsonNode order = served(Map.of(), stage).getFirst();

        final Set<String> members = new java.util.TreeSet<>();
        members.addAll(order.propertyNames());
        assertThat(members)
                .as("Start's members from the role, and no other")
                .containsExactlyInAnyOrder(
                        "offer",
                        "repository",
                        "repositoryKey",
                        "issues",
                        "kind",
                        "role",
                        "agent",
                        "model",
                        "mode",
                        "prompt",
                        "result",
                        "screenGiven",
                        "readOnly",
                        "rights",
                        "readLanded",
                        "projectServices");
        assertThat(
                        List.of(
                                order.get("kind").asText(),
                                order.get("rights").toString(),
                                order.get("readLanded").toString(),
                                order.get("projectServices").asBoolean(),
                                order.get("readOnly").asBoolean()))
                .containsExactly("work", "[\"report\"]", "[]", true, true);
    }

    // Harm: the window hands Start readOnly beside allRepositories, and Porelo refuses every task
    // of a role that reads every repository.
    @Test
    void aTaskOverEveryRepositoryIsServedWithoutReadOnly() throws Exception {
        final org.fuin.porelo.planner.core.Role overseer =
                new org.fuin.porelo.planner.core.Role(
                        "overseer",
                        org.fuin.porelo.planner.core.Role.End.HANDS_BACK_RESULT,
                        org.fuin.porelo.planner.core.Role.Workspace.ALL_REPOSITORIES,
                        false,
                        true,
                        List.of(org.fuin.porelo.planner.core.Role.Right.REPORT));
        final org.fuin.porelo.planner.core.WorkOrder.Task task =
                new org.fuin.porelo.planner.core.WorkOrder.Task(
                        "repo",
                        List.of("PR1"),
                        overseer,
                        "codex",
                        "model",
                        null,
                        "UNATTENDED",
                        "Analyze.",
                        List.of(),
                        "",
                        null,
                        "analysis.json",
                        List.of(),
                        java.util.Map.of());

        final tools.jackson.databind.JsonNode order = served(Map.of(), task).getFirst();

        assertThat(order.propertyNames())
                .as("Start's one member for the workspace")
                .contains("allRepositories")
                .doesNotContain("readOnly", "noGate");
        assertThat(order.get("allRepositories").asBoolean()).as("named as true").isTrue();
    }

    // Harm: a role holding no right is started with Porelo's default rights, an account to write
    // as reaches Start, which refuses one everywhere, or a task at another task's work starts at
    // its own.
    @Test
    void rightsAreAlwaysNamedNoAccountToWriteAsAndAnotherTasksWorkOnlyAtItsPlace()
            throws Exception {
        final org.fuin.porelo.planner.core.Role holdsNothing =
                new org.fuin.porelo.planner.core.Role(
                        "watcher",
                        org.fuin.porelo.planner.core.Role.End.REPORTS_FINDINGS,
                        org.fuin.porelo.planner.core.Role.Workspace.NONE,
                        false,
                        false,
                        List.of());
        final org.fuin.porelo.planner.core.WorkOrder.Task author = task(Roles.AUTHOR, "AGENT");

        final List<tools.jackson.databind.JsonNode> orders =
                served(
                        Map.of(
                                "AA1",
                                org.fuin.porelo.planner.core.IssuePlace.atGate(
                                        "alpha-author-aa1",
                                        "00000000-0000-0000-0000-000000000009")),
                        task(holdsNothing, "UNATTENDED"),
                        author.again(
                                org.fuin.porelo.planner.core.RunPlace.gate(
                                        null, "alpha-author-aa1")),
                        author.again(org.fuin.porelo.planner.core.RunPlace.own()),
                        Roles.as(author, Roles.REVIEWER, PULL_REQUEST),
                        author.again(null));

        assertThat(orders.getFirst().get("rights").toString())
                .as("a role holding no right")
                .isEqualTo("[]");
        assertThat(orders.getFirst().path("noGate").asBoolean()).as("and no workspace").isTrue();
        assertThat(orders)
                .as("no writeAs, the task run again and a name of the window's own, by place")
                .extracting(
                        order -> order.path("writeAs").asText("absent"),
                        order -> order.path("task").asText("absent"),
                        order -> order.path("ownTask").asText("absent"))
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("absent", "absent", "absent"),
                        org.assertj.core.groups.Tuple.tuple("absent", "alpha-author-aa1", "absent"),
                        org.assertj.core.groups.Tuple.tuple("absent", "alpha-author-aa1", "absent"),
                        org.assertj.core.groups.Tuple.tuple("absent", "absent", "true"),
                        org.assertj.core.groups.Tuple.tuple("absent", "absent", "true"));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> served(Map.of(), Roles.as(author, Roles.REVIEWER, null)))
                .as("another task's work at no place is never served")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("o-0");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                served(
                                        Map.of(),
                                        author.again(org.fuin.porelo.planner.core.RunPlace.own())))
                .as("a rework at its own pull request whose kept place is unknown")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("o-0");
    }

    // Harm: the window opens its terminal on a reading, on two tasks, or on one the person does
    // not work with.
    @Test
    void theTerminalOpensOnTheFirstAgentTaskThatPushesWorkAlone() throws Exception {
        final List<tools.jackson.databind.JsonNode> orders =
                served(
                        Map.of(),
                        Roles.as(task(Roles.AUTHOR, "AGENT"), Roles.REVIEWER, PULL_REQUEST),
                        task(Roles.AUTHOR, "UNATTENDED"),
                        task(Roles.AUTHOR, "AGENT"),
                        task(Roles.AUTHOR, "AGENT"));

        assertThat(orders)
                .extracting(order -> order.path("opensTerminal").asText("absent"))
                .containsExactly("absent", "absent", "true", "absent");
        assertThat(
                        served(
                                        Map.of(),
                                        task(Roles.READER, "AGENT"),
                                        task(Roles.AUTHOR, "UNATTENDED"))
                                .stream()
                                .filter(order -> order.has("opensTerminal"))
                                .count())
                .as("none where none qualifies")
                .isZero();
        assertThat(
                        WorkAnswers.assistant(
                                        "o-1",
                                        new org.fuin.porelo.planner.core.BoardAssistant(
                                                "codex", "model", null, "Help.", ""))
                                .opensTerminal())
                .as("the assistant's task")
                .isTrue();
    }

    @Test
    void aStorysPriorityCorrectionOffersNoChoiceBelowItsOpenIssues() {
        // Harm: a window offering a priority the planner then refuses, or one that leaves the
        // story below its open issue.
        final org.fuin.porelo.planner.store.Correction all =
                new org.fuin.porelo.planner.store.Correction(
                        "Priority", org.fuin.porelo.planner.store.Story.PRIORITIES);
        final List<org.fuin.porelo.planner.store.Warning> warnings =
                List.of(org.fuin.porelo.planner.store.Warning.noPriority().offering(all));

        assertThat(BoardViews.warnings(warnings, "High").getFirst().correction().choices())
                .containsExactly("Highest", "High");
        assertThat(BoardViews.warnings(warnings, null).getFirst().correction().choices())
                .containsExactlyElementsOf(org.fuin.porelo.planner.store.Story.PRIORITIES);
    }

    // Harm: the window asks a model for an agent Porelo refuses every model for, so no start
    // passes.
    @Test
    void theProposalNamesTheAgentsThatTakeNoModelSorted() {
        final org.fuin.porelo.planner.core.WorkProposal proposal =
                new org.fuin.porelo.planner.core.WorkProposal(
                        List.of("AGENT"),
                        List.of(),
                        "START",
                        "",
                        1,
                        List.of(),
                        new Revision("r1"),
                        List.of());
        assertThat(
                        WorkAnswers.proposal(
                                        new org.fuin.porelo.planner.core.WorkRun.Proposed(
                                                proposal,
                                                org.fuin.porelo.planner.core.porelo
                                                        .ReleaseRepositories.NONE,
                                                null),
                                        Map.of(),
                                        java.util.Set.of("stub", "codex"),
                                        RepositoryKeys.SAME)
                                .noModel())
                .as("the agents Porelo lists without a model flag, by name")
                .containsExactly("codex", "stub");
        assertThat(
                        WorkAnswers.proposal(
                                        new org.fuin.porelo.planner.core.WorkRun.Proposed(
                                                proposal,
                                                org.fuin.porelo.planner.core.porelo
                                                        .ReleaseRepositories.NONE,
                                                null),
                                        Map.of(),
                                        java.util.Set.of(),
                                        RepositoryKeys.SAME)
                                .noModel())
                .as("none where Porelo could not list its agents")
                .isEmpty();
    }

    // Harm: the work rules of every project with a deputy's role answer as a fault of the planner.
    @Test
    void aRoleThatMayDecideIsAnsweredWithThatWord() {
        final org.fuin.porelo.planner.core.Role deputy =
                new org.fuin.porelo.planner.core.Role(
                        "deputy",
                        org.fuin.porelo.planner.core.Role.End.HANDS_BACK_RESULT,
                        org.fuin.porelo.planner.core.Role.Workspace.NONE,
                        false,
                        true,
                        List.of(
                                org.fuin.porelo.planner.core.Role.Right.REPORT,
                                org.fuin.porelo.planner.core.Role.Right.DECIDE));

        assertThat(WorkAnswers.role(deputy).rights())
                .extracting(right -> right == null ? null : right.text())
                .containsExactly("report", "decide");
    }
}
