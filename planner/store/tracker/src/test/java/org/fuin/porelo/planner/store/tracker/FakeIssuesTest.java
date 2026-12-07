package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardChange;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.BoardOutcome;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueChanges;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.NewIssue;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The fake answers the issues service as its contract says, so tests built on it are true to it.
 */
class FakeIssuesTest {

    private static final String REPO = "https://github.com/o/r";
    private static final String BOARD = "https://github.com/orgs/o/projects/1";

    private final FakeIssues fake = new FakeIssues();
    private final ForgeAccess access = new ForgeAccess("https://api.github.com", "tok-1");

    @BeforeEach
    void setUp() {
        fake.board(BOARD)
                .field("Status", BoardField.Kind.SELECT, "Ready", "Done")
                .field("Size", BoardField.Kind.TEXT)
                .issue(REPO + "#1")
                .title("First")
                .field("Status", "Ready");
    }

    private static IssueChanges title(final String title) {
        return new IssueChanges(title, null, null, null, null, null, null, null, null, null);
    }

    private static IssueChanges fields(final Map<String, String> fields) {
        return new IssueChanges(null, null, null, null, null, null, fields, null, null, null);
    }

    private static IssueChanges state(final String state) {
        return new IssueChanges(null, null, state, null, null, null, null, null, null, null);
    }

    private static NewIssue newIssue(final Map<String, String> fields, final String board) {
        return new NewIssue(
                "New", "text", null, List.of(), List.of(), fields, null, List.of(), board);
    }

