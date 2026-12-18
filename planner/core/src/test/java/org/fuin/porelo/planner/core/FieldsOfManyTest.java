package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Fields of many issues and priorities of stories set in one call, each item judged alone. */
class FieldsOfManyTest {

    private static final MovePreview.Running NOTHING_RUNS = (issues, stories) -> List.of();

    private static final Fields NONE =
            new Fields(EnumSet.noneOf(Fields.Field.class), null, null, null, null);

    private static Board board(final List<Story> stories, final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(
                                List.of("Idea", "Backlog", "Building", "Review", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Building"), "Review"),
                stories,
                List.of(issues),
                new Work(Map.of(), List.of()));
    }

    private static Issue issue(final String id, final String priority) {
        return new Issue(
                        id, "porelo-planner", "An issue", "Backlog", "S", List.of(), null, null, "")
                .withPriority(priority);
    }

    private static Story story(final String id, final String priority, final String... issues) {
        return new Story(id, "A story", "Backlog", priority, null, List.of(issues), "", null);
    }

    private static FieldsOfMany.IssueAsk size(final String issue, final String size) {
        return new FieldsOfMany.IssueAsk(
                issue, new Fields(Set.of(Fields.Field.SIZE), size, null, null, null), null);
    }

    private static FieldsOfMany.IssueAsk priority(final String issue, final String priority) {
        return new FieldsOfMany.IssueAsk(
                issue, new Fields(Set.of(Fields.Field.PRIORITY), null, null, priority, null), null);
    }

    private static Fields medium() {
        return new Fields(Set.of(Fields.Field.PRIORITY), null, null, "Medium", null);
    }

    private static FieldsOfMany.IssueAsk joining(final String issue, final String story) {
        return new FieldsOfMany.IssueAsk(issue, NONE, story);
    }

    private static FieldsOfMany.Judged judge(
            final Board board,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        return FieldsOfMany.judge(board, issues, stories, NOTHING_RUNS);
    }

    /** The name of the item's refusal, or empty for an item not refused. */
    private static String refusalName(final FieldsOfMany.Item item) {
        final @Nullable RuntimeException refusal = item.refusal();
        if (refusal instanceof Moves.Refused refused) {
            return refused.name();
        }
        return refusal instanceof WorkRefusal work ? work.name() : "";
    }

    @Test
    void tenSizesAreSetInOneSaveAndEachIsAnsweredSaved() {
        // Harm: a call that saves some of the sizes, or answers them in another order.
        final List<Issue> issues = new ArrayList<>();
        final List<FieldsOfMany.IssueAsk> asks = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            issues.add(issue("PL" + i, "Medium"));
            asks.add(size("PL" + i, "M"));
        }

        final FieldsOfMany.Judged judged =
                judge(board(List.of(), issues.toArray(new Issue[0])), asks, List.of());

        assertThat(judged.items())
                .as("every issue answered once, in the order sent, saved")
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactlyElementsOf(
                        asks.stream()
                                .map(ask -> tuple(ask.issue(), FieldsOfMany.Outcome.SAVED))
                                .toList());
        assertThat(judged.steps())
                .as("ten writes of the size, one per issue")
                .hasSize(10)
                .allSatisfy(
                        step ->
                                assertThat(((FieldsOfMany.SetIssue) step).fields().size())
                                        .as("the size written")
                                        .isEqualTo("M"));
    }

