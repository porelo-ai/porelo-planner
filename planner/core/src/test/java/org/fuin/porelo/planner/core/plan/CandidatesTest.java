package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.Candidates.Candidate;
import org.fuin.porelo.planner.core.plan.DraftCheck.Kind;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Each issue of a board is offered for a draft exactly when a draft of it could be released. */
class CandidatesTest {

    private static final String HOST = "host-1";

    private static final Map<String, String> HELD = Map.of("ST2", "plan-1", "NN1", "plan-3");

    private static Issue issue(final String id, final String state, final String... by) {
        return DraftCheckTest.issue(id, state, 30.0, null, by);
    }

    private static List<Candidate> all(final Board board) {
        return Candidates.of(board, HOST, Map.of(), List.of());
    }

    private static List<String> found(final Board board, final String... parts) {
        return Candidates.of(board, HOST, Map.of(), List.of(parts)).stream()
                .map(Candidate::issue)
                .toList();
    }

    private static Candidate of(final List<Candidate> candidates, final String id) {
        return candidates.stream()
                .filter(each -> each.issue().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no candidate " + id));
    }

    @Test
    void anIssueOutsideADraftGetsExactlyTheChecksADraftOfItAloneGets() {
        // Harm: the person picks an issue the draft then refuses, or never sees one that could be
        // planned, as the picker and the draft judge by rules of their own.
        final Board board =
                DraftCheckTest.board(
                        issue("AA1", "Backlog", "OO1", "HH1", "RV1"),
                        DraftCheckTest.issue("AA1.1", "Backlog", 5.0, "AA1"),
                        issue("AA3", "Implementing"),
                        issue("BB1", "Backlog"),
                        issue("HH1", "Backlog").withPlan("host-1/plan-7"),
                        issue("NN1", "Backlog"),
                        DraftCheckTest.issue("OO1", "Backlog", null, null),
                        issue("RV1", "Review"),
                        issue("TT1", "Backlog").withPlan("a text"));
        final Map<String, String> stories = Map.of("AA1", "ST1", "AA1.1", "ST1", "AA3", "ST1");

        final List<Candidate> candidates = Candidates.of(board, HOST, HELD, List.of());

        assertThat(candidates)
                .extracting(Candidate::issue)
                .as("every issue, in the board's order")
                .containsExactlyElementsOf(board.issues().stream().map(Issue::id).toList());
        for (final Candidate each : candidates) {
            final @Nullable String story =
                    each.issue().equals("BB1") ? "ST2" : stories.get(each.issue());
            assertThat(each.reasons())
                    .as("the checks of %s", each.issue())
                    .isEqualTo(
                            DraftCheck.check(
                                    DraftCheckTest.draft(new Scope.Entry(each.issue(), story)),
                                    board,
                                    HOST,
                                    true,
                                    HELD));
        }
        assertThat(candidates.stream().flatMap(each -> each.reasons().stream()))
                .extracting(DraftCheck.Check::kind)
                .as("each kind that can stand against an issue is among them")
                .contains(
                        Kind.NOT_IN_BACKLOG,
                        Kind.NO_ESTIMATE,
                        Kind.DEPENDENCY_OUTSIDE,
                        Kind.HELD_BY_PLAN,
                        Kind.STORY_HELD);
        assertThat(candidates.stream().filter(Candidate::ready))
                .as("neither a held issue, nor one not estimated, nor what waits for it")
                .extracting(Candidate::issue)
                .containsExactly("AA1.1");
        assertThat(candidates.stream().filter(Candidate::built))
                .extracting(Candidate::issue)
                .containsExactly("RV1");
    }

    @Test
    void anIssueThatWaitsForAPartIsOfferedWhereTheWholeCanBePlanned() {
        // Harm: an issue can never be picked although a draft of it and the whole is released.
        final Board board =
                DraftCheckTest.board(
                        issue("AA1", "Backlog", "PP1.1"),
                        issue("PP1", "Backlog"),
                        DraftCheckTest.issue("PP1.1", "Backlog", null, "PP1"),
                        issue("BB1", "Backlog", "QQ1.1"),
                        issue("QQ1", "Implementing"),
                        DraftCheckTest.issue("QQ1.1", "Backlog", null, "QQ1"));

        assertThat(all(board))
                .filteredOn(Candidate::ready)
                .extracting(Candidate::issue)
                .as("the whole takes its part along; one that cannot be planned does not")
                .containsExactly("AA1", "PP1");
        assertThat(
                        DraftCheck.check(
                                DraftCheckTest.draft(
                                        new Scope.Entry("AA1", "ST1"),
                                        new Scope.Entry("PP1", null)),
                                board,
                                HOST,
                                true,
                                Map.of()))
                .as("the draft of both")
                .isEmpty();
    }

    @Test
    void anIssueIsOfferedOnlyWhereEveryBlockerItWaitsForCanBePlannedToo() {
        // Harm: the person picks an issue with its blocker and meets a draft no picking settles.
        final List<Candidate> candidates =
                all(
                        DraftCheckTest.board(
                                issue("AA1", "Backlog", "OK1"),
                                issue("OK1", "Backlog", "OK2"),
                                issue("OK2", "Backlog"),
                                issue("FF1", "Backlog", "OK1", "FF2"),
                                issue("FF2", "Backlog", "FF3"),
                                DraftCheckTest.issue("FF3", "Backlog", null, null),
                                issue("GG1", "Backlog", "ZZ9")));

        assertThat(candidates)
                .filteredOn(Candidate::ready)
                .extracting(Candidate::issue)
                .as("those whose blockers can be planned, however far off")
                .containsExactly("AA1", "OK1", "OK2");
        assertThat(of(candidates, "FF1").reasons())
                .extracting(DraftCheck.Check::kind, DraftCheck.Check::names)
                .as("both blockers stay named")
                .containsExactly(
                        tuple(Kind.DEPENDENCY_OUTSIDE, "OK1"),
                        tuple(Kind.DEPENDENCY_OUTSIDE, "FF2"));
    }

    @Test
    @Timeout(10)
    void blockersThatWaitOnEachOtherAreJudgedAndEndTheSearch() {
        // Harm: two issues that name each other keep the picker loading for ever, or are never
        // offered though a draft of both is released.
        final List<Candidate> candidates =
                all(
                        DraftCheckTest.board(
                                issue("AA1", "Backlog", "AA3"),
                                issue("AA3", "Backlog", "AA1"),
                                issue("CC1", "Backlog", "CC2"),
                                issue("CC2", "Backlog", "CC1", "CC3"),
                                issue("CC3", "Implementing"),
                                issue("DD1", "Backlog", "DD2"),
                                DraftCheckTest.issue("DD2", "Backlog", null, null, "DD1")));

        assertThat(candidates)
                .filteredOn(Candidate::ready)
                .extracting(Candidate::issue)
                .as("the two circles nothing else stands against")
                .containsExactly("AA1", "AA3", "CC1", "CC2");
    }

    @Test
    void anIdTwoIssuesShareStandsOnceAndCannotBePlanned() {
        // Harm: a draft takes one of two issues of one number, and nobody can say which.
        final Issue one = issue("AA1", "Backlog").withWarnings(List.of(Warning.idTwice()));
        final Issue two =
                new Issue("AA1", "beta", "Another", "Review", null, List.of(), null, null, "Text")
                        .withWarnings(List.of(Warning.idTwice()));
        final Board plain = DraftCheckTest.board();
        final List<Candidate> candidates =
                all(
                        new Board(
                                plain.revision(),
                                plain.workflow(),
                                plain.stories(),
                                List.of(one, issue("BB1", "Backlog", "AA1"), two),
                                ProjectRepository.named(List.of("alpha", "beta"))));

        assertThat(candidates).extracting(Candidate::issue).containsExactly("AA1", "BB1");
        final Candidate shared = of(candidates, "AA1");
        assertThat(shared.reasons())
                .extracting(DraftCheck.Check::kind)
                .containsExactly(Kind.NOT_ON_BOARD);
        assertThat(shared.estimate()).as("of neither").isNull();
        assertThat(shared.built()).as("built").isFalse();
        assertThat(shared.ready()).as("ready").isFalse();
        assertThat(of(candidates, "BB1").ready()).as("what waits for it").isFalse();
    }

    @Test
    void anIssueUnderTwoStoriesIsJudgedWithTheFirstOfThemAndASubIssueWithItsParents() {
        // Harm: an issue is offered though the story the picker adds it with is worked by another
        // plan.
        final Board plain =
                DraftCheckTest.board(
                        issue("AA1", "Backlog"),
                        DraftCheckTest.issue("AA1.1", "Backlog", 5.0, "AA1"));
        final Board board =
                new Board(
                        plain.revision(),
                        plain.workflow(),
                        List.of(story("ST5", "First", "AA1"), story("ST4", "Second", "AA1")),
                        plain.issues());

        assertThat(Candidates.of(board, HOST, Map.of("ST5", "plan-1"), List.of()))
                .as("the first story is held")
                .noneMatch(Candidate::ready);
        assertThat(Candidates.of(board, HOST, Map.of("ST4", "plan-1"), List.of()))
                .as("the second is held")
                .allMatch(Candidate::ready);
    }

    @Test
    void theSearchFindsEveryPartAnywhereInTheStoryAndTheIssueTogether() {
        // Harm: the person takes an issue for missing, as what they remember of it stands only in
        // its text or in its story.
        final Board plain = DraftCheckTest.board();
        final Board board =
                new Board(
                        plain.revision(),
                        plain.workflow(),
                        List.of(story("ST7", "The Window's Picker", "AA1", "AA3")),
                        List.of(
                                texted("AA1", "Show the state", "It loads the \u00c4nderungen."),
                                texted("AA3", "Show the text", "Nothing else."),
                                texted("NN1", "A window of no story", "Nothing.")));

        assertThat(found(board, "nderung")).as("a part of a word of a text").containsExactly("AA1");
        assertThat(found(board, "\u00e4NDER")).as("without regard to case").containsExactly("AA1");
        assertThat(found(board, "window"))
                .as("in a story's title or an issue's own")
                .containsExactly("AA1", "AA3", "NN1");
        assertThat(found(board, "st7", "aa3", "nothing"))
                .as("one part in the story, one in the number, one in the text")
                .containsExactly("AA3");
        assertThat(found(board, "window", "nowhere")).as("a part found nowhere").isEmpty();
    }

    @Test
    void aBlockerTheSearchLeavesOutIsJudgedAllTheSame() {
        // Harm: a word typed into the search makes an issue that cannot be planned pickable.
        final Board board =
                DraftCheckTest.board(
                        issue("AA1", "Backlog", "BB1"),
                        DraftCheckTest.issue("BB1", "Backlog", null, null));

        final List<Candidate> candidates = Candidates.of(board, HOST, Map.of(), List.of("aa1"));

        assertThat(candidates).extracting(Candidate::issue).containsExactly("AA1");
        assertThat(Objects.requireNonNull(candidates.getFirst()).ready()).isFalse();
    }

    private static Story story(final String id, final String title, final String... issues) {
        return new Story(id, title, "Backlog", "High", null, List.of(issues), "", null);
    }

    private static Issue texted(final String id, final String title, final String text) {
        return new Issue(id, "alpha", title, "Backlog", null, List.of(), null, null, text);
    }
}
