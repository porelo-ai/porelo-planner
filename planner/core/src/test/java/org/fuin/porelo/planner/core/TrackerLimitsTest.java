package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What a tracker other than the usual one takes, checked before anything is saved to it. */
class TrackerLimitsTest {

    /** A tracker whose limits are its own and that has no Lowest. */
    private static final Takes ELSEWHERE =
            new Takes(
                    "Elsewhere",
                    10,
                    20,
                    15,
                    2,
                    2,
                    2,
                    13,
                    List.of("Highest", "High", "Medium", "Low"));

    /** A tracker that names no limit but those of its texts, which are wide. */
    private static final Takes UNNAMED =
            new Takes(
                    "Elsewhere", 5_000, 500_000, 500_000, null, null, null, null, Story.PRIORITIES);

    /** A tracker that has no priority at all. */
    private static final Takes NO_PRIORITY =
            new Takes("Elsewhere", 10, 20, 15, null, null, null, null, List.of());

    private static Issue issue(final String id, final List<String> blockedBy) {
        return new Issue(
                id, "porelo-store", "Issue " + id, "Idea", null, blockedBy, null, null, "");
    }

    private static Board board(final Takes takes) {
        return holding(takes, List.of());
    }

    /** The board with a story that holds the issues named. */
    private static Board holding(final Takes takes, final List<String> held) {
        final java.util.ArrayList<Issue> issues = new java.util.ArrayList<>();
        for (int number = 1; number <= 130; number++) {
            issues.add(issue("AB" + number, List.of()));
        }
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                List.of(new Story("ST1", "A story", "Idea", "High", null, held, "", null)),
                issues,
                ProjectRepository.named(List.of("porelo-store")),
                List.of(),
                false,
                List.of(
                        new UnlistedIssue(
                                "porelo-store#7",
                                "porelo-store",
                                "Offered",
                                UnlistedIssue.Kind.ISSUE,
                                URI.create("https://example.org/porelo-store/issues/7"))),
                List.of(),
                takes);
    }

    private static List<String> ids(final int first, final int last) {
        return java.util.stream.IntStream.rangeClosed(first, last)
                .mapToObj(number -> "AB" + number)
                .toList();
    }

    private static TextEdit edit(
            final @Nullable String title, final Map<TextEdit.Part, String> parts) {
        return new TextEdit(TextEdit.Kind.ISSUE, title, parts, Set.of());
    }

    private static String words(final org.assertj.core.api.ThrowableAssert.ThrowingCallable save) {
        final Throwable refused = catchThrowable(save);
        assertThat(refused).as("the save is refused").isNotNull();
        return refused instanceof WorkRefusal work
                ? String.valueOf(work.parameters().get("faults"))
                : String.valueOf(refused.getMessage());
    }

    @Test
    void aTextOverTheTrackersLimitIsRefusedBeforeASaveWithItsNameInTheWords() {
        // Harm: a text the tracker refuses is taken for saving, and the person reads only later,
        // and in the tracker's words, that it was not kept.
        final Board board = board(ELSEWHERE);

        assertThat(words(() -> Edits.text(board, "AB1", edit("x".repeat(11), Map.of()))))
                .as("a title")
                .isEqualTo(
                        "title: The title must have 1 to 10 characters, the most Elsewhere takes.");
        assertThat(
                        words(
                                () ->
                                        Edits.text(
                                                board,
                                                "AB1",
                                                edit(
                                                        null,
                                                        Map.of(
                                                                TextEdit.Part.PLAN,
                                                                "x".repeat(21))))))
                .as("a part")
                .contains("20 characters, the most Elsewhere takes");
        assertThat(words(() -> Edits.comment(board, "AB1", "x".repeat(16))))
                .as("a comment")
                .contains("15 characters, the most Elsewhere takes");
        assertThat(
                        words(
                                () ->
                                        NewIssues.check(
                                                board,
                                                "porelo-store",
                                                "x".repeat(11),
                                                "It is so.",
                                                null,
                                                null)))
                .as("a new issue's title")
                .contains("10 characters, the most Elsewhere takes");
        assertThat(
                        words(
                                () ->
                                        NewIssues.check(
                                                board,
                                                "porelo-store",
                                                "A title",
                                                "x".repeat(21),
                                                null,
                                                null)))
                .as("a new issue's text")
                .contains("20 characters, the most Elsewhere takes");
        assertThat(words(() -> NewIdeas.check(board, idea("x".repeat(11), "High"), List.of())))
                .as("an idea's title")
                .contains("10 characters, the most Elsewhere takes");
    }

    private static NewIdeas.Idea idea(final String title, final String priority) {
        return new NewIdeas.Idea(
                new NewIdeas.Story(title, "A gain", "A test", priority),
                List.of(
                        new NewIdeas.Issue(
                                "porelo-store", "An issue", "It is so.", null, "Agent")));
    }

    @Test
    void blockersOverTheTrackersLimitAreRefusedTheSameWayByEveryPath() {
        // Harm: a change of many items sends more links than the tracker keeps, where setting them
        // on one issue is refused, so the last ones are lost after the first were written.
        final Board board = board(ELSEWHERE);
        final String expected = "An issue has at most 2 blockers, the most Elsewhere takes.";

        assertThat(words(() -> Edits.blockedBy(board, "AB1", ids(2, 4))))
                .as("set on one issue")
                .isEqualTo(expected);
        assertThat(
                        BoardChanges.judge(
                                        board,
                                        List.of(
                                                new BoardChanges.Item(
                                                        null, "AB1", null, null, ids(2, 4), null)))
                                .get(0))
                .as("in a change of many items")
                .isNotNull()
                .hasMessage(expected);
        final Throwable whole =
                catchThrowable(() -> Rules.unlisted(live(board, ids(2, 4)), "porelo-store#7"));
        assertThat(whole)
                .as("an issue added with its blockers")
                .isInstanceOf(StoreException.NotSavable.class);
        assertThatCode(() -> Edits.blockedBy(board, "AB1", ids(2, 3)))
                .as("as many as the tracker takes")
                .doesNotThrowAnyException();
    }

    private static Dependencies live(final Board board, final List<String> blockers) {
        return new Dependencies() {
            @Override
            public Board board() {
                return board;
            }

            @Override
            public List<Double> ranks(final boolean story, final String priority) {
                return List.of();
            }

            @Override
            public UnlistedLinks unlisted(final String issue) {
                return new UnlistedLinks(null, blockers, true, Set.of(), Set.of());
            }
        };
    }

    @Test
    void issuesOfAStoryOverTheTrackersLimitAreRefused() {
        // Harm: the issues past the tracker's limit are missing from their story after the save.
        final Board board = board(ELSEWHERE);

        assertThat(words(() -> Edits.storyIssues(board, "ST1", ids(1, 3))))
                .as("a story's list")
                .isEqualTo("A story holds at most 2 issues, the most Elsewhere takes.");
        assertThat(
                        words(
                                () ->
                                        NewIdeas.checkFromIssues(
                                                board,
                                                new NewIdeas.Story("Title", "Gain", "Test", "High"),
                                                ids(1, 3),
                                                List.of())))
                .as("a story made over issues")
                .contains("A story holds at most 2 issues, the most Elsewhere takes.");
    }

    @Test
    void aNewIssueInAStoryThatHoldsAsManyAsTheTrackerTakesIsRefusedBeforeItIsMade() {
        // Harm: the issue is made, the tracker refuses its place, and it stands in no story.
        final Board full = holding(ELSEWHERE, List.of("AB1", "AB2"));

        assertThat(catchThrowable(() -> NewIssues.joins(full, "ST1")))
                .isInstanceOf(Moves.Refused.class)
                .hasMessageContaining("at most 2 issues, the most Elsewhere takes");
        assertThatCode(() -> NewIssues.joins(holding(ELSEWHERE, List.of("AB1")), "ST1"))
                .as("one more fits")
                .doesNotThrowAnyException();
    }

    @Test
    void anIdeaWithMoreIssuesThanAStoryMayHoldIsRefusedBeforeItIsMade() {
        // Harm: the story is made with some of its issues, the rest stands in no story.
        final NewIdeas.Issue each =
                new NewIdeas.Issue("porelo-store", "One", "It is.", null, "Agent");
        final NewIdeas.Idea idea =
                new NewIdeas.Idea(
                        new NewIdeas.Story("Story", "Gain", "Test", "High"),
                        List.of(each, each, each));

        assertThat(catchThrowable(() -> NewIdeas.check(board(ELSEWHERE), idea, List.of())))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters().toString())
                                        .contains("issues: A story holds at most 2 issues"));
    }

    @Test
    void aLimitTheTrackerLeavesOutIsNotCheckedHere() {
        // Harm: a tracker that takes more is held to the numbers of another one.
        final Board board = board(UNNAMED);

        assertThatCode(() -> Edits.blockedBy(board, "AB1", ids(2, 130)))
                .as("129 blockers")
                .doesNotThrowAnyException();
        assertThatCode(() -> Edits.storyIssues(board, "ST1", ids(1, 130)))
                .as("130 issues of a story")
                .doesNotThrowAnyException();
        assertThatCode(() -> Edits.text(board, "AB1", edit("x".repeat(1_000), Map.of())))
                .as("a title of 1,000 characters")
                .doesNotThrowAnyException();
        assertThatCode(() -> Edits.comment(board, "AB1", "x".repeat(262_144)))
                .as("a comment of 262,144 characters")
                .doesNotThrowAnyException();
        assertThat(words(() -> Edits.text(board, "AB1", edit("x".repeat(1_001), Map.of()))))
                .as("a title past what a request holds")
                .isEqualTo("title: The title must have 1 to 1000 characters.");
    }

    @Test
    void moreLabelsOrALongerNameThanTheTrackerTakesAreRefused() {
        // Harm: labels are taken for saving that the tracker drops or refuses.
        final Board board = board(ELSEWHERE);

        assertThat(words(() -> Edits.text(board, "AB1", labels("tests", "build", "security"))))
                .as("three labels")
                .contains("2 labels, the most Elsewhere takes");
        assertThatCode(() -> Edits.text(board, "AB1", labels("tests", "documentation")))
                .as("two labels, one as long as the tracker takes")
                .doesNotThrowAnyException();
        final Board shorter =
                board(new Takes("Elsewhere", 10, 20, 15, null, null, null, 5, Story.PRIORITIES));
        assertThat(words(() -> Edits.text(shorter, "AB1", labels("security"))))
                .as("a label of eight characters where five are taken")
                .contains("5 characters, the most Elsewhere takes");
    }

    private static TextEdit labels(final String... labels) {
        return new TextEdit(
                TextEdit.Kind.ISSUE,
                null,
                Map.of(),
                Set.of(),
                List.of(labels),
                List.of(),
                List.of());
    }

    @Test
    void aPriorityTheTrackerLacksIsRefusedBeforeASaveWithThoseItHas() {
        // Harm: a priority the tracker has no option for is shown as saved, then lost.
        final Board board = board(ELSEWHERE);
        final String expected = "A priority on Elsewhere is Highest, High, Medium or Low.";

        assertThat(words(() -> Edits.fields(board, "AB1", priority("Lowest"))))
                .as("an issue's")
                .isEqualTo(expected);
        assertThat(words(() -> Priorities.check(board, "ST1", "Lowest")))
                .as("a story's")
                .isEqualTo(expected);
        assertThat(words(() -> NewIdeas.check(board, idea("Title", "Lowest"), List.of())))
                .as("an idea's")
                .contains(expected);
        assertThatCode(() -> Edits.fields(board, "AB1", priority("Low")))
                .as("one the tracker has")
                .doesNotThrowAnyException();
    }

    private static Fields priority(final @Nullable String priority) {
        return new Fields(Set.of(Fields.Field.PRIORITY), null, null, priority, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"High", "Medium"})
    void aTrackerWithoutPrioritiesTakesAnIdeaWithTheFilledInOneAlone(final String priority) {
        // Harm: no idea can be saved to a tracker without priorities, or one the person chose is
        // dropped without a word.
        final Board board = board(NO_PRIORITY);

        if (priority.equals("Medium")) {
            assertThatCode(() -> NewIdeas.check(board, idea("Title", priority), List.of()))
                    .doesNotThrowAnyException();
        } else {
            assertThat(words(() -> NewIdeas.check(board, idea("Title", priority), List.of())))
                    .contains("Elsewhere has no priorities.");
        }
        assertThat(words(() -> Edits.fields(board, "AB1", priority(priority))))
                .as("chosen for an issue")
                .isEqualTo("Elsewhere has no priorities.");
    }

    @Test
    void aDiscussionIsGivenTheTrackersOwnBoundsAndPriorities() {
        // Harm: a format wider than the check lets a discussion write an idea the planner refuses.
        final String prompt =
                IdeaDiscussion.offer(
                                WorkProposalTest.board(),
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "Let people tag stories")
                        .prompt();
        assertThat(prompt).as("without a tracker's limits").contains("\"maxLength\": 1000,");

        final Board held = WorkProposalTest.board();
        final String elsewhere =
                IdeaDiscussion.offer(
                                new Board(
                                        held.revision(),
                                        held.workflow(),
                                        held.stories(),
                                        held.issues(),
                                        held.repositories(),
                                        held.faults(),
                                        held.tracked(),
                                        held.unlisted(),
                                        held.repositoryWarnings(),
                                        ELSEWHERE),
                                WorkProposalTest.rules(WorkRule.Per.REPOSITORY),
                                "Let people tag stories")
                        .prompt();
        assertThat(elsewhere)
                .as("the tracker's title, text and priorities")
                .contains(
                        "\"maxLength\": 10,",
                        "\"maxLength\": 20,",
                        "[\"Highest\", \"High\", \"Medium\", \"Low\"]")
                .doesNotContain("Lowest", "\"maxLength\": 256");
    }
}
