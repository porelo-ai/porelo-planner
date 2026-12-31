package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The names a person tells the planner's tasks apart by. */
class TaskNamesTest {

    // Harm: two tasks a person cannot tell apart, and the wrong one is stopped.
    @Test
    void anAnalysisNamesItsStoryOrHowManyAndItsRepositoryOrThatItReadsThemAll() {
        assertThat(TaskNames.analysis(List.of("#12"), "planner"))
                .isEqualTo("Analysis · #12 · planner");
        assertThat(TaskNames.analysis(List.of("#12", "#13", "#14"), null))
                .isEqualTo("Analysis · 3 stories · all repositories");
    }

    // Harm: a deputy that cannot be told from another plan's.
    @Test
    void aPlansTasksCarryThePlansName() {
        assertThat(TaskNames.deputy("Round 14")).isEqualTo("Deputy · Round 14");
        assertThat(TaskNames.assistant("Round 14")).isEqualTo("Assistant · Round 14");
    }

    // Harm: Porelo refuses the name, so a start fails for a name nobody needs.
    @ParameterizedTest
    @MethodSource("odd")
    void noNameMakesAStartFail(final String repository) {
        final String name = TaskNames.analysis(List.of("#12"), repository);

        assertThat(name).startsWith("Analysis · #12");
        assertThat(name.codePointCount(0, name.length())).isBetween(1, 100);
        assertThat(name.codePoints())
                .noneMatch(
                        each -> Character.isISOControl(each) || each == 0x2028 || each == 0x2029);
    }

    static Stream<String> odd() {
        return Stream.of(
                "",
                " ",
                "a\nb",
                "a\u0000\u0085b",
                "a\u2028b\u2029",
                "x".repeat(101),
                "\uD83D\uDE00".repeat(100));
    }

    // Harm: a long name loses its story, which tells the tasks apart, and nothing says it was cut.
    @Test
    void aLongNameIsCutAtItsRepository() {
        final String fits = "x".repeat(100 - "Analysis · #12 · ".length());

        assertThat(TaskNames.analysis(List.of("#12"), fits)).endsWith("x").hasSize(100);
        assertThat(TaskNames.analysis(List.of("#12"), fits + "x"))
                .startsWith("Analysis · #12 · xx")
                .endsWith("x…")
                .hasSize(100);
    }

    // Harm: a long id takes the repository's place, and two tasks of one item read alike.
    @Test
    void aLongIdIsCutBeforeTheRepositoryIsLost() {
        final String id = "x".repeat(128);

        assertThat(TaskNames.analysis(List.of(id), "planner"))
                .startsWith("Analysis · xxx")
                .endsWith("x… · planner")
                .hasSizeLessThanOrEqualTo(100);
        assertThat(TaskNames.offer(offer("s".repeat(128), id), board("#12")))
                .startsWith("sss")
                .contains("s… · xxx")
                .contains("x… · alpha")
                .hasSizeLessThanOrEqualTo(100);
    }

    // Harm: a build of several issues reads as a build of one of them, or of none.
    @Test
    void anOfferNamesItsOneIssueOrElseItsStory() {
        final Board board = board(new ItemNames("1", "#12", null), new ItemNames("2", "#13", null));

        assertThat(TaskNames.offer(offer("Implementing", "AA1"), board))
                .isEqualTo("Implementing · #13 · alpha");
        assertThat(TaskNames.offer(offer("Implementing", "AA1", "AA2"), board))
                .isEqualTo("Implementing · #12 · alpha");
    }

    private static Offer offer(final String state, final String... issues) {
        final Role role =
                new Role(
                        "author",
                        Role.End.PUSHES_WORK,
                        Role.Workspace.OWN,
                        false,
                        true,
                        List.of(Role.Right.PUSH));
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Finished",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("agent", "model"),
                        Map.of(),
                        null,
                        role);
        return new Offer(
                "offer-1",
                new WorkOrder.Task(
                        "alpha", List.of(issues), role, "agent", "model", null, "AGENT", "Build"),
                new NextStep.Binding("ST1", "alpha", List.of(issues), false, state, "AGENT", rule),
                "OFFERED",
                null,
                null,
                null,
                "2026-01-01T00:00:00Z",
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    // Harm: the name shows another number than the board, or a whole address.
    @ParameterizedTest
    @MethodSource("numbers")
    void aNumberIsTheTrackersOwnOrTheId(
            final String shortName, final @Nullable String mention, final String number) {
        final Board board = board(new ItemNames("1", shortName, mention));

        assertThat(TaskNames.number(board, "ST1")).as("a story's").isEqualTo(number);
        assertThat(TaskNames.number(board, "AA1")).as("an issue's").isEqualTo(number(number));
        assertThat(TaskNames.number(board, "gone")).as("off the board").isEqualTo("gone");
    }

    private static String number(final String story) {
        return story.equals("ST1") ? "AA1" : story;
    }

    static Stream<Arguments> numbers() {
        return Stream.of(
                Arguments.of("#12", "acme/central#12", "#12"),
                Arguments.of("central#12", "acme/central#12", "#12"),
                Arguments.of("Some words", "acme/central#12", "#12"),
                Arguments.of("central!12", null, "!12"),
                Arguments.of("KEY-7", "KEY-7", "ST1"),
                Arguments.of("Phase 12", null, "ST1"),
                Arguments.of("ST1", null, "ST1"));
    }

    private static Board board(final String shortName) {
        return board(new ItemNames("1", shortName, null));
    }

    private static Board board(final ItemNames names) {
        return board(names, names);
    }

    private static Board board(final ItemNames names, final ItemNames issue) {
        return new Board(
                new Revision("board@1"),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story("ST1", "Story", "Backlog", "High", null, List.of("AA1"), "", null)
                                .withNames(names)),
                List.of(
                        new Issue(
                                        "AA1", "alpha", "Issue", "Backlog", null, List.of(), null,
                                        null, "")
                                .withNames(issue)),
                ProjectRepository.named(List.of("alpha")));
    }
}
