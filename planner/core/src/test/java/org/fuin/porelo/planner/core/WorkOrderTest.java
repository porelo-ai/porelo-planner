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
                .as("one leading task for each repository")
                .extracting(Roles::duty)
                .containsExactly("MAIN", "MAIN");
        assertThat(order.tasks().getFirst().issues())
                .as("main owns only its repository")
                .containsExactly("AA1", "AA1.1");
        assertThat(order.tasks().getFirst().prompt())
                .as("the main's expanded order and successful destination")
                .contains("ST1", "AA1", "Keep the data.", "Private notes", "Review")
                .doesNotContain("BB1", "SECRET DESCRIPTION");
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

    @Test
    void eachRepositoryHasOneTaskThatOwnsItsSubIssuesToo() {
        // Harm: a sub-issue is worked in a task of its own beside the one that works its issue.
        final Board board = WorkProposalTest.board();
        assertThat(
                        WorkOrder.accept(
                                        board,
                                        WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        decision(board, null, null, null, null))
                                .tasks())
                .as("one task for each repository, with all of its open issues")
                .extracting(WorkOrder.Task::repository, WorkOrder.Task::issues)
                .containsExactly(
                        tuple("alpha", List.of("AA1", "AA1.1")), tuple("beta", List.of("BB1")));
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
                .as("each issue it owns, whole, with its fields, as the board holds it")
                .containsExactly(
                        new WorkOrder.Given(
                                "AA1.md",
                                "The board's fields of AA1, beside its text below:\n"
                                        + "- Size: none\n"
                                        + "- Blocked by: none\n"
                                        + "- Waits on: none\n\n"
                                        + "**What must be true.** Parent holds."),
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
                    .as("the task names every issue it owns, the sub-issue too, " + result)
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
                                            List.of(
                                                    "Example-Org/alpha#2",
                                                    "Example-Org/alpha#3",
                                                    "Example-Org/alpha#4"),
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

    // Prevents a task without a role from being handed parameters Start refuses for a task that
    // works no
    // issue.
    @Test
    void aTaskWithoutARoleNamesNoParametersEvenOnATrackedProject() {
        final Board board = tracked("Example-Org", true);
        final WorkRule rule =
                WorkProposalTest.rules(WorkRule.Per.REPOSITORY).rules().get("Building");
        final WorkOrder.Task talk =
                new WorkOrder.Task(
                        "alpha",
                        List.of("alpha#2"),
                        null,
                        "codex",
                        "model",
                        null,
                        "AGENT",
                        "Talk.");
        assertThat(StageOrder.staged(board, rule, "Building", talk).parameters())
                .as("it names none")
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
    void storyWorkIsOneTaskInTheRulesRepository() {
        // A story's one task in another repository would work in a checkout that lacks its issues.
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
        assertThat(order.tasks()).as("no other task").hasSize(1);
    }

    @Test
    void theCommentReachesTheTaskAndChoicesStandWithoutOne() {
        // Harm: a person's word to the task is lost, or a changed choice needs a word nobody has.
        final Board board = WorkProposalTest.board();
        final List<WorkProposal.Repository> proposed =
                WorkProposal.propose(
                                board,
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "ST1",
                                "Building")
                        .repositories();
        for (final String comment : java.util.Arrays.asList("Mind the data.", "", null)) {
            final WorkOrder.Task task =
                    WorkOrder.accept(
                                    board,
                                    WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                    "ST1",
                                    "Building",
                                    decision(
                                            board,
                                            withMain(proposed, "alpha", "small"),
                                            comment,
                                            null,
                                            null))
                            .tasks()
                            .getFirst();
            assertThat(task.agent()).as("the agent chosen").isEqualTo("alpha");
            assertThat(task.prompt())
                    .as("the comment, where there is one")
                    .endsWith("Operator comment:\n" + (comment == null ? "" : comment));
        }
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
                            new WorkProposal.Repository(repo.repository(), repo.issues(), forged),
                            proposed.get(1)),
                    "Changed.");
        }
        refused(
                board,
                List.of(
                        new WorkProposal.Repository(repo.repository(), List.of("BB1"), main),
                        proposed.get(1)),
                "Changed.");
    }

    @Test
    void everyRepositoryMustBeChosenExactlyOnce() {
        // Missing, duplicate or added repositories would lose work or authorize extra tasks.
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
                        new WorkProposal.Repository("unknown", repo.issues(), repo.main()),
                        proposed.get(1)),
                "");
    }

    @Test
    void aModeTheRuleDoesNotOfferIsRefused() {
        // A task in a mode the rule never allowed goes beyond the project's rules.
        final Board board = WorkProposalTest.board();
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
                                withMain(proposed, "zeta", "medium-2"),
                                "Another model.",
                                null,
                                null));
        assertThat(order.tasks())
                .as("the main starts with the model the person chose")
                .extracting(Roles::duty, WorkOrder.Task::agent, WorkOrder.Task::model)
                .startsWith(org.assertj.core.groups.Tuple.tuple("MAIN", "zeta", "medium-2"));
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
        for (final String unsound :
                List.of("", "  ", "large\nsmall", "x".repeat(WorkRule.LONGEST + 1))) {
            refused(board, withMain(proposed, "zeta", unsound), "");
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

    // Harm: an agent builds from a title alone, or without the plan and the acceptance, and reports
    // that there is nothing to do.
    @Test
    void anOrderHoldsTheWholeTextOfAnIssueWhateverHeadingsItHas() {
        final String analyzed =
                """
                ## What must be true
                The README.md of objects4j ends with one sentence of its own, on its own last line, that names the project's license in words, without the reader having to follow a link, and that sentence ends with the words quiet harbor, so that a search for "quiet harbor" finds it (story javalibs#6).

                ## What is there now
                The license is the GNU Lesser General Public License, version 3: the file license.txt in the repository root holds its text, and README.md names it only through the LGPLv3 badge near the top, which links to gnu.org. README.md currently ends with the closing ``` of the snapshot repository block. Nothing else in the README names the license in words.

                ## Plan
                Append, after a blank line, one paragraph as the last line of README.md:
                "objects4j is licensed under the GNU Lesser General Public License, version 3 (LGPLv3), whose full text is in the file license.txt, so your code can rest in a quiet harbor."
                Leave the badge, the rest of the README and the license file as they are. The file ends with that line and a single newline, with no trailing blank or whitespace-only lines after it.

                ## Acceptance
                - The last non-empty line of README.md is the new sentence, and it is a line of its own.
                - The sentence names the license in words: GNU Lesser General Public License, version 3.
                - The sentence ends with the words quiet harbor (followed only by the full stop); `grep -n "quiet harbor" README.md` finds it on the last line.
                - No other file changes.
                """;
        final String led =
                "**What must be true.** It is built.\n\n## Plan\n\nBuild it so.\n\n## Acceptance\n\n- Seen.";
        for (final String text : List.of(analyzed, led)) {
            final Board original = WorkProposalTest.board();
            final List<Issue> issues = new ArrayList<>(original.issues());
            issues.set(0, WorkProposalTest.issue("AA1", "alpha", "Parent", "Backlog", null, text));
            final Board board =
                    new Board(
                            original.revision(),
                            original.workflow(),
                            original.stories(),
                            issues,
                            original.repositories());
            assertThat(
                            WorkOrder.accept(
                                            board,
                                            WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            decision(board, null, null, null, null))
                                    .tasks()
                                    .getFirst()
                                    .prompt())
                    .as("the issue's title and its whole text, once")
                    .containsOnlyOnce("AA1 — Parent\n\n" + text.strip() + "\n");
        }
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
                        "Operator instruction",
                        "Hidden section")
                .doesNotContain("Preserve ST1");
    }

    @Test
    void oversizedBriefsAndUtf8PromptsAreRefusedWithoutTruncation() {
        // Truncation could silently remove acceptance criteria or instructions.
        final Board original = WorkProposalTest.board();
        final List<Issue> issues = new ArrayList<>(original.issues());
        issues.set(
                0,
                WorkProposalTest.issue(
                        "AA1", "alpha", "Parent", "Backlog", null, "x".repeat(65537)));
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
                .as("an issue whose text no task can be given is refused, naming it")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("The text of AA1 exceeds 65536 UTF-8 bytes");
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
                                assertThat(((WorkRefusal) error).parameters().get("reason"))
                                        .as("the refusal names the issues and the bound")
                                        .asString()
                                        .startsWith("The texts of DD1, DD2,")
                                        .contains("together exceed 65536 UTF-8 bytes"));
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
                harmRules(),
                List.of(
                        new WorkProposal.Repository(
                                first.repository(),
                                first.issues(),
                                new WorkProposal.Main(
                                        main.name(), main.role(), "alpha", "small", main.brief())),
                        proposed.get(1)),
                "Lighter.");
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
                                                        main.basis())),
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
        }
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
                                        "Forged")),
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
                                main.basis())),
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
                                main.basis())),
                proposed.get(1));
    }

    private static WorkOrder.Decision decision(
            final Board board,
            final @Nullable List<WorkProposal.Repository> repos,
            final @Nullable String comment,
            final @Nullable Number rounds,
            final @Nullable List<WorkOrder.Limit> overrides) {
        return new WorkOrder.Decision("AGENT", Basis.of(board), repos, comment, rounds, overrides);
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
