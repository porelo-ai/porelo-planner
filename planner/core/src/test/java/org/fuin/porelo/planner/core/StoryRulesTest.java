package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The stories' rules as a board breaks them, the same for every store. */
class StoryRulesTest {

    private static final List<String> STATES =
            List.of(
                    "Idea",
                    "Backlog",
                    "Implementing",
                    "Reworking",
                    "Review",
                    "Rework",
                    "Finished",
                    "Rejected");

    /** Measured as a live workflow is: Review is R, Implementing and Reworking are built in. */
    private static final List<String> MEASURED = List.of("Implementing", "Reworking", "Review");

    private static final List<String> CLOSED = List.of("Finished", "Rejected");

    @Test
    void anOpenIssuePastTheFirstStateInNoStoryIsABreach() {
        // Harm: work planned past an idea that no story carries is never seen, nor its gain.
        assertThat(
                        breaches(
                                List.of(story("ST1", "High", "Backlog", "PL1")),
                                issue("PL1", null, "Backlog"),
                                issue("PL2", null, "Backlog")))
                .as("PL2 in Backlog stands in no story; PL1 stands in ST1")
                .containsExactly("PL2 IssueInNoStory");
    }

    @Test
    void noIssueIsInNoStoryWhileAStorysIssuesAreNotAllKnown() {
        // Harm: an issue a story's unread Also needs names marked as in no story.
        final Story partly =
                new Story("ST1", "A story", "Backlog", "High", null, List.of(), "", null, false);
        assertThat(breaches(List.of(partly), issue("PL2", null, "Backlog")))
                .as("PL2 may be one ST1's unread lines name")
                .isEmpty();
    }

    @Test
    void anIssueInTheFirstStateOrClosedInNoStoryIsNoBreach() {
        // Harm: a fresh idea or finished work marked as wrong, so the marks are not read.
        assertThat(
                        breaches(
                                List.of(),
                                issue("PL1", null, "Idea"),
                                issue("PL2", null, "Finished"),
                                issue("PL3", null, "Rejected")))
                .as("Idea is the first state, Finished and Rejected are closed")
                .isEmpty();
    }

    @Test
    void theFirstStateIsTheWorkflowsWhateverItIsCalled() {
        // Harm: a workflow that does not begin with Idea marking every new issue, or none.
        final Workflow workflow =
                new Workflow(List.of("Draft", "Idea", "Finished"), List.of(), List.of("Finished"));
        final Board board =
                new Board(
                        new Revision("r1"),
                        workflow,
                        List.of(),
                        List.of(issue("PL1", null, "Draft"), issue("PL2", null, "Idea")),
                        new Work(Map.of(), List.of()));
        assertThat(spelled(StoryRules.of(board)))
                .as("Draft is this workflow's first state, Idea its second")
                .containsExactly("PL2 IssueInNoStory");
    }

    @Test
    void aSubIssueOfAStorysIssueStandsInThatStoryAtAnyDepth() {
        // Harm: the parts of a story's issue marked as belonging to none.
        assertThat(
                        breaches(
                                List.of(story("ST1", "High", "Backlog", "example-lib#1")),
                                issue("example-lib#1", null, "Backlog"),
                                sub("example-lib#2", "example-lib#1", "Backlog", null),
                                sub("example-lib#3", "example-lib#2", "Backlog", null)))
                .as("#2 and #3 stand under ST1's #1")
                .isEmpty();
    }

    // Rule: a story's priority below its open issues'.

    @Test
    void aStoryBelowTheHighestPriorityOfItsOpenIssuesIsABreach() {
        // Harm: urgent work waits behind a story ranked lower, so it is built late.
        final List<StoryRules.Breach> found =
                StoryRules.of(
                        board(
                                List.of(story("ST1", "Low", "Backlog", "PL1", "PL2")),
                                issue("PL1", "Medium", "Backlog"),
                                issue("PL2", "Highest", "Backlog")));
        assertThat(spelled(found))
                .as("PL2 is Highest under a Low story")
                .containsExactly("ST1 StoryPriorityBelowIssue");
        assertThat(found.get(0).words())
                .as("the words name the story and the issue, never a title")
                .isEqualTo("ST1 has a lower priority than its open issue PL2.");
    }

    @Test
    void aStoryAtOrAboveItsIssuesPrioritiesIsNoBreach() {
        // Harm: a story ranked rightly marked as wrong.
        assertThat(
                        breaches(
                                List.of(story("ST1", "High", "Backlog", "PL1", "PL2")),
                                issue("PL1", "High", "Backlog"),
                                issue("PL2", "Low", "Backlog")))
                .as("High over High and Low")
                .isEmpty();
    }

