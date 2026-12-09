package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.BoardSide;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssuePage;
import org.fuin.porelo.issues.api.IssuesReader;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class IssuesBoardReaderTest {

    private static final String TOKEN = "issues_reader_test_token_0123456789";

    private static final String OWNER = "example-org";

    private static final String FORGE = "https://github.com";

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    private static final String PROJECT = FORGE + "/" + OWNER + "/example-project";

    private static final String LIB = FORGE + "/" + OWNER + "/example-lib";

    private static final String OTHER = FORGE + "/" + OWNER + "/other";

    private static final String STORY = PROJECT + "#1";

    private static final String ISSUE = LIB + "#3";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished", "Rejected"),
                    List.of(
                            new Workflow.Phase(
                                    "All", List.of("Idea", "Backlog", "Finished", "Rejected"))),
                    List.of("Finished", "Rejected"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create(FORGE),
                    new ProjectRef(OWNER, 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project", "example-lib")),
                    Map.of(),
                    Map.of());

    private static final StoryStates FIRST_OPEN = states -> states.isEmpty() ? null : states.get(0);

    private final FakeIssues fake = new FakeIssues();

    /** The board with every field the store uses, of its kind, Status without the options given. */
    private FakeIssues.BoardBuilder board(final String... lacking) {
        final List<String> status = new java.util.ArrayList<>(WORKFLOW.states());
        status.removeAll(List.of(lacking));
        final FakeIssues.BoardBuilder board =
                fake.board(BOARD)
                        .field(
                                FieldNames.STATUS,
                                BoardField.Kind.SELECT,
                                status.toArray(String[]::new))
                        .field(FieldNames.RISK, BoardField.Kind.SELECT, "harm", "ordinary", "small")
                        .field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual");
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
        return board;
    }

    private FakeIssues.BoardBuilder fullBoard() {
        return board().field(
                        FieldNames.SIZE,
                        BoardField.Kind.SELECT,
                        IssueMapping.SIZES.toArray(String[]::new));
    }

    private void story(final FakeIssues.BoardBuilder board) {
        board.issue(STORY)
                .type(IssueMapping.STORY_TYPE)
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "M");
    }

    @Test
    void aBoardOfOneStoryAndOneIssueIsReadIntoTheSnapshotTheStoreExpects() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE)
                .field(FieldNames.STATUS, "Backlog")
                .field(FieldNames.SIZE, "S")
                .field(FieldNames.WORKER, "Agent")
                .field(FieldNames.ESTIMATE, "30")
                .parent(STORY);
        final Instant statusSet =
                Instant.parse(
                        Objects.requireNonNull(fake.current(ISSUE).fieldsSet().get("Status")));

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.board().faults()).as("a board with every field has no fault").isEmpty();
        assertThat(read.board().stories())
                .as("the story of the own repository, with its issue")
                .extracting(Story::id, Story::state, Story::size, Story::issues)
                .containsExactly(
                        tuple("example-project#1", "Backlog", "M", List.of("example-lib#3")));
        assertThat(read.board().issues())
                .as("the issue, with its fields and the time its status was set")
                .extracting(
                        Issue::id,
                        Issue::state,
                        Issue::size,
                        Issue::estimate,
                        Issue::link,
                        Issue::stateSince)
                .containsExactly(
                        tuple(
                                "example-lib#3",
                                "Backlog",
                                "S",
                                30.0,
                                URI.create(FORGE + "/" + OWNER + "/example-lib/issues/3"),
                                statusSet));
        assertThat(read.raw().keySet())
                .as("each item is held by its reference, which a write names")
                .containsExactly(STORY, ISSUE);
        assertThat(read.items().get("example-lib#3"))
                .as("the item the store writes the issue through")
                .extracting(ItemView::itemId, ItemView::issueId, ItemView::repository)
                .containsExactly(ISSUE, ISSUE, "example-lib");
    }

    @Test
    void aClosedStoryTakesTheClosedStateItsReasonNamesAsGitHubsDoes() {
        final FakeIssues.BoardBuilder board = fullBoard();
        board.issue(PROJECT + "#4").type(IssueMapping.STORY_TYPE).state("completed");
        board.issue(PROJECT + "#5").type(IssueMapping.STORY_TYPE).state("not planned");
        board.issue(PROJECT + "#6").type(IssueMapping.STORY_TYPE);
        final Instant closed =
                Instant.parse(Objects.requireNonNull(fake.current(PROJECT + "#4").closed()));

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.items().values())
                .as("open, and the reason a closed one was closed for, as GitHub's reader maps it")
                .extracting(ItemView::number, ItemView::open, ItemView::stateReason)
                .containsExactlyInAnyOrder(
                        tuple(4, false, "completed"),
                        tuple(5, false, "not_planned"),
                        tuple(6, true, null));
        assertThat(read.board().stories())
                .as("a completed story is finished on the day it closed, one not planned rejected")
                .extracting(Story::id, Story::state, Story::closedAt)
                .contains(
                        tuple("example-project#4", "Finished", closed),
                        tuple("example-project#5", "Rejected", null));
    }

    @Test
    void anIssueInAStateThePlannerDoesNotKnowIsLeftOutWithAFault() {
        fullBoard().issue(LIB + "#4").state("in review");

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.board().issues()).as("no state is guessed for it").isEmpty();
        assertThat(read.board().faults())
                .as("the board says why it is missing")
                .anyMatch(fault -> fault.contains("example-org/example-lib#4"));
    }

    @Test
    void aBoardThatLacksAFieldOrAnOptionNamesItAsGitHubsReaderDoes() {
        board("Rejected");

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.fieldFaults())
                .as("the words GitHub's reader gives a missing field and a missing option")
                .contains(
                        "The project has no field Size",
                        "The project's field Status has no option Rejected");
        assertThat(read.board().faults())
                .as("the board shows them")
                .contains("The project has no field Size");
    }

    @Test
    void aProbeOfAnUnchangedBoardAsksWithTheTokenAndReadsNoPageOfIt() {
        // Harm: every poll reads the whole board, spending the person's rate limit.
        story(fullBoard());
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        final int before = fake.calls();

        final boolean unchanged = reader.probe().unchanged(held);

        assertThat(unchanged).as("nothing changed").isTrue();
        assertThat(fake.log().subList(before, fake.calls()))
                .as("the board's first page asked with its token, and each repository's list")
                .extracting(FakeIssues.Call::fn, FakeIssues.Call::target)
                .containsExactly(
                        tuple(FakeIssues.Fn.BOARD, BOARD),
                        tuple(FakeIssues.Fn.BOARD, PROJECT),
                        tuple(FakeIssues.Fn.BOARD, LIB));
    }

    @Test
    void aProbeThatSeesTheBoardChangedKeepsItsFirstPageForTheReadThatFollows() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(STORY).title("A new title");

        assertThat(reader.probe().unchanged(held)).as("the board changed").isFalse();
        final int before = fake.calls();
        final Snapshot read = reader.read(CONFIG);

        assertThat(fake.log().subList(before, fake.calls()))
                .as("the read takes the board's page the probe got, asking only the lists")
                .extracting(FakeIssues.Call::target)
                .containsExactly(PROJECT, LIB);
        assertThat(read.board().stories())
                .as("the change is read")
                .extracting(Story::title)
                .containsExactly("A new title");
    }

    @Test
    void aReadAfterASaveNeverTakesThePageAProbeKeptBeforeIt() {
        // Harm: a save's read-back, or the poll after it, shows the board from before the save,
        // so the save seems undone until the board changes again.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(STORY).title("Seen by the probe");
        assertThat(reader.probe().unchanged(held)).as("the board changed").isFalse();
        board.issue(STORY).title("Written by the save");

        final Snapshot saved =
                reader.apply(held, reader.fetch(CONFIG, held, touched(STORY), Map.of()));
        final Snapshot polled = reader.read(CONFIG);

        assertThat(saved.board().stories())
                .as("the save's read-back shows the save")
                .extracting(Story::title)
                .containsExactly("Written by the save");
        assertThat(polled.board().stories())
                .as("a read after the save's takes no page kept from before it")
                .extracting(Story::title)
                .containsExactly("Written by the save");
    }

    @Test
    void aBoardReadThatEndsAfterANewerOneNeverMovesTheProbesTokenBack() throws Exception {
        // Harm: the probe asks with the token of the older read, finds the board changed and reads
        // it whole again at every look, or holds a token that vouches for another read's board.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final HookedIssues hooked = new HookedIssues(fake);
        final IssuesBoardReader reader = reader(hooked);
        reader.read(CONFIG);
        final Interleave older = new Interleave(BoardSide.BOARD);
        hooked.afterEachPage(older);

        final Future<Snapshot> late = older.start(() -> reader.read(CONFIG));
        board.issue(STORY).title("Changed meanwhile");
        final Snapshot newer = reader.read(CONFIG);
        older.release();
        late.get(10, TimeUnit.SECONDS);

        assertThat(reader.probe().unchanged(newer))
                .as("the probe asks with the newer read's token, which the board still has")
                .isTrue();
    }

    @Test
    void aListReadThatEndsAfterANewerOneNeverReplacesTheListHeld() throws Exception {
        // Harm: an issue opened off the board vanishes from the list kept for a refused read,
        // or a list is held under a token that vouches for another one.
        story(fullBoard());
        final HookedIssues hooked = new HookedIssues(fake);
        final IssuesBoardReader reader = reader(hooked);
        reader.read(CONFIG);
        final Interleave older = new Interleave(BoardSide.UNLISTED);
        hooked.afterEachPage(older);

        final Future<Snapshot> late = older.start(() -> reader.read(CONFIG));
        fake.repositoryIssue(PROJECT + "#9").title("Opened meanwhile");
        reader.read(CONFIG);
        older.release();
        late.get(10, TimeUnit.SECONDS);
        fake.failNext(
                FakeIssues.Fn.BOARD,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE));
        final Snapshot refused = reader.read(CONFIG);

        assertThat(refused.board().unlisted())
                .as("the list kept for the refused read is the newer read's")
                .extracting(UnlistedIssue::id)
                .containsExactly("example-project#9");
    }

    /**
     * Holds one read on another thread after the first page of a side it gets, until the test lets
     * it go on, so a newer read runs to its end meanwhile.
     */
    private static final class Interleave implements java.util.function.Consumer<BoardSide> {

        private final BoardSide side;

        private final java.util.concurrent.CountDownLatch reached =
                new java.util.concurrent.CountDownLatch(1);

        private final java.util.concurrent.CountDownLatch released =
                new java.util.concurrent.CountDownLatch(1);

        private final java.util.concurrent.atomic.AtomicReference<@Nullable Thread> held =
                new java.util.concurrent.atomic.AtomicReference<>();

        private final java.util.concurrent.atomic.AtomicBoolean once =
                new java.util.concurrent.atomic.AtomicBoolean(true);

        Interleave(final BoardSide side) {
            this.side = side;
        }

        /** Starts the read to hold and waits until it is held. */
        Future<Snapshot> start(final java.util.concurrent.Callable<Snapshot> read)
                throws InterruptedException {
            final ExecutorService thread = Executors.newSingleThreadExecutor();
            final Future<Snapshot> running =
                    thread.submit(
                            () -> {
                                held.set(Thread.currentThread());
                                return read.call();
                            });
            thread.shutdown();
            assertThat(reached.await(10, TimeUnit.SECONDS))
                    .as("the older read reached the page it is held after")
                    .isTrue();
            return running;
        }

        void release() {
            released.countDown();
        }

        @Override
        public void accept(final BoardSide answered) {
            if (answered != side
                    || Thread.currentThread() != held.get()
                    || !once.compareAndSet(true, false)) {
                return;
            }
            reached.countDown();
            try {
                if (!released.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the held read was never let go on");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    void aProbeSeesAnIssueOpenedOffTheBoardWhichTheBoardsTokenDoesNotCover() {
        story(fullBoard());
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        final String token = fake.changesOf(BOARD);
        fake.repositoryIssue(LIB + "#9").title("Outside");
        assertThat(fake.changesOf(BOARD)).as("the board's token did not move").isEqualTo(token);

        assertThat(reader.probe().unchanged(held))
                .as("a new issue off the board is a change the store reads")
                .isFalse();
    }

    @Test
    void aFetchAfterAWriteReadsAgainWhenTheBoardsTokenDidNotMove() {
        // Harm: the board shows the state from before a save until the next whole read.
        final FakeIssues.IssueBuilder other = fake.repositoryIssue(OTHER + "#5");
        fullBoard().issue(ISSUE).field(FieldNames.STATUS, "Backlog").blockedBy(OTHER + "#5");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        final String token = fake.changesOf(BOARD);
        other.state("completed");
        assertThat(fake.changesOf(BOARD)).as("the board's token did not move").isEqualTo(token);

        final Snapshot after =
                reader.apply(held, reader.fetch(CONFIG, held, touched(ISSUE), Map.of()));

        assertThat(after.waits())
                .as("what the save touched is read again")
                .containsExactly(Map.entry(OTHER + "#5", new Waited(OWNER + "/other", 5, true)));
    }

    @Test
    void aBoardWithoutAFieldPriorityOffersThePrioritiesTheOrganizationsFieldHolds() {
        story(fullBoard());

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.config().priorities())
                .as("the issue field Priority is the organization's, not the board's")
                .containsExactly("Highest", "High", "Medium", "Low");
    }

    @Test
    void aBoardFieldPriorityOffersTheOptionsItHolds() {
        story(fullBoard().field(FieldNames.PRIORITY, BoardField.Kind.SELECT, "Urgent", "High"));

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.config().priorities())
                .as("Urgent is the planner's Highest")
                .containsExactly("Highest", "High");
    }

    @Test
    void aRereadOfIssuesLaysOnlyThoseAndTheirStoryOnTheBoardHeld() {
        // Harm: a call that reads one issue again takes another issue it wrote meanwhile as a
        // person's change, as the tracker's board is read whole, and refuses its own next step.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        final String apart = LIB + "#4";
        board.issue(apart).field(FieldNames.STATUS, "Backlog");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(STORY).title("The story's new title");
        board.issue(ISSUE).title("The issue's new title");
        board.issue(apart).title("Another title");

        final Snapshot after = reader.reread(CONFIG, held, touched(ISSUE));

        assertThat(after.items().values())
                .as("the issue and its story read again, the issue apart as held")
                .extracting(ItemView::issueId, ItemView::title)
                .contains(
                        tuple(ISSUE, "The issue's new title"),
                        tuple(STORY, "The story's new title"),
                        tuple(apart, titleOf(held, apart)));
    }

    @Test
    void aRereadOfAStoryLaysAnIssueAPersonHungUnderItSinceTheBoardWasRead() {
        // Harm: a story's close is judged without the open issue a person just hung under it, as
        // the story names the issue while the board held lacks it.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);

        final Snapshot after = reader.reread(CONFIG, held, touched(STORY));

        assertThat(after.items().values())
                .as("the issue new under the story is laid with it")
                .extracting(ItemView::issueId)
                .contains(STORY, ISSUE);
    }

    @Test
    void aRereadOfAnIssueLaysTheStateOfTheBlockersOffTheBoardItWaitsOnNow() {
        // Harm: an issue read again keeps a blocker it waits on as done after it was reopened,
        // or never waits on one a person added since.
        final FakeIssues.IssueBuilder done = fake.repositoryIssue(OTHER + "#5").state("completed");
        fake.repositoryIssue(OTHER + "#8");
        final FakeIssues.BoardBuilder board = fullBoard();
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").blockedBy(OTHER + "#5");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        done.state("open");
        board.issue(ISSUE).blockedBy(OTHER + "#8");

        final Snapshot after = reader.reread(CONFIG, held, touched(ISSUE));

        assertThat(after.waits())
                .as("the reopened blocker and the one added, each as it stands now")
                .containsEntry(OTHER + "#5", new Waited(OWNER + "/other", 5, false))
                .containsEntry(OTHER + "#8", new Waited(OWNER + "/other", 8, false));
    }

    @Test
    void aRereadOfIssuesReadsThemByNameAndNeverPagesTheBoard() {
        // Harm: the read after a save of one item pages a board of thousands again, so a long
        // call's next step is judged on a read older than the call allows.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        final int pages = fake.calls(FakeIssues.Fn.BOARD);
        board.issue(ISSUE).field(FieldNames.STATUS, "Finished");

        final Snapshot after = reader.reread(CONFIG, held, touched(ISSUE));

        assertThat(fake.calls(FakeIssues.Fn.BOARD)).as("no page read again").isEqualTo(pages);
        assertThat(fake.calls(FakeIssues.Fn.BOARD_ISSUES))
                .as("the issues read by name")
                .isPositive();
        assertThat(after.items().values())
                .as("the issue as it stands now")
                .extracting(ItemView::issueId, item -> item.fields().get(FieldNames.STATUS))
                .contains(tuple(ISSUE, "Finished"));
    }

    @Test
    void aRereadLeavesOutAnIssueAPersonTookOffTheBoard() {
        // Harm: an issue no longer on the board is shown and written to as if it stood there.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.remove(ISSUE);

        final Snapshot after = reader.reread(CONFIG, held, touched(ISSUE));

        assertThat(after.items().values())
                .as("the issue off the board is left out, the story kept")
                .extracting(ItemView::issueId)
                .containsExactly(STORY);
    }

    @Test
    void aFetchOfIssuesReadsThemByNameAndLeavesTheBoardsChangeTokenAsItStood() {
        // Harm: the read after a save pages the whole board because a person did something, or
        // takes a token that would hide the save's own write and others from the next probe.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        final int pages = fake.calls(FakeIssues.Fn.BOARD);
        board.issue(ISSUE).field(FieldNames.STATUS, "Finished");

        final Reread delta = reader.fetch(CONFIG, held, touched(ISSUE), Map.of());

        assertThat(fake.calls(FakeIssues.Fn.BOARD)).as("no page read").isEqualTo(pages);
        assertThat(delta.whole()).as("no whole board answered").isNull();
        assertThat(reader.probe().unchanged(held))
                .as("the next probe still finds the board changed")
                .isFalse();
        assertThat(reader.apply(held, delta).items().values())
                .as("the issue as it stands now")
                .extracting(ItemView::issueId, item -> item.fields().get(FieldNames.STATUS))
                .contains(tuple(ISSUE, "Finished"));
    }

    @Test
    void aFetchLaidOntoANewerWholeReadKeepsWhatThatReadShowsOfOtherItems() {
        // Harm: a read by name begun before a newer whole read lays the older board under it,
        // so a person's change the newer read showed is undone until the next read.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(ISSUE).field(FieldNames.STATUS, "Finished");
        final Reread delta = reader.fetch(CONFIG, held, touched(ISSUE), Map.of());
        board.issue(STORY).title("Retitled by a person");
        final Snapshot newest = reader.read(CONFIG);

        final Snapshot after = reader.apply(newest, delta);

        assertThat(titleOf(after, STORY))
                .as("the newer read's title of the story")
                .isEqualTo("Retitled by a person");
        assertThat(after.items().values())
                .as("the issue read by name")
                .extracting(ItemView::issueId, item -> item.fields().get(FieldNames.STATUS))
                .contains(tuple(ISSUE, "Finished"));
    }

    @Test
    void aFetchLaysAnIssueAPersonTookOffTheBoardAsOffIt() {
        // Harm: an issue no longer on the board stays shown, and is written to, after a save.
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.remove(ISSUE);

        final Reread delta = reader.fetch(CONFIG, held, touched(ISSUE), Map.of());

        assertThat(reader.apply(held, delta).items().values())
                .as("the issue off the board is left out, the story kept")
                .extracting(ItemView::issueId)
                .containsExactly(STORY);
    }

    private static String titleOf(final Snapshot held, final String issue) {
        return held.items().values().stream()
                .filter(item -> item.issueId().equals(issue))
                .findFirst()
                .orElseThrow()
                .title();
    }

    @Test
    void aFetchOfAChangedBoardReadsItWhole() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        board.issue(STORY).title("A new title");

        final Reread delta = reader.fetch(CONFIG, held, touched(STORY), Map.of());

        final Snapshot after = reader.apply(held, delta);
        assertThat(after.board().stories())
                .as("the change is read")
                .extracting(Story::title)
                .containsExactly("A new title");
        assertThat(after.board().revision())
                .as("a change gives another revision")
                .isNotEqualTo(held.board().revision());
    }

    @Test
    void theOpenIssuesOffTheBoardAreReadPerRepositoryWithTheirAuthors() {
        story(fullBoard());
        fake.repositoryIssue(LIB + "#9")
                .title("Outside")
                .author("octo-cat", TrackerIssue.Standing.MEMBER);

        final Snapshot read = reader().read(CONFIG);

        assertThat(fake.log())
                .as("each of the project's repositories is asked for the issues off the board")
                .extracting(FakeIssues.Call::target)
                .contains(PROJECT, LIB);
        assertThat(read.board().unlisted())
                .as("the issue off the board, named by its reference in its repository")
                .extracting(
                        UnlistedIssue::id,
                        UnlistedIssue::title,
                        UnlistedIssue::author,
                        UnlistedIssue::authorAssociation)
                .containsExactly(tuple("example-lib#9", "Outside", "octo-cat", "MEMBER"));
    }

    @Test
    void aRepositoryListTheTrackerRefusesKeepsTheListLastReadWithAFault() {
        story(fullBoard());
        fake.repositoryIssue(PROJECT + "#9").title("Outside");
        final IssuesBoardReader reader = reader();
        reader.read(CONFIG);
        fake.failNext(
                FakeIssues.Fn.BOARD,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE));

        final Snapshot read = reader.read(CONFIG);

        assertThat(read.board().unlisted())
                .as("the list last read is kept")
                .extracting(UnlistedIssue::id)
                .containsExactly("example-project#9");
        assertThat(read.board().faults())
                .as("the board says the list was refused")
                .anyMatch(fault -> fault.contains("example-project"));
    }

    @Test
    void theIssuesTheBoardNamesOffItAreReadTogetherNotOneByOne() {
        // Harm: a board naming many issues off it is read one call a second each, so a whole read
        // and every save waiting on it take minutes and run out their call time.
        fake.repositoryIssue(OTHER + "#5").state("completed");
        fake.repositoryIssue(OTHER + "#6");
        fake.repositoryIssue(OTHER + "#7");
        fullBoard()
                .issue(ISSUE)
                .field(FieldNames.STATUS, "Backlog")
                .blockedBy(OTHER + "#5", OTHER + "#6", OTHER + "#7");
        final IssuesBoardReader reader = reader();

        final Snapshot read = reader.read(CONFIG);
        final int before = fake.calls();
        final Reread waits = reader.fetchWaits(CONFIG, read);

        assertThat(waits).as("no wait changed since the whole read").isNull();
        assertThat(fake.calls(FakeIssues.Fn.ISSUE))
                .as("issues read one by one, by the whole read and the read of the waits")
                .isZero();
        assertThat(fake.log().subList(before, fake.calls()))
                .as("the read of the waits asks for all of them in one call")
                .extracting(FakeIssues.Call::fn)
                .containsExactly(FakeIssues.Fn.BOARD_ISSUES);
        assertThat(read.waits())
                .as("each issue off the board, with its state")
                .containsOnlyKeys(OTHER + "#5", OTHER + "#6", OTHER + "#7")
                .containsEntry(OTHER + "#5", new Waited(OWNER + "/other", 5, true))
                .containsEntry(OTHER + "#6", new Waited(OWNER + "/other", 6, false));
    }

    @Test
    void aBatchTheTrackerRefusesWholeIsReadOneByOneSoOnlyTheUnreadableIssueIsLeftOut() {
        // Harm: one blocker in a repository the token cannot see would fail the person's whole
        // board read, where it should only be left out.
        fake.repositoryIssue(OTHER + "#5").state("completed");
        fake.repositoryIssue(OTHER + "#8");
        fullBoard()
                .issue(ISSUE)
                .field(FieldNames.STATUS, "Backlog")
                .blockedBy(OTHER + "#8", OTHER + "#5");
        fake.deleteIssue(OTHER + "#8");
        fake.failNext(
                FakeIssues.Fn.BOARD_ISSUES,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE));

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.waits())
                .as("the blocker read alone, with its state")
                .containsExactly(Map.entry(OTHER + "#5", new Waited(OWNER + "/other", 5, true)));
        assertThat(read.items().get("example-lib#3").unseenBlockers())
                .as("the unreadable blocker is counted, so it holds the issue")
                .isEqualTo(1);
    }

    @Test
    void aBlockerOffTheBoardIsReadForItsStateAndOneUnreadableHoldsItsIssueBack() {
        fake.repositoryIssue(OTHER + "#5").state("completed");
        fake.repositoryIssue(OTHER + "#8");
        fullBoard()
                .issue(ISSUE)
                .field(FieldNames.STATUS, "Backlog")
                .blockedBy(OTHER + "#8", OTHER + "#5");
        // The blocker #8 is one the tracker does not show.
        fake.deleteIssue(OTHER + "#8");

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.waits())
                .as("the blocker off the board, with its state")
                .containsExactly(Map.entry(OTHER + "#5", new Waited(OWNER + "/other", 5, true)));
        assertThat(read.items().get("example-lib#3").unseenBlockers())
                .as("a blocker the tracker would not show is counted, so it holds the issue")
                .isEqualTo(1);
    }

    @Test
    void aWaitThatClosedIsReadAgainWithoutTheBoard() {
        final FakeIssues.IssueBuilder other = fake.repositoryIssue(OTHER + "#5");
        fullBoard().issue(ISSUE).field(FieldNames.STATUS, "Backlog").blockedBy(OTHER + "#5");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        assertThat(reader.fetchWaits(CONFIG, held)).as("no wait changed").isNull();
        other.state("completed");
        final int before = fake.calls();

        final Reread delta = reader.fetchWaits(CONFIG, held);

        assertThat(fake.log().subList(before, fake.calls()))
                .as("only the wait is read")
                .extracting(FakeIssues.Call::fn)
                .containsExactly(FakeIssues.Fn.BOARD_ISSUES);
        assertThat(delta).as("the wait changed").isNotNull();
        assertThat(reader.apply(held, Objects.requireNonNull(delta)).waits())
                .as("the wait is done")
                .containsExactly(Map.entry(OTHER + "#5", new Waited(OWNER + "/other", 5, true)));
    }

    @Test
    void anArchivedItemIsHeldButNotOnTheBoard() {
        fullBoard().issue(LIB + "#4").archived(true);

        final Snapshot read = reader().read(CONFIG);

        assertThat(read.raw().get(LIB + "#4").archived()).as("the item is held archived").isTrue();
        assertThat(read.board().issues()).as("an archived item is not on the board").isEmpty();
    }

    @Test
    void aRefusalOfTheTrackerLeavesAsTheServicesOwnForTheStoreToAnswer() {
        story(fullBoard());
        fake.failNext(FakeIssues.Fn.BOARD, ForgeIssuesRefused.rateLimited(30));

        assertThatThrownBy(() -> reader().read(CONFIG))
                .as("the rate limit with the wait the tracker named")
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        refused -> {
                            assertThat(refused.reason())
                                    .as("its reason")
                                    .isEqualTo(ForgeIssuesRefused.Reason.RATE_LIMITED);
                            assertThat(refused.retryAfterSeconds()).as("its wait").isEqualTo(30);
                        });

        fake.failNext(
                FakeIssues.Fn.BOARD,
                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED));
        assertThatThrownBy(() -> reader().read(CONFIG))
                .as("a refused token")
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        refused ->
                                assertThat(refused.reason())
                                        .as("its reason")
                                        .isEqualTo(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED));
    }

    @Test
    void aBoardWhoseCursorComesBackIsRefusedRatherThanReadWithoutEnd() {
        story(fullBoard());
        final IssuesReader looping =
                new IssuesReader() {
                    @Override
                    public TrackerIssue issue(final ForgeAccess access, final String reference) {
                        return fake.issue(access, reference);
                    }

                    @Override
                    public IssuePage board(
                            final ForgeAccess access,
                            final String scope,
                            final BoardSide which,
                            final @Nullable String board,
                            final @Nullable String cursor,
                            final @Nullable String since) {
                        final IssuePage page = fake.board(access, scope, which, board, null, since);
                        return which == BoardSide.BOARD
                                ? new IssuePage(page.issues(), "same", false, null, page.fields())
                                : page;
                    }

                    @Override
                    public org.fuin.porelo.issues.api.UnlistedPage unlisted(
                            final ForgeAccess access,
                            final String board,
                            final List<String> scopes,
                            final Map<String, String> since,
                            final @Nullable String cursor) {
                        return fake.unlisted(access, board, scopes, since, cursor);
                    }
                };

        assertThatThrownBy(() -> reader(looping).read(CONFIG))
                .as("a page that does not move the read on ends it")
                .isInstanceOf(StoreException.Unreadable.class);
    }

    // Harm: a change made on the tracker laid wrong onto the board held, or an issue taken off
    // the board shown on it still, when the tracker answers what changed instead of the board.
    @Test
    void aDeltaReplacesTheIssuesChangedAndDropsThoseGoneWithoutReadingTheBoard() {
        final FakeIssues.BoardBuilder board = fullBoard();
        final FakeIssues.IssueBuilder story =
                board.issue(STORY)
                        .type(IssueMapping.STORY_TYPE)
                        .field(FieldNames.STATUS, "Backlog")
                        .field(FieldNames.SIZE, "M");
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        // Under no story the delta names, so only the delta's word takes it off.
        board.issue(LIB + "#4").field(FieldNames.STATUS, "Backlog");
        final IssuesBoardReader reader = reader();
        final Snapshot held = reader.read(CONFIG);
        assertThat(held.board().issues())
                .as("the issues on the board before")
                .extracting(org.fuin.porelo.planner.store.Issue::id)
                .containsExactlyInAnyOrder("example-lib#3", "example-lib#4");
        story.title("The story, renamed on the tracker");
        board.remove(LIB + "#4");
        final int calls = fake.log().size();

        final Snapshot laid =
                java.util.Objects.requireNonNull(
                        reader.delta(
                                CONFIG,
                                held,
                                List.of(fake.current(STORY)),
                                List.of(LIB + "#4"),
                                "token-after-the-delta"));

        assertThat(laid.board().stories())
                .as("the story changed on the tracker")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("The story, renamed on the tracker");
        assertThat(laid.board().issues())
                .as("the issues left on the board")
                .extracting(org.fuin.porelo.planner.store.Issue::id)
                .containsExactly("example-lib#3");
        assertThat(fake.log().subList(calls, fake.log().size()))
                .as("the board's own pages read for the delta")
                .noneMatch(call -> call.fn() == FakeIssues.Fn.BOARD);
        assertThat(laid.tokens().board())
                .as("the token the delta ended with, for the next look")
                .isEqualTo("token-after-the-delta");
    }

    // Harm: every look and every whole read asks each of the project's repositories for its list
    // in a call of its own, minutes on a project of twenty repositories.
    @Test
    void theListsOffTheBoardAreReadInOneCallForAllRepositories() {
        story(fullBoard());
        fake.repositoryIssue(PROJECT + "#9").title("Outside");
        final java.util.concurrent.atomic.AtomicInteger together =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger alone =
                new java.util.concurrent.atomic.AtomicInteger();
        final IssuesReader counted =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    if (method.getName().equals("unlisted")) {
                                        together.incrementAndGet();
                                    } else if (method.getName().equals("board")
                                            && arguments[2] == BoardSide.UNLISTED) {
                                        alone.incrementAndGet();
                                    }
                                    try {
                                        return method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });

        final Snapshot read = reader(counted).read(CONFIG);

        assertThat(read.board().unlisted())
                .as("the issue off the board")
                .extracting(UnlistedIssue::id)
                .containsExactly("example-project#9");
        assertThat(CONFIG.names()).as("the project's repositories").hasSizeGreaterThan(1);
        assertThat(together.get()).as("the calls that read every list together").isEqualTo(1);
        assertThat(alone.get()).as("the calls that read one list alone").isZero();
    }

    // Harm: a board the tracker answers a delta for is read whole all the same at each change,
    // minutes for a board of thousands of items, or the delta is lost and the change never shown.
    @Test
    void aLookTheTrackerAnswersWithADeltaLaysItOnTheBoardInsteadOfAWholeRead() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        board.issue(LIB + "#4").field(FieldNames.STATUS, "Backlog");
        final List<IssuePage> answer = new ArrayList<>();
        final IssuesReader delta =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    if (method.getName().equals("board")
                                            && arguments[2] == BoardSide.BOARD
                                            && arguments[5] != null
                                            && !answer.isEmpty()) {
                                        return answer.remove(0);
                                    }
                                    try {
                                        return method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
        final IssuesBoardReader reader = reader(delta);
        final Snapshot held = reader.read(CONFIG);
        board.remove(LIB + "#4");
        answer.add(
                new IssuePage(
                        List.of(fake.current(ISSUE)),
                        null,
                        false,
                        true,
                        List.of(LIB + "#4"),
                        "token-after-the-delta",
                        null));
        final int calls = fake.log().size();

        assertThat(reader.probe().unchanged(held)).as("the look at the board").isFalse();
        final Snapshot laid = reader.probe().listsChanged(held);

        assertThat(laid).as("the board with the delta laid on").isNotNull();
        assertThat(java.util.Objects.requireNonNull(laid).board().issues())
                .as("the issues left on the board")
                .extracting(org.fuin.porelo.planner.store.Issue::id)
                .containsExactly("example-lib#3");
        assertThat(fake.log().subList(calls, fake.log().size()))
                .as("the board's pages read by the look besides its delta")
                .noneMatch(call -> call.fn() == FakeIssues.Fn.BOARD && BOARD.equals(call.target()));
        assertThat(laid.tokens().board())
                .as("the delta's token, for the next look")
                .isEqualTo("token-after-the-delta");
    }

    // Harm: a change the tracker answered as a delta is lost for good when the look fails after
    // it, or its result is never held: the next look, asked from the delta's token, is told
    // nothing changed, and the board shows the old state until that issue changes again.
    @Test
    void aDeltaThatWasNeverHeldIsAskedForAgainAtTheNextLook() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        final List<String> asked = new ArrayList<>();
        final boolean[] listsFail = {false};
        final IssuesReader delta =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    if (method.getName().equals("board")
                                            && arguments[2] == BoardSide.BOARD
                                            && arguments[5] != null
                                            && !asked.isEmpty()) {
                                        asked.add((String) arguments[5]);
                                        return "token-after-the-delta".equals(arguments[5])
                                                ? new IssuePage(
                                                        List.of(),
                                                        null,
                                                        true,
                                                        "token-after-the-delta",
                                                        null)
                                                : new IssuePage(
                                                        List.of(fake.current(ISSUE)),
                                                        null,
                                                        false,
                                                        true,
                                                        List.of(),
                                                        "token-after-the-delta",
                                                        null);
                                    }
                                    if (method.getName().equals("unlisted") && listsFail[0]) {
                                        throw new ForgeIssuesRefused(
                                                ForgeIssuesRefused.Reason.UNREACHABLE);
                                    }
                                    try {
                                        return method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
        final IssuesBoardReader reader = reader(delta);
        final Snapshot held = reader.read(CONFIG);
        asked.add("armed");
        listsFail[0] = true;
        assertThatThrownBy(() -> reader.probe().unchanged(held))
                .as("a look whose lists could not be read after the board's delta")
                .isInstanceOf(ForgeIssuesRefused.class);
        listsFail[0] = false;

        final boolean unchanged = reader.probe().unchanged(held);

        assertThat(unchanged).as("the next look at the board held").isFalse();
        assertThat(reader.probe().listsChanged(held))
                .as("the delta laid on again for the store to hold")
                .isNotNull();
        assertThat(reader.probe().unchanged(held))
                .as("a look after a board laid on that the store never held")
                .isFalse();
        final Snapshot laid = reader.probe().listsChanged(held);
        reader.probe().held(java.util.Objects.requireNonNull(laid));
        assertThat(reader.probe().unchanged(laid))
                .as("a look after the store held the board laid on")
                .isTrue();
    }

    // Harm: a repository's list the tracker leaves out of its answer vanishes from the board with
    // nothing said, and its issues are never offered again until that list changes.
    @Test
    void aListTheTrackerLeavesOutFailsTheReadInsteadOfVanishing() {
        story(fullBoard());
        final IssuesReader shortOfOne =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    try {
                                        final Object answer = method.invoke(fake, arguments);
                                        if (answer
                                                        instanceof
                                                        final org.fuin.porelo.issues.api
                                                                        .UnlistedPage
                                                                page
                                                && page.cursor() == null) {
                                            return new org.fuin.porelo.issues.api.UnlistedPage(
                                                    page.issues(),
                                                    null,
                                                    page.lists().subList(1, page.lists().size()));
                                        }
                                        return answer;
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });

        assertThatThrownBy(() -> reader(shortOfOne).read(CONFIG))
                .as("a read whose answer lacks one of the lists asked for")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("when asked for those of");
    }

    // Harm: a list answered as unchanged or as a delta for a repository the planner sent no token
    // for is shown empty, and its issues are never offered again until that list changes.
    @Test
    void aListAnsweredUnchangedWithoutATokenFailsTheReadInsteadOfShowingEmpty() {
        story(fullBoard());
        fake.repositoryIssue(PROJECT + "#9").title("Outside");
        final IssuesReader unchangedAlways =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    try {
                                        final Object answer = method.invoke(fake, arguments);
                                        if (answer
                                                        instanceof
                                                        final org.fuin.porelo.issues.api
                                                                        .UnlistedPage
                                                                page
                                                && page.cursor() == null) {
                                            return new org.fuin.porelo.issues.api.UnlistedPage(
                                                    List.of(),
                                                    null,
                                                    page.lists().stream()
                                                            .map(
                                                                    list ->
                                                                            new org.fuin.porelo
                                                                                    .issues.api
                                                                                    .UnlistedList(
                                                                                    list.scope(),
                                                                                    true,
                                                                                    false,
                                                                                    List.of(),
                                                                                    list.changes(),
                                                                                    null))
                                                            .toList());
                                        }
                                        return answer;
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });

        assertThatThrownBy(() -> reader(unchangedAlways).read(CONFIG))
                .as("a first read whose lists are answered unchanged")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("no token");
    }

    // Harm: a delta laid on a board this reader never read whole, under fields it never saw.
    @Test
    void aDeltaOnABoardNotReadHereIsRefusedForAWholeRead() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        final Snapshot held = reader().read(CONFIG);

        assertThat(reader().delta(CONFIG, held, List.of(), List.of(), "any-token"))
                .as("a delta for a reader that read no board whole")
                .isNull();
    }

    // Harm: a window waiting minutes for the first board sees only that the planner is loading,
    // never how far it has come, and cannot tell a slow read from a hung one.
    @Test
    void aWholeReadTellsTheIssuesReadOfThoseExpectedAfterEachPage() {
        final FakeIssues.BoardBuilder board = fullBoard();
        story(board);
        board.issue(ISSUE).field(FieldNames.STATUS, "Backlog").parent(STORY);
        board.issue(LIB + "#4").field(FieldNames.STATUS, "Backlog").parent(STORY);
        fake.pageSize(2);
        final List<org.fuin.porelo.planner.store.ReadProgress> seen =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final IssuesBoardReader[] reader = new IssuesBoardReader[1];
        final IssuesReader watched =
                (IssuesReader)
                        java.lang.reflect.Proxy.newProxyInstance(
                                IssuesReader.class.getClassLoader(),
                                new Class<?>[] {IssuesReader.class},
                                (proxy, method, arguments) -> {
                                    if (method.getName().equals("board")
                                            && arguments[2] == BoardSide.BOARD) {
                                        reader[0].progress().ifPresent(seen::add);
                                    }
                                    try {
                                        return method.invoke(fake, arguments);
                                    } catch (final java.lang.reflect.InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
        reader[0] = reader(watched);

        reader[0].read(CONFIG);
        final int first = seen.size();
        reader[0].read(CONFIG);

        assertThat(seen.subList(0, first))
                .as("the first read's progress before each page: nothing expected yet")
                .extracting(
                        org.fuin.porelo.planner.store.ReadProgress::read,
                        org.fuin.porelo.planner.store.ReadProgress::total)
                .containsExactly(tuple(0, null), tuple(2, null));
        assertThat(seen.subList(first, seen.size()))
                .as("the second read's progress: the issues the first read gave are expected")
                .extracting(
                        org.fuin.porelo.planner.store.ReadProgress::read,
                        org.fuin.porelo.planner.store.ReadProgress::total)
                .containsExactly(tuple(0, 3), tuple(2, 3));
        assertThat(reader[0].progress()).as("no progress once the read ended").isEmpty();
    }

    private IssuesBoardReader reader() {
        return reader(fake);
    }

    private static IssuesBoardReader reader(final IssuesReader tracker) {
        return new IssuesBoardReader(
                tracker, () -> new ForgeAccess(FORGE, TOKEN), BOARD, FIRST_OPEN);
    }

    private static Touched.Ids touched(final String reference) {
        return new Touched.Ids(Set.of(reference), Set.of(), Set.of(), Set.of());
    }
}