    @Test
    void anIssueIsReadWithItsScopeNumberAndTransitions() {
        final TrackerIssue issue = fake.issue(access, REPO + "#1");

        assertThat(issue.scope()).isEqualTo(REPO);
        assertThat(issue.number()).isEqualTo(1L);
        assertThat(issue.title()).isEqualTo("First");
        assertThat(issue.state()).isEqualTo("open");
        assertThat(issue.transitions()).containsExactly("completed", "not planned");
        // One issue's read names no board, so a board's values are not in it.
        assertThat(issue.fields()).doesNotContainKey("Status");
        assertThat(issue.fieldsSet()).doesNotContainKey("Status");
        assertThat(issue.archived()).isNull();
        assertThatThrownBy(() -> fake.issue(access, REPO + "#9"))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e ->
                                assertThat(e.reason())
                                        .isEqualTo(ForgeIssuesRefused.Reason.NO_SUCH_ISSUE));
    }

    @Test
    void everyEditGivesANewVersionAndAStaleOneIsAConflict() {
        final TrackerIssue read = fake.issue(access, REPO + "#1");

        final TrackerIssue edited = fake.edit(access, REPO + "#1", title("Second"), read.version());

        assertThat(edited.version()).isNotEqualTo(read.version());
        assertThat(edited.title()).isEqualTo("Second");
        assertThatThrownBy(() -> fake.edit(access, REPO + "#1", title("Third"), read.version()))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> {
                            assertThat(e.reason()).isEqualTo(ForgeIssuesRefused.Reason.CONFLICT);
                            assertThat(e.version()).isEqualTo(edited.version());
                        });
        assertThat(fake.current(REPO + "#1").title()).isEqualTo("Second");
    }

    @Test
    void closingAndReopeningFollowTheTransitions() {
        final TrackerIssue open = fake.issue(access, REPO + "#1");

        final TrackerIssue closed =
                fake.edit(access, REPO + "#1", state("not planned"), open.version());

        assertThat(closed.state()).isEqualTo("not planned");
        assertThat(closed.closed()).isNotNull();
        assertThat(closed.transitions()).containsExactly("open", "completed");
        assertThatThrownBy(
                        () ->
                                fake.edit(
                                        access,
                                        REPO + "#1",
                                        state("not planned"),
                                        closed.version()))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class, e -> assertThat(e.field()).isEqualTo("state"));
        final TrackerIssue done =
                fake.edit(access, REPO + "#1", state("completed"), closed.version());
        assertThat(done.transitions()).containsExactly("open", "not planned");
        final TrackerIssue reopened = fake.edit(access, REPO + "#1", state("open"), done.version());
        assertThat(reopened.closed()).isNull();
    }

    @Test
    void aBoardFieldIsSetByABoardWriteKeepAndEditRefusesIt() {
        final TrackerIssue read = fake.issue(access, REPO + "#1");
        final String token = fake.changesOf(BOARD);

        assertThat(
                        fake.boardWrite(
                                access,
                                BOARD,
                                List.of(keep(Map.of("Status", "Done", "Size", "S")))))
                .extracting(BoardOutcome::outcome)
                .containsExactly(BoardOutcome.Outcome.DONE);
        final TrackerIssue set = fake.current(REPO + "#1");
        assertThat(set.fields()).containsEntry("Status", "Done").containsEntry("Size", "S");
        assertThat(set.version())
                .as("a board write moves the version")
                .isNotEqualTo(read.version());
        assertThat(fake.changesOf(BOARD)).as("and the board's token").isNotEqualTo(token);

        fake.boardWrite(access, BOARD, List.of(keep(Map.of("Size", ""))));
        final TrackerIssue cleared = fake.current(REPO + "#1");
        assertThat(cleared.fields()).containsEntry("Status", "Done").doesNotContainKey("Size");
        assertThat(cleared.fieldsSet()).doesNotContainKey("Size");

        assertThat(fake.boardWrite(access, BOARD, List.of(keep(Map.of("Status", "Nope")))))
                .extracting(BoardOutcome::field)
                .containsExactly("Status");
        assertThatThrownBy(
                        () ->
                                fake.edit(
                                        access,
                                        REPO + "#1",
                                        fields(Map.of("Status", "Done")),
                                        cleared.version()))
                .as("Edit holds no board field")
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> {
                            assertThat(e.reason()).isEqualTo(ForgeIssuesRefused.Reason.REFUSED);
                            assertThat(e.field()).isEqualTo("Status");
                            assertThat(e.reference()).isNull();
                        });
        assertThatThrownBy(
                        () ->
                                fake.edit(
                                        access,
                                        REPO + "#1",
                                        fields(Map.of("Priority", "P1")),
                                        cleared.version()))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class, e -> assertThat(e.field()).isEqualTo("Priority"));
        assertThat(fake.current(REPO + "#1").version()).isEqualTo(cleared.version());
    }

    private static BoardChange keep(final Map<String, String> fields) {
        return new BoardChange(REPO + "#1", BoardChange.Place.KEEP, fields);
    }

    @Test
    void parentChildrenAndBlockedByStayConsistent() {
        fake.board(BOARD).issue(REPO + "#2").title("Second");
        fake.board(BOARD).issue(REPO + "#3").title("Third");

        final TrackerIssue two = fake.issue(access, REPO + "#2");
        fake.edit(
                access,
                REPO + "#2",
                new IssueChanges(
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        REPO + "#1",
                        null,
                        List.of(REPO + "#3")),
                two.version());

        assertThat(fake.current(REPO + "#2").parent()).isEqualTo(REPO + "#1");
        assertThat(fake.current(REPO + "#1").children()).containsExactly(REPO + "#2");
        assertThat(fake.current(REPO + "#2").blockedBy()).containsExactly(REPO + "#3");

        fake.edit(
                access,
                REPO + "#2",
                new IssueChanges(null, null, null, null, null, null, null, "", null, null),
                fake.current(REPO + "#2").version());

        assertThat(fake.current(REPO + "#2").parent()).isNull();
        assertThat(fake.current(REPO + "#1").children()).isEmpty();
    }

    @Test
    void aBoardIsReadInPagesWithItsFieldsOnTheFirstAndTheTokenOnTheLast() {
        for (int i = 2; i <= 5; i++) {
            fake.board(BOARD).issue(REPO + "#" + i);
        }
        fake.pageSize(2);

        final IssuePage first = fake.board(access, BOARD, BoardSide.BOARD, null, null, null);
        assertThat(first.issues())
                .extracting(TrackerIssue::reference)
                .containsExactly(REPO + "#1", REPO + "#2");
        assertThat(first.fields()).extracting(BoardField::name).containsExactly("Status", "Size");
        assertThat(first.fields().get(0).options()).containsExactly("Ready", "Done");
        assertThat(first.cursor()).isNotNull();
        assertThat(first.changes()).isNull();

        final IssuePage second =
                fake.board(access, BOARD, BoardSide.BOARD, null, first.cursor(), null);
        assertThat(second.fields()).isNull();
        assertThat(second.issues())
                .extracting(TrackerIssue::reference)
                .containsExactly(REPO + "#3", REPO + "#4");

        final IssuePage third =
                fake.board(access, BOARD, BoardSide.BOARD, null, second.cursor(), null);
        assertThat(third.issues()).extracting(TrackerIssue::reference).containsExactly(REPO + "#5");
        assertThat(third.cursor()).isNull();
        assertThat(third.changes()).isEqualTo(fake.changesOf(BOARD));
    }

    @Test
    void aFirstPageWithTheCurrentTokenIsUnchangedUntilAnyWriteToABoardIssue() {
        final String token = fake.board(access, BOARD, BoardSide.BOARD, null, null, null).changes();

        final IssuePage same = fake.board(access, BOARD, BoardSide.BOARD, null, null, token);
        assertThat(same.unchanged()).isTrue();
        assertThat(same.issues()).isEmpty();
        assertThat(same.cursor()).isNull();
        assertThat(same.changes()).isEqualTo(token);

        final TrackerIssue read = fake.issue(access, REPO + "#1");
        fake.edit(access, REPO + "#1", title("Changed"), read.version());

        final IssuePage changed = fake.board(access, BOARD, BoardSide.BOARD, null, null, token);
        assertThat(changed.unchanged()).isFalse();
        assertThat(changed.issues()).hasSize(1);
        assertThat(changed.changes()).isNotEqualTo(token);
    }

    @Test
    void unlistedAreTheScopesOpenIssuesNotOnTheBoard() {
        fake.repositoryIssue(REPO + "#7").title("Off the board");
        fake.repositoryIssue(REPO + "#8").title("Closed off the board").state("completed");
        fake.repositoryIssue("https://github.com/o/other#1");

        final IssuePage page = fake.board(access, REPO, BoardSide.UNLISTED, BOARD, null, null);

        assertThat(page.issues()).extracting(TrackerIssue::reference).containsExactly(REPO + "#7");
        assertThat(page.fields()).isNull();
        assertThat(page.issues().get(0).archived()).isNull();
    }

    @Test
    void aCreatePlacesTheIssueOnTheBoardAndSetsItsFields() {
        final TrackerIssue made =
                fake.create(access, REPO, newIssue(Map.of("Status", "Done"), BOARD));

        assertThat(made.reference()).isEqualTo(REPO + "#2");
        assertThat(made.number()).isEqualTo(2L);
        assertThat(made.fields()).containsEntry("Status", "Done");
        assertThat(fake.onBoard(BOARD, made.reference())).isTrue();
    }

    @Test
    void aCreateFailingAfterTheIssueExistsNamesTheStepAndTheReferenceMade() {
        fake.failCreateAt("fields");

        assertThatThrownBy(
                        () -> fake.create(access, REPO, newIssue(Map.of("Status", "Done"), BOARD)))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> {
                            assertThat(e.reason()).isEqualTo(ForgeIssuesRefused.Reason.REFUSED);
                            assertThat(e.field()).isEqualTo("fields");
                            assertThat(e.reference()).isEqualTo(REPO + "#2");
                        });
        assertThat(fake.current(REPO + "#2").fields()).isEmpty();
        assertThat(fake.onBoard(BOARD, REPO + "#2")).isTrue();

        fake.failCreateAt("board");
        assertThatThrownBy(() -> fake.create(access, REPO, newIssue(Map.of(), BOARD)))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> assertThat(e.reference()).isEqualTo(REPO + "#3"));
        assertThat(fake.onBoard(BOARD, REPO + "#3")).isFalse();
    }

    @Test
    void aCreateWithAFieldTheBoardDoesNotDefineIsRefusedWithTheReferenceMade() {
        assertThatThrownBy(
                        () -> fake.create(access, REPO, newIssue(Map.of("Priority", "P1"), BOARD)))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> {
                            assertThat(e.field()).isEqualTo("Priority");
                            assertThat(e.reference()).isEqualTo(REPO + "#2");
                        });
    }

    @Test
    void aBoardWriteAnswersEachChangeByItsOwnOutcome() {
        fake.repositoryIssue(REPO + "#7");

        final List<BoardOutcome> outcomes =
                fake.boardWrite(
                        access,
                        BOARD,
                        List.of(
                                new BoardChange(
                                        REPO + "#7",
                                        BoardChange.Place.ADD,
                                        Map.of("Status", "Ready")),
                                new BoardChange(
                                        REPO + "#1", BoardChange.Place.KEEP, Map.of("Bad", "x")),
                                new BoardChange(REPO + "#99", BoardChange.Place.ADD, Map.of()),
                                new BoardChange(REPO + "#1", BoardChange.Place.REMOVE, Map.of())));

        assertThat(outcomes)
                .extracting(BoardOutcome::outcome)
                .containsExactly(
                        BoardOutcome.Outcome.DONE,
                        BoardOutcome.Outcome.REFUSED,
                        BoardOutcome.Outcome.NO_SUCH_ISSUE,
                        BoardOutcome.Outcome.DONE);
        assertThat(outcomes.get(1).field()).isEqualTo("Bad");
        assertThat(fake.onBoard(BOARD, REPO + "#7")).isTrue();
        assertThat(fake.onBoard(BOARD, REPO + "#1")).isFalse();
        assertThat(fake.current(REPO + "#7").fields()).containsEntry("Status", "Ready");
    }

    @Test
    void commentsArePostedAndReadOldestFirstInPages() {
        fake.commentPageSize(2);
        fake.comment(access, REPO + "#1", "a");
        fake.comment(access, REPO + "#1", "b");
        fake.comment(access, REPO + "#1", "c");

        final var first = fake.issueComments(access, REPO + "#1", null);
        assertThat(first.comments()).extracting(c -> c.body()).containsExactly("a", "b");
        final var second = fake.issueComments(access, REPO + "#1", first.cursor());
        assertThat(second.comments()).extracting(c -> c.body()).containsExactly("c");
        assertThat(second.cursor()).isNull();
    }

    @Test
    void labelsAreListedAndAnExistingOneIsNotAddedAgain() {
        final var label = new org.fuin.porelo.issues.api.IssueLabel("bug", "ff0000", null);

        assertThat(fake.addLabel(access, REPO, label)).isTrue();
        assertThat(fake.addLabel(access, REPO, label)).isFalse();
        assertThat(fake.labels(access, REPO)).containsExactly(label);
        assertThat(fake.account(access).login()).isEqualTo("tester");
    }

    @Test
    void aSetFailureIsThrownOnTheNextCallOnlyAndWritesNothing() {
        fake.failNext(FakeIssues.Fn.EDIT, ForgeIssuesRefused.rateLimited(30));
        final TrackerIssue read = fake.issue(access, REPO + "#1");

        assertThatThrownBy(() -> fake.edit(access, REPO + "#1", title("X"), read.version()))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> {
                            assertThat(e.reason())
                                    .isEqualTo(ForgeIssuesRefused.Reason.RATE_LIMITED);
                            assertThat(e.retryAfterSeconds()).isEqualTo(30);
                        });
        assertThat(fake.current(REPO + "#1").title()).isEqualTo("First");
        assertThat(fake.edit(access, REPO + "#1", title("X"), read.version()).title())
                .isEqualTo("X");
    }

    @Test
    void writeOutcomeUnknownIsAnsweredWithTheWriteMadeOrNot() {
        final TrackerIssue read = fake.issue(access, REPO + "#1");

        fake.unknownAfterWrite(FakeIssues.Fn.EDIT);
        assertThatThrownBy(() -> fake.edit(access, REPO + "#1", title("Made"), read.version()))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e ->
                                assertThat(e.reason())
                                        .isEqualTo(
                                                ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN));
        assertThat(fake.current(REPO + "#1").title()).isEqualTo("Made");

        fake.unknownWithoutWrite(FakeIssues.Fn.COMMENT);
        assertThatThrownBy(() -> fake.comment(access, REPO + "#1", "lost"))
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e ->
                                assertThat(e.reason())
                                        .isEqualTo(
                                                ForgeIssuesRefused.Reason.WRITE_OUTCOME_UNKNOWN));
        assertThat(fake.issueComments(access, REPO + "#1", null).comments()).isEmpty();
    }

    @Test
    void everyCallIsCountedWithItsTokenAndAFailedCallCountsToo() {
        final ForgeAccess other = new ForgeAccess("https://api.github.com", "tok-2");
        fake.issue(access, REPO + "#1");
        fake.failNext(
                FakeIssues.Fn.COMMENT,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.UNREACHABLE));
        assertThatThrownBy(() -> fake.comment(other, REPO + "#1", "x"))
                .isInstanceOf(ForgeIssuesRefused.class);
        fake.comment(other, REPO + "#1", "y");

        assertThat(fake.calls(FakeIssues.Fn.ISSUE)).isEqualTo(1);
        assertThat(fake.calls(FakeIssues.Fn.COMMENT)).isEqualTo(2);
        assertThat(fake.writeCalls()).isEqualTo(2);
        assertThat(fake.calls()).isEqualTo(3);
        assertThat(fake.tokens()).containsExactly("tok-1", "tok-2", "tok-2");
    }
}
