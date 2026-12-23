package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class WorkProposalTest {

    @Test
    void eachRepositoryGetsItsOwnMainAndOnlyItsOpenSubIssues() {
        // Tasks in the wrong repository or for closed work can change unrelated code.
        final WorkProposal proposal =
                WorkProposal.propose(board(), rules(WorkRule.Per.REPOSITORY), "ST1", "Building");
        assertThat(proposal.repositories())
                .as("repository groups in story order")
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("alpha", "beta");
        assertThat(proposal.repositories().getFirst().issues())
                .as("parent and open child named once")
                .containsExactly("AA1", "AA1.1");
        assertThat(proposal.repositories().getFirst().subAgents())
                .as("one builder, with no reader or closed child")
                .extracting(WorkProposal.Assignment::issue)
                .containsExactly("AA1.1");
        final WorkProposal.Assignment sub =
                proposal.repositories().getFirst().subAgents().getFirst();
        assertThat(sub.kind()).as("only implementation starts now").isEqualTo(WorkProposal.HELPER);
        assertThat(sub.choice()).as("known participants default to retention").isEqualTo("KEEP");
        assertThat(sub.brief())
                .as("only identity, title and acceptance paragraph enter the brief")
                .contains("AA1.1", "Open child", "Keep the data.")
                .doesNotContain("Private notes", "SECRET DESCRIPTION");
        assertThat(proposal.modes())
                .as("mode preference stays ordered")
                .containsExactly("AGENT", "SHELL");
        assertThat(proposal.repositories())
                .as("model preference follows file order rather than lexical order")
                .allSatisfy(
                        repo -> {
                            assertThat(repo.main().agent())
                                    .as("first offered agent")
                                    .isEqualTo("zeta");
                            assertThat(repo.main().model())
                                    .as("model of the first agent")
                                    .isEqualTo("large");
                        });
        assertThat(proposal.comment()).as("the operator has not commented").isEmpty();
        assertThat(proposal.readingRounds()).as("the default reading bound").isEqualTo(2);
        assertThat(proposal.issueReadingRounds()).as("no unsolicited overrides").isEmpty();
        assertThat(proposal.coordinator())
                .as("no runtime coordinator is invented")
                .isEqualTo("START");
        assertThat(WorkProposal.propose(board(), rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("identities survive recomputation at the same revision")
                .isEqualTo(proposal);
    }

    @Test
    void openChildrenRemainWorkWhenTheirNamedParentIsClosed() {
        // A closed parent's state must not silently discard an open sub-issue's work.
        final Board original = board();
        final Board board =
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
                                        List.of("AA1", "AA1.1"),
                                        "",
                                        null)),
                        List.of(
                                issue("AA1", "alpha", "Closed parent", "Finished", null, ""),
                                issue("AA1.1", "alpha", "Open child", "Backlog", "AA1", "")),
                        original.repositories());
        final WorkProposal.Repository repository =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building")
                        .repositories()
                        .getFirst();
        assertThat(repository.issues())
                .as("only the open child remains in scope")
                .containsExactly("AA1.1");
        assertThat(repository.subAgents())
                .as("the child still has its own builder")
                .extracting(WorkProposal.Assignment::issue)
                .containsExactly("AA1.1");
    }

    @Test
    void theMainProposalShowsTheRulesOrderWithinTheBriefBound() {
        // The operator must see the rule's instructions before accepting a participant.
        final Board board = board();
        assertThat(
                        WorkProposal.propose(board, rules(WorkRule.Per.STORY), "ST1", "Building")
                                .repositories()
                                .getFirst()
                                .main()
                                .brief())
                .as("the proposed main carries the configured order")
                .isEqualTo(rules(WorkRule.Per.STORY).rules().get("Building").order());
        final WorkRule rule = rules(WorkRule.Per.STORY).rules().get("Building");
        final WorkRule large =
                new WorkRule(
                        rule.from(),
                        rule.done(),
                        null,
                        null,
                        rule.per(),
                        rule.modes(),
                        "x".repeat(4001),
                        rule.models(),
                        Roles.forRule(null, null));
        final Work oversized = new Work(Map.of("Building", large), List.of());
        assertThatThrownBy(() -> WorkProposal.propose(board, oversized, "ST1", "Building"))
                .as("the main's brief has the same bound as helpers")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aLongMultilineAcceptanceParagraphIsRefusedWithoutTakingTheStack() {
        // A repository paragraph must produce a bounded refusal instead of crashing the planner.
        final Board original = board();
        final Board board =
                new Board(
                        original.revision(),
                        original.workflow(),
                        original.stories(),
                        List.of(
                                issue(
                                        "AA1",
                                        "alpha",
                                        "Parent",
                                        "Backlog",
                                        null,
                                        "**What must be true.** Keep\n" + "a\n".repeat(20000)),
                                issue("AA1.1", "alpha", "Child", "Backlog", "AA1", ""),
                                issue("BB1", "beta", "Other", "Backlog", null, ""),
                                issue("CC1", "alpha", "Closed", "Finished", null, "")),
                        original.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.STORY), "ST1", "Building"))
                .as("long multiline criteria are refused through the work contract")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void storyWorkUsesTheRepositoryTheRuleNamesEvenWhenItHasNoIssuesThere() {
        // Picking an issue's repository for story work starts the main task in the wrong checkout.
        final WorkProposal proposal =
                WorkProposal.propose(board(), rules(WorkRule.Per.STORY), "ST1", "Building");
        assertThat(proposal.repositories()).as("one story task").hasSize(1);
        assertThat(proposal.repositories().getFirst().repository())
                .as("the repository the rule names, not the project's own")
                .isEqualTo("alpha");
        assertThat(proposal.repositories().getFirst().issues())
                .as("all open issues once")
                .containsExactly("AA1", "AA1.1", "BB1");
    }

    @Test
    void onlyAnExplicitRunRecordChangesTheCoordinatorProposal() {
        // Inferring a run from a state would tell a coordinator that does not exist.
        final WorkProposal.RunningWork runs =
                new WorkProposal.RunningWork() {
                    /** Supplies no active task for this scenario. */
                    @Override
                    public List<String> tasks(final String story) {
                        return List.of();
                    }

                    /** Supplies an existing coordinator independently of story state. */
                    @Override
                    public boolean coordinatorActive() {
                        return true;
                    }
                };
        assertThat(
                        WorkProposal.propose(
                                        board(), rules(WorkRule.Per.STORY), "ST1", "Building", runs)
                                .coordinator())
                .as("the coordinator supplied by the run")
                .isEqualTo("TELL");
    }

    @Test
    void missingStoriesAndUnknownOrDisallowedTargetsCannotProduceWork() {
        // A missing or unsound rule must never authorize tasks.
        final Board board = board();
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.STORY), "ST9", "Building"))
                .as("an absent story")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).name())
                                        .as("typed absence")
                                        .isEqualTo("NoSuchStory"));
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.STORY), "ST1", "secret target"))
                .as("unchecked target text is not echoed")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).parameters())
                                        .as("fixed invalid settings detail")
                                        .containsOnlyKeys("detail")
                                        .doesNotContainValue("secret target"));
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.STORY), "ST1", "Review"))
                .as("a known waiting target has no rule")
                .isInstanceOf(WorkRefusal.class);
        final Board wrongFrom =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Review",
                                        "High",
                                        null,
                                        List.of("AA1"),
                                        "",
                                        null)),
                        board.issues(),
                        board.repositories());
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        wrongFrom, rules(WorkRule.Per.STORY), "ST1", "Building")))
                .as("the story's own state is no bar: its issues standing in from are worked")
                .isNotEmpty();
        final Board noIssues =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Story", "Review", "High", null, List.of(), "",
                                        null)),
                        board.issues(),
                        board.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        noIssues, rules(WorkRule.Per.STORY), "ST1", "Building"))
                .as("a story without open issues is judged by its own state")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(
                                                String.valueOf(
                                                        ((WorkRefusal) error)
                                                                .parameters()
                                                                .get("reason")))
                                        .contains("The rule does not allow work from this state."));
        final WorkRule bad =
                new WorkRule(
                        List.of("Backlog"),
                        "Unknown",
                        null,
                        null,
                        WorkRule.Per.STORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("agent", "model"),
                        Roles.forRule(null, null));
        final Work unsound = new Work(Map.of("Building", bad), List.of());
        assertThatThrownBy(() -> WorkProposal.propose(board, unsound, "ST1", "Building"))
                .as("an unsound rule is never used")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void missingIssuesAndRepositoryWorkWithoutIssuesAreRefused() {
        // Silently omitting an issue would lose work the story requires.
        final Board original = board();
        final Board missing =
                new Board(
                        original.revision(),
                        original.workflow(),
                        original.stories(),
                        List.of(),
                        original.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        missing, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("all story references must resolve")
                .isInstanceOf(WorkRefusal.class);
        final Board empty =
                new Board(
                        original.revision(),
                        original.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Empty", "Backlog", "High", null, List.of(), "",
                                        null)),
                        List.of(),
                        original.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        empty, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("repository work needs a repository with open work")
                .isInstanceOf(WorkRefusal.class);
        assertThat(
                        WorkProposal.propose(empty, rules(WorkRule.Per.STORY), "ST1", "Building")
                                .repositories()
                                .getFirst()
                                .repository())
                .as("a story without issues still uses the rule's repository")
                .isEqualTo("alpha");
    }

    @Test
    void aSubIssueTheStoryNamesWithoutItsParentIsWorkedAsAnIssueOfItsOwn() {
        // Skipped for having a parent outside the story, its work would silently go undone.
        final Board original = board();
        final Story story = original.stories().getFirst();
        final Board board =
                new Board(
                        original.revision(),
                        original.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        List.of("AA1.1", "BB1"),
                                        story.description(),
                                        null)),
                        original.issues(),
                        original.repositories());

        final WorkProposal proposal =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");

        assertThat(proposal.repositories())
                .as("the sub-issue's repository works it")
                .anySatisfy(
                        repository ->
                                assertThat(repository.issues())
                                        .as("named once")
                                        .containsExactly("AA1.1"));
    }

    @Test
    void aMixedStoryProposesOnlyItsAgentIssuesAndNamesThoseAPersonWorks() {
        // An agent's task over an issue a person works would change what that person is doing.
        final Board board = ManualIssues.of(board(), "BB1");

        final WorkProposal proposal =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");

        assertThat(proposal.repositories())
                .as("only the repository with an agent's issue gets a task")
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("alpha");
        assertThat(proposal.repositories())
                .as("no task names the issue a person works")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("AA1", "AA1.1");
        assertThat(proposal.manual())
                .as("the issue a person works is named, so the window can say so")
                .containsExactly("BB1");
    }

    @Test
    void aSubIssueIsLeftOutWithItsParentWhenAPersonWorksIt() {
        // A builder for a sub-issue of a person's issue would be an agent working that issue.
        final Board board = ManualIssues.of(board(), "AA1");

        final WorkProposal proposal =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");

        assertThat(proposal.repositories())
                .as("only the other repository's agent issue gets a task")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("BB1");
        assertThat(proposal.repositories())
                .as("no builder for the sub-issue")
                .flatExtracting(WorkProposal.Repository::subAgents)
                .isEmpty();
        assertThat(proposal.manual())
                .as("parent and sub-issue named")
                .containsExactly("AA1", "AA1.1");
    }

    @Test
    void aStoryWhoseOpenIssuesAPersonWorksAllProposesNoTask() {
        // Story-wide work over issues people work would hand them to an agent all the same.
        for (final WorkRule.Per per : WorkRule.Per.values()) {
            final Board board = ManualIssues.of(board(), "AA1", "BB1");

            assertThatThrownBy(() -> WorkProposal.propose(board, rules(per), "ST1", "Building"))
                    .as("no task for a story only people work, per " + per)
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessageContaining("AA1")
                    .hasMessageContaining("AA1.1")
                    .hasMessageContaining("BB1")
                    .extracting(e -> ((WorkRefusal) e).name())
                    .isEqualTo("WorkNotAllowed");
        }
    }

    @Test
    void aPersonsIssueFurtherBackDoesNotHoldBackTheAgentsWork() {
        // A story held in Idea by a person's issue would never start its agent's ready issue.
        final Board board = staggered(Worker.AGENT, Worker.MANUAL);

        final WorkProposal proposal =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");

        assertThat(proposal.repositories())
                .as("the agent's issue in Backlog gets its task")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("AA1");
        assertThat(proposal.manual()).as("the person's issue is named").containsExactly("BB1");
    }

    @Test
    void anAgentsIssueFurtherBackStillHoldsTheStoryBack() {
        // An agent's issue started from a state its rule does not allow skips the work before it.
        final Board board = staggered(Worker.MANUAL, Worker.AGENT);

        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("the agent's issue in Idea is not ready for Building")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aRepositoryOfASmallAndAHarmIssueIsProposedHarmsChoiceAndEachHelperItsOwn() {
        // A main proposed the light choice of the small issue beside one that can do harm would
        // build the harmful change carelessly.
        final Board board =
                risked(board(), Map.of("AA1", Risk.SMALL, "AA1.1", Risk.HARM, "BB1", Risk.SMALL));
        final WorkProposal proposal =
                WorkProposal.propose(
                        board, risked(rules(WorkRule.Per.REPOSITORY)), "ST1", "Building");
        final WorkProposal.Main alpha = proposal.repositories().getFirst().main();
        assertThat(List.of(alpha.agent(), alpha.model()))
                .as("the main of a repository holding a harm issue takes harm's model")
                .containsExactly("omega", "huge");
        assertThat(alpha.effort()).as("and harm's effort").isEqualTo("max");
        assertThat(alpha.basis()).as("named as harm's").isEqualTo("Building, risk harm");
        final WorkProposal.Assignment builder =
                proposal.repositories().getFirst().subAgents().getFirst();
        assertThat(List.of(builder.issue(), builder.model(), builder.basis()))
                .as("the harm sub-issue's builder takes harm's choice")
                .containsExactly("AA1.1", "huge", "Building, risk harm");
        final WorkProposal.Main beta = proposal.repositories().get(1).main();
        assertThat(List.of(beta.agent(), beta.model(), beta.basis()))
                .as("the repository of only a small issue takes small's choice")
                .containsExactly("alpha", "small", "Building, risk small");
        assertThat(beta.effort()).as("small's effort").isEqualTo("low");
    }

    @Test
    void theMainOffersTheRulesAgentsInTheRulesOrderWithTheProposedFirst() {
        // The window preselects the first offered agent ready on the machine; another order would
        // pass over the agent the rule prefers, or preselect one the rule does not offer.
        final WorkProposal.Main plain =
                WorkProposal.propose(board(), rules(WorkRule.Per.REPOSITORY), "ST1", "Building")
                        .repositories()
                        .getFirst()
                        .main();
        assertThat(plain.offered())
                .as("the rule's models in its file order, not lexical order")
                .containsExactly(
                        new WorkProposal.Offer("zeta", "large"),
                        new WorkProposal.Offer("alpha", "small"));
        final Board board =
                risked(board(), Map.of("AA1", Risk.SMALL, "AA1.1", Risk.HARM, "BB1", Risk.SMALL));
        final WorkProposal proposal =
                WorkProposal.propose(
                        board, risked(rules(WorkRule.Per.REPOSITORY)), "ST1", "Building");
        assertThat(proposal.repositories().getFirst().main().offered())
                .as("a harm issue's main offers harm's models, its proposed agent first")
                .containsExactly(
                        new WorkProposal.Offer("omega", "huge"),
                        new WorkProposal.Offer("zeta", "large"));
        assertThat(proposal.repositories().get(1).main().offered())
                .as("a small issue's main offers small's models alone")
                .containsExactly(new WorkProposal.Offer("alpha", "small"));
    }

    @Test
    void aStoryOfNoOpenIssueIsProposedTheOrdinaryChoice() {
        // A story's own work with no issue to weigh must still get a choice, the ordinary one.
        final Board original = risked(board(), Map.of());
        final Board board =
                new Board(
                        original.revision(),
                        original.workflow(),
                        List.of(
                                new Story(
                                        "ST1", "Story", "Backlog", "High", null, List.of(), "",
                                        null)),
                        original.issues(),
                        original.repositories());
        final WorkProposal.Main main =
                WorkProposal.propose(board, risked(rules(WorkRule.Per.STORY)), "ST1", "Building")
                        .repositories()
                        .getFirst()
                        .main();
        assertThat(List.of(main.agent(), main.model(), main.basis()))
                .as("the rule's own first model, named as ordinary")
                .containsExactly("zeta", "large", "Building, risk ordinary");
        assertThat(main.effort()).as("the rule names no effort for ordinary").isNull();
    }

    /** The rules with the one for Building naming harm and small. */
    static Work risked(final Work work) {
        final WorkRule plain = work.rules().get("Building");
        final Map<String, String> harm = new LinkedHashMap<>();
        harm.put("omega", "huge");
        harm.put("zeta", "large");
        final WorkRule rule =
                new WorkRule(
                        plain.from(),
                        plain.done(),
                        plain.then(),
                        plain.blocked(),
                        plain.per(),
                        plain.modes(),
                        plain.order(),
                        plain.models(),
                        Map.of(
                                Risk.HARM,
                                new WorkRule.ForRisk(harm, "max"),
                                Risk.SMALL,
                                new WorkRule.ForRisk(Map.of("alpha", "small"), "low")),
                        null,
                        Roles.forRule(plain.blocked(), null),
                        plain.repository());
        return new Work(Map.of("Building", rule), List.of());
    }

    /** The board with the issues given their risks. */
    static Board risked(final Board board, final Map<String, Risk> risks) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        new Issue(
                                                i.id(),
                                                i.repository(),
                                                i.title(),
                                                i.state(),
                                                i.size(),
                                                i.blockedBy(),
                                                i.parent(),
                                                i.link(),
                                                i.text(),
                                                i.worker(),
                                                risks.getOrDefault(i.id(), i.risk())))
                        .toList(),
                board.repositories());
    }

    /** A story in Idea: AA1 in Backlog, BB1 in Idea, each with the worker given. */
    private static Board staggered(final Worker inBacklog, final Worker inIdea) {
        final Board original = board();
        return new Board(
                original.revision(),
                new Workflow(
                                List.of("Idea", "Backlog", "Building", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Idea",
                                "High",
                                null,
                                List.of("AA1", "BB1"),
                                "",
                                null)),
                List.of(
                        new Issue(
                                "AA1",
                                "alpha",
                                "Ready",
                                "Backlog",
                                null,
                                List.of(),
                                null,
                                null,
                                "",
                                inBacklog,
                                Risk.ORDINARY),
                        new Issue(
                                "BB1",
                                "beta",
                                "Behind",
                                "Idea",
                                null,
                                List.of(),
                                null,
                                null,
                                "",
                                inIdea,
                                Risk.ORDINARY)),
                original.repositories());
    }

    @Test
    void aStoryProposesOnlyItsLeastAdvancedIssuesTheRuleTakesFrom() {
        // An issue already read and in Review built again would be worked twice and moved back.
        final Board board = with(board(), Map.of("BB1", "Review"));
        assertThat(
                        WorkProposal.propose(
                                        board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building")
                                .repositories())
                .as("only the issues in Backlog are proposed")
                .flatExtracting(WorkProposal.Repository::issues)
                .containsExactly("AA1", "AA1.1");
        final Board allRead =
                with(board(), Map.of("AA1", "Review", "AA1.1", "Review", "BB1", "Review"));
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        allRead, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("a story stated in Backlog whose issues all stand in Review builds none again")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aProposalForNamedIssuesNamesThemAlone() {
        // Work proposed for issues the person did not move starts agents nobody asked for.
        final Board board = board();
        final WorkProposal proposal =
                WorkProposal.propose(
                        board,
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building",
                        story -> List.of(),
                        List.of("BB1"));
        assertThat(proposal.repositories())
                .as("one repository, for the named issue alone")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("beta", List.of("BB1")));
    }

    @Test
    void nothingToStartNamesEachOpenIssueWithItsStateAndWhereTheRuleTakesFrom() {
        // Prevents a person who cannot tell why the story's work does not start.
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog", "Rework"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build {story}; issues {issues}.",
                        Map.of("zeta", "large"),
                        Roles.forRule(null, null));
        final Board board =
                new Board(
                        new Revision("board@1"),
                        new Workflow(
                                        List.of(
                                                "Idea",
                                                "Backlog",
                                                "Rework",
                                                "Implementing",
                                                "Review",
                                                "Finished"),
                                        List.of(),
                                        List.of("Finished"))
                                .marked(List.of("Implementing"), "Review"),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null)),
                        List.of(
                                issue("AA1", "alpha", "Done", "Finished", null, ""),
                                issue("AA2", "alpha", "Open", "Idea", null, "")),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("project", "alpha")));
        final Work work = new Work(Map.of("Implementing", rule), List.of());
        assertThatThrownBy(() -> WorkProposal.propose(board, work, "ST1", "Implementing"))
                .as("the refusal says where the open issue stands and where the rule takes from")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(((WorkRefusal) error).parameters())
                                        .as("the refusal keeps its parameters and names the states")
                                        .containsEntry("from", "Backlog")
                                        .containsEntry("to", "Implementing")
                                        .containsEntry(
                                                "reason",
                                                "AA2 stands in Idea; Implementing takes from"
                                                        + " Backlog and Rework."));
    }

    @Test
    void aStoryReadingAWorkingStateIsProposedThereByItsFreeIssueStandingWhereTheRuleTakesFrom() {
        // Harm: a story whose blocked issue became free while another of its issues is built
        // cannot get its work into that working state again, as if the story had a state of its
        // own beside its issues.
        final WorkProposal proposal =
                WorkProposal.propose(building("AA0"), implementing(), "ST1", "Implementing");
        assertThat(offered(proposal))
                .as("only the free issue in Backlog is offered, never the one being built")
                .containsExactly("AA2");
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        building("AA1"), implementing(), "ST1", "Implementing"))
                .as("an issue whose blocker is not done is still not offered")
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(
                                                String.valueOf(
                                                        ((WorkRefusal) error)
                                                                .parameters()
                                                                .get("reason")))
                                        .as("the refusal names the held issue")
                                        .contains("AA2"));
    }

    @Test
    void aHeldIssueTheRuleWouldNotTakeOnceFreeIsNotNamedBesideTheIssuesStandingElsewhere() {
        // Harm: the refusal promises that the held issue's work starts once its blocker is done,
        // while the rule would not take it from the state it stands in.
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        building("AA1", "Review"),
                                        implementing(),
                                        "ST1",
                                        "Implementing"))
                .isInstanceOf(WorkRefusal.class)
                .satisfies(
                        error ->
                                assertThat(
                                                String.valueOf(
                                                        ((WorkRefusal) error)
                                                                .parameters()
                                                                .get("reason")))
                                        .as("the issue standing in Implementing is named")
                                        .contains("AA1")
                                        .as("the held issue outside from is not")
                                        .doesNotContain("AA2"));
    }

    /**
     * A story reading Implementing: AA1 in Implementing, AA0 closed, and AA2 in Backlog blocked by
     * {@code blocker}.
     */
    private static Board building(final String blocker) {
        return building(blocker, "Backlog");
    }

    /** The work rules of {@link #building}: a build from Backlog or Rework, per repository. */
    private static Work implementing() {
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog", "Rework"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build {story}; issues {issues}.",
                        Map.of("zeta", "large"),
                        Roles.forRule(null, null));
        return new Work(Map.of("Implementing", rule), List.of());
    }

    /** As {@link #building(String)}, with AA2 in {@code state}. */
    private static Board building(final String blocker, final String state) {
        return new Board(
                new Revision("board@1"),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Backlog",
                                        "Rework",
                                        "Implementing",
                                        "Review",
                                        "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Implementing"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Implementing",
                                "High",
                                null,
                                List.of("AA0", "AA1", "AA2"),
                                "",
                                null)),
                List.of(
                        issue("AA0", "alpha", "Done", "Finished", null, ""),
                        issue("AA1", "alpha", "Built", "Implementing", null, ""),
                        new Issue(
                                "AA2",
                                "alpha",
                                "Freed",
                                state,
                                null,
                                List.of(blocker),
                                null,
                                null,
                                "")),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("project", "alpha")));
    }

    @Test
    void aNamedIssueListThatIsEmptyRepeatsOrNamesWhatTheRuleCannotWorkIsRefused() {
        // An issue started that is not the story's, not in a state the rule takes from, worked
        // by a person, or named twice would start work no one asked for or two agents on one.
        final Board board = board();
        final Map<String, Board> boards = new LinkedHashMap<>();
        final Map<String, List<String>> lists = new LinkedHashMap<>();
        lists.put("none", List.of());
        lists.put("twice", List.of("BB1", "BB1"));
        lists.put("unknown", List.of("ZZ9"));
        lists.put("closed", List.of("AA1.2"));
        lists.put("another repository's child", List.of("AA1.3"));
        lists.put("closed parent", List.of("CC1"));
        for (final String name : lists.keySet()) {
            boards.put(name, board);
        }
        lists.put("a person's", List.of("BB1"));
        boards.put("a person's", ManualIssues.of(board, "BB1"));
        lists.put("in Review", List.of("BB1"));
        boards.put("in Review", with(board, Map.of("BB1", "Review")));
        for (final String name : lists.keySet()) {
            assertThatThrownBy(
                            () ->
                                    WorkProposal.propose(
                                            boards.get(name),
                                            rules(WorkRule.Per.REPOSITORY),
                                            "ST1",
                                            "Building",
                                            story -> List.of(),
                                            lists.get(name)))
                    .as("the list naming %s", name)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRuleWhoseRoleReadsAnothersWorkIsNeverProposedByHand() {
        // Harm: a task at another task's work is ordered with no place to read, which Porelo
        // refuses or, worse, the planner serves as an order it cannot make.
        final Board board = reading(with(board(), Map.of("BB1", "Review")));
        final Map<String, WorkRule> rules =
                new LinkedHashMap<>(reading(rules(WorkRule.Per.REPOSITORY)).rules());
        final WorkRule reading = rules.get("Reading");
        rules.put(
                "Reading",
                new WorkRule(
                        reading.from(),
                        reading.done(),
                        reading.then(),
                        reading.blocked(),
                        reading.per(),
                        reading.modes(),
                        reading.order(),
                        reading.models(),
                        Roles.REVIEWER));
        final Work work = new Work(rules, List.of());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board,
                                        work,
                                        "ST1",
                                        "Reading",
                                        story -> List.of(),
                                        List.of("BB1")))
                .as("the reviewer's rule offers its task only where the work waits")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("reads where the work waits");
    }

    @Test
    void aReadingIsProposedByHandForAnIssueInReviewWithItsOwnReader() {
        // An issue in Review that cannot be read again by hand can only be passed unread.
        final Board board = reading(with(board(), Map.of("BB1", "Review")));
        final WorkProposal proposal =
                WorkProposal.propose(
                        board,
                        reading(rules(WorkRule.Per.REPOSITORY)),
                        "ST1",
                        "Reading",
                        story -> List.of(),
                        List.of("BB1"));
        assertThat(proposal.repositories())
                .as("one reading, of the named issue alone")
                .extracting(WorkProposal.Repository::issues)
                .containsExactly(List.of("BB1"));
        assertThat(proposal.repositories().getFirst().main().role().reads())
                .as("the task reads; it does not build")
                .isTrue();
        assertThat(proposal.repositories().getFirst().subAgents())
                .as("a reading has no helpers")
                .isEmpty();
    }

    /** The board with the given issues warned, those in {@code states} moved there too. */
    static Board warned(
            final Board board,
            final Map<String, Warning> warnings,
            final Map<String, String> states) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        i.title(),
                                                        states.getOrDefault(i.id(), i.state()),
                                                        i.size(),
                                                        i.blockedBy(),
                                                        i.parent(),
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk())
                                                .withWarnings(
                                                        warnings.containsKey(i.id())
                                                                ? List.of(warnings.get(i.id()))
                                                                : List.of()))
                        .toList(),
                board.repositories());
    }

    @Test
    void anIssueWarnedAboutItsParentIsHeldWithItsTextWhileTheOthersAreProposed() {
        // A hand edit of a parent must not slip the issue into work under rules it escapes.
        final WorkProposal proposal =
                WorkProposal.propose(
                        warned(board(), Map.of("BB1", Warning.parentOutsideProject()), Map.of()),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");
        assertThat(proposal.repositories())
                .as("only alpha's issues are worked")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", List.of("AA1", "AA1.1")));
        assertThat(proposal.held())
                .as("the warned issue is named with its warning")
                .containsExactly(
                        new WorkProposal.Held(
                                "BB1", "BB1: " + Warning.parentOutsideProject().text()));
    }

    @Test
    void anIssueInAStateOutsideTheWorkflowIsHeldWithItsSubIssuesAndItsSiblingsStillChosen() {
        // A state the workflow does not know must never count as the least advanced one, and work
        // under a parent a person stopped by hand must not start while the parent stays stopped.
        final WorkProposal proposal =
                WorkProposal.propose(
                        warned(
                                board(),
                                Map.of("AA1", Warning.stateOutsideWorkflow()),
                                Map.of("AA1", "Parked")),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");
        assertThat(proposal.repositories())
                .as("only the other repository's issue in Backlog is worked")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("beta", List.of("BB1")));
        assertThat(proposal.held())
                .as("the issue in doubt is held, and its sub-issue with the parent's words")
                .containsExactly(
                        new WorkProposal.Held(
                                "AA1", "AA1: " + Warning.stateOutsideWorkflow().text()),
                        new WorkProposal.Held(
                                "AA1.1",
                                "AA1.1: it stands under AA1, which is held back. AA1: "
                                        + Warning.stateOutsideWorkflow().text()));
    }

    @Test
    void anIssueItsTrackerHasClosedUnderAnOpenStateIsHeldAndOneOpenUnderAClosedStateIsNot() {
        // Harm: work started on an issue a person or a merge closed on GitHub while its Status
        // still names an open state; or an issue held for a warning that holds nothing.
        final WorkProposal closed =
                WorkProposal.propose(
                        warned(board(), Map.of("BB1", Warning.closedUnderOpenState()), Map.of()),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");
        final WorkProposal open =
                WorkProposal.propose(
                        warned(board(), Map.of("BB1", Warning.openUnderClosedState()), Map.of()),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");

        assertThat(closed.held())
                .as("the closed one held with its warning")
                .containsExactly(
                        new WorkProposal.Held(
                                "BB1", "BB1: " + Warning.closedUnderOpenState().text()));
        assertThat(offered(closed)).as("and not offered").doesNotContain("BB1");
        assertThat(open.held()).as("the open one holds nothing").isEmpty();
        assertThat(offered(open)).as("and is offered as it stands").contains("BB1");
    }

    @Test
    void anIssueWhoseWorkerOrRiskThePlannerDoesNotKnowIsHeldWithItsWarning() {
        // An issue a person meant to work, or meant to be worked with care, must not reach an
        // agent as an ordinary agent's issue because its field holds a value the planner lacks.
        final WorkProposal proposal =
                WorkProposal.propose(
                        warned(
                                board(),
                                Map.of(
                                        "BB1",
                                        Warning.unknownWorker(),
                                        "AA1.1",
                                        Warning.unknownRisk()),
                                Map.of()),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");
        assertThat(proposal.repositories())
                .as("only the parent whose own fields are known is worked")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("alpha", List.of("AA1")));
        assertThat(proposal.held())
                .as("each named with its warning")
                .containsExactlyInAnyOrder(
                        new WorkProposal.Held("AA1.1", "AA1.1: " + Warning.unknownRisk().text()),
                        new WorkProposal.Held("BB1", "BB1: " + Warning.unknownWorker().text()));
        // Harm: the parent's task run with less care than the person meant for a part of it.
        assertThat(proposal.repositories().getFirst().main().basis())
                .as("the parent's task chosen at the most care, for its part held over its risk")
                .isEqualTo("Building, risk harm");
    }

    @Test
    void anIssueBlockedByOneOutsideTheWorkflowIsHeldAsWaitingOnIt() {
        // Harm: an issue whose blocker a person set to a state the workflow lacks is worked, as
        // if that blocker were done.
        // Its sub-issue stands under a held parent and is held too, so nothing is left to start.
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        waiting(
                                                warned(
                                                        board(),
                                                        Map.of(
                                                                "AA1",
                                                                Warning.stateOutsideWorkflow()),
                                                        Map.of("AA1", "Parked")),
                                                "BB1",
                                                List.of("AA1"),
                                                List.of()),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building"))
                .as("the blocker held, its sub-issue under it, the blocked issue as waiting on it")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA1.1: it stands under AA1")
                .hasMessageContaining("BB1 waits on AA1");
    }

    @Test
    void anIssueCarryingAnyKindTheGitHubStoreWarnsWithIsHeldWhileTheOthersAreProposed() {
        // Harm: work starts on an issue a person edited by hand into what the board cannot hold -
        // a story label in another repository, a cut parent or blocker, an item read in part.
        for (final Warning warning : HeldBoards.HAND_EDITS) {
            final WorkProposal proposal =
                    WorkProposal.propose(
                            warned(board(), Map.of("BB1", warning), Map.of()),
                            rules(WorkRule.Per.REPOSITORY),
                            "ST1",
                            "Building");
            assertThat(proposal.repositories())
                    .as("only alpha's issues are worked beside an issue warned " + warning.kind())
                    .extracting(
                            WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("alpha", List.of("AA1", "AA1.1")));
            assertThat(proposal.held())
                    .as("the issue warned " + warning.kind() + ", named with its warning")
                    .containsExactly(new WorkProposal.Held("BB1", "BB1: " + warning.text()));
        }
    }

    @Test
    void anIssueWithoutAPriorityIsStillProposed() {
        // A warning that touches nothing a work rule reads must not stop the work.
        final WorkProposal proposal =
                WorkProposal.propose(
                        warned(board(), Map.of("BB1", Warning.noPriority()), Map.of()),
                        rules(WorkRule.Per.REPOSITORY),
                        "ST1",
                        "Building");
        assertThat(proposal.repositories())
                .as("both repositories are worked")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", List.of("AA1", "AA1.1")),
                        org.assertj.core.groups.Tuple.tuple("beta", List.of("BB1")));
        assertThat(proposal.held()).as("nothing is held").isEmpty();
    }

    @Test
    void aStartNamingAHeldIssueIsRefusedWithItsWarning() {
        // A person's pick must not reach what the story's own work leaves out.
        final Board board =
                warned(board(), Map.of("BB1", Warning.blockerOutsideProject()), Map.of());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board,
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        story -> List.of(),
                                        List.of("BB1")))
                .as("the named issue is held back")
                .isInstanceOf(WorkRefusal.class)
                .hasMessage("BB1: " + Warning.blockerOutsideProject().text());
    }

    @Test
    void aStoryHeldBackOffersNoneOfItsIssues() {
        // A story whose state is in doubt must not start work on any of its issues.
        final Board plain = board();
        final Board board =
                new Board(
                        plain.revision(),
                        plain.workflow(),
                        List.of(
                                plain.stories()
                                        .getFirst()
                                        .withWarnings(List.of(Warning.stateOutsideWorkflow()))),
                        plain.issues(),
                        plain.repositories());
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("the story is held back")
                .isInstanceOf(WorkRefusal.class)
                .hasMessage("ST1: " + Warning.stateOutsideWorkflow().text());
    }

    @Test
    void anIdOnTwoIssuesIsHeldWithWordsNamingBothRepositories() {
        // One id naming two issues would start a task on whichever was found first.
        final Board plain = board();
        final List<Issue> issues = new java.util.ArrayList<>();
        for (final Issue issue : plain.issues()) {
            issues.add(
                    issue.id().equals("BB1")
                            ? issue.withWarnings(List.of(Warning.idTwice()))
                            : issue);
        }
        issues.add(
                issue("BB1", "alpha", "Same id", "Backlog", null, "")
                        .withWarnings(List.of(Warning.idTwice())));
        final Board board =
                new Board(
                        plain.revision(),
                        plain.workflow(),
                        plain.stories(),
                        issues,
                        plain.repositories());
        final WorkProposal proposal =
                WorkProposal.propose(board, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");
        assertThat(proposal.repositories())
                .as("only the issues of one id each are worked")
                .extracting(WorkProposal.Repository::repository, WorkProposal.Repository::issues)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha", List.of("AA1", "AA1.1")));
        assertThat(proposal.held())
                .as("the id is held with both repositories named")
                .containsExactly(
                        new WorkProposal.Held(
                                "BB1",
                                "BB1 names an issue in beta and alpha; it can be neither worked"
                                        + " nor moved until one id is changed."));
    }

    @Test
    void aReadingOfTheStoryHoldsAnIssueThatWaits() {
        // Harm: a reading the story's own Start picks reads an issue whose blocker is open.
        final Board waits =
                reading(
                        waiting(
                                with(
                                        board(),
                                        Map.of(
                                                "AA1",
                                                "Finished",
                                                "AA1.1",
                                                "Finished",
                                                "BB1",
                                                "Review",
                                                "CC1",
                                                "Finished")),
                                "BB1",
                                List.of(),
                                far(false)));
        final Board review =
                new Board(
                        waits.revision(),
                        waits.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Review",
                                        "High",
                                        null,
                                        List.of("AA1", "AA1.1", "BB1", "CC1"),
                                        "",
                                        null)),
                        waits.issues(),
                        waits.repositories());

        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        review,
                                        reading(rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Reading"))
                .as("the reading the story picks")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("BB1 waits on other-org/elsewhere#7");
    }

    @Test
    void aStoryWhoseOtherIssuesAPersonWorksIsRefusedNamingTheHeldOne() {
        // Harm: the refusal names only the person's issues, hiding the wait that holds the rest.
        Board board = waiting(board(), "BB1", List.of(), far(false));
        board =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues().stream()
                                .map(
                                        i ->
                                                i.id().equals("BB1")
                                                        ? i
                                                        : new Issue(
                                                                i.id(),
                                                                i.repository(),
                                                                i.title(),
                                                                i.state(),
                                                                i.size(),
                                                                i.blockedBy(),
                                                                i.parent(),
                                                                i.link(),
                                                                i.text(),
                                                                org.fuin.porelo.planner.store.Worker
                                                                        .MANUAL,
                                                                i.risk()))
                                .toList(),
                        board.repositories());
        final Board manual = board;

        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        manual, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("nothing an agent may start")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("BB1 waits on other-org/elsewhere#7");
    }

    /** The board with one issue's blockers on the board and waits outside it set. */
    static Board waiting(
            final Board board,
            final String id,
            final List<String> blockedBy,
            final List<Wait> waitsOn) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        !i.id().equals(id)
                                                ? i
                                                : new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        i.title(),
                                                        i.state(),
                                                        i.size(),
                                                        blockedBy,
                                                        i.parent(),
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk(),
                                                        i.estimate(),
                                                        i.minutes(),
                                                        i.priority(),
                                                        i.warnings(),
                                                        waitsOn))
                        .toList(),
                board.repositories());
    }

    private static final java.net.URI FAR_LINK =
            java.net.URI.create("https://github.com/other-org/elsewhere/issues/7");

    private static List<Wait> far(final @Nullable Boolean done) {
        return List.of(new Wait("other-org/elsewhere#7", done, FAR_LINK));
    }

    private static List<String> offered(final WorkProposal proposal) {
        return proposal.repositories().stream()
                .flatMap(repository -> repository.issues().stream())
                .toList();
    }

    @Test
    void anIssueBlockedByAnOpenIssueOfTheBoardIsNotOfferedUntilItsBlockerCloses() {
        // Harm: an agent builds on work that is not there yet, its blocker still open beside it.
        final Board blocked = waiting(board(), "BB1", List.of("AA1"), List.of());

        final WorkProposal proposal =
                WorkProposal.propose(blocked, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");
        assertThat(offered(proposal))
                .as("the blocked issue held back, the rest offered")
                .containsExactly("AA1", "AA1.1");
        assertThat(proposal.held())
                .as("the held issue named with what it waits on")
                .containsExactly(
                        new WorkProposal.Held(
                                "BB1", "BB1 waits on AA1. Work on it starts once that is done."));
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        with(blocked, Map.of("AA1", "Finished")),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("offered once its blocker closed")
                .containsExactly("AA1.1", "BB1");
    }

    @Test
    void aBlockerInReviewOrClosedFreesTheIssueAndOneBackInReworkHoldsItAgain() {
        // Harm: an issue waits on a blocker its builder has finished until a person closes it, so
        // the story stalls; or a blocker sent back to rework is built on as if it were done.
        final Board board = reviewed(waiting(board(), "BB1", List.of("AA1"), List.of()));

        for (final String state : List.of("Review", "Finished")) {
            assertThat(Blockers.openBlockers(with(board, Map.of("AA1", state)), issue(board)))
                    .as("a blocker in %s holds nothing back", state)
                    .isEmpty();
        }
        for (final String state : List.of("Rework", "Building", "Backlog")) {
            assertThat(Blockers.openBlockers(with(board, Map.of("AA1", state)), issue(board)))
                    .as("a blocker in %s still holds the issue", state)
                    .containsExactly("AA1");
        }
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        with(board, Map.of("AA1", "Review")),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("offered once its blocker stands in review")
                .contains("BB1");
    }

    @Test
    void aBlockerInAMeasuredStateAfterReviewFreesTheIssueInTheProposalToo() {
        // Harm: an issue a draft calls free is never offered, as its blocker already went past
        // review.
        final Board board = reviewed(waiting(board(), "BB1", List.of("AA1"), List.of()));

        assertThat(
                        offered(
                                WorkProposal.propose(
                                        with(board, Map.of("AA1", "Finishing")),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("offered once its blocker is past review")
                .contains("BB1");
    }

    @Test
    void aBlockerInReviewStillHoldsWhereTheWorkflowHasNoReviewState() {
        // Harm: a workflow that names no review state frees an issue by a state's name alone.
        final Board board = waiting(board(), "BB1", List.of("AA1"), List.of());

        assertThat(Blockers.openBlockers(with(board, Map.of("AA1", "Review")), issue(board)))
                .as("only a closed state counts without a review rule")
                .containsExactly("AA1");
    }

    private static Issue issue(final Board board) {
        return board.issue("BB1").orElseThrow();
    }

    @Test
    void aBlockerHoldsAnIssueBackOnlyFromTheBuildingWork() {
        // Harm: a blocked issue never gets its analysis or estimate, so its story stalls before it
        // can be built; or the building work starts on an issue whose blocker is not done.
        final Board board = analysing(reviewed(waiting(board(), "BB1", List.of("AA1"), List.of())));

        assertThat(
                        WorkProposal.blockersHold(
                                board, analysing(rules(WorkRule.Per.REPOSITORY)), "Building"))
                .as("the building work")
                .isTrue();
        assertThat(
                        WorkProposal.blockersHold(
                                board, analysing(rules(WorkRule.Per.REPOSITORY)), "Analysing"))
                .as("an analysis")
                .isFalse();
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        board,
                                        analysing(rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Analysing")))
                .as("the analysis takes the blocked issue like any other")
                .contains("BB1");
        final WorkProposal building =
                WorkProposal.propose(
                        board, analysing(rules(WorkRule.Per.REPOSITORY)), "ST1", "Building");
        assertThat(offered(building))
                .as("the building work offers the free issues")
                .contains("AA1")
                .doesNotContain("BB1");
        assertThat(building.held())
                .as("and holds the blocked one, naming its blocker")
                .extracting(WorkProposal.Held::issue)
                .containsExactly("BB1");
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board,
                                        analysing(rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Building",
                                        story -> List.of(),
                                        List.of("BB1")))
                .as("a Start naming the blocked issue alone is refused")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA1");
    }

    @Test
    void aBlockerHoldsUnderEveryRuleWhereNoBacklogStateTellsTheBuildingWork() {
        // Harm: a workflow that cannot tell its building work apart starts it over an open blocker.
        final Board board = analysing(waiting(board(), "BB1", List.of("AA1"), List.of()));

        assertThat(
                        WorkProposal.blockersHold(
                                board, analysing(rules(WorkRule.Per.REPOSITORY)), "Analysing"))
                .isTrue();
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        board,
                                        analysing(rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Analysing")))
                .as("held as today")
                .doesNotContain("BB1");
    }

    /** The board with an analysis from Backlog, before Backlog, beside the building work. */
    private static Board analysing(final Board board) {
        final List<String> states = new ArrayList<>(board.workflow().states());
        states.add(states.indexOf("Backlog"), "Analysing");
        return new Board(
                board.revision(),
                new Workflow(
                                states,
                                board.workflow().phases(),
                                board.workflow().closed(),
                                board.workflow().measured())
                        .marked(
                                with(board.workflow().working(), "Analysing"),
                                board.workflow().review()),
                board.stories(),
                board.issues(),
                board.repositories());
    }

    /** The rules with one more, an analysis from Backlog. */
    private static Work analysing(final Work work) {
        final Map<String, WorkRule> rules = new LinkedHashMap<>(work.rules());
        rules.put(
                "Analysing",
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Analyze {story}; issues {issues}.",
                        Map.of("zeta", "large"),
                        Map.of(),
                        WorkRule.Result.ANALYSIS,
                        Roles.forRule(null, WorkRule.Result.ANALYSIS)));
        return new Work(rules, work.faults());
    }

    /** The board with a workflow whose review state is Review, followed by Rework. */
    private static Board reviewed(final Board board) {
        return new Board(
                board.revision(),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "Backlog",
                                        "Building",
                                        "Review",
                                        "Rework",
                                        "Finishing",
                                        "Finished"),
                                board.workflow().phases(),
                                board.workflow().closed(),
                                List.of("Building", "Review", "Finishing", "Finished"))
                        .marked(List.of("Building"), "Review"),
                board.stories(),
                board.issues(),
                board.repositories());
    }

    @Test
    void anIssueWaitingOutsideTheBoardIsOfferedOnlyWhileItsWaitIsDone() {
        // Harm: work starts on an issue whose blocker in another repository is open or unknown,
        // or a blocker reopened since the last board is taken as still done.
        final Board board = board();

        assertThat(
                        offered(
                                WorkProposal.propose(
                                        waiting(board, "BB1", List.of(), far(true)),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("a done wait")
                .contains("BB1");
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        waiting(board, "BB1", List.of(), far(false)),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("the same wait open again on the next board")
                .doesNotContain("BB1");
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        waiting(board, "BB1", List.of(), far(null)),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("a wait not read")
                .doesNotContain("BB1");
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        waiting(
                                                board,
                                                "BB1",
                                                List.of(),
                                                List.of(Wait.unreadable())),
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building")))
                .as("a wait on an issue not readable")
                .doesNotContain("BB1");
    }

    @Test
    void aStoryWhoseIssuesAllWaitIsRefusedNamingWhatEachWaitsOn() {
        // Harm: a refusal that names no wait leaves the person guessing why nothing starts.
        Board board = board();
        board = waiting(board, "AA1", List.of("BB1"), List.of());
        board = waiting(board, "AA1.1", List.of(), far(false));
        board = waiting(board, "BB1", List.of(), List.of(Wait.unreadable()));
        final Board all = board;

        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        all, rules(WorkRule.Per.REPOSITORY), "ST1", "Building"))
                .as("nothing offered")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("AA1 waits on BB1")
                .hasMessageContaining("AA1.1 waits on other-org/elsewhere#7")
                .hasMessageContaining("BB1 waits on something not readable");
    }

    @Test
    void aWaitingIssueANamedListOrAReadingNamesIsRefused() {
        // Harm: a person's own list or a reading started by hand passes the hold, so an agent
        // works an issue whose blocker is not done.
        final Board board = waiting(board(), "BB1", List.of(), far(false));

        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board,
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        story -> List.of(),
                                        List.of("BB1")))
                .as("the named list")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("BB1 waits on other-org/elsewhere#7");
        assertThat(
                        offered(
                                WorkProposal.propose(
                                        board,
                                        rules(WorkRule.Per.REPOSITORY),
                                        "ST1",
                                        "Building",
                                        story -> List.of(),
                                        List.of("AA1"))))
                .as("a list naming only a free issue")
                .containsExactly("AA1");
        final Board review =
                reading(
                        waiting(
                                with(board(), Map.of("BB1", "Review")),
                                "BB1",
                                List.of(),
                                far(false)));
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        review,
                                        reading(rules(WorkRule.Per.REPOSITORY)),
                                        "ST1",
                                        "Reading",
                                        story -> List.of(),
                                        List.of("BB1")))
                .as("a reading by hand")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("BB1 waits on other-org/elsewhere#7");
    }

    /** The board with its story naming only the given issues and its repositories as given. */
    private static Board storyOf(
            final Board board, final List<String> ids, final List<String> repositories) {
        final Story story = board.stories().getFirst();
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(
                        new Story(
                                story.id(),
                                story.title(),
                                story.state(),
                                story.priority(),
                                null,
                                ids,
                                story.description(),
                                null)),
                board.issues(),
                org.fuin.porelo.planner.store.ProjectRepository.named(repositories));
    }

    /** The rules with the one for Building naming the repository of its task per story. */
    private static Work naming(final Work work, final @Nullable String repository) {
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
                                rule.result(),
                                rule.role(),
                                repository)),
                List.of());
    }

    @Test
    void aStoryTaskWorksInTheRepositoryTheRuleNamesNotInTheProjectsOwn() {
        // Porelo refuses a task in the own repository once the project names others, after the
        // person confirmed it.
        final WorkProposal proposal =
                WorkProposal.propose(
                        board(), naming(rules(WorkRule.Per.STORY), "beta"), "ST1", "Building");
        assertThat(proposal.repositories())
                .as("one task, in the repository the rule names")
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("beta");
    }

    @Test
    void aStoryTaskWorksInTheOneRepositoryEveryOpenIssueLiesIn() {
        // Without a named repository the shared one is the only place the task can be meant for.
        final Board board =
                storyOf(board(), List.of("AA1", "AA1.1"), List.of("project", "alpha", "beta"));
        assertThat(
                        WorkProposal.propose(
                                        board,
                                        naming(rules(WorkRule.Per.STORY), null),
                                        "ST1",
                                        "Building")
                                .repositories())
                .as("the repository all open issues share")
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("alpha");
    }

    @Test
    void aStoryTaskIsRefusedInWordsWhenNeitherTheRuleNorTheIssuesNameOneRepository() {
        // Starting in the own repository would be refused by Porelo only after the person
        // confirmed.
        assertThatThrownBy(
                        () ->
                                WorkProposal.propose(
                                        board(),
                                        naming(rules(WorkRule.Per.STORY), null),
                                        "ST1",
                                        "Building"))
                .as("issues in two repositories and no repository in the rule")
                .isInstanceOf(WorkRefusal.class)
                .hasMessageContaining("repository")
                .hasMessageContaining("stories/work.yml")
                .hasMessageContaining("Building")
                .hasMessageContaining("alpha")
                .hasMessageContaining("beta");
    }

    @Test
    void anIssueOfTheOwnRepositoryIsHeldWhenTheProjectNamesOtherRepositories() {
        // A task in the own repository is refused by Porelo, so it must never be ordered.
        final Board board = board();
        final List<Issue> issues = new ArrayList<>(board.issues());
        issues.add(issue("PP1", "project", "In the own repository", "Backlog", null, ""));
        final Story story = board.stories().getFirst();
        final List<String> ids = new ArrayList<>(story.issues());
        ids.add("PP1");
        final Board own =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        ids,
                                        story.description(),
                                        null)),
                        issues,
                        board.repositories());
        final WorkProposal proposal =
                WorkProposal.propose(own, rules(WorkRule.Per.REPOSITORY), "ST1", "Building");
        assertThat(proposal.repositories())
                .as("no task in the own repository")
                .extracting(WorkProposal.Repository::repository)
                .containsExactly("alpha", "beta");
        assertThat(proposal.held())
                .as("the issue is named with the reason")
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.issue()).as("the held issue").isEqualTo("PP1");
                            assertThat(held.reason())
                                    .as("the reason")
                                    .contains("No task works in the project's own repository");
                        });
    }

    @Test
    void aProjectThatNamesNoOtherRepositoryWorksInItsOwn() {
        // A project of one repository has nowhere else to work.
        final List<Issue> issues = List.of(issue("PP1", "project", "Own", "Backlog", null, ""));
        for (final WorkRule.Per kind : WorkRule.Per.values()) {
            final Board one = board();
            final Board alone =
                    new Board(
                            one.revision(),
                            one.workflow(),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("PP1"),
                                            "",
                                            null)),
                            issues,
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("project")));
            assertThat(WorkProposal.propose(alone, rules(kind), "ST1", "Building").repositories())
                    .as("the own repository for per " + kind)
                    .extracting(WorkProposal.Repository::repository)
                    .containsExactly("project");
        }
    }

    /** The board with the given issues moved to the given states. */
    static Board with(final Board board, final Map<String, String> states) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        new Issue(
                                                i.id(),
                                                i.repository(),
                                                i.title(),
                                                states.getOrDefault(i.id(), i.state()),
                                                i.size(),
                                                i.blockedBy(),
                                                i.parent(),
                                                i.link(),
                                                i.text(),
                                                i.worker(),
                                                i.risk()))
                        .toList(),
                board.repositories());
    }

    /** The board with a Reading state whose rule reads from Building and from Review. */
    static Board reading(final Board board) {
        final List<String> states = new java.util.ArrayList<>(board.workflow().states());
        states.add(states.indexOf("Review"), "Reading");
        return new Board(
                board.revision(),
                new Workflow(states, board.workflow().phases(), board.workflow().closed())
                        .marked(
                                with(board.workflow().working(), "Reading"),
                                board.workflow().review()),
                board.stories(),
                board.issues(),
                board.repositories());
    }

    private static List<String> with(final List<String> states, final String state) {
        final List<String> all = new ArrayList<>(states);
        all.add(state);
        return all;
    }

    /** The rules with one more, which reads from Building and from Review. */
    static Work reading(final Work work) {
        final Map<String, WorkRule> rules = new LinkedHashMap<>(work.rules());
        rules.put(
                "Reading",
                new WorkRule(
                        List.of("Building", "Review"),
                        "Review",
                        null,
                        "Building",
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Read {issues}",
                        Map.of("zeta", "large"),
                        Roles.forRule("Building", null)));
        return new Work(rules, work.faults());
    }

    /** The work rules of {@link #board()}: a build from Backlog, per story or per repository. */
    static Work rules(final WorkRule.Per per) {
        final Map<String, String> models = new LinkedHashMap<>();
        models.put("zeta", "large");
        models.put("alpha", "small");
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        per,
                        List.of("AGENT", "SHELL"),
                        "Build {story}; issues {issues}; helpers {tasks}.",
                        models,
                        Map.of(),
                        null,
                        Roles.forRule(null, null),
                        per == WorkRule.Per.STORY ? "alpha" : null);
        return new Work(Map.of("Building", rule), List.of());
    }

    static Board board() {
        return new Board(
                new Revision("board@1"),
                new Workflow(
                                List.of("Backlog", "Building", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), "Review"),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Backlog",
                                "High",
                                null,
                                List.of("AA1", "AA1.1", "BB1", "CC1"),
                                "SECRET DESCRIPTION",
                                null)),
                List.of(
                        issue(
                                "AA1",
                                "alpha",
                                "Parent",
                                "Backlog",
                                null,
                                "**What must be true.** Parent holds."),
                        issue(
                                "AA1.1",
                                "alpha",
                                "Open child",
                                "Backlog",
                                "AA1",
                                "**What must be true.** Keep the data.\n\nPrivate notes"),
                        issue("AA1.2", "alpha", "Closed child", "Finished", "AA1", ""),
                        issue("AA1.3", "beta", "Wrong repository", "Backlog", "AA1", ""),
                        issue("BB1", "beta", "Other parent", "Backlog", null, ""),
                        issue("CC1", "alpha", "Closed parent", "Finished", null, "")),
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("project", "alpha", "beta")));
    }

    static Issue issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String parent,
            final String text) {
        return new Issue(id, repository, title, state, null, List.of(), parent, null, text);
    }
}
