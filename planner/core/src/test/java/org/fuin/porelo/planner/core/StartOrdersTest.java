package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** The work proposal and the start orders. */
class StartOrdersTest extends WorkRunSupport {

    @Test
    void aStartIsProposedByTheWorkRulesTheBoardsOwnReadFound() {
        // Harm: the person narrows a role or takes a rule away, and the next start still works by
        // the rules of before.
        final Fixture f = twoFree();
        final Map<String, WorkRule> edited = new java.util.LinkedHashMap<>(f.store.work.rules());
        edited.remove("Building");
        f.store.looks = () -> f.store.work = new Work(edited, f.store.work.faults());

        assertThatThrownBy(() -> f.run.propose("ST1", "Building"))
                .as("the rule is gone with the board's read")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aStartLeavingOutAWaitingIssueThatWouldBringInAnIssueFurtherOnIsRefused() {
        // Harm: leaving the waiting issue out starts an issue that stands further on, which the
        // person was never offered.
        final Fixture f = twoFree();
        final WorkRule building = NextStepTest.rule("Building");
        final Board two = f.store.current;
        final Workflow flow = two.workflow();
        final List<String> states = new java.util.ArrayList<>(flow.states());
        states.add(states.indexOf("Backlog") + 1, "Ready");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                List.of("Backlog", "Ready"),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Roles.forRule(building.blocked(), null)));
        f.store.current =
                moved(
                        new Board(
                                two.revision(),
                                new Workflow(states, flow.phases(), flow.closed(), flow.measured())
                                        .marked(flow.working(), flow.review()),
                                two.stories(),
                                two.issues(),
                                two.repositories()),
                        "AA1",
                        "Ready");
        assertThat(
                        WorkProposal.propose(f.store.board(), f.store.work, "ST1", "Building")
                                .repositories())
                .as("AA2 alone offered, AA1 standing further on")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("AA2");
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));

        assertThatThrownBy(f::order)
                .as("refused with the waiting words")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA2 waits on other-org/elsewhere#7");
        assertThat(f.run.work("ST1")).as("no run recorded, AA1 not started").isNull();
    }

    @Test
    void aStartLeavingOutAWaitingIssueThatRaisedTheRiskIsRefusedRatherThanChangingTheAgent() {
        // Harm: the agent the person chose for the risk the waiting issue raised is refused with
        // words about the agent, or silently swapped for one of the lighter risk.
        final Fixture f = twoFree();
        final WorkRule building = NextStepTest.rule("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Map.of(
                                        Risk.HARM,
                                        new WorkRule.ForRisk(Map.of("claude", "careful"), "max")),
                                null,
                                Roles.forRule(building.blocked(), null)));
        f.store.current =
                changed(f.store.current, "AA2", i -> i.withWorkerAndRisk(i.worker(), Risk.HARM));
        final Board board = f.store.board();
        final WorkProposal seen = WorkProposal.propose(board, f.store.work, "ST1", "Building");
        assertThat(seen.repositories())
                .as("the main agent offered for AA2's risk alone")
                .extracting(r -> r.main().agent())
                .containsExactly("claude");
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));

        assertThatThrownBy(
                        () ->
                                f.run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(board),
                                                seen.repositories(),
                                                "",
                                                1,
                                                null),
                                        Start.NONE))
                .as("refused with the waiting words")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA2 waits on other-org/elsewhere#7")
                .hasMessageNotContaining("Choose");
        assertThat(f.run.work("ST1")).as("no run recorded").isNull();
    }

    @Test
    void aStartNamingAnIssueThatWaitsIsRefusedNamingIt() {
        // Harm: a person who named the issues gets work on fewer than named, silently.
        final Fixture f = twoFree();
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));

        assertThatThrownBy(
                        () ->
                                f.run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                1,
                                                null,
                                                List.of("AA1", "AA2"),
                                                null),
                                        Start.NONE))
                .as("the start")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA2 waits on other-org/elsewhere#7");
        assertThat(f.run.work("ST1")).as("no run recorded").isNull();
    }

    @Test
    void aPersonsIssueInAWorkingStateWithoutARunDoesNotHoldBackTheStorysWork() {
        // A person's issue in Implementing would otherwise read as lost work and block the agents.
        final Fixture f = new Fixture();
        f.store.current = ManualIssues.of(withSecondIssue(f.store.board(), "Building"), "BB1");

        final WorkProposal proposal = f.run.propose("ST1", "Building");

        assertThat(proposal.repositories())
                .as("the agent's issue gets its task")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("AA1");
        assertThat(proposal.manual()).as("the person's issue is named").containsExactly("BB1");
    }

    @Test
    void aStartPassesOverNoChangedPlace() {
        // Harm: a new start passes over an issue whose work waits at another place, and its
        // author pushes work beside the push that waits there.
        final Fixture f = new Fixture();
        waiting(f);
        final Run run = f.run.work("ST1");
        assertThat(
                        catchThrowable(
                                () ->
                                        f.order(
                                                new Start(
                                                        run.id(),
                                                        f.passOver(
                                                                run,
                                                                "AA1",
                                                                WorkRun.PLACE_CHANGED)))))
                .as("a start naming a changed place")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        e -> assertThat(e.name()).as("its name").isEqualTo("InvalidSettings"));
    }

    @Test
    void aTaskOrderedWithARoleAndAPlaceKeepsThemAsItsStageGivesItItsFiles() {
        // Harm: Start runs an author at its own push where the planner asked for a run at another
        // place, because the copy that hands a stage's task its files dropped them.
        final Fixture f = new Fixture();
        final RunPlace place = RunPlace.gate(null, "cart");
        final WorkOrder.Task task = f.order().tasks().getFirst().task().again(place);
        final Board board = f.store.board();
        final WorkRule plain = f.store.work.rules().get("Building");
        final WorkRule readiness =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Check {story}: {issues}; {tasks}",
                        Map.of("codex", "model"),
                        Map.of(),
                        WorkRule.Result.READINESS,
                        Roles.forRule(null, WorkRule.Result.READINESS));
        for (final WorkRule rule : List.of(plain, readiness)) {
            final WorkOrder.Task staged = StageOrder.staged(board, rule, "Building", task);
            assertThat(List.of(staged.again(), staged.place()))
                    .as("the role and place handed on, result file " + staged.result())
                    .containsExactly(true, place);
        }
    }

    @Test
    void anOrderedTaskIsOfferedWithItsRisksEffort() {
        // An effort dropped where the run saves the person's order would start work that can do
        // harm without the care the rule names.
        final Fixture f = new Fixture();
        final WorkRule building = NextStepTest.rule("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                building.done(),
                                building.then(),
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Map.of(
                                        Risk.HARM,
                                        new WorkRule.ForRisk(Map.of("codex", "careful"), "max")),
                                null,
                                Roles.forRule(building.blocked(), null)));
        f.store.current = NextStepTest.risked(f.store.board(), Risk.HARM);
        final WorkOrder.Task task = f.order().tasks().getFirst().task();
        assertThat(List.of(task.issues().getFirst(), task.model()))
                .as("the offered task of a harm issue takes harm's model")
                .containsExactly("AA1", "careful");
        assertThat(task.effort()).as("and keeps harm's effort").isEqualTo("max");
    }

    @Test
    void aRunsSaveReachesTheQueueAsOneTheRunSettles() {
        // Harm: a run's save kept in the outbox as a window's, so the owner account resends a
        // halted run's save behind its halt, or a refused task end around its run, which then never
        // clears the refusal, and the outbox never drops the group once the end is saved again.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        keptEnd(f, offer);

        assertThat(f.queue.groups).as("the run's saves").isNotEmpty();
        assertThat(f.queue.groups)
                .as("each settled by its run")
                .extracting(CommandGroup::settles)
                .containsOnly(true);
    }

    @Test
    void aRunSaveIsOneGroupNamedByItsMarkAndJudgedOnTheVersionsItRead() throws Exception {
        // Harm: a save written over items changed since its judgment, and a mark the repair and
        // the settling cannot tie to its save.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        final Basis judged = Basis.of(f.store.board());
        final CountDownLatch[] held = f.queue.holdNext();
        final CompletableFuture<Void> starting = heldStart(f, offer, held);
        try {
            final CommandGroup group = f.queue.groups.getLast();
            assertThat(f.run.work("ST1").pending().id())
                    .as("the pending mark names the group")
                    .isEqualTo(group.id());
            assertThat(group.commands())
                    .as("each command carries the versions the start was judged on")
                    .isNotEmpty()
                    .allSatisfy(command -> assertThat(command.basis()).isEqualTo(judged));
            assertThat(group.commands().getFirst().recheck().from())
                    .as("the read set is checked before anything is written")
                    .contains("ST1");
        } finally {
            held[1].countDown();
        }
        starting.get(5, TimeUnit.SECONDS);
    }

    @Test
    void aGoneStorysRunWhoseSaveIsInFlightIsKept() {
        // Harm: a run dropped from the record while its save is at GitHub, so the save's outcome
        // finds no run to settle.
        final Fixture f = new Fixture();
        f.order();
        final Run gone = otherStory(f.run.work("ST1"), "ST9", pendingMark());
        final Snapshot record = withRun(f.record.value, gone);

        assertThat(RunSaves.without(record, RunSaves.goneRuns(record, f.store.board())).runs())
                .as("the run of a story no longer shown, its save in flight")
                .containsEntry("ST9", gone);
    }

    @Test
    void aStoryWithASubIssueStartsOneTaskThatOwnsBoth() {
        // Harm: two tasks work one issue and its sub-issue beside each other in one repository.
        final Fixture f = new Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");

        f.order();

        assertThat(f.run.work("ST1").offers())
                .as("one offer, the leading one")
                .singleElement()
                .satisfies(
                        offer -> {
                            assertThat(offer.binding().issues())
                                    .as("it owns the issue and its sub-issue")
                                    .containsExactly("AA1", "AA1.1");
                            assertThat(offer.binding().lead()).as("it leads").isTrue();
                        });
    }

    @Test
    void aReadingStartedByHandWithAChangedEffortStartsEachReaderWithIt() {
        // A person's effort replaced by the rule's on the way to the readers it starts.
        final Fixture f = readInReview();
        final WorkProposal proposal = f.run.propose("ST1", "Reading", List.of("AA1"));
        final List<WorkProposal.Repository> chosen =
                proposal.repositories().stream()
                        .map(
                                repository -> {
                                    final WorkProposal.Main main = repository.main();
                                    return new WorkProposal.Repository(
                                            repository.repository(),
                                            repository.issues(),
                                            new WorkProposal.Main(
                                                    main.name(),
                                                    main.role(),
                                                    main.agent(),
                                                    main.model(),
                                                    main.brief(),
                                                    "low",
                                                    main.basis()));
                                })
                        .toList();
        final var order =
                f.run.order(
                        "ST1",
                        "Reading",
                        new WorkOrder.Decision(
                                "AGENT",
                                Basis.of(f.store.board()),
                                chosen,
                                "",
                                null,
                                null,
                                List.of("AA1"),
                                null));
        assertThat(order.tasks())
                .as("every reader starts with the effort the person chose, and used it")
                .extracting(o -> o.task().effort(), o -> o.task().used())
                .containsOnly(org.assertj.core.groups.Tuple.tuple("low", "low"));
    }

    @Test
    void aStartPassingOverASaveRefusalReplacesTheHaltedRunInOneWrite() {
        // A halted run nothing but a stop could start again leaves the row without its answer.
        final Fixture f = new Fixture();
        final Run halted = f.halted();
        final int writes = f.record.writes;

        final Order order = f.order(new Start(null, f.passOver(halted, "AA1", "SAVE_REFUSED")));

        final Run now = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(order.tasks()).as("the new run offers its tasks").isNotEmpty();
        assertThat(now.id())
                .as("a new run stands in place of the halted one")
                .isNotEqualTo(halted.id());
        assertThat(now.halted()).as("the new run is not halted").isFalse();
        assertThat(f.record.writes - writes)
                .as("the halted run is replaced in one write under the lock")
                .isEqualTo(1);
    }

    @Test
    void aHaltedRunTakesNoStartPassingOverAnotherReason() {
        // A Start over a refused save nobody looked at would launch an agent past it.
        final Fixture f = new Fixture();
        final Run halted = f.halted();

        assertThatThrownBy(() -> f.order(new Start(null, f.passOver(halted, "AA1", "STOPPED"))))
                .as("a reason that is not the issue's is a conflict")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThat(f.run.work("ST1").id()).as("the halted run stands").isEqualTo(halted.id());
    }

    @Test
    void aStartPassingOverAFailedBuildStartsTheRunAgain() {
        // Harm: a builder that ran out of time leaves its row with no way on but a move by hand.
        final Fixture f = new Fixture();
        final Run failed = failedBuild(f, 0);

        assertThat(f.run.propose("ST1", "Building", List.of("AA1")).repositories())
                .as("the row's Start is proposed for the raised issue where it stands")
                .isNotEmpty();
        final Order order = again(f, f.passOver(failed, "AA1", "FAILED"));

        final Run now = java.util.Objects.requireNonNull(f.run.work("ST1"));
        assertThat(now.id()).as("a new run stands").isNotEqualTo(failed.id());
        assertThat(order.tasks())
                .as("the new run offers a builder for the issue the failed task covered")
                .extracting(o -> o.task().issues())
                .containsExactly(List.of("AA1"));
        assertThat(now.issues().get("AA1").needsYou())
                .as("the new run no longer raises the issue")
                .isFalse();
    }

    @Test
    void aRepeatedStartIsRefusedWhileOffersAreUnstartedUnlessItNamesTheirRun() {
        // A replayed Start would get a second set of offers to launch beside the first.
        final Fixture f = new Fixture();
        f.order();
        final String first = f.run.work("ST1").id();

        assertThatThrownBy(f::order)
                .as("a Start naming no run is refused while offers wait")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThatThrownBy(() -> f.order(new Start(java.util.UUID.randomUUID().toString(), null)))
                .as("a Start naming another run is refused")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThat(f.run.work("ST1").id()).as("the first run stands").isEqualTo(first);
        assertThat(f.order(new Start(first, null)).tasks())
                .as("a Start naming the run standing replaces its offers")
                .isNotEmpty();
    }

    @Test
    void aStartReplacingAnotherRunIsAConflictOverAHaltedRun() {
        // The window reads a run that changed as a conflict and reloads, never as a refused move.
        final Fixture f = new Fixture();
        final Run halted = f.halted();

        assertThatThrownBy(() -> f.order(new Start(java.util.UUID.randomUUID().toString(), null)))
                .as("another run's id is a conflict before the halt is judged")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThat(f.run.work("ST1").id()).as("the halted run stands").isEqualTo(halted.id());
    }

    @Test
    void aStoryReadingItsWorkingStateIsStartedThereAgainOnTheIssueThatBecameFree() {
        // Harm: a story whose blocked issue became free while another of its issues is built
        // cannot be started into its working state again, so the freed issue waits for a person
        // to start it on its own.
        final Fixture f = heldBack();
        f.order();
        final Run first = f.run.work("ST1");
        assertThat(first.heldBack()).as("the blocked issue is held back").containsExactly("AA2");
        // Another issue of the story is being built meanwhile.
        f.store.current =
                withIssue(
                        f.store.current,
                        new Issue(
                                "AA3",
                                "alpha",
                                "Third",
                                "Building",
                                null,
                                List.of(),
                                null,
                                null,
                                "**What must be true.** Third."));
        f.store.current = storyIn(moved(f.store.current, "AA1", "Review"), "Building");

        final Order again = f.order(new Start(first.id(), null));

        assertThat(again.tasks())
                .as("the Start into the story's own working state offers the freed issue alone")
                .isNotEmpty()
                .allSatisfy(o -> assertThat(o.task().issues()).containsExactly("AA2"));
        final Run second = f.run.work("ST1");
        assertThat(second.id()).as("the Start replaces the story's run").isNotEqualTo(first.id());
        assertThat(f.store.current.issue("AA3").orElseThrow().state())
                .as("the issue being built is left alone")
                .isEqualTo("Building");
    }

    @Test
    void aStartByHandNamesTheIssuesDoneBlockerInItsOrder() {
        // Harm: the issue's text says to wait for its blocker, and the agent does.
        final Fixture f = heldBack();
        f.store.current = moved(f.store.current, "AA1", "Review");

        final Order order = f.order();

        assertThat(order.tasks())
                .singleElement()
                .satisfies(
                        o ->
                                assertThat(o.task().prompt())
                                        .contains(
                                                "- AA1, a blocker of AA2, is done: it stands in"
                                                        + " Review.\n")
                                        .doesNotContain("First"));
    }

    @Test
    void aProposalOfOneIssueNamesNoIssueWhileTheRunItReplacesHoldsAnotherBack() {
        // Harm: the person releases one issue where the Start keeps another of the story held
        // back for later, so the release names too little.
        final Fixture f = heldBack();
        f.order();
        assertThat(f.run.work("ST1").heldBack())
                .as("the blocked issue is held back")
                .containsExactly("AA2");

        assertThat(f.run.proposed("ST1", "Building", List.of("AA1")).issue())
                .as("the work is the story's, not the one issue's")
                .isNull();
    }

    @Test
    void aStageStartedOnAWorkflowWithoutABacklogStateHoldsNothingBack() {
        // Harm: a stage holds back an issue a blocker holds and later starts it unasked.
        final Fixture f = heldBack();
        final WorkRule building = NextStepTest.rule("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                "Backlog",
                                null,
                                null,
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Map.of(),
                                WorkRule.Result.READINESS,
                                Roles.forRule(null, WorkRule.Result.READINESS)));
        f.store.current = unmeasured(f.store.current);
        f.order();
        assertThat(f.run.work("ST1").heldBack()).as("nothing held back by a stage").isEmpty();
    }

    /** A story read clean and standing in Review, whose Reworking rule also takes from Review. */
    private static Fixture reviewedForRework() {
        final Fixture f = readInReview();
        final WorkRule reworking = NextStepTest.rule("Reworking");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Reworking",
                        new WorkRule(
                                List.of("Reading", "Review"),
                                reworking.done(),
                                reworking.then(),
                                reworking.blocked(),
                                reworking.per(),
                                reworking.modes(),
                                reworking.order(),
                                reworking.models(),
                                reworking.role()));
        return f;
    }

    private static WorkOrder.Decision rework(final Fixture f, final String findings) {
        return new WorkOrder.Decision(
                "AGENT", Basis.of(f.store.board()), null, "", null, null, null, findings);
    }

    @Test
    void aReworkFromReviewWithoutFindingsIsRefused() {
        // Harm: a rework of reviewed work starts with nothing to fix.
        final Fixture f = reviewedForRework();
        for (final String findings : new String[] {null, "", "  \n "}) {
            assertThatThrownBy(() -> f.run.order("ST1", "Reworking", rework(f, findings)))
                    .as("a rework from Review needs the person's findings: " + findings)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refused -> {
                                assertThat(refused.name()).isEqualTo("ReworkNeedsFindings");
                                assertThat(refused.parameters()).containsEntry("issue", "AA1");
                            });
        }
        assertThat(f.run.work("ST1").offers())
                .as("nothing is offered")
                .noneMatch(o -> o.status().equals("OFFERED"));
    }

    @Test
    void aReworkFromReviewCarriesTheFindingsAndLeadsToReviewThenReading() {
        // Harm: the rework task never sees what the person found, or skips the reading after it.
        final Fixture f = reviewedForRework();
        final Offered rework =
                f.run.order("ST1", "Reworking", rework(f, "The total is off by one."))
                        .tasks()
                        .getFirst();
        assertThat(rework.task().prompt())
                .as("the order carries the findings, fenced as the person's words")
                .contains("Reading and operator words:\n```\nThe total is off by one.\n```");
        f.start(rework);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the started rework moves the issue to Reworking")
                .isEqualTo("Reworking");
        final var reworked =
                f.run.report(
                        "task",
                        new org.fuin.porelo.planner.core.work.Report(
                                rework.offer(),
                                org.fuin.porelo.planner.core.work.Event.ENDED,
                                "box",
                                "workstation",
                                ended("Reworked")));
        assertThat(reworked.tasks())
                .as("a reading follows the rework")
                .singleElement()
                .satisfies(o -> assertThat(o.task().role().readLanded()).isTrue());
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the rework's done state leads on to the reading its rule names")
                .isEqualTo("Reading");
    }

    @Test
    void findingsOnAStartThatIsNoReworkFromOutsideItsReadingAreRefusedBeforeAnythingIsWritten() {
        // Harm: words the person wrote as findings silently dropped by a start that takes none.
        final Fixture f = new Fixture();
        assertThatThrownBy(
                        () ->
                                f.run.reworkedFromOutside(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                1,
                                                null,
                                                null,
                                                "Fix it."),
                                        Start.NONE))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
    }

    @Test
    void theIssuesWhoseFindingsAreWrittenAreThoseTheOrderWouldReworkFromOutsideItsReading() {
        // Harm: the person's findings written on issues no task of the start works on.
        final Fixture f = reviewedForRework();
        final var before = f.run.work("ST1").offers();
        assertThat(
                        f.run.reworkedFromOutside(
                                "ST1", "Reworking", rework(f, "Off by one."), Start.NONE))
                .containsExactly("AA1");
        assertThat(f.run.work("ST1").offers()).as("judging offers nothing").isEqualTo(before);
    }

    @Test
    void findingsAnOrderNoLongerTakesUnderItsLockAreRefusedAsTheBoardChanged() {
        // Harm: a board moved after the findings were written refused as a malformed request,
        // which the window cannot answer by reading the board again.
        final Fixture f = new Fixture();
        assertThatThrownBy(
                        () ->
                                f.run.order(
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(f.store.board()),
                                                null,
                                                "",
                                                1,
                                                null,
                                                null,
                                                "Fix it.")))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.store.StoreException.Changed.class,
                        changed -> assertThat(changed.ids()).contains("AA1"));
    }

    @Test
    void thePersonsFindingsBecomeOneBulletALineAsAReadingsDo() {
        // Harm: the person's findings and a reading's stand in two forms in the same section.
        assertThat(WorkOrder.findingsSection(" Off by one.\n\n- No hint shown.\n* Wrong order \n"))
                .isEqualTo("- Off by one.\n- No hint shown.\n- Wrong order\n");
    }

    @Test
    void aStartAsksTheTrackerOfItsWaitsWithTheRecordFree() {
        // Harm: one slow answer of the tracker stops every save of the project's work record.
        final Fixture f = twoFree();
        final List<Boolean> held = new java.util.ArrayList<>();
        f.store.onWaits = issues -> held.add(f.record.held);

        f.order();

        assertThat(held).as("the record held at each ask").isNotEmpty().containsOnly(false);
    }

    /** Two issues of the story, each held by a blocker of its own outside the story. */
    private static Fixture eachBlocked() {
        final Fixture f = twoFree();
        final org.fuin.porelo.planner.store.Board board = f.store.current;
        final List<org.fuin.porelo.planner.store.Issue> issues = new java.util.ArrayList<>();
        issues.add(blocked(board.issue("AA1").orElseThrow(), List.of("ZZ1")));
        issues.add(blocked(board.issue("AA2").orElseThrow(), List.of("ZZ2")));
        for (final String blocker : List.of("ZZ1", "ZZ2")) {
            issues.add(
                    new org.fuin.porelo.planner.store.Issue(
                            blocker, "alpha", "Other", "Backlog", null, List.of(), null, null, ""));
        }
        f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        issues,
                        board.repositories());
        return f;
    }

    private static org.fuin.porelo.planner.store.Issue blocked(
            final org.fuin.porelo.planner.store.Issue issue, final List<String> by) {
        return new org.fuin.porelo.planner.store.Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                by,
                issue.parent(),
                issue.link(),
                issue.text());
    }

    @Test
    void anIssueOfferedOnlySinceTheTrackerWasAskedIsAskedForBeforeItIsOffered() {
        // Harm: work starts on an issue whose blocker outside the project opened again, as the
        // board's older copy of it says done.
        final Fixture f = eachBlocked();
        f.store.current = moved(f.store.current, "ZZ1", "Review");
        f.store.waitsNow = Map.of("AA2", List.of(waitOn(false)));
        final List<List<String>> asked = new java.util.ArrayList<>();
        f.store.onWaits =
                issues -> {
                    asked.add(List.copyOf(issues));
                    f.store.current = moved(f.store.current, "ZZ2", "Review");
                };

        final Order order = f.order();

        assertThat(asked)
                .as("asked again with the issue offered since")
                .containsExactly(List.of("AA1"), List.of("AA1", "AA2"));
        assertThat(order.tasks())
                .as("the waiting issue is not offered")
                .flatExtracting(o -> o.task().issues())
                .containsExactly("AA1");
        assertThat(java.util.Objects.requireNonNull(f.run.work("ST1")).heldBack())
                .as("it is held back until it is free")
                .containsExactly("AA2");
    }

    @Test
    void aStartWhoseIssuesChangeAtEveryAskOfTheTrackerIsRefusedAndRecordsNothing() {
        // Harm: a board that moves all the time keeps a start asking the tracker without an end.
        final Fixture f = eachBlocked();
        f.store.current = moved(f.store.current, "ZZ1", "Review");
        final java.util.concurrent.atomic.AtomicInteger asks =
                new java.util.concurrent.atomic.AtomicInteger();
        f.store.onWaits =
                issues -> {
                    if (asks.incrementAndGet() > 20) {
                        throw new AssertionError("asked without an end");
                    }
                    final boolean first = issues.contains("AA1");
                    f.store.current = moved(f.store.current, "ZZ1", first ? "Backlog" : "Review");
                    f.store.current = moved(f.store.current, "ZZ2", first ? "Review" : "Backlog");
                };

        assertThatThrownBy(f::order)
                .as("the start")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));
        assertThat(f.run.work("ST1")).as("no run recorded").isNull();
    }

    @Test
    void anOfferKeepsTheVersionsOfItsStoryItsIssuesAndTheirBlockersThroughItsChanges() {
        // Harm: an offer that lost what it was judged on starts on a story that changed since.
        final Fixture f = eachBlocked();
        f.store.current = moved(f.store.current, "ZZ1", "Review");
        final Board board = f.store.current;

        f.order();

        final org.fuin.porelo.planner.core.work.Offer offer =
                java.util.Objects.requireNonNull(f.run.work("ST1")).offers().getFirst();
        final Map<String, String> judged =
                Map.of(
                        "ST1", board.story("ST1").orElseThrow().version().value(),
                        "AA1", board.issue("AA1").orElseThrow().version().value(),
                        "ZZ1", board.issue("ZZ1").orElseThrow().version().value());
        assertThat(offer.judged()).as("as judged").isEqualTo(judged);
        assertThat(RunSaves.withStatus(offer, "OFFERED").judged())
                .as("kept by a change of the offer")
                .isEqualTo(judged);
    }

    @Test
    void twoStartsAtOnceMakeOneRun() {
        // Harm: two windows start one story at once and two runs, or two agents, work its issues.
        final Fixture f = twoFree();
        final List<Order> other = new java.util.ArrayList<>();
        f.store.onWaits =
                issues -> {
                    f.store.onWaits = again -> {};
                    other.add(f.order());
                };

        assertThatThrownBy(f::order)
                .as("the start overtaken while it asked the tracker")
                .satisfies(e -> assertThat(conflictOf(e)).as("named").isEqualTo("RunChanged"));

        assertThat(
                        java.util.Objects.requireNonNull(f.run.work("ST1")).offers().stream()
                                .map(o -> o.id())
                                .toList())
                .as("the run of the start that came first stands alone")
                .containsExactlyElementsOf(
                        other.getFirst().tasks().stream().map(Offered::offer).toList());
    }
}
