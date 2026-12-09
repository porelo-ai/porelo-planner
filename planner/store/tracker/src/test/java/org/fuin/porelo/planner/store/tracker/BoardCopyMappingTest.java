package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.TrackerBoard;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.junit.jupiter.api.Test;

/** The board's copy on disk: an item part for part, and a board read through an adapter. */
class BoardCopyMappingTest {

    private static final String TOKEN = "invented-token-copy-mapping-0123456789";

    private static final String OWNER = "example-org";

    private static final String FORGE = "https://github.com";

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final String PROJECT = FORGE + "/" + OWNER + "/example-project";

    private static final String LIB = FORGE + "/" + OWNER + "/example-lib";

    private static final String OTHER = FORGE + "/" + OWNER + "/other";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG = config(new ProjectRef(OWNER, 7), "c0ffee0");

    private static final StoryStates FIRST_OPEN = states -> states.isEmpty() ? null : states.get(0);

    private final FakeIssues fake = new FakeIssues();

    private static ProjectConfig config(final ProjectRef project, final String commit) {
        return config(project, commit, List.of("example-project", "example-lib"));
    }

    private static ProjectConfig config(
            final ProjectRef project, final String commit, final List<String> repositories) {
        return new ProjectConfig(
                URI.create(FORGE),
                project,
                commit,
                WORKFLOW,
                new Work(Map.of(), List.of()),
                org.fuin.porelo.planner.store.ProjectRepository.named(repositories),
                Map.of(),
                Map.of());
    }

    private IssuesBoardReader reader(final String board) {
        return new IssuesBoardReader(
                fake, () -> new ForgeAccess(FORGE, TOKEN), board, FIRST_OPEN, () -> Instant.EPOCH);
    }

