package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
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
                        List.of(issue("PL1", null, "Draft"), issue("PL2", null, "Idea")));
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
                                issue("PL2", "Highest", "Finished")));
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
    void theIssuesAChangeOpenedAreThoseOfAnyStoryAtAnyDepthThatWereNotOpenBefore() {
        // Harm: an issue given back to the work is missed, so its story stays below it, or one
        // that was open all along raises a story nobody touched.
        final Board before =
                board(
                        List.of(
                                story("ST1", "Low", "Implementing", "PL1", "PL2", "PL3"),
                                story("ST2", "Low", "Implementing", "PL4", "PL2"),
                                story("ST3", "Low", "Implementing", "PL6")),
                        issue("PL1", "High", "Backlog"),
                        sub("PL1.1", "PL1", "Review", "High"),
                        sub("PL1.1.1", "PL1.1", "Finished", "High"),
                        issue("PL2", "High", "Review"),
                        issue("PL3", "High", "Finished"),
                        issue("PL4", "High", "Rejected"),
                        issue("PL5", "High", "Review"),
                        issue("PL6", "High", "Backlog"));
        final Board after =
                StoryRules.withStates(
                        before,
                        Map.of(
                                "PL1", "Implementing",
                                "PL1.1", "Implementing",
                                "PL1.1.1", "Reworking",
                                "PL2", "Implementing",
                                "PL4", "Backlog",
                                "PL5", "Implementing",
                                "PL6", "Finished"));

        assertThat(StoryRules.opened(before, after))
                .as("not PL1, open before, nor PL5, which no story holds")
                .containsExactly("PL2", "PL1.1", "PL1.1.1", "PL4");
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

    // Rule: nothing done stands over open work it needs.

    @Test
    void aFinishedIssueOverAnOpenBlockerIsABreach() {
        // Harm: work finished while what it waits on is still open is taken as usable, whoever
        // closed it or opened the blocker again.
        final List<StoryRules.Breach> found =
                StoryRules.of(
                        board(
                                List.of(story("ST1", null, "Backlog", "PL1", "PL2", "PL3", "PL4")),
                                waiting("PL1", "Finished", List.of(), "PL2", "PL3", "PL4"),
                                issue("PL2", null, "Review"),
                                issue("PL3", null, "Finished"),
                                issue("PL4", null, "Backlog")));
        assertThat(spelled(found))
                .as("PL2 in Review and PL4 in Backlog are open, PL3 is closed")
                .containsExactly("PL1 IssueFinishedOverOpenBlocker");
        assertThat(found.get(0).words())
                .as("the words name the issue and each open blocker, never a title")
                .isEqualTo("PL1 is finished while its blockers PL2, PL4 are open.");
        assertThat(found.get(0).issues())
                .as("the issue, then its open blockers")
                .containsExactly("PL1", "PL2", "PL4");
    }

    @Test
    void anIssueWaitsOnNothingOnceRejectedAndAnOpenOneMayWait() {
        // Harm: work nobody builds, or work that rightly waits, marked as wrong.
        assertThat(
                        breaches(
                                List.of(story("ST1", null, "Backlog", "PL1", "PL2", "PL3", "PL4")),
                                waiting("PL1", "Rejected", List.of(), "PL3"),
                                waiting("PL2", "Review", List.of(), "PL3"),
                                issue("PL3", null, "Backlog"),
                                waiting("PL4", "Finished", List.of(), "PL5"),
                                issue("PL5", null, "Rejected")))
                .as("PL1 is rejected, PL2 not yet finished, PL4's blocker closed")
                .isEmpty();
    }

    @Test
    void aBlockerOutsideTheBoardIsReadFromItsClosedMark() {
        // Harm: a blocker in another repository hides the warning, or one nobody could read makes
        // one up.
        final List<StoryRules.Breach> found =
                StoryRules.of(
                        board(
                                List.of(),
                                waiting("PL1", "Finished", List.of(outside(7, false))),
                                waiting("PL2", "Finished", List.of(outside(8, true))),
                                waiting("PL3", "Finished", List.of(outside(9, null))),
                                waiting("PL4", "Finished", List.of(Wait.unreadable()))));
        assertThat(found.stream().map(StoryRules.Breach::words).toList())
                .as("the open one alone: the others are done or not known to be open")
                .containsExactly("PL1 is finished while its blocker other/lib#7 is open.");
        assertThat(found.get(0).issues())
                .as("the board's own issues alone, as an id outside it opens nothing here")
                .containsExactly("PL1");
    }

    @Test
    void aClosedIssueWithAnOpenSubIssueIsABreach() {
        // Harm: a part of an issue still to be built is lost under its closed parent.
        final List<StoryRules.Breach> found =
                StoryRules.of(
                        board(
                                List.of(story("ST1", null, "Backlog", "PL1", "PL2", "PL3")),
                                issue("PL1", null, "Finished"),
                                sub("PL1.1", "PL1", "Review", null),
                                sub("PL1.2", "PL1", "Finished", null),
                                issue("PL2", null, "Rejected"),
                                sub("PL2.1", "PL2", "Idea", null),
                                issue("PL3", null, "Review"),
                                sub("PL3.1", "PL3", "Backlog", null)));
        assertThat(spelled(found))
                .as("either closed state holds no open part; PL3 is open itself")
                .containsExactly(
                        "PL1 IssueClosedOverOpenSubIssue", "PL2 IssueClosedOverOpenSubIssue");
        assertThat(found.get(0).words())
                .as("the words name the issue and its open sub-issue")
                .isEqualTo("PL1 is closed while its sub-issue PL1.1 is open.");
        assertThat(found.get(0).issues()).containsExactly("PL1", "PL1.1");
    }

    @Test
    void aFinishedStoryWithAnIssueThatIsNotClosedIsABreach() {
        // Harm: a story taken as delivered while an issue of it is still open, in review or in a
        // state nobody planned, and nobody is told before the story is archived.
        final List<StoryRules.Breach> found =
                StoryRules.of(
                        board(
                                List.of(
                                        story("ST1", null, "Finished", "PL1", "PL2"),
                                        story("ST2", null, "Finished", "PL3", "PL4"),
                                        story("ST3", null, "Rejected", "PL5"),
                                        story("ST4", null, "Review", "PL5"),
                                        story("ST5", null, "Finished", "PL6", "PL7"),
                                        story("ST6", null, "Finished", "PL7", "PL8")),
                                issue("PL1", null, "Implementing"),
                                issue("PL2", null, "Review"),
                                sub("PL2.1", "PL2", "Backlog", null),
                                issue("PL3", null, "Review"),
                                issue("PL4", null, "Rejected"),
                                issue("PL5", null, "Backlog"),
                                issue("PL6", null, "Parked")
                                        .withWarnings(List.of(Warning.stateOutsideWorkflow())),
                                issue("PL7", null, "Finished")));
        assertThat(spelled(found))
                .as("ST3 and ST4 are not finished, ST6 has no open issue the board holds")
                .containsExactly(
                        "ST1 StoryFinishedOverOpenIssue",
                        "ST2 StoryFinishedOverOpenIssue",
                        "ST5 StoryFinishedOverOpenIssue");
        assertThat(found.get(0).words())
                .as("the words name the story and its open issues, its sub-issues included")
                .isEqualTo("ST1 is finished while its issues PL1, PL2, PL2.1 are open.");
        assertThat(found.get(0).issues()).containsExactly("PL1", "PL2", "PL2.1");
        assertThat(found.get(1).issues()).as("the issue in review").containsExactly("PL3");
        assertThat(found.get(2).issues())
                .as("the issue in a state the workflow does not have")
                .containsExactly("PL6");
    }

    @Test
    void aStoryNotWhollyKnownIsNotJudgedFinishedButItsIssuesAre() {
        // Harm: one story with an unread line turns the warnings of every issue off.
        final Story partly =
                new Story(
                        "ST1", "A story", "Finished", null, null, List.of("PL2"), "", null, false);
        assertThat(
                        breaches(
                                List.of(partly),
                                waiting("PL1", "Finished", List.of(), "PL2"),
                                issue("PL2", null, "Backlog")))
                .as("ST1 is skipped, PL1 is judged")
                .containsExactly("PL1 IssueFinishedOverOpenBlocker");
    }

    @Test
    void theRulesOfOneItemAnswerWhatTheRulesOverTheBoardDo() {
        // Harm: a change frame shows other warnings than the whole board, until a reconnect.
        final Issue[] issues = {
            waiting("PL1", "Finished", List.of(outside(7, false)), "PL2"),
            issue("PL2", "High", "Backlog"),
            issue("PL3", null, "Finished"),
            sub("PL3.1", "PL3", "Backlog", "Highest"),
            issue("PL4", null, "Backlog")
        };
        final Story whole = story("ST1", "Low", "Finished", "PL1", "PL2", "PL3");
        final Story partly =
                new Story("ST2", "A story", "Idea", null, null, List.of(), "", null, false);
        for (final Board board :
                List.of(board(List.of(whole), issues), board(List.of(whole, partly), issues))) {
            final boolean allWhole = board.stories().stream().allMatch(Story::issuesWhole);
            final StoryRules.Indexed rules = new StoryRules.Indexed(board, BoardIndex.of(board));
            final List<StoryRules.Breach> each = new ArrayList<>();
            board.stories().forEach(story -> each.addAll(rules.ofStory(story)));
            board.issues().forEach(issue -> each.addAll(rules.ofIssue(issue, allWhole)));
            assertThat(each)
                    .as(
                            "every item's breaches in the board's order, all stories whole: %s",
                            allWhole)
                    .isEqualTo(StoryRules.of(board))
                    .hasSize(allWhole ? 5 : 4);
        }
    }

    @Test
    void anIssueUnderAnArchivedParentInNoStoryIsABreachWhileAStorysIssuesAreNotAllKnown() {
        // Harm: a story elsewhere that names an issue the board lacks turns the note off that an
        // issue left open under an archived story stands in no story.
        final Story partly =
                new Story("ST1", "A story", "Backlog", null, null, List.of("PL4"), "", null, false);
        final List<Warning> archived = List.of(Warning.parentArchived("example-project#9"));
        final Board board =
                board(
                        List.of(partly),
                        issue("PL1", null, "Review").withWarnings(archived),
                        issue("PL2", null, "Backlog"),
                        issue("PL3", null, "Finished").withWarnings(archived),
                        issue("PL4", null, "Review").withWarnings(archived));
        assertThat(spelled(StoryRules.of(board)))
                .as("PL2 may be one ST1 cannot name, PL3 is closed, ST1 names PL4")
                .containsExactly("PL1 IssueInNoStory");
        final StoryRules.Indexed rules = new StoryRules.Indexed(board, BoardIndex.of(board));
        assertThat(
                        board.issues().stream()
                                .flatMap(issue -> rules.ofIssue(issue, false).stream())
                                .toList())
                .as("each issue judged alone")
                .isEqualTo(StoryRules.of(board));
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
                List.of(issues));
    }

    private static Story story(
            final String id,
            final @Nullable String priority,
            final String state,
            final String... issues) {
        return new Story(id, "A story", state, priority, null, List.of(issues), "", null);
    }

    private static Issue issue(
            final String id, final @Nullable String priority, final String state) {
        return sub(id, null, state, priority);
    }

    private static Issue waiting(
            final String id,
            final String state,
            final List<Wait> outside,
            final String... blockers) {
        return new Issue(
                        id,
                        "example-lib",
                        "An issue",
                        state,
                        "S",
                        List.of(blockers),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        null,
                        null,
                        null,
                        List.of(),
                        List.of())
                .withWaits(outside);
    }

    private static Wait outside(final int number, final @Nullable Boolean done) {
        return new Wait("other/lib#" + number, done, null);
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