    @Test
    void anIssueWithoutAPriorityIsNeverRanked() {
        // Harm: a breach made up from a priority nobody gave.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Lowest", "Backlog", "PL1")),
                                issue("PL1", null, "Backlog")))
                .as("PL1 holds no priority")
                .isEmpty();
        assertThat(StoryRules.rank(null)).as("no priority").isEmpty();
        assertThat(StoryRules.rank("Urgent")).as("an unknown priority").isEmpty();
        assertThat(StoryRules.rank("Highest")).as("the highest").hasValue(0);
    }

    @Test
    void aStoryWithAnUnknownPriorityIsNeverRanked() {
        // Harm: a story whose priority could not be read marked below every issue.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Urgent", "Backlog", "PL1")),
                                issue("PL1", "Highest", "Backlog")))
                .as("Urgent is no priority")
                .isEmpty();
    }

    @Test
    void aClosedIssueDoesNotRankItsStory() {
        // Harm: a finished urgent issue keeping its story marked for good.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Backlog", "PL1", "PL2")),
                                issue("PL1", "Highest", "Finished"),
                                issue("PL2", "Low", "Backlog")))
                .as("PL1 is finished")
                .isEmpty();
    }

    @Test
    void anIssueStillToBeBuiltAndASubIssueRankTheirStory() {
        // Harm: urgent work, or a part of an issue, still to be built hiding behind a low story.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Implementing", "PL1")),
                                issue("PL1", "Low", "Implementing"),
                                sub("PL1.1", "PL1", "Backlog", "High")))
                .as("the sub-issue PL1.1 is High under the Low story")
                .containsExactly("ST1 StoryPriorityBelowIssue");
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Reworking", "PL1")),
                                issue("PL1", "High", "Reworking")))
                .as("PL1 in Reworking is built in, though after Implementing")
                .containsExactly("ST1 StoryPriorityBelowIssue");
    }

    @Test
    void anIssueInReviewOrLaterRanksNoStory() {
        // Harm: a story marked as below its priority for work already built, so the board shows
        // breaches nobody can act on and the real ones are not read.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Review", "PL1", "PL2")),
                                issue("PL1", "High", "Review"),
                                issue("PL2", "Highest", "Rework")))
                .as("PL1 waits for review, PL2 is reworked after it")
                .isEmpty();
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Review", "PL1")),
                                issue("PL1", "Low", "Review"),
                                sub("PL1.1", "PL1", "Review", "High")))
                .as("a sub-issue in Review ranks no story either")
                .isEmpty();
    }

    @Test
    void aWorkflowThatGivesNoStoryItsStateRanksEveryOpenIssue() {
        // Harm: a workflow without measured states hiding every urgent open issue behind its story.
        final Board board =
                new Board(
                        new Revision("r1"),
                        new Workflow(STATES, List.of(), CLOSED)
                                .marked(List.of("Implementing", "Reworking"), "Review"),
                        List.of(story("ST1", "Low", "Review", "PL1", "PL2")),
                        List.of(
                                issue("PL1", "High", "Review"),
                                issue("PL2", "Highest", "Finished")),
                        new Work(Map.of(), List.of()));
        assertThat(spelled(StoryRules.of(board)))
                .as("with no rule PL1 in Review is open; PL2 is closed")
                .containsExactly("ST1 StoryPriorityBelowIssue");
    }

    @Test
    void anIssueInTwoStoriesRanksEachOfThem() {
        // Harm: a story sharing an urgent issue left unmarked because another story holds it.
        assertThat(
                        breaches(
                                List.of(
                                        story("ST1", "Highest", "Backlog", "PL1"),
                                        story("ST2", "Low", "Backlog", "PL1")),
                                issue("PL1", "High", "Backlog")))
                .as("ST2 alone is below PL1")
                .containsExactly("ST2 StoryPriorityBelowIssue");
    }

    @Test
    void aClosedStoryIsRankedByItsOpenIssuesToo() {
        // Harm: a story closed over open urgent work hiding that work.
        assertThat(
                        breaches(
                                List.of(story("ST1", "Low", "Finished", "PL1")),
                                issue("PL1", "High", "Finished"),
                                sub("PL1.1", "PL1", "Backlog", "High")))
                .as("PL1.1 is open and High under the Low story")
                .contains("ST1 StoryPriorityBelowIssue");
    }

    @Test
    void aBoardKeepingEveryRuleHasNoBreach() {
        // Harm: marks on a sound board, so the person learns to ignore them.
        assertThat(
                        breaches(
                                List.of(story("ST1", "High", "Backlog", "PL1")),
                                issue("PL1", "High", "Backlog"),
                                issue("PL2", null, "Idea")))
                .as("a sound board")
                .isEmpty();
    }

    @Test
    void theIssuesInStoriesAreThoseTheyNameAndTheirSubIssues() {
        // Harm: the list of issues in no story and the rule disagreeing on one issue.
        final Board board =
                board(
                        List.of(story("ST1", "High", "Backlog", "PL1")),
                        issue("PL1", null, "Backlog"),
                        sub("PL1.1", "PL1", "Backlog", null),
                        issue("PL2", null, "Backlog"));
        assertThat(StoryRules.inStories(board))
                .as("PL1 and its sub-issue")
                .containsExactlyInAnyOrder("PL1", "PL1.1");
    }

    @Test
    void aChangeRaisesTheStoriesItLeavesBelowTheirOpenIssuesAndNoOtherStory() {
        // Harm: a save rewriting a story a person left low by hand, or leaving one it broke.
        final Board before =
                board(
                        List.of(
                                story("ST1", "Low", "Backlog", "PL1"),
                                story("ST2", "Low", "Backlog", "PL2", "PL3"),
                                story("ST3", "Medium", "Backlog", "PL4")),
                        issue("PL1", "Low", "Backlog"),
                        issue("PL2", "Low", "Backlog"),
                        issue("PL3", "High", "Backlog"),
                        issue("PL4", "Low", "Backlog"));

        assertThat(StoryRules.floors(before))
                .as("the story below its issue, with the priority and issue")
                .containsExactly(Map.entry("ST2", new StoryRules.Floor("High", "PL3")));
        assertThat(
                        StoryRules.raisedBy(
                                before,
                                StoryRules.leaving(
                                        before,
                                        Map.of("PL1", "Highest", "PL2", "Medium", "PL4", "Low"),
                                        Map.of(),
                                        Map.of())))
                .as("ST1 is raised; ST2 stood below High already and is not worsened")
                .containsExactly(Map.entry("ST1", "Highest"));
        assertThat(
                        StoryRules.raisedBy(
                                before,
                                StoryRules.leaving(
                                        before, Map.of("PL2", "Highest"), Map.of(), Map.of())))
                .as("ST2 worsened from High to Highest")
                .containsExactly(Map.entry("ST2", "Highest"));
        assertThat(
                        StoryRules.raisedBy(
                                before,
                                StoryRules.leaving(
                                        before, Map.of(), Map.of(), Map.of("ST3", List.of("PL3")))))
                .as("an issue joining a lower story raises it")
                .containsExactly(Map.entry("ST3", "High"));
        assertThat(StoryRules.openIssues(before, "ST2"))
                .as("the open issues a story follows")
                .containsExactly("PL2", "PL3");
    }

    @Test
    void aStoryAlreadyBelowAnIssueIsRaisedWhenAnotherIssueIsSetAboveItOrJoinsAndNotOtherwise() {
        // Harm: a story left below an issue given a priority above it, since a hand edit had
        // left it below another.
        final Board before =
                board(
                        List.of(
                                story("ST1", "Low", "Backlog", "PL1", "PL2"),
                                story("ST2", "Low", "Backlog", "PL4")),
                        issue("PL1", "High", "Backlog"),
                        issue("PL2", "Low", "Backlog"),
                        issue("PL3", "High", "Backlog"),
                        issue("PL4", "Low", "Backlog"));
        final Board set = StoryRules.leaving(before, Map.of("PL2", "High"), Map.of(), Map.of());

        assertThat(StoryRules.raisedBy(before, set))
                .as("untouched: the story stood below High already")
                .isEmpty();
        assertThat(StoryRules.raisedBy(before, set, java.util.Set.of("PL2")))
                .as("the issue given High raises the story")
                .containsExactly(Map.entry("ST1", "High"));
        assertThat(StoryRules.raisedBy(before, set, java.util.Set.of("PL4")))
                .as("an issue of another story touched raises nothing here")
                .isEmpty();
        final Board joined =
                StoryRules.leaving(
                        before, Map.of(), Map.of(), Map.of("ST2", List.of("PL4", "PL3")));
        assertThat(StoryRules.raisedBy(before, joined, java.util.Set.of("PL3")))
                .as("a High issue joining a Low story raises it")
                .containsExactly(Map.entry("ST2", "High"));
    }

    private static List<String> breaches(final List<Story> stories, final Issue... issues) {
        return spelled(StoryRules.of(board(stories, issues)));
    }

    @Test
    void theLeastPriorityOfAStoryIsTheHighestOfItsOpenIssuesBeforeReview() {
        // Harm: the window offering a priority below the story's open issues, which the planner
        // refuses, or greying out one it would save.
        final Board board =
                board(
                        List.of(
                                story("ST1", "Highest", "Implementing", "PL1", "PL2"),
                                story("ST2", "Low", "Implementing", "PL3"),
                                story("ST3", "Medium", "Review", "PL4"),
                                story("ST4", "Low", "Backlog")),
                        issue("PL1", "Medium", "Backlog"),
                        sub("PL1.1", "PL1", "Implementing", "High"),
                        issue("PL2", "Highest", "Review"),
                        issue("PL3", null, "Backlog"),
                        issue("PL4", "Highest", "Review"));

        assertThat(StoryRules.leastPriorities(board))
                .as(
                        "ST1 by its sub-issue PL1.1, PL2 in review left out; ST2's issue has none; ST3's"
                                + " issue is built; ST4 has none")
                .containsExactly(Map.entry("ST1", "High"));
    }

    @Test
    void theLeastPriorityTheFloorsTheHighestOpenIssueAndTheOpenIssuesAgreeOnOneBoard() {
        // Harm: four copies of "open before review" drift apart, so the window is offered a
        // priority
        // the planner refuses, or a story is warned about an issue the planner would not raise it
        // for.
        final Board board =
                board(
                        List.of(
                                story("ST1", "Low", "Implementing", "PL1", "PL2"),
                                story("ST2", "Medium", "Implementing", "PL3"),
                                story("ST3", "Low", "Implementing", "PL6")),
                        issue("PL1", "Medium", "Backlog"),
                        sub("PL1.1", "PL1", "Implementing", "High"),
                        issue("PL2", "Highest", "Review"),
                        issue("PL3", "Highest", "Finished"),
                        issue("PL6", "High", "Backlog"));

        final Map<String, String> least = StoryRules.leastPriorities(board);
        final Map<String, StoryRules.Floor> floors = StoryRules.floors(board);

        for (final Story story : board.stories()) {
            final var highest = StoryRules.highestOpen(board, story.id());
            assertThat(least.get(story.id()))
                    .as("least priority of %s as the highest open issue", story.id())
                    .isEqualTo(highest.map(StoryRules.Floor::priority).orElse(null));
            final var floor = floors.get(story.id());
            final boolean below =
                    highest.isPresent()
                            && StoryRules.rank(story.priority()).getAsInt()
                                    > StoryRules.rank(highest.get().priority()).getAsInt();
            assertThat(floor != null).as("%s below its open issue", story.id()).isEqualTo(below);
            for (final String id : StoryRules.openIssues(board, story.id())) {
                assertThat(
                                StoryRules.openBeforeReview(
                                        board, board.issue(id).orElseThrow().state()))
                        .as("%s is open before review as the one definition says", id)
                        .isTrue();
            }
        }
        assertThat(StoryRules.openIssues(board, "ST1"))
                .as("an issue in review is no open work")
                .containsExactly("PL1", "PL1.1");
        assertThat(least).containsExactly(Map.entry("ST1", "High"), Map.entry("ST3", "High"));
    }

    private static List<String> spelled(final List<StoryRules.Breach> breaches) {
        return breaches.stream().map(b -> b.item() + " " + b.rule().spelled()).toList();
    }

    private static Board board(final List<Story> stories, final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(STATES, List.of(), CLOSED, MEASURED)
                        .marked(List.of("Implementing", "Reworking"), "Review"),
                stories,
                List.of(issues),
                new Work(Map.of(), List.of()));
    }

    private static Story story(
            final String id, final String priority, final String state, final String... issues) {
        return new Story(id, "A story", state, priority, null, List.of(issues), "", null);
    }

    private static Issue issue(
            final String id, final @Nullable String priority, final String state) {
        return sub(id, null, state, priority);
    }

    private static Issue sub(
            final String id,
            final @Nullable String parent,
            final String state,
            final @Nullable String priority) {
        return new Issue(
                id,
                "example-lib",
                "An issue",
                state,
                "S",
                List.of(),
                parent,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                priority,
                List.of(),
                List.of());
    }
}
