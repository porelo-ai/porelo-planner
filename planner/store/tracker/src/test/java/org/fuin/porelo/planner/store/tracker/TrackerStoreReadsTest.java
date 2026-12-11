package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.LookFailure;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The store's reads through the issues interface: a failure keeps the board and its token, a rate
 * limit is obeyed without a gate of the planner's own, and an execute's answer is laid on the
 * newest board held.
 */
class TrackerStoreReadsTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static boolean unconfirmed(final Board board) {
        return board.faults().stream()
                .anyMatch(fault -> fault.startsWith(TrackerBoardReader.UNCONFIRMED));
    }

    /** The token the last change question asked from. */
    private String lastAskedToken() {
        final List<View.ChangedSince> asked = boards.counting.reads(View.ChangedSince.class);
        assertThat(asked).as("the change questions asked").isNotEmpty();
        return asked.getLast().since().value();
    }

    @Test
    void aFailedLookKeepsTheBoardAndItsTokenMarkedUnconfirmed() {
        // Harm: a look the tracker failed drops the board or its token, so the next poll reads
        // the whole board, or the board is shown as confirmed though nobody could ask.
        final Board before = store.board();
        store.poll();
        final String token = lastAskedToken();
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));

        assertThatThrownBy(store::poll)
                .as("the poll the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);

        final Board kept = store.board();
        assertThat(kept.issue(TrackerBoards.ISSUE_ID))
                .as("the issue after the failed look")
                .isEqualTo(before.issue(TrackerBoards.ISSUE_ID));
        assertThat(unconfirmed(kept)).as("the board marked unconfirmed").isTrue();
        boards.counting.reset();
        assertThat(unconfirmed(store.poll())).as("the board after a look answered").isFalse();
        assertThat(boards.counting.reads())
                .as("the poll after the failed look")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
        assertThat(lastAskedToken()).as("the token asked from after it").isEqualTo(token);
    }

    @Test
    void aFailedWholeReadKeepsTheBoardAndItsTokenMarkedUnconfirmed() {
        // Harm: a reload the tracker failed drops the board, so the window shows nothing, and
        // the next poll reads the whole board again.
        store.board();
        store.poll();
        final String token = lastAskedToken();
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));

        assertThatThrownBy(store::refresh)
                .as("the reload the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);

        assertThat(unconfirmed(store.board())).as("the board marked unconfirmed").isTrue();
        boards.counting.reset();
        store.poll();
        assertThat(boards.counting.reads())
                .as("the poll after the failed reload")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
        assertThat(lastAskedToken()).as("the token asked from after it").isEqualTo(token);
    }

    @Test
    void aFailedReadByNameKeepsTheBoardAndItsTokenMarkedUnconfirmed() {
        // Harm: a refresh of one item the tracker failed drops the board, and the next poll
        // reads it whole.
        store.board();
        store.poll();
        final String token = lastAskedToken();
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));

        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .as("the refresh the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);

        assertThat(unconfirmed(store.board())).as("the board marked unconfirmed").isTrue();
        boards.counting.reset();
        store.poll();
        assertThat(boards.counting.reads())
                .as("the poll after the failed read by name")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
        assertThat(lastAskedToken()).as("the token asked from after it").isEqualTo(token);
    }

    @Test
    void aRateLimitedPollWaitsItsWholeWaitFromTheFailureWithNoCallInside() {
        // Harm: the planner asks again sooner than the tracker named, or calls the tracker while
        // the wait stands.
        store.board();
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(90), "The rate limit is spent."));
        final Instant before = Instant.now();
        assertThatThrownBy(store::poll)
                .as("the poll the tracker limited")
                .isInstanceOf(StoreException.Unreachable.class);
        boards.counting.reset();

        final Duration wait = store.pollDelay(Duration.ofSeconds(30), Duration.ofSeconds(30));
        store.board();
        store.poll();

        assertThat(Instant.now().plus(wait))
                .as("the time of the next poll")
                .isAfterOrEqualTo(before.plusSeconds(90));
        assertThat(wait)
                .as("the wait, counted from the failure")
                .isLessThanOrEqualTo(Duration.ofSeconds(90));
        assertThat(boards.counting.reads()).as("the calls during the wait").isEmpty();
    }

    @Test
    void aRateLimitOnAReadByNameStandsThoughAnotherFailureFollows() {
        // Harm: a later failure of another kind replaces the tracker's wait, and the next poll
        // asks while the limit still holds.
        store.board();
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(90), "The rate limit is spent."));
        final Instant before = Instant.now();
        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .as("the read by name the tracker limited")
                .isInstanceOf(StoreException.Unreachable.class);
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));
        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .as("the read by name the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);
        boards.counting.reset();

        final Duration wait = store.pollDelay(Duration.ofSeconds(30), Duration.ofSeconds(30));
        store.poll();

        assertThat(Instant.now().plus(wait))
                .as("the time of the next poll")
                .isAfterOrEqualTo(before.plusSeconds(90));
        assertThat(boards.counting.reads(View.ChangedSince.class))
                .as("change questions inside the wait")
                .isEmpty();
    }

    @Test
    void aLookWithARefusedScopeMovesTheTokenButLeavesTheBoardUnconfirmed() {
        // Harm: a look whose answer left a scope out shows the board as confirmed and moves its
        // time, though part of it was not asked.
        store.board();
        store.poll();
        final Instant confirmed = store.boardReadAt(store.board()).orElseThrow();
        final String token = lastAskedToken();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        boards.memory.failScopeNextLook(
                new Failure.Unreachable("The scope's list is not reachable."));

        final Board looked = store.poll();

        assertThat(store.lookFailure().map(LookFailure::kind))
                .as("the failure the look told")
                .contains(LookFailure.Kind.UNREACHABLE);
        assertThat(unconfirmed(looked)).as("the board marked unconfirmed").isTrue();
        assertThat(store.boardReadAt(looked)).as("the time confirmed").contains(confirmed);
        boards.counting.reset();
        store.poll();
        assertThat(lastAskedToken()).as("the token asked from after it").isNotEqualTo(token);
    }

    @Test
    void aLookWhoseOnlyNewsIsARefusedScopeLeavesThePictureAsItIs(@TempDir final Path directory)
            throws Exception {
        // Harm: every poll writes the picture anew while a scope stays refused, though nothing
        // shown changed.
        final BoardCopies copies = copies(directory);
        final PlanningStore kept = boards.store(new AtomicReference<>(), copies);
        kept.board();
        final Path picture = awaitPicture(copies, directory);
        final java.nio.file.attribute.FileTime written = Files.getLastModifiedTime(picture);
        Thread.sleep(50);
        boards.memory.failScopeNextLook(
                new Failure.Unreachable("The scope's list is not reachable."));

        kept.poll();
        Thread.sleep(300);

        assertThat(Files.getLastModifiedTime(picture))
                .as("the picture after a look with a refused scope")
                .isEqualTo(written);
    }

    @Test
    void aLookHeldAfterTheSaveWasSentWinsForItsIssuesOverTheExecutesAnswer() {
        // Harm: an execute's answer laid after a look that held a person's newer change to the
        // same issue writes it over, and no later look names that issue again.
        store.board();
        final TrackerStore.SaveMark mark = store.beginSave();
        final BatchResult result = moved();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed by a person");
        store.poll();

        final Board laid = store.answered(mark, ((BatchResult.Written) result).issues());

        assertThat(laid.issue(TrackerBoards.ISSUE_ID).map(Issue::title))
                .as("the issue as the later look held it")
                .contains("Renamed by a person");
        assertThat(store.poll().issue(TrackerBoards.ISSUE_ID).map(Issue::title))
                .as("the issue after the next look")
                .contains("Renamed by a person");
    }

    @Test
    void aSavesAnswerOlderThanAReadByIdBegunDuringTheSaveIsNotLaid() {
        // Harm: a save's answer lays the issue back behind a read by id made while the save ran,
        // so its version goes back and a write sent with the one read is refused as changed.
        store.board();
        final TrackerStore.SaveMark mark = store.beginSave();
        final BatchResult result = moved();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed by a person");
        final org.fuin.porelo.planner.store.Version read =
                store.refreshItem(TrackerBoards.ISSUE_ID)
                        .issue(TrackerBoards.ISSUE_ID)
                        .orElseThrow()
                        .version();

        final Board laid = store.answered(mark, ((BatchResult.Written) result).issues());

        assertThat(laid.issue(TrackerBoards.ISSUE_ID).map(Issue::version))
                .as("the issue's version after the save's answer")
                .contains(read);
    }

    @Test
    void anExecutesAnswerIsLaidOnTheNewestBoardHeldWithoutAReadBack() {
        // Harm: a save's answer is laid on the board the save began from, so a look that ended
        // while the save ran is written over with older issues, or the planner reads back after
        // its own write.
        store.board();
        boards.memory.asPerson(boards.story, entry -> entry.title = "Renamed at the tracker");
        store.poll();
        final TrackerStore.SaveMark mark = store.beginSave();
        final BatchResult result = moved();
        boards.counting.reset();

        final Board laid =
                store.answered(mark, ((BatchResult.Written) result).issues().stream().toList());

        assertThat(laid.story(TrackerBoards.STORY_ID).map(Story::title))
                .as("the story as the look that ended during the save gave it")
                .contains("Renamed at the tracker");
        assertThat(laid.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue as the execute answered it")
                .contains("Backlog");
        assertThat(boards.counting.reads()).as("reads after the own write").isEmpty();
    }

    @Test
    void aFailedLookIsToldWithItsKindAndWaitAndForgottenOnceALookAnswers() {
        // Harm: the window cannot say why the board is not confirmed, or still says so after
        // the tracker answered again.
        store.board();
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));
        assertThatThrownBy(store::poll)
                .as("the poll the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);
        assertThat(store.lookFailure().map(LookFailure::kind))
                .as("the kind of an unreachable look")
                .contains(LookFailure.Kind.UNREACHABLE);
        store.poll();
        assertThat(store.lookFailure()).as("the failure after a look answered").isEmpty();
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(90), "The rate limit is spent."));
        final Instant before = Instant.now();
        assertThatThrownBy(store::poll)
                .as("the poll the tracker limited")
                .isInstanceOf(StoreException.Unreachable.class);

        final LookFailure limited = store.lookFailure().orElse(null);

        assertThat(limited).as("the failure of the limited look").isNotNull();
        assertThat(limited.kind()).as("its kind").isEqualTo(LookFailure.Kind.RATE_LIMITED);
        assertThat(limited.retryAt())
                .as("when the tracker may be asked again")
                .isNotNull()
                .isAfterOrEqualTo(before.plusSeconds(90));
    }

    @Test
    void theTimeTheTrackerLastConfirmedTheBoardMovesWithEachLookAndStaysAcrossAFailedOne() {
        // Harm: the window shows the time of the first read long after every poll confirmed the
        // board, or a failed look moves the time as though it had confirmed it.
        store.board();
        final Instant before = Instant.now();
        store.poll();
        final Instant confirmed = store.boardReadAt(store.board()).orElse(null);
        assertThat(confirmed)
                .as("the time a quiet look confirmed the board")
                .isNotNull()
                .isAfterOrEqualTo(before);
        boards.memory.failNextRead(new Failure.Unreachable("The tracker is not reachable."));

        assertThatThrownBy(store::poll)
                .as("the poll the tracker failed")
                .isInstanceOf(StoreException.Unreachable.class);

        assertThat(store.boardReadAt(store.board()))
                .as("the time after a failed look")
                .contains(confirmed);
    }

    @Test
    void aStartShowsThePictureUnconfirmedThenAsksWhatChangedSinceItsToken(
            @TempDir final Path directory) throws Exception {
        // Harm: a start asks the whole board, which the adapter answers by reading the whole
        // tracker again, or tells the picture's time as though the tracker had confirmed it.
        final BoardCopies copies = copies(directory);
        boards.store(new AtomicReference<>(), copies).board();
        final BoardCopy.Project project = new BoardCopy.Project("github.com", "example-org", 7);
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (copies.read(project).isEmpty() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        final PlanningStore started = boards.store(new AtomicReference<>(), copies);
        boards.counting.reset();

        final Board shown = started.board();

        assertThat(shown.issue(TrackerBoards.ISSUE_ID).map(Issue::title))
                .as("the issue the picture shows")
                .contains("The issue");
        assertThat(
                        boards.counting.reads().stream()
                                .filter(read -> !(read instanceof View.Labels))
                                .toList())
                .as("reads of the board to show the picture")
                .isEmpty();
        assertThat(started.boardReadAt(shown)).as("the time of the picture").isEmpty();
        final Board polled = started.poll();
        assertThat(boards.counting.reads(View.ChangedSince.class))
                .as("change questions after a start")
                .hasSize(1);
        assertThat(boards.counting.reads(View.WholeBoard.class))
                .as("whole reads after a start")
                .isEmpty();
        assertThat(polled.issue(TrackerBoards.ISSUE_ID).map(Issue::title))
                .as("the issue the tracker answered")
                .contains("Renamed at the tracker");
        assertThat(started.boardReadAt(polled)).as("the time after the answer").isPresent();
        // The look's answer changed the board: its picture is written before the folder goes.
        started.retire();
    }

    @Test
    void aSaveDuringAWholeReadIsShownSavedAndNeverReportedAsNotSeen() {
        // Harm: a move saved while the board is read whole is reported as not seen, or the whole
        // read that began before it lays the older issue over the saved one.
        store.board();
        final Board[] during = new Board[1];
        boards.afterWholeRead.set(
                () -> {
                    final TrackerStore.SaveMark mark = store.beginSave();
                    during[0] = store.answered(mark, ((BatchResult.Written) moved()).issues());
                });

        final Board reloaded = store.refresh();

        assertThat(during[0]).as("the board answered to the save").isNotNull();
        for (final Board board : List.of(during[0], reloaded, store.board())) {
            assertThat(board.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                    .as("the saved move on the board")
                    .contains("Backlog");
            assertThat(board.faults())
                    .as("faults of the board")
                    .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
        }
    }

    /** Moves the issue to Backlog at the tracker as the planner's own execute does. */
    private BatchResult moved() {
        return boards.memory.execute(
                new Batch(
                        new BatchId("b1"),
                        List.of(new Command.MoveTo(new CommandId("c1"), boards.issue, "Backlog"))));
    }

    /** Waits until the store wrote the board's picture, and answers its file. */
    private static Path awaitPicture(final BoardCopies copies, final Path directory)
            throws Exception {
        final BoardCopy.Project project = new BoardCopy.Project("github.com", "example-org", 7);
        final long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (copies.read(project).isEmpty() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        try (java.util.stream.Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
    }

    private static BoardCopies copies(final Path directory) {
        return new BoardCopies(
                directory,
                new CopyFiles() {
                    @Override
                    public FileAttribute<?>[] ownerOnlyFile() {
                        return new FileAttribute<?>[0];
                    }

                    @Override
                    public void requireOwnFile(final Path file, final boolean alone) {
                        if (Files.isSymbolicLink(file)) {
                            throw new IllegalStateException("a link");
                        }
                    }
                });
    }
}
