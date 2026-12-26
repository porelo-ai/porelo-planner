package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class WorkOrderTest {

    @Test
    void acceptingDefaultsOnlyReturnsTasksAndLeavesTheBoardAndRevisionAlone() {
        // Preparing work must neither move a story nor create a run without the window.
        final Board board = WorkProposalTest.board();
        final Board before =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues(),
                        board.repositories());
        final WorkOrder order =
                WorkOrder.accept(
                        board,
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(board, null, null, null, null));
        assertThat(order.tasks())
                .as("two mains and one open builder")
                .extracting(Roles::duty)
                .containsExactly("MAIN", "BUILDER", "MAIN");
        assertThat(order.tasks().getFirst().issues())
                .as("main owns only its repository")
                .containsExactly("AA1", "AA1.1");
        assertThat(order.tasks().get(1).issues())
                .as("builder owns only its sub-issue")
                .containsExactly("AA1.1");
        assertThat(order.tasks().getFirst().prompt())
                .as("the main's expanded order and successful destination")
                .contains("ST1", "AA1", "alpha/AA1.1/helper", "Review")
                .doesNotContain("BB1", "SECRET DESCRIPTION", "Private notes");
        assertThat(order.tasks().get(1).prompt())
                .as("sub-issue expansion has no siblings or helper tasks")
                .contains("Keep the data.")
                .doesNotContain("BB1", "alpha/AA1.1/helper");
        assertThat(order.tasks())
                .as("selected default mode and model")
                .allSatisfy(
                        task -> {
                            assertThat(task.mode())
                                    .as("mode of the window's selection")
                                    .isEqualTo("AGENT");
                            assertThat(task.agent()).as("ordered default agent").isEqualTo("zeta");
                            assertThat(task.model()).as("ordered default model").isEqualTo("large");
                        });
        assertThat(board).as("acceptance preserves every board field").isEqualTo(before);
        assertThat(order.revision())
                .as("the order uses the original revision")
                .isEqualTo(before.revision());
    }

    // Prevents a stage over an outdated issue copy and a stage task that pushes beside its
    // result.
    @Test
    void aStageIsGivenEachIssuesTextAndAskedForItsResultAlone() {
        final WorkOrder order =
                WorkOrder.accept(
                        WorkProposalTest.board(),
                        readiness(WorkProposalTest.rules(WorkRule.Per.REPOSITORY)),
                        "ST1",
                        "Building",
                        decision(WorkProposalTest.board(), null, null, null, null));
        final WorkOrder.Task main = order.tasks().getFirst();
        assertThat(main.result()).as("the stage's result file").isEqualTo("readiness.json");
        assertThat(main.given())
                .as(
                        "the issue it owns, whole, with its fields, as the board holds it; its builder owns AA1.1")
                .containsExactly(
                        new WorkOrder.Given(
                                "AA1.md",
                                "The board's fields of AA1, beside its text below:\n"
                                        + "- Size: none\n"
                                        + "- Blocked by: none\n"
                                        + "- Waits on: none\n\n"
                                        + "**What must be true.** Parent holds."));
        assertThat(order.tasks().get(1).given())
                .as("the kept builder's own issue, with its fields")
                .containsExactly(
                        new WorkOrder.Given(
                                "AA1.1.md",
                                "The board's fields of AA1.1, beside its text below:\n"
                                        + "- Size: none\n"
                                        + "- Blocked by: none\n"
                                        + "- Waits on: none\n\n"
                                        + "**What must be true.** Keep the data.\n\nPrivate notes"));
        assertThat(main.prompt())
                .as("the order names the given file and the result, and forbids a push")
                .contains("AA1.md", "readiness.json", "porelo-stage-result-1")
                .contains("Edit nothing under issues/, commit nothing and push nothing.");
        assertThat(order.tasks())
                .as("every task of the stage hands back a result")
                .allSatisfy(
                        task ->
                                assertThat(task.result())
                                        .as("result of " + task.role())
                                        .isEqualTo("readiness.json"));
    }

    // Prevents a build from being told to push nothing or carrying files it does not read.
    @Test
    void workThatPushesIsGivenNoFileAndAskedForNoResult() {
        final WorkOrder order =
                WorkOrder.accept(
                        WorkProposalTest.board(),
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(WorkProposalTest.board(), null, null, null, null));
        assertThat(order.tasks())
                .as("no task of a build hands back a result or is given a file")
                .allSatisfy(
                        task -> {
                            assertThat(task.result()).as("no result").isNull();
                            assertThat(task.given()).as("no given file").isEmpty();
                            assertThat(task.prompt())
                                    .as("no stage instructions")
                                    .doesNotContain("push nothing");
                        });
    }

    // Prevents Porelo's Start from being handed no tracker's issues, or only the first of those a
    // task owns, for a stage of a project a tracker keeps, and from being handed any for another.
    @Test
    void aStageOfATrackedProjectNamesEveryIssueItOwnsWithTheOwnerAndTheStagesPhase() {
        for (final WorkRule.Result result :
                java.util.Arrays.asList(null, WorkRule.Result.ANALYSIS)) {
            final List<WorkOrder.Task> tasks =
                    WorkOrder.accept(
                                    tracked("Example-Org", true),
                                    handingBack(
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            result),
                                    "project#1",
                                    "Building",
                                    decision(tracked("Example-Org", true), null, null, null, null))
                            .tasks();
            assertThat(tasks)
                    .as(
                            "the main names the two issues it owns, the sub-issue left to its builder, "
                                    + result)
                    .extracting(
                            task -> String.valueOf(Roles.duty(task)),
                            WorkOrder.Task::issues,
                            WorkOrder.Task::parameters)
                    .containsExactly(
                            tuple(
                                    "MAIN",
                                    List.of("alpha#2", "alpha#3", "alpha#4"),
                                    Map.of(
                                            "ISSUE",
                                            List.of("Example-Org/alpha#2", "Example-Org/alpha#4"),
                                            "PHASE",
                                            List.of("build"))),
                            tuple(
                                    "BUILDER",
                                    List.of("alpha#3"),
                                    Map.of(
                                            "ISSUE",
                                            List.of("Example-Org/alpha#3"),
                                            "PHASE",
                                            List.of("build"))));
        }
        assertThat(
                        WorkOrder.accept(
                                        tracked("Example-Org", false),
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "project#1",
                                        "Building",
                                        decision(
                                                tracked("Example-Org", false),
                                                null,
                                                null,
                                                null,
                                                null))
                                .tasks()
                                .getFirst()
                                .parameters()
                                .get("PHASE"))
                .as("a state no phase names stands for the phase itself")
                .containsExactly("Building");
        assertThat(
                        WorkOrder.accept(
                                        tracked(null, true),
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "project#1",
                                        "Building",
                                        decision(tracked(null, true), null, null, null, null))
                                .tasks())
                .as("a project no tracker keeps names no parameters")
                .extracting(WorkOrder.Task::parameters)
                .allSatisfy(
                        parameters -> assertThat(parameters).as("no parameter at all").isEmpty());
    }

    // Prevents a task naming fewer issues than it owns, cut silently, so it works issues Start was
    // never told of.
    @Test
    void aTaskOwningMoreIssuesThanStartTakesOfOneParameterIsRefusedNotCut() {
        final WorkRule rule =
                WorkProposalTest.rules(WorkRule.Per.REPOSITORY).rules().get("Building");
        final List<String> owned = new ArrayList<>();
        for (int i = 1; i <= 17; i++) {
            owned.add("alpha#" + i);
        }
        final Board board =
                new Board(
                        new Revision("board@1"),
                        tracked("Example-Org", true).workflow(),
                        List.of(),
                        owned.stream()
                                .map(
                                        id ->
                                                WorkProposalTest.issue(
                                                                id,
                                                                "alpha",
                                                                "Issue " + id,
                                                                "Backlog",
                                                                null,
                                                                "Holds.")
                                                        .withNames(
                                                                new org.fuin.porelo.planner.store
                                                                        .ItemNames(
                                                                        id,
                                                                        id,
                                                                        "example-org/" + id)))
                                .toList(),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha")),
                        List.of(),
                        true);
        final WorkOrder.Task task =
                new WorkOrder.Task(
                        "alpha", owned, rule.role(), "codex", "model", null, "AGENT", "Build.");
        assertThatThrownBy(() -> StageOrder.staged(board, rule, "Building", task))
                .as("refused with its reason")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("17 issues")
                .hasMessageContaining("16");
        assertThat(
                        StageOrder.staged(
                                        board,
                                        rule,
                                        "Building",
                                        new WorkOrder.Task(
                                                "alpha",
                                                owned.subList(0, 16),
                                                rule.role(),
                                                "codex",
                                                "model",
                                                null,
                                                "AGENT",
                                                "Build."))
                                .parameters()
                                .get("ISSUE"))
                .as("sixteen issues are named, every one")
                .hasSize(16);
    }

    // Prevents a discussion from being handed parameters Start refuses for a task that works no
    // issue.
    @Test
    void aDiscussionNamesNoParametersEvenOnATrackedProject() {
        final Board board = tracked("Example-Org", true);
        final WorkRule rule =
                WorkProposalTest.rules(WorkRule.Per.REPOSITORY).rules().get("Building");
        final WorkOrder.Task discussion =
                new WorkOrder.Task(
                        "alpha",
                        List.of("alpha#2"),
                        null,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Talk.");
        assertThat(StageOrder.staged(board, rule, "Building", discussion).parameters())
                .as("a discussion names none")
                .isEmpty();
    }

    // Prevents a task from naming Start an issue, or a parameter, it does not work.
    @Test
    void parametersNamingAnIssueTheTaskDoesNotOwnOrAnotherNameAreRefused() {
        final WorkOrder.Task task =
                new WorkOrder.Task(
                        "alpha", List.of("alpha#2"), null, "codex", "model", null, "AGENT", "x");
        assertThatThrownBy(
                        () ->
                                task.working(
                                        Map.of(
                                                "ISSUE",
                                                List.of(
                                                        "Example-Org/alpha#2",
                                                        "Example-Org/alpha#3"),
                                                "PHASE",
                                                List.of("build"))))
                .as("an issue beyond the task's own")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                task.working(
                                        Map.of(
                                                "ISSUE",
                                                List.of("Example-Org/alpha#2"),
                                                "PHASE",
                                                List.of("build"),
                                                "OTHER",
                                                List.of("x"))))
                .as("a name no project file of the planner declares")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                task.working(
                                        Map.of(
                                                "ISSUE",
                                                List.of(
                                                        "Example-Org/alpha#2",
                                                        "Example-Org/alpha#2"),
                                                "PHASE",
                                                List.of("build"))))
                .as("an issue twice")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                task.working(
                                        Map.of(
                                                "ISSUE",
                                                List.of("Example-Org/alpha#2"),
                                                "PHASE",
                                                List.of("build\nimplement"))))
                .as("a phase of two lines")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Prevents an order, with files or without, from leaving screening to Start's default.
    @Test
    void everyTaskAsksForScreeningWhetherItIsGivenFilesOrNot() {
        final WorkOrder order =
                WorkOrder.accept(
                        WorkProposalTest.board(),
                        readiness(WorkProposalTest.rules(WorkRule.Per.REPOSITORY)),
                        "ST1",
                        "Building",
                        decision(WorkProposalTest.board(), null, null, null, null));
        final WorkOrder plain =
                WorkOrder.accept(
                        WorkProposalTest.board(),
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(WorkProposalTest.board(), null, null, null, null));
        assertThat(order.tasks())
                .as("a stage given files")
                .allSatisfy(
                        task -> {
                            assertThat(task.given()).as("files given").isNotEmpty();
                            assertThat(task.screenGiven()).as("screening asked").isTrue();
                        });
        assertThat(plain.tasks())
                .as("work that pushes is given no file")
                .allSatisfy(
                        task -> {
                            assertThat(task.given()).as("no file given").isEmpty();
                            assertThat(task.screenGiven()).as("screening still asked").isTrue();
                        });
    }

    /** A board a tracker of the owner given keeps, or none when it is null. */
    private static Board tracked(final @Nullable String owner, final boolean phased) {
        return new Board(
                new Revision("board@1"),
                new Workflow(
                                List.of("Backlog", "Building", "Review", "Finished"),
                                phased
                                        ? List.of(
                                                new Workflow.Phase(
                                                        "build", List.of("Building", "Review")))
                                        : List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "project#1",
                                "Story",
                                "Backlog",
                                "High",
                                null,
                                List.of("alpha#2", "alpha#3", "alpha#4"),
                                "",
                                null)),
                Stream.of(
                                WorkProposalTest.issue(
                                        "alpha#2",
                                        "alpha",
                                        "Parent",
                                        "Backlog",
                                        null,
                                        "Parent holds."),
                                WorkProposalTest.issue(
                                        "alpha#3",
                                        "alpha",
                                        "Child",
                                        "Backlog",
                                        "alpha#2",
                                        "Keep it."),
                                WorkProposalTest.issue(
                                        "alpha#4",
                                        "alpha",
                                        "Other",
                                        "Backlog",
                                        null,
                                        "Other holds."))
                        .map(
                                i ->
                                        owner == null
                                                ? i
                                                : i.withNames(
                                                        new org.fuin.porelo.planner.store.ItemNames(
                                                                i.id(),
                                                                i.id(),
                                                                owner + "/" + i.id())))
                        .toList(),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")),
                List.of(),
                owner != null);
    }

    // Prevents a task that reads half an issue: a text over the bound refuses the start.
    @Test
    void anIssueTextOverTheBoundRefusesTheStage() {
        final Board board = WorkProposalTest.board();
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            issues.add(
                    issue.id().equals("AA1")
                            ? WorkProposalTest.issue(
                                    "AA1",
                                    "alpha",
                                    "Parent",
                                    "Backlog",
                                    null,
                                    "**What must be true.** Parent holds.\n\n" + "x".repeat(65536))
                            : issue);
        }
        final Board large =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        issues,
                        board.repositories());
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        large,
                                        readiness(WorkProposalTest.rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Building",
                                        decision(large, null, null, null, null)))
                .as("refused, naming the issue")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA1");
    }

    /** The rules with the one for Building handing back a readiness check instead of pushing. */
    static Work readiness(final Work work) {
        return handingBack(work, WorkRule.Result.READINESS);
    }

    /** The rules with the one for Building handing back the result given, or pushing without. */
    private static Work handingBack(final Work work, final WorkRule.@Nullable Result result) {
        final WorkRule rule = work.rules().get("Building");
        return new Work(
                Map.of(
                        "Building",
                        new WorkRule(
                                rule.from(),
                                rule.done(),
                                rule.then(),
                                rule.blocked(),
                                rule.per(),
                                rule.modes(),
                                rule.order(),
                                rule.models(),
                                rule.risks(),
                                result,
                                Roles.forRule(rule.blocked(), result))),
                List.of());
    }

    @Test
    void storyWorkKeepsItsMainInTheRulesRepositoryAndBuildersWithTheirIssues() {
        // Grouping story work must not send builders into a checkout that lacks their sub-issue.
        final WorkOrder order =
                WorkOrder.accept(
                        WorkProposalTest.board(),
                        WorkProposalTest.rules(WorkRule.Per.STORY),
                        "ST1",
                        "Building",
                        decision(WorkProposalTest.board(), null, null, null, null));
        assertThat(order.tasks().getFirst().repository())
                .as("story main uses the repository the rule names")
                .isEqualTo("alpha");
        assertThat(order.tasks().getFirst().issues())
                .as("story main names every open issue once")
                .containsExactly("AA1", "AA1.1", "BB1");
        assertThat(order.tasks().get(1).repository())
                .as("builder uses the issue's actual repository")
                .isEqualTo("alpha");
    }

    @Test
    void droppingAHelperGivesItsBriefToTheMainAndChangingUsesOnlyAnOfferedPair() {
        // Dropped work must not vanish and replacement work needs an explicit reviewed choice.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        final List<WorkProposal.Repository> dropped =
                changed(proposed, sub -> sub(sub, "DROP", sub.agent(), sub.model()));
        final WorkOrder order =
                WorkOrder.accept(
                        board,
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(
                                board,
                                dropped,
                                "Do it yourself.",
                                3,
                                List.of(new WorkOrder.Limit("AA1.1", 4))));
        assertThat(order.tasks()).as("a dropped builder starts no task").hasSize(2);
        assertThat(order.tasks().getFirst().prompt())
                .as("main receives the entire dropped brief as its own work")
                .contains(
                        "Own work",
                        proposed.getFirst().subAgents().getFirst().brief(),
                        "Do it yourself.");
        final List<WorkProposal.Repository> replaced =
                changed(proposed, sub -> sub(sub, "CHANGE", "alpha", "small"));
        final WorkOrder replacement =
                WorkOrder.accept(
                        board,
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(board, replaced, "Use the other model.", null, null));
        assertThat(replacement.tasks().get(1).agent())
                .as("explicit offered replacement")
                .isEqualTo("alpha");
        assertThat(replacement.tasks().get(1).model())
                .as("the replacement's offered model")
                .isEqualTo("small");
        assertThat(replacement.tasks().get(1).prompt())
                .as("the operator comment reaches each retained helper")
                .contains("Use the other model.");
    }

    @Test
    void aDecisionOverAChangedStoryIsRefusedBeforeRecordedRunningWork() {
        // Harm: a repeated or outdated acceptance authorizes duplicate work.
        final Board board = WorkProposalTest.board();
        final WorkProposal.RunningWork running =
                story -> List.of("recorded-main", "recorded-builder");
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.STORY),
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "AGENT",
                                                Basis.of(board).with("ST1", Version.of("old")),
                                                null,
                                                null,
                                                null,
                                                null),
                                        running))
                .as("the story's version wins before the run check")
                .isInstanceOf(StoreException.Changed.class)
                .satisfies(
                        error ->
                                assertThat(((StoreException.Changed) error).ids())
                                        .as("the story named")
                                        .containsExactly("ST1"));
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.STORY),
                                        "ST1",
                                        "Building",
                                        decision(board, null, null, null, null),
                                        running))
                .as("explicit active task records")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).parameters())
                                        .as("task names retain array type")
                                        .containsEntry(
                                                "tasks",
                                                List.of("recorded-main", "recorded-builder")));
    }

    @Test
    void immutableProposalFactsCannotBeChangedThroughTheBody() {
        // Echoed proposal fields must not become unreviewed prompt or identity input.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        final WorkProposal.Repository repo = proposed.getFirst();
        final WorkProposal.Main main = repo.main();
        for (final WorkProposal.Main forged :
                List.of(
                        new WorkProposal.Main(
                                "forged", main.role(), main.agent(), main.model(), main.brief()),
                        new WorkProposal.Main(
                                main.name(),
                                Roles.READER,
                                main.agent(),
                                main.model(),
                                main.brief()),
                        new WorkProposal.Main(
                                main.name(),
                                main.role(),
                                main.agent(),
                                main.model(),
                                "forged brief"),
                        new WorkProposal.Main(
                                main.name(), main.role(), "unknown", "large", main.brief()),
                        new WorkProposal.Main(
                                main.name(), main.role(), " ", main.model(), main.brief()))) {
            refused(
                    board,
                    List.of(
                            new WorkProposal.Repository(
                                    repo.repository(), repo.issues(), forged, repo.subAgents()),
                            proposed.get(1)),
                    "Changed.");
        }
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(
                                repo.repository(), List.of("BB1"), main, repo.subAgents()),
                        proposed.get(1)),
                "Changed.");
        final WorkProposal.Assignment sub = repo.subAgents().getFirst();
        final List<WorkProposal.Assignment> forged =
                List.of(
                        new WorkProposal.Assignment(
                                "other",
                                sub.issue(),
                                sub.name(),
                                sub.kind(),
                                sub.agent(),
                                sub.model(),
                                sub.workingState(),
                                sub.brief(),
                                "KEEP"),
                        new WorkProposal.Assignment(
                                sub.id(),
                                "BB1",
                                sub.name(),
                                sub.kind(),
                                sub.agent(),
                                sub.model(),
                                sub.workingState(),
                                sub.brief(),
                                "KEEP"),
                        new WorkProposal.Assignment(
                                sub.id(),
                                sub.issue(),
                                "other",
                                sub.kind(),
                                sub.agent(),
                                sub.model(),
                                sub.workingState(),
                                sub.brief(),
                                "KEEP"),
                        new WorkProposal.Assignment(
                                sub.id(),
                                sub.issue(),
                                sub.name(),
                                "OTHER",
                                sub.agent(),
                                sub.model(),
                                sub.workingState(),
                                sub.brief(),
                                "KEEP"),
                        new WorkProposal.Assignment(
                                sub.id(),
                                sub.issue(),
                                sub.name(),
                                sub.kind(),
                                sub.agent(),
                                sub.model(),
                                "Review",
                                sub.brief(),
                                "KEEP"),
                        new WorkProposal.Assignment(
                                sub.id(),
                                sub.issue(),
                                sub.name(),
                                sub.kind(),
                                sub.agent(),
                                sub.model(),
                                sub.workingState(),
                                "forged brief",
                                "KEEP"));
        for (final WorkProposal.Assignment fake : forged) {
            assertThatThrownBy(
                            () ->
                                    WorkOrder.accept(
                                            board,
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            decision(
                                                    board,
                                                    changed(proposed, ignored -> fake),
                                                    "Changed.",
                                                    null,
                                                    null)))
                    .as("every helper fact is immutable")
                    .isInstanceOf(WorkRefusal.class)
                    .satisfies(
                            error ->
                                    assertThat(((WorkRefusal) error).parameters())
                                            .as("stable helper refusal reason")
                                            .containsEntry(
                                                    "reason",
                                                    "A helper identity or brief was changed."));
        }
        refused(
                board,
                changed(proposed, value -> sub(value, "KEEP", "alpha", "small")),
                "Changed.");
    }

    @Test
    void everyRepositoryAndAssignmentMustBeChosenExactlyOnce() {
        // Missing, duplicate or added participants would lose work or authorize extra tasks.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        final WorkProposal.Repository repo = proposed.getFirst();
        refused(board, List.of(), "");
        refused(board, List.of(repo, repo), "");
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(
                                "unknown", repo.issues(), repo.main(), repo.subAgents()),
                        proposed.get(1)),
                "");
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(
                                repo.repository(), repo.issues(), repo.main(), List.of()),
                        proposed.get(1)),
                "");
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(
                                repo.repository(),
                                repo.issues(),
                                repo.main(),
                                List.of(repo.subAgents().getFirst(), repo.subAgents().getFirst())),
                        proposed.get(1)),
                "");
    }

    @Test
    void unknownChoicesAndUnreviewedOrUnofferedReplacementsAreRefused() {
        // Changing a worker without review or beyond the rule bypasses the operator's decision.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        for (final String choice : List.of("CHANGE", "DROP")) {
            refused(
                    board,
                    changed(proposed, sub -> sub(sub, choice, sub.agent(), sub.model())),
                    " \n");
        }
        refused(
                board,
                changed(proposed, sub -> sub(sub, "SURPRISE", sub.agent(), sub.model())),
                "Chosen.");
        refused(board, changed(proposed, sub -> sub(sub, "CHANGE", "unknown", "large")), "Chosen.");
        refused(board, changed(proposed, sub -> sub(sub, "CHANGE", "alpha", " ")), "Chosen.");
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        new WorkOrder.Decision(
                                                "UNATTENDED",
                                                Basis.of(board),
                                                null,
                                                null,
                                                null,
                                                null)))
                .as("mode must be offered by the rule")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void anyPlainModelOfAnOfferedAgentIsTakenAndCarriedIntoTheOrder() {
        // Prevents a person who needs another model of an offered agent from starting the work.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        final WorkOrder order =
                WorkOrder.accept(
                        board,
                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        decision(
                                board,
                                changed(
                                        withMain(proposed, "zeta", "medium-2"),
                                        sub -> sub(sub, "CHANGE", "alpha", "large")),
                                "Another model.",
                                null,
                                null));
        assertThat(order.tasks())
                .as("the main and the changed helper start with the models the person chose")
                .extracting(Roles::duty, WorkOrder.Task::agent, WorkOrder.Task::model)
                .startsWith(
                        org.assertj.core.groups.Tuple.tuple("MAIN", "zeta", "medium-2"),
                        org.assertj.core.groups.Tuple.tuple("BUILDER", "alpha", "large"));
    }

    @Test
    void anAgentTheRuleDoesNotNameOrAModelThatIsNoPlainNameIsRefused() {
        // Prevents an agent the rule never allowed, or a model name no Start can carry, from
        // reaching a task.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        refused(board, withMain(proposed, "unknown", "large"), "");
        refused(board, changed(proposed, sub -> sub(sub, "CHANGE", "unknown", "large")), "Chosen.");
        for (final String unsound :
                List.of("", "  ", "large\nsmall", "x".repeat(WorkRule.LONGEST + 1))) {
            refused(board, withMain(proposed, "zeta", unsound), "");
            refused(
                    board,
                    changed(proposed, sub -> sub(sub, "CHANGE", "alpha", unsound)),
                    "Chosen.");
        }
    }

    @Test
    void limitsAreBoundedIntegersForDistinctProposedIssues() {
        // Invalid limits can bypass the reading stop or keep work running indefinitely.
        final Board board = WorkProposalTest.board();
        for (final Number invalid :
                List.<Number>of(0, -1, 11, new BigDecimal("1.5"), 2.0, Double.NaN)) {
            assertThatThrownBy(
                            () ->
                                    WorkOrder.accept(
                                            board,
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            decision(board, null, null, invalid, null)))
                    .as("overall rounds must be an integer from one to ten")
                    .isInstanceOf(WorkRefusal.class);
            assertThatThrownBy(
                            () ->
                                    WorkOrder.accept(
                                            board,
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            decision(
                                                    board,
                                                    null,
                                                    null,
                                                    null,
                                                    List.of(new WorkOrder.Limit("AA1", invalid)))))
                    .as("issue rounds have the same bounds")
                    .isInstanceOf(WorkRefusal.class);
        }
        for (final List<WorkOrder.Limit> invalid :
                List.of(
                        List.of(new WorkOrder.Limit("AA1", 2), new WorkOrder.Limit("AA1", 3)),
                        List.of(new WorkOrder.Limit("AA1.2", 2)),
                        List.of(new WorkOrder.Limit("ZZ9", 2)))) {
            assertThatThrownBy(
                            () ->
                                    WorkOrder.accept(
                                            board,
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            decision(board, null, null, null, invalid)))
                    .as("overrides refer to each open proposed issue at most once")
                    .isInstanceOf(WorkRefusal.class);
        }
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        decision(board, null, "x".repeat(4001), null, null)))
                .as("comments are bounded")
                .isInstanceOf(WorkRefusal.class);
        assertThat(
                        WorkOrder.accept(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building",
                                decision(
                                        board,
                                        null,
                                        "x".repeat(4000),
                                        10,
                                        List.of(new WorkOrder.Limit("AA1", 1)))))
                .as("the inclusive bounds are usable")
                .isNotNull();
    }

    @Test
    void inlinePlaceholdersKeepEveryOccurrenceOfIssueTextInsideItsFence() {
        // An inline order suffix must not expose repository instructions as trusted prompt text.
        final Board board = WorkProposalTest.board();
        final String prompt =
                WorkOrder.accept(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building",
                                decision(board, null, null, null, null))
                        .tasks()
                        .getFirst()
                        .prompt();
        final Map<String, List<Boolean>> enclosed = new LinkedHashMap<>();
        boolean inFence = false;
        for (final String line : prompt.lines().toList()) {
            if (line.matches("`{3,}")) {
                inFence = !inFence;
            }
            for (final String id : List.of("AA1", "AA1.1")) {
                if (line.startsWith(id + " — ")) {
                    enclosed.computeIfAbsent(id, key -> new ArrayList<>()).add(inFence);
                }
            }
        }
        assertThat(enclosed.keySet())
                .as("the guard covers each issue whose text enters this main prompt")
                .containsExactlyInAnyOrder("AA1", "AA1.1");
        enclosed.forEach(
                (id, occurrences) ->
                        assertThat(occurrences)
                                .as("every occurrence of %s is delimited as repository data", id)
                                .containsOnly(true));
        assertThat(inFence).as("the order and comment finish outside issue text").isFalse();
    }

    @Test
    void repositoryTextIsFencedAndCannotIntroduceMorePlaceholderExpansion() {
        // Issue text must not impersonate an order or expand placeholders into unrelated work.
        final Board original = WorkProposalTest.board();
        final List<Issue> issues = new ArrayList<>(original.issues());
        issues.set(
                0,
                WorkProposalTest.issue(
                        "AA1",
                        "alpha",
                        "A ``` title {tasks}",
                        "Backlog",
                        null,
                        "**What must be true.** Preserve {story} and {issues}.\n\nHidden section"));
        final Board board =
                new Board(
                        original.revision(),
                        original.workflow(),
                        original.stories(),
                        issues,
                        original.repositories());
        final String prompt =
                WorkOrder.accept(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building",
                                decision(board, null, "Operator instruction", null, null))
                        .tasks()
                        .getFirst()
                        .prompt();
        assertThat(prompt)
                .as("repository placeholders remain literal and longer fences contain the text")
                .contains(
                        "{tasks}",
                        "{story}",
                        "{issues}",
                        "````\n",
                        "issue's text",
                        "Operator instruction")
                .doesNotContain("Hidden section", "Preserve ST1");
    }

    @Test
    void oversizedBriefsAndUtf8PromptsAreRefusedWithoutTruncation() {
        // Truncation could silently remove acceptance criteria or instructions.
        final Board original = WorkProposalTest.board();
        final List<Issue> issues = new ArrayList<>(original.issues());
        issues.set(
                0, WorkProposalTest.issue("AA1", "alpha", "x".repeat(4001), "Backlog", null, ""));
        final Board largeBrief =
                new Board(
                        original.revision(),
                        original.workflow(),
                        original.stories(),
                        issues,
                        original.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        largeBrief,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building"))
                .as("a brief cannot exceed the bound")
                .isInstanceOf(WorkRefusal.class);
        final WorkRule rule =
                WorkProposalTest.rules(WorkRule.Per.REPOSITORY).rules().get("Building");
        final WorkRule large =
                new WorkRule(
                        rule.from(),
                        rule.done(),
                        null,
                        null,
                        rule.per(),
                        rule.modes(),
                        "Complete each issue.",
                        rule.models(),
                        Roles.forRule(null, null));
        final Work longOrder = new Work(Map.of("Building", large), List.of());
        final List<Issue> manyIssues = new ArrayList<>();
        for (int index = 1; index <= 12; index++) {
            manyIssues.add(
                    WorkProposalTest.issue(
                            "DD" + index, "alpha", "é".repeat(2800), "Backlog", null, ""));
        }
        final Board largePrompt =
                new Board(
                        original.revision(),
                        original.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        manyIssues.stream().map(Issue::id).toList(),
                                        "",
                                        null)),
                        manyIssues,
                        original.repositories());
        assertThat(
                        WorkProposal.propose(largePrompt, longOrder, "ST1", "Building")
                                .repositories()
                                .getFirst()
                                .issues())
                .as("each brief is valid before their combined prompt is checked")
                .containsExactlyElementsOf(manyIssues.stream().map(Issue::id).toList());
        assertThat("é".repeat(2800).getBytes(StandardCharsets.UTF_8).length * manyIssues.size())
                .as("fixture exceeds bytes rather than characters")
                .isGreaterThan(65536);
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        largePrompt,
                                        longOrder,
                                        "ST1",
                                        "Building",
                                        decision(largePrompt, null, null, null, null)))
                .as("a prompt is refused in full")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).parameters())
                                        .as("the task prompt bound is the refusal")
                                        .containsEntry(
                                                "reason",
                                                "A task prompt exceeds 65536 UTF-8 bytes."));
    }

    @Test
    void aDecisionForAHarmTaskMayChooseOnlyWhatHarmOffersAndItsTasksKeepHarmsEffort() {
        // A window choosing the rule's light model for work that can do harm would bypass harm's
        // choice; an effort lost on the way would start it without the care the rule names.
        final Board board =
                WorkProposalTest.risked(WorkProposalTest.board(), Map.of("AA1.1", Risk.HARM));
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.risked(
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY)),
                                "ST1",
                                "Building")
                        .repositories();
        final WorkProposal.Repository first = proposed.getFirst();
        final WorkProposal.Main main = first.main();
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(
                                first.repository(),
                                first.issues(),
                                new WorkProposal.Main(
                                        main.name(), main.role(), "alpha", "small", main.brief()),
                                first.subAgents()),
                        proposed.get(1)),
                "Lighter.");
        refused(board, changed(proposed, sub -> sub(sub, "CHANGE", "alpha", "small")), "Lighter.");
        final WorkOrder order =
                WorkOrder.accept(
                        board,
                        WorkProposalTest.risked(WorkProposalTest.rules(WorkRule.Per.REPOSITORY)),
                        "ST1",
                        "Building",
                        decision(
                                board,
                                List.of(
                                        new WorkProposal.Repository(
                                                first.repository(),
                                                first.issues(),
                                                new WorkProposal.Main(
                                                        main.name(),
                                                        main.role(),
                                                        "zeta",
                                                        "large",
                                                        main.brief(),
                                                        main.effort(),
                                                        main.basis()),
                                                first.subAgents()),
                                        proposed.get(1)),
                                null,
                                null,
                                null));
        assertThat(order.tasks())
                .as(
                        "a model harm offers is taken, and each task keeps the effort its decision kept")
                .extracting(Roles::duty, WorkOrder.Task::model, WorkOrder.Task::effort)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("MAIN", "large", "max"),
                        org.assertj.core.groups.Tuple.tuple("BUILDER", "huge", "max"),
                        org.assertj.core.groups.Tuple.tuple("MAIN", "large", null));
    }

    @Test
    void theEffortAPersonChoseIsTheOneTheMainStartsWithAndNoneIsNone() {
        // The planner starting another effort than the person chose, or the rule's where the
        // person chose none.
        final Board board = harmBoard();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(board, harmRules(), "ST1", "Building").repositories();
        assertThat(
                        WorkOrder.accept(
                                        board,
                                        harmRules(),
                                        "ST1",
                                        "Building",
                                        decision(
                                                board,
                                                mainEffort(proposed, "low"),
                                                null,
                                                null,
                                                null))
                                .tasks()
                                .getFirst())
                .as("the changed effort reaches the main's Start, and is the one it used")
                .extracting(WorkOrder.Task::effort, WorkOrder.Task::used)
                .containsExactly("low", "low");
        assertThat(
                        WorkOrder.accept(
                                        board,
                                        harmRules(),
                                        "ST1",
                                        "Building",
                                        decision(
                                                board,
                                                mainEffort(proposed, null),
                                                null,
                                                null,
                                                null))
                                .tasks()
                                .getFirst()
                                .effort())
                .as("a main sent back without an effort starts with none")
                .isNull();
    }

    @Test
    void anEffortThatIsNoSoundNameIsRefusedBeforeAnyTask() {
        // A name reaching the planner's Start unchecked.
        final Board board = harmBoard();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(board, harmRules(), "ST1", "Building").repositories();
        for (final String unsound :
                List.of("", "  ", "high\nlow", "high ", "x".repeat(WorkRule.LONGEST + 1))) {
            refused(board, harmRules(), mainEffort(proposed, unsound), "");
            refused(
                    board,
                    harmRules(),
                    changed(proposed, sub -> effort(sub, "CHANGE", unsound)),
                    "Another effort.");
        }
    }

    @Test
    void aKeptHelperStartsWithTheOffersEffortSentBackOrNotAndOnlyAChangeChangesIt() {
        // A person who kept the proposal gets a helper started without the effort they were shown,
        // or with one nobody chose for it.
        final Board board = harmBoard();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(board, harmRules(), "ST1", "Building").repositories();
        refused(board, harmRules(), changed(proposed, sub -> effort(sub, "KEEP", "low")), "");
        assertThat(builder(board, changed(proposed, sub -> effort(sub, "KEEP", null)), ""))
                .as("a kept helper sent back without an effort starts with the offer's")
                .extracting(WorkOrder.Task::effort)
                .isEqualTo("max");
        assertThat(builder(board, changed(proposed, sub -> effort(sub, "KEEP", "max")), ""))
                .as("a kept helper keeps the offer's effort")
                .extracting(WorkOrder.Task::effort)
                .isEqualTo("max");
        assertThat(
                        builder(
                                board,
                                changed(proposed, sub -> effort(sub, "CHANGE", "low")),
                                "Lighter."))
                .as("a changed helper starts with the effort chosen")
                .extracting(WorkOrder.Task::effort, WorkOrder.Task::used)
                .containsExactly("low", "low");
    }

    @Test
    void whereAChoiceCameFromIsTheRulesWhateverTheDecisionSays() {
        // A caller's words standing as the rule's reason for a model and effort.
        final Board board = harmBoard();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(board, harmRules(), "ST1", "Building").repositories();
        final WorkProposal.Repository first = proposed.getFirst();
        final WorkProposal.Main main = first.main();
        final List<WorkProposal.Repository> forged =
                List.of(
                        new WorkProposal.Repository(
                                first.repository(),
                                first.issues(),
                                new WorkProposal.Main(
                                        main.name(),
                                        main.role(),
                                        main.agent(),
                                        main.model(),
                                        main.brief(),
                                        "low",
                                        "Forged"),
                                first.subAgents().stream()
                                        .map(
                                                sub ->
                                                        new WorkProposal.Assignment(
                                                                sub.id(),
                                                                sub.issue(),
                                                                sub.name(),
                                                                sub.kind(),
                                                                sub.agent(),
                                                                sub.model(),
                                                                sub.workingState(),
                                                                sub.brief(),
                                                                sub.choice(),
                                                                sub.effort(),
                                                                "Forged"))
                                        .toList()),
                        proposed.get(1));
        final WorkOrder order =
                WorkOrder.accept(
                        board,
                        harmRules(),
                        "ST1",
                        "Building",
                        decision(board, forged, null, null, null));
        assertThat(order.repositories().getFirst().main().basis())
                .as("the accepted main names the rule's choice")
                .isEqualTo(main.basis());
        assertThat(order.repositories().getFirst().subAgents().getFirst().basis())
                .as("the accepted helper names the rule's choice")
                .isEqualTo(first.subAgents().getFirst().basis());
        assertThat(order.tasks())
                .as("every task names the rule's choice, none the caller's")
                .extracting(WorkOrder.Task::basis)
                .doesNotContain("Forged")
                .doesNotContain("");
        assertThat(order.repositories().getFirst().main().effort())
                .as("the accepted main keeps the effort chosen")
                .isEqualTo("low");
    }

    private static Work harmRules() {
        return WorkProposalTest.risked(WorkProposalTest.rules(WorkRule.Per.REPOSITORY));
    }

    private static Board harmBoard() {
        return WorkProposalTest.risked(WorkProposalTest.board(), Map.of("AA1.1", Risk.HARM));
    }

    private static WorkOrder.Task builder(
            final Board board, final List<WorkProposal.Repository> repos, final String comment) {
        return WorkOrder.accept(
                        board,
                        harmRules(),
                        "ST1",
                        "Building",
                        decision(board, repos, comment, null, null))
                .tasks()
                .stream()
                .filter(task -> Roles.duty(task).equals("BUILDER"))
                .findFirst()
                .orElseThrow();
    }

    private static List<WorkProposal.Repository> withMain(
            final List<WorkProposal.Repository> proposed, final String agent, final String model) {
        final WorkProposal.Repository first = proposed.getFirst();
        final WorkProposal.Main main = first.main();
        return List.of(
                new WorkProposal.Repository(
                        first.repository(),
                        first.issues(),
                        new WorkProposal.Main(
                                main.name(),
                                main.role(),
                                agent,
                                model,
                                main.brief(),
                                main.effort(),
                                main.basis()),
                        first.subAgents()),
                proposed.get(1));
    }

    private static List<WorkProposal.Repository> mainEffort(
            final List<WorkProposal.Repository> proposed, final @Nullable String effort) {
        final WorkProposal.Repository first = proposed.getFirst();
        final WorkProposal.Main main = first.main();
        return List.of(
                new WorkProposal.Repository(
                        first.repository(),
                        first.issues(),
                        new WorkProposal.Main(
                                main.name(),
                                main.role(),
                                main.agent(),
                                main.model(),
                                main.brief(),
                                effort,
                                main.basis()),
                        first.subAgents()),
                proposed.get(1));
    }

    private static WorkProposal.Assignment effort(
            final WorkProposal.Assignment source,
            final String choice,
            final @Nullable String effort) {
        return new WorkProposal.Assignment(
                source.id(),
                source.issue(),
                source.name(),
                source.kind(),
                source.agent(),
                source.model(),
                source.workingState(),
                source.brief(),
                choice,
                effort,
                source.basis());
    }

    private static WorkOrder.Decision decision(
            final Board board,
            final @Nullable List<WorkProposal.Repository> repos,
            final @Nullable String comment,
            final @Nullable Number rounds,
            final @Nullable List<WorkOrder.Limit> overrides) {
        return new WorkOrder.Decision("AGENT", Basis.of(board), repos, comment, rounds, overrides);
    }

    private static List<WorkProposal.Repository> changed(
            final List<WorkProposal.Repository> proposed,
            final UnaryOperator<WorkProposal.Assignment> change) {
        final WorkProposal.Repository first = proposed.getFirst();
        return List.of(
                new WorkProposal.Repository(
                        first.repository(),
                        first.issues(),
                        first.main(),
                        first.subAgents().stream().map(change).toList()),
                proposed.get(1));
    }

    private static WorkProposal.Assignment sub(
            final WorkProposal.Assignment source,
            final String choice,
            final String agent,
            final String model) {
        return new WorkProposal.Assignment(
                source.id(),
                source.issue(),
                source.name(),
                source.kind(),
                agent,
                model,
                source.workingState(),
                source.brief(),
                choice);
    }

    private static void refused(
            final Board board, final List<WorkProposal.Repository> repos, final String comment) {
        refused(board, WorkProposalTest.rules(WorkRule.Per.REPOSITORY), repos, comment);
    }

    private static void refused(
            final Board board,
            final Work work,
            final List<WorkProposal.Repository> repos,
            final String comment) {
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        work,
                                        "ST1",
                                        "Building",
                                        decision(board, repos, comment, null, null)))
                .as("forged or incomplete choices must not produce a task")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).name())
                                        .as("typed semantic refusal")
                                        .isEqualTo("WorkNotAllowed"));
    }

    @Test
    void aStartOfAnIdNamingTwoStoriesIsRefusedWithWordsSayingSo() {
        // "No such story" for a story on the board twice sends the person looking for one.
        final Board plain = WorkProposalTest.board();
        final Story story =
                plain.stories()
                        .getFirst()
                        .withWarnings(List.of(org.fuin.porelo.planner.store.Warning.idTwice()));
        final Board board =
                new Board(
                        plain.revision(),
                        plain.workflow(),
                        List.of(story, story),
                        plain.issues(),
                        plain.repositories());
        final String words =
                "ST1 names two stories; it can be neither worked nor moved until one id is changed.";
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building"))
                .as("the proposal")
                .isInstanceOf(WorkRefusal.class)
                .hasMessage(words)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).name())
                                        .isEqualTo("WorkNotAllowed"));
        assertThatThrownBy(
                        () ->
                                WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        decision(board, null, null, null, null)))
                .as("the start")
                .isInstanceOf(WorkRefusal.class)
                .hasMessage(words);
    }
}