    @Test
    void anIssueTheRulesRefuseIsNamedWithItsRefusalWhileTheOthersAreSaved() {
        // Harm: one refused issue holding back the others, or dropped without its refusal.
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(), issue("PL1", "Medium"), issue("PL2", "Medium")),
                        List.of(size("PL1", "M"), size("PL9", "M"), size("PL2", "L")),
                        List.of());

        assertThat(judged.items())
                .as("what became of each issue")
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactly(
                        tuple("PL1", FieldsOfMany.Outcome.SAVED),
                        tuple("PL9", FieldsOfMany.Outcome.REFUSED),
                        tuple("PL2", FieldsOfMany.Outcome.SAVED));
        assertThat(refusalName(judged.items().get(1)))
                .as("the refusal the call alone would give for an issue the board lacks")
                .isEqualTo("NoSuchIssue");
        assertThat(judged.steps())
                .as("only the two allowed issues are written")
                .extracting(step -> ((FieldsOfMany.SetIssue) step).issue())
                .containsExactly("PL1", "PL2");
    }

    @Test
    void aValueAnIssueHoldsAlreadyIsUnchangedAndNothingIsWritten() {
        // Harm: a commit for a change that changes nothing.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Medium", "PL1", "PL2", "PL3")),
                                issue("PL1", "Medium"),
                                issue("PL2", "Medium"),
                                issue("PL3", "Medium")),
                        List.of(size("PL1", "S"), priority("PL2", "Medium"), joining("PL3", "ST1")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Medium")));

        assertThat(judged.items())
                .as("each item answered unchanged")
                .extracting(FieldsOfMany.Item::outcome)
                .containsOnly(FieldsOfMany.Outcome.UNCHANGED);
        assertThat(judged.items())
                .as("nothing is raised")
                .allSatisfy(item -> assertThat(item.raised()).isNull());
        assertThat(judged.steps()).as("nothing is written").isEmpty();
    }

    @Test
    void anIssueSetAboveItsStoryRaisesTheStoryInTheSameSaveAndNamesIt() {
        // Harm: a story left below an issue the call raised, shown as a breach of the stories'
        // priority rule after a save through the planner.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Medium", "PL1"), story("ST2", "Low", "PL2")),
                                issue("PL1", "Medium"),
                                issue("PL2", "Low")),
                        List.of(priority("PL2", "High")),
                        List.of());

        assertThat(judged.items())
                .as("the issue is saved and names the story raised with it")
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.outcome()).isEqualTo(FieldsOfMany.Outcome.SAVED);
                            assertThat(item.raised())
                                    .as("the stories raised")
                                    .containsExactly("ST2");
                        });
        assertThat(judged.steps())
                .as("the issue's priority, then the story raised to it, ST1 untouched")
                .containsExactly(
                        new FieldsOfMany.SetIssue(
                                "PL2",
                                new Fields(
                                        Set.of(Fields.Field.PRIORITY), null, null, "High", null)),
                        new FieldsOfMany.Priority("ST2", "High"));
    }

    @Test
    void anIssueJoiningALowerStoryRaisesThatStory() {
        // Harm: an issue moved under a story that ranks lower, which then builds it late.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Low"), story("ST2", "High", "PL1")),
                                issue("PL1", "High")),
                        List.of(joining("PL1", "ST1")),
                        List.of());

        assertThat(judged.items().getFirst().raised())
                .as("the story the issue joins is raised with it")
                .containsExactly("ST1");
        assertThat(judged.steps())
                .as("the new list, then the priority of the story that took the issue")
                .extracting(step -> step.getClass().getSimpleName())
                .containsExactly("Members", "Priority");
        assertThat(judged.steps().getLast()).isEqualTo(new FieldsOfMany.Priority("ST1", "High"));
    }

    @Test
    void aStoryGivenAPriorityBelowItsOpenIssueIsRefusedNamingTheIssue() {
        // Harm: a story saved below its issues, where the planner then reports it as broken.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Highest", "PL1", "PL2")),
                                issue("PL1", "High"),
                                issue("PL2", "Low")),
                        List.of(),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Medium")));

        assertThat(judged.items())
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.outcome()).isEqualTo(FieldsOfMany.Outcome.REFUSED);
                            assertThat(refusalName(item)).isEqualTo("MoveNotAllowed");
                            assertThat(item.refusal()).hasMessageContaining("PL1");
                        });
        assertThat(judged.steps()).as("nothing is written, no issue is raised").isEmpty();
    }

    @Test
    void aStorySetHigherThanItsIssuesIsSavedAndRaisesNothing() {
        // Harm: a person's higher setting overwritten or refused.
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(story("ST1", "Low", "PL1")), issue("PL1", "Medium")),
                        List.of(),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Highest")));

        assertThat(judged.steps()).containsExactly(new FieldsOfMany.Priority("ST1", "Highest"));
    }

    @Test
    void aCallLoweringIssuesAndTheirStoryTogetherIsSaved() {
        // Harm: a story that can never be lowered, since its issues are judged on the old board.
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(story("ST1", "High", "PL1")), issue("PL1", "High")),
                        List.of(priority("PL1", "Low")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Low")));

        assertThat(judged.items())
                .extracting(FieldsOfMany.Item::outcome)
                .containsOnly(FieldsOfMany.Outcome.SAVED);
        assertThat(judged.steps())
                .extracting(FieldsOfMany.Step::targets)
                .containsExactly(Set.of("ST1"), Set.of("PL1"));
    }

    @Test
    void aStoryThatCannotBeSetRefusesTheIssueThatWouldRaiseIt() {
        // Harm: a story saved over a hand edit it holds back, or a breach left in its place.
        final Story held = story("ST1", "Low", "PL1").withWarnings(List.of(Warning.wrongParent()));
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(held), issue("PL1", "Low")),
                        List.of(priority("PL1", "High")),
                        List.of());

        assertThat(judged.items())
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.outcome()).isEqualTo(FieldsOfMany.Outcome.REFUSED);
                            assertThat(refusalName(item)).isEqualTo("MoveNotAllowed");
                        });
        assertThat(judged.steps()).isEmpty();
    }

    @Test
    void aClosedIssueRaisesNoStory() {
        // Harm: finished work holding its story's priority up.
        final Issue finished =
                new Issue(
                                "PL1",
                                "porelo-planner",
                                "An issue",
                                "Finished",
                                "S",
                                List.of(),
                                null,
                                null,
                                "")
                        .withPriority("Low");
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(story("ST1", "Low", "PL1")), finished),
                        List.of(priority("PL1", "Highest")),
                        List.of());

        assertThat(judged.steps())
                .extracting(FieldsOfMany.Step::targets)
                .containsExactly(Set.of("PL1"));
    }

    @Test
    void aStoryPriorityTheCallSendsUnchangedBesideAnIssueAboveItIsRefusedAndTheStoryRaised() {
        // Harm: a story answered unchanged while the same save writes it another priority.
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(story("ST1", "Low", "PL1")), issue("PL1", "Low")),
                        List.of(priority("PL1", "High")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Low")));

        assertThat(judged.items())
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactly(
                        tuple("PL1", FieldsOfMany.Outcome.SAVED),
                        tuple("ST1", FieldsOfMany.Outcome.REFUSED));
        assertThat(refusalName(judged.items().getLast())).isEqualTo("MoveNotAllowed");
        assertThat(judged.items().getFirst().raised()).containsExactly("ST1");
        assertThat(judged.steps()).contains(new FieldsOfMany.Priority("ST1", "High"));
    }

    @Test
    void aStoryPriorityAtOrAboveTheIssuesThatTheCallRaisesStandsWithoutASecondWrite() {
        // Harm: the story written twice, or the issue said to have raised a story the person set.
        final FieldsOfMany.Judged judged =
                judge(
                        board(List.of(story("ST1", "Low", "PL1")), issue("PL1", "Low")),
                        List.of(priority("PL1", "High")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Highest")));

        assertThat(judged.items())
                .extracting(FieldsOfMany.Item::outcome)
                .containsOnly(FieldsOfMany.Outcome.SAVED);
        assertThat(judged.items().getFirst().raised()).as("nothing raised").isNull();
        assertThat(judged.steps())
                .filteredOn(step -> step instanceof FieldsOfMany.Priority)
                .containsExactly(new FieldsOfMany.Priority("ST1", "Highest"));
    }

    @Test
    void onlyTheIssueThatReachesAboveAHeldStoryIsRefusedAndOnlyItNamesTheRaise() {
        // Harm: an issue set at or below its story refused or told it raised the story, because
        // another issue of the call did.
        final Story held =
                story("ST1", "Medium", "PL1", "PL2").withWarnings(List.of(Warning.wrongParent()));
        final FieldsOfMany.Judged refused =
                judge(
                        board(List.of(held), issue("PL1", "Medium"), issue("PL2", "Medium")),
                        List.of(priority("PL1", "High"), priority("PL2", "Low")),
                        List.of());
        assertThat(refused.items())
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactly(
                        tuple("PL1", FieldsOfMany.Outcome.REFUSED),
                        tuple("PL2", FieldsOfMany.Outcome.SAVED));

        final FieldsOfMany.Judged raised =
                judge(
                        board(
                                List.of(story("ST1", "Low", "PL1", "PL2", "PL3")),
                                issue("PL1", "Low"),
                                issue("PL2", "Low"),
                                issue("PL3", "Low")),
                        List.of(
                                priority("PL1", "High"),
                                priority("PL2", "Lowest"),
                                priority("PL3", "Low")),
                        List.of());
        assertThat(raised.items())
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::raised)
                .containsExactly(
                        tuple("PL1", List.of("ST1")), tuple("PL2", null), tuple("PL3", null));
        assertThat(raised.items().get(2).outcome()).isEqualTo(FieldsOfMany.Outcome.UNCHANGED);
    }

    @Test
    void anIssueSetAboveItsStoryRaisesItThoughAnotherOpenIssueAlreadyBreachesIt() {
        // Harm: a story left below an issue the call raised because a hand edit had left it below
        // another; a size alone still leaves it as it is.
        final Board breached =
                board(
                        List.of(story("ST1", "Low", "PL1", "PL2")),
                        issue("PL1", "High"),
                        issue("PL2", "Low"));

        assertThat(judge(breached, List.of(priority("PL2", "High")), List.of()).steps())
                .contains(new FieldsOfMany.Priority("ST1", "High"));
        assertThat(judge(breached, List.of(size("PL2", "M")), List.of()).steps())
                .extracting(FieldsOfMany.Step::targets)
                .containsExactly(Set.of("PL2"));
    }

    @Test
    void aBreachMadeByHandIsNotRaisedByACallThatDoesNotWorsenIt() {
        // Harm: a save of another issue rewriting a story the person left low on purpose.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Low", "PL1", "PL2")),
                                issue("PL1", "High"),
                                issue("PL2", "Low")),
                        List.of(size("PL2", "M")),
                        List.of());

        assertThat(judged.steps())
                .extracting(FieldsOfMany.Step::targets)
                .containsExactly(Set.of("PL2"));
    }

    @Test
    void aStoryLoweredBesideAJoinOfAHigherIssueSavesNoBreachUnnamed() {
        // Harm: a story saved at Low over an issue at High that joined it in the same call.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Medium", "PL1"), story("ST2", "Low", "PL2")),
                                issue("PL1", "Low"),
                                issue("PL2", "High")),
                        List.of(joining("PL2", "ST1")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "Low")));

        assertThat(judged.steps())
                .as("the story is raised to the joined issue, not lowered to what was asked")
                .filteredOn(step -> step instanceof FieldsOfMany.Priority)
                .containsExactly(new FieldsOfMany.Priority("ST1", "High"));
        assertThat(judged.items().getLast())
                .as("the story is refused, not saved below the joined issue")
                .satisfies(
                        item ->
                                assertThat(item.outcome())
                                        .as("outcome")
                                        .isEqualTo(FieldsOfMany.Outcome.REFUSED));
    }

    @Test
    void anIssueGivenAStoryJoinsItAndLeavesTheOneThatHeldIt() {
        // Harm: an issue in two stories, or a story list written without the issue it was given.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Low", "PL1"), story("ST2", "Low", "PL2")),
                                issue("PL1", "Low"),
                                issue("PL2", "Low"),
                                issue("PL3", "Low")),
                        List.of(joining("PL2", "ST1"), joining("PL3", "ST1")),
                        List.of());

        assertThat(judged.items())
                .as("both joins saved")
                .extracting(FieldsOfMany.Item::outcome)
                .containsOnly(FieldsOfMany.Outcome.SAVED);
        assertThat(judged.steps())
                .as("one list of the story, with both issues after its own")
                .singleElement()
                .isInstanceOfSatisfying(
                        FieldsOfMany.Members.class,
                        members -> {
                            assertThat(members.story()).as("story").isEqualTo("ST1");
                            assertThat(members.issues())
                                    .as("the whole list")
                                    .containsExactly("PL1", "PL2", "PL3");
                            assertThat(members.targets())
                                    .as("the story, the issues it gains and the story one leaves")
                                    .containsExactlyInAnyOrder("ST1", "ST2", "PL2", "PL3");
                        });
    }

    @Test
    void anIssueAnotherStoryHoldsThatATaskWorksIsRefusedAndTheOthersAreSaved() {
        // Harm: a started task's result no longer belonging to the story it works for.
        final MovePreview.Running running =
                (issues, stories) ->
                        issues.contains("PL2")
                                ? List.of(
                                        new MovePreview.Owned(
                                                "ST2", "run", List.of("t1"), List.of()))
                                : List.of();

        final FieldsOfMany.Judged judged =
                FieldsOfMany.judge(
                        board(
                                List.of(story("ST1", "Low"), story("ST2", "Low", "PL2")),
                                issue("PL2", "Low"),
                                issue("PL3", "Low")),
                        List.of(joining("PL2", "ST1"), joining("PL3", "ST1")),
                        List.of(),
                        running);

        assertThat(judged.items())
                .as("the worked issue is refused, the free one saved")
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactly(
                        tuple("PL2", FieldsOfMany.Outcome.REFUSED),
                        tuple("PL3", FieldsOfMany.Outcome.SAVED));
        assertThat(refusalName(judged.items().getFirst()))
                .as("the refusal naming the work")
                .isEqualTo("WorkRunning");
        assertThat(judged.steps())
                .as("the list holds the free issue alone")
                .singleElement()
                .isInstanceOfSatisfying(
                        FieldsOfMany.Members.class,
                        members ->
                                assertThat(members.issues()).as("the list").containsExactly("PL3"));
    }

    @Test
    void aStoryWrittenTwiceInOneCallIsRefusedTheSecondTime() {
        // Harm: a write judged on a version an earlier write of the same call already moved.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Low"), story("ST2", "Low", "PL2")),
                                issue("PL2", "Low")),
                        List.of(joining("PL2", "ST1")),
                        List.of(new FieldsOfMany.StoryAsk("ST1", "High")));

        assertThat(judged.items())
                .as("the join first, the story's priority refused")
                .extracting(FieldsOfMany.Item::item, FieldsOfMany.Item::outcome)
                .containsExactly(
                        tuple("PL2", FieldsOfMany.Outcome.SAVED),
                        tuple("ST1", FieldsOfMany.Outcome.REFUSED));
        assertThat(refusalName(judged.items().getLast()))
                .as("the refusal")
                .isEqualTo("EditNotAllowed");
    }

    @Test
    void anItemNamedTwiceOrNamingNothingIsRefused() {
        // Harm: two asks for one item judged on the same version, or an empty ask saved.
        final FieldsOfMany.Judged judged =
                judge(
                        board(
                                List.of(story("ST1", "Low")),
                                issue("PL1", "Low"),
                                issue("PL2", "Low")),
                        List.of(
                                size("PL1", "M"),
                                size("PL1", "L"),
                                new FieldsOfMany.IssueAsk("PL2", NONE, null)),
                        List.of(
                                new FieldsOfMany.StoryAsk("ST1", "High"),
                                new FieldsOfMany.StoryAsk("ST1", "Low")));

        assertThat(judged.items())
                .as("every item refused")
                .extracting(FieldsOfMany.Item::outcome)
                .containsOnly(FieldsOfMany.Outcome.REFUSED);
        assertThat(judged.steps()).as("nothing is written").isEmpty();
    }
}