    /**
     * A board with every field the store uses, a story with its issue, an issue blocked by one off
     * the board, and an issue off the board in one of the project's repositories.
     */
    private void tracker() {
        final FakeIssues.BoardBuilder board =
                fake.board(BOARD)
                        .field(
                                FieldNames.STATUS,
                                BoardField.Kind.SELECT,
                                WORKFLOW.states().toArray(String[]::new))
                        .field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                        .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual")
                        .field(
                                FieldNames.SIZE,
                                BoardField.Kind.SELECT,
                                IssueMapping.SIZES.toArray(String[]::new));
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            board.field(number, BoardField.Kind.NUMBER);
        }
        fake.repositoryIssue(OTHER + "#5").state("completed");
        board.issue(PROJECT + "#1")
                .title("A story")
                .body("What it is for")
                .type(IssueMapping.STORY_TYPE)
                .labels("tests")
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "M")
                .field(FieldNames.RANK, "3")
                .field(FieldNames.PRIORITY, "High");
        board.issue(LIB + "#3")
                .title("An issue")
                .parent(PROJECT + "#1")
                .field(FieldNames.STATUS, "Backlog")
                .blockedBy(OTHER + "#5");
        fake.repositoryIssue(LIB + "#9")
                .title("Outside the board")
                .author("octo-cat", TrackerIssue.Standing.MEMBER);
    }

    @Test
    void anItemReadFromTheCopyKeepsTheTrackersCountsOfItsLabelsAndValues() {
        // Harm: an item read from the copy counts fewer labels or values than the tracker's read
        // of it by its id, so the version a write is checked against differs from the one the
        // board showed, and every write to an item with labels or values past the page is refused.
        final BoardModel.IssueRefs none =
                new BoardModel.IssueRefs(List.of(), new BoardModel.PageInfo(false, null), 0);
        final BoardModel.ProjectItem read =
                new BoardModel.ProjectItem(
                        "PVTI_1",
                        false,
                        new BoardModel.BoardIssue(
                                "I_1",
                                1L,
                                1,
                                "One",
                                "",
                                "OPEN",
                                null,
                                Instant.parse("2026-11-20T10:00:00Z"),
                                "example-org/example-project",
                                List.of("bug"),
                                null,
                                none,
                                none,
                                new BoardModel.PageInfo(true, "next"),
                                null,
                                null,
                                List.of(),
                                150,
                                List.of(),
                                null,
                                "NONE"),
                        List.of(),
                        new BoardModel.PageInfo(true, "next"),
                        30);

        final BoardModel.ProjectItem copied =
                BoardCopyMapping.item(BoardCopyMapping.tracked(read, null));

        assertThat(copied.valueCount()).as("the values the tracker counts").isEqualTo(30);
        assertThat(Objects.requireNonNull(copied.issue()).labelCount())
                .as("the labels the tracker counts")
                .isEqualTo(150);
    }

    @Test
    void aCopyWhoseStatusLacksAStateTheWorkflowNamesNowSaysWhichOptionIsMissing() {
        // Harm: a start from a copy written while the workflow had fewer states shows a board
        // whose Status cannot hold a state, with no word of it until the next whole read.
        tracker();
        final BoardCopy copy =
                Objects.requireNonNull(
                        reader(BOARD)
                                .toCopy(reader(BOARD).read(CONFIG), ChangeCursor.NONE, List.of()));
        final List<String> more = List.of("Idea", "Backlog", "Parked", "Finished");
        final ProjectConfig parked =
                new ProjectConfig(
                        URI.create(FORGE),
                        new ProjectRef(OWNER, 7),
                        "c0ffee0",
                        new Workflow(
                                more,
                                List.of(new Workflow.Phase("All", more)),
                                List.of("Finished")),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project", "example-lib")),
                        Map.of(),
                        Map.of());

        final Snapshot back = reader(BOARD).fromCopy(copy, parked);

        assertThat(Objects.requireNonNull(back).board().faults())
                .as("the fault naming the option Status lacks")
                .anyMatch(fault -> fault.contains("Parked"));
    }

    @Test
    void aBoardReadThroughAnAdapterComesBackFromItsCopyAsTheSameBoardAndRevision() {
        // Harm: a start from the copy shows another board than the one copied, or one whose
        // revision differs, so the window's first save after the start is refused as stale.
        tracker();
        final Snapshot read = reader(BOARD).read(CONFIG);
        assertThat(read.board().stories()).as("the stories read").hasSize(1);
        assertThat(read.waits()).as("the blocker off the board read").hasSize(1);
        assertThat(read.unlisted()).as("the issue off the board read").hasSize(1);

        final BoardCopy copy =
                Objects.requireNonNull(
                        reader(BOARD).toCopy(read, ChangeCursor.NONE, List.of()),
                        "the copy of a board read through the adapter");
        final IssuesBoardReader started = reader(BOARD);
        final Snapshot back = started.fromCopy(copy, CONFIG);

        assertThat(back).as("the snapshot from the copy").isNotNull();
        assertThat(Objects.requireNonNull(back).board())
                .as("the board from the copy")
                .isEqualTo(read.board());
        assertThat(back.board().revision())
                .as("the revision from the copy")
                .isEqualTo(read.board().revision());
        assertThat(back.waits()).as("the waits from the copy").isEqualTo(read.waits());
        assertThat(back.unlisted()).as("the issues off the board").isEqualTo(read.unlisted());
        assertThat(back.config().projectId()).as("the board read").isEqualTo(BOARD);
        assertThat(back.tokens().board())
                .as("the board's change token of the read the copy was made from")
                .isEqualTo(read.tokens().board());
        assertThat(started.probe().unchanged(back))
                .as(
                        "the first look after a start from the copy, with its token, of a board unchanged")
                .isTrue();
    }

    @Test
    void aCopyOfAnotherProjectBoardOrPriorityGivesNoBoardAndOneOfOtherFilesNoToken() {
        // Harm: a start shows a board copied for another project or board, or one holding a
        // priority the planner cannot show; or it takes the copy's token for a board mapped under
        // files of another shape, so the look never reads it under the files as they stand.
        tracker();
        final Snapshot read = reader(BOARD).read(CONFIG);
        final BoardCopy copy =
                Objects.requireNonNull(reader(BOARD).toCopy(read, ChangeCursor.NONE, List.of()));
        final TrackerBoard board = copy.board();
        final List<String> priorities = new ArrayList<>(board.priorities());
        priorities.add("Urgent");
        final BoardCopy unknownPriority =
                new BoardCopy(
                        copy.project(),
                        copy.shape(),
                        copy.repositories(),
                        copy.takenAt(),
                        new TrackerBoard(
                                board.id(),
                                board.fieldIds(),
                                board.fieldNames(),
                                board.optionIds(),
                                board.faults(),
                                board.restFieldIds(),
                                priorities),
                        copy.items(),
                        copy.cursor(),
                        copy.held(),
                        copy.waits(),
                        copy.unlisted());

        assertThat(reader(BOARD).fromCopy(copy, config(new ProjectRef(OWNER, 8), "c0ffee0")))
                .as("a copy of another project")
                .isNull();
        assertThat(
                        Objects.requireNonNull(
                                        reader(BOARD)
                                                .fromCopy(
                                                        copy,
                                                        config(
                                                                new ProjectRef(OWNER, 7),
                                                                "decaf00")))
                                .tokens()
                                .board())
                .as("a copy of files at another commit of the same shape keeps its token")
                .isEqualTo(copy.boardToken());
        final Snapshot otherRepositories =
                reader(BOARD)
                        .fromCopy(
                                copy,
                                config(
                                        new ProjectRef(OWNER, 7),
                                        "c0ffee0",
                                        List.of("example-project")));
        assertThat(otherRepositories).as("a copy of other repositories, shown").isNotNull();
        assertThat(Objects.requireNonNull(otherRepositories).tokens())
                .as("its tokens, of another shape")
                .isEqualTo(Snapshot.Tokens.NONE);
        assertThat(otherRepositories.unlisted())
                .as("only the lists of the repositories the files still name")
                .allSatisfy(issue -> assertThat(issue.repository()).isEqualTo("example-project"));
        assertThat(reader(FORGE + "/orgs/" + OWNER + "/projects/9").fromCopy(copy, CONFIG))
                .as("a copy of another board")
                .isNull();
        assertThat(reader(BOARD).fromCopy(unknownPriority, CONFIG))
                .as("a copy holding a priority none of the planner's")
                .isNull();
        assertThat(
                        reader(FORGE + "/orgs/" + OWNER + "/projects/9")
                                .toCopy(read, ChangeCursor.NONE, List.of()))
                .as("the copy of a board another reader read")
                .isNull();
    }
}
