package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Harm: two saves that write one issue are taken for apart and race, or all wait for all. */
class TouchedTest {

    /** ST1 holds AA1 and AA2, ST2 holds AB1; AA2 waits on AB1; AC1 stands in no story. */
    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(story("ST1", "AA1", "AA2"), story("ST2", "AB1")),
                    List.of(issue("AA1"), issue("AA2", "AB1"), issue("AB1"), issue("AC1")));

    private static Story story(final String id, final String... issues) {
        return new Story(id, "Title", "Idea", "High", null, List.of(issues), "", null);
    }

    private static Issue issue(final String id, final String... blockedBy) {
        return new Issue(
                id, "planner", "Title", "Idea", null, List.of(blockedBy), null, null, "Text");
    }

    private static Set<String> touched(final Command... commands) {
        return Touched.by(List.of(commands), BOARD);
    }

    private static Command.SetText text(final String item) {
        return new Command.SetText(
                "text-" + item,
                item,
                new TextEdit(TextEdit.Kind.ISSUE, "New", Map.of(), Set.of()),
                Basis.none(),
                Recheck.none());
    }

    private static Command.Write write(final String item, final Writes writes) {
        return new Command.Write("write-" + item, item, writes, Basis.none(), Recheck.none());
    }

    private static NewIssue under(final String story) {
        return new NewIssue(
                "planner", "New", "It holds.", null, Worker.AGENT, null, null, story, null);
    }

    @Test
    void anEditNamesItsIssueAndNeverTheStoryThatHoldsIt() {
        assertThat(touched(text("AA1"))).containsExactly("AA1");
        assertThat(touched(text("AA2"))).containsExactly("AA2");
        assertThat(touched(write("AA1", new Writes(Map.of("AA1", "Finished"), Map.of()))))
                .containsExactly("AA1");
        assertThat(
                        touched(
                                new Command.SetFields(
                                        "fields",
                                        "AA1",
                                        new Fields(Set.of(Fields.Field.RANK), null, null, null, 3),
                                        Basis.none(),
                                        Recheck.none())))
                .containsExactly("AA1");
        assertThat(touched(new Command.Comment("comment", "AA1", "Seen."))).containsExactly("AA1");
        assertThat(touched(new Command.AddUnlisted("add", "XX9", Basis.none(), Recheck.none())))
                .containsExactly("XX9");
    }

    @Test
    void aStorysPriorityBesideAnIssuesMoveNamesBoth() {
        assertThat(
                        touched(
                                write("AA1", new Writes(Map.of("AA1", "Finished"), Map.of())),
                                write(
                                        "ST1",
                                        new Writes(
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of("ST1", "Highest")))))
                .containsExactlyInAnyOrder("AA1", "ST1");
    }

    @Test
    void blockersNameTheIssueAndEachBlockerGoingInOrOutAlone() {
        assertThat(
                        touched(
                                new Command.SetBlockers(
                                        "swap",
                                        "AA2",
                                        List.of("AC1"),
                                        Basis.none(),
                                        Recheck.none())))
                .containsExactlyInAnyOrder("AA2", "AB1", "AC1");
        assertThat(
                        touched(
                                new Command.SetBlockers(
                                        "more",
                                        "AA2",
                                        List.of("AB1", "AC1"),
                                        Basis.none(),
                                        Recheck.none())))
                .as("a blocker that stays is not written")
                .containsExactlyInAnyOrder("AA2", "AC1");
    }

    @Test
    void aStorysListNamesEachIssueGoingInOrOutAndTheStoryItComesFrom() {
        assertThat(
                        touched(
                                new Command.SetStoryIssues(
                                        "list",
                                        "ST1",
                                        List.of("AA2", "AB1", "AC1"),
                                        Basis.none(),
                                        Recheck.none())))
                .containsExactlyInAnyOrder("ST1", "AA1", "AB1", "ST2", "AC1");
        assertThat(
                        touched(
                                new Command.SetStoryIssues(
                                        "order",
                                        "ST1",
                                        List.of("AA2", "AA1"),
                                        Basis.none(),
                                        Recheck.none())))
                .as("a new order writes the story alone")
                .containsExactly("ST1");
    }

    @Test
    void aNewItemNamesWhatItHangsUnderOrTakes() {
        assertThat(
                        touched(
                                new Command.CreateIssue(
                                        "new", under("ST1"), Basis.none(), Recheck.none())))
                .containsExactly("ST1");
        assertThat(
                        touched(
                                new Command.CreateIssue(
                                        "new", under(null), Basis.none(), Recheck.none())))
                .as("nobody else knows an issue not made yet")
                .isEmpty();
        assertThat(
                        touched(
                                new Command.CreateStory(
                                        "story",
                                        new StoryFromIssues(
                                                "Story",
                                                "Gain",
                                                "Test",
                                                "High",
                                                List.of("AB1", "AC1")),
                                        Basis.none(),
                                        Recheck.none())))
                .containsExactlyInAnyOrder("AB1", "ST2", "AC1");
    }

    @Test
    void aRepositorysLabelsAreANameNoIssueHas() {
        final Set<String> labels =
                touched(
                        new Command.CorrectLabels(
                                "labels",
                                "planner",
                                List.of(
                                        new RepositoryWarning.Call(
                                                RepositoryWarning.Call.Action.DELETE,
                                                "old",
                                                null,
                                                null))));
        assertThat(labels).containsExactly("labels:planner");
        assertThat(
                        org.assertj.core.api.Assertions.catchThrowable(
                                () -> Ids.issue("labels:planner")))
                .as("no issue can be named so")
                .isNotNull();
    }
}
