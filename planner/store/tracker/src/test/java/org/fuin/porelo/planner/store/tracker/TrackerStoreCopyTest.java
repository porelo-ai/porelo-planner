package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.cache.OverlaidItem;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The tracker store's copy of its board on disk, over a fake tracker reached through an adapter's
 * issues service: a start from the copy, a vault locked at the start or during a save, the copy a
 * save writes and when it is removed.
 */
class TrackerStoreCopyTest {

    private static final String TOKEN = "invented-token-copy-0123456789";

    private static final String OWNER = "example-org";

    private static final URI FORGE = URI.create("https://github.com");

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    /** The board's one item, a story, named by its reference. */
    private static final String STORY = OWNER + "/example-project#1";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    FORGE,
                    new ProjectRef(OWNER, 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    private static final BoardCopy.Project PROJECT = new BoardCopy.Project("github.com", OWNER, 7);

    private static final Instant FIRST = Instant.parse("2026-11-21T10:00:00Z");

    @TempDir Path directory;

    private final CopyFiles files =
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
            };

    private final AtomicReference<Instant> now = new AtomicReference<>(FIRST);

    /** While set, each time told moves the clock on by half a minute, as time passes in a read. */
    private final AtomicBoolean ticking = new AtomicBoolean();

    private final InstantSource clock =
            () -> {
                final Instant at = now.get();
                if (ticking.get()) {
                    now.set(at.plusSeconds(30));
                }
                return at;
            };

    /** The tracker the store reaches through the issues interface, with its one story. */
    private static final class Tracker {

        private final MemoryTracker memory =
                new MemoryTracker(
                        WORKFLOW.states(),
                        new org.fuin.porelo.issues.api.model.ScopeRef(
                                FORGE + "/" + OWNER + "/example-project"));

        private final CountingTracker counting = new CountingTracker(memory);

        private final org.fuin.porelo.issues.api.model.IssueRef story;

        Tracker() {
            story = memory.seed("One", "Idea");
            memory.asPerson(
                    story,
                    entry -> {
                        entry.body = "A body";
                        entry.type = IssueMapping.STORY_TYPE;
                    });
        }

        /** Sets the story's title on the tracker. */
        void title(final String title) {
            memory.asPerson(story, entry -> entry.title = title);
        }

        /** How many calls the tracker received. */
        int calls() {
            return counting.reads().size() + counting.executes().size();
        }

        /** Whether the board itself was read whole. */
        boolean boardRead() {
            return !counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class).isEmpty();
        }

        /** Every read asked of the tracker, a refused one among them. */
        private final java.util.concurrent.atomic.AtomicInteger asked =
                new java.util.concurrent.atomic.AtomicInteger();

        /** Every read of the tracker from now on is refused for this reason, when set. */
        private org.fuin.porelo.issues.api.@Nullable Failure refusing;

        /** The tracker's reads are refused for this reason from now on. */
        void refuse(final org.fuin.porelo.issues.api.Failure failure) {
            refusing = failure;
        }

        /** The tracker as the store reaches it: each call takes the person's token first. */
        org.fuin.porelo.issues.api.IssueTracker lent(
                final org.fuin.porelo.planner.store.TokenSource tokens) {
            return new org.fuin.porelo.issues.api.IssueTracker() {
                @Override
                public <R> R read(
                        final org.fuin.porelo.issues.api.view.View<R> view,
                        final org.fuin.porelo.issues.api.Progress progress) {
                    tokens.token(FORGE);
                    asked.incrementAndGet();
                    final org.fuin.porelo.issues.api.Failure failure = refusing;
                    if (failure != null) {
                        throw new org.fuin.porelo.issues.api.TrackerException(failure);
                    }
                    return counting.read(view, progress);
                }

                @Override
                public List<org.fuin.porelo.issues.api.command.BatchResult> execute(
                        final List<org.fuin.porelo.issues.api.command.Batch> batches) {
                    tokens.token(FORGE);
                    return counting.execute(batches);
                }
            };
        }
    }

    /** The story's id on the planner's board. */
    private static final String STORY_ID = "example-project#1";

    private BoardCopies copies() {
        return new BoardCopies(directory, files);
    }

    /** Saves one move of the story through the store's one execute. */
    private static org.fuin.porelo.planner.store.GroupWritten save(
            final TrackerStore store, final String state) {
        return save(store, state, org.fuin.porelo.planner.store.Basis.none());
    }

    /** Saves one move of the story, judged on the versions given, as the window saw them. */
    private static org.fuin.porelo.planner.store.GroupWritten save(
            final TrackerStore store,
            final String state,
            final org.fuin.porelo.planner.store.Basis seen) {
        final List<org.fuin.porelo.planner.store.Command> commands =
                List.of(
                        new org.fuin.porelo.planner.store.Command.Write(
                                "move",
                                STORY_ID,
                                new Writes(Map.of(), Map.of(STORY_ID, state), Map.of(), Map.of()),
                                seen,
                                org.fuin.porelo.planner.store.Recheck.none()));
        return store.write(
                store.judgment(new org.fuin.porelo.planner.store.CommandGroup("g1", commands)),
                commands);
    }

    private TrackerStore store(final Tracker tracker) {
        return store(tracker, Runnable::run);
    }

    private TrackerStore store(
            final Tracker tracker, final java.util.concurrent.Executor copyWrites) {
        return store(tracker, origin -> TOKEN, () -> CONFIG, copyWrites);
    }

    /** A store whose token source answers as Porelo does for a shut vault while [locked] holds. */
    private TrackerStore lockable(final Tracker tracker, final AtomicBoolean locked) {
        return lockable(tracker, locked, () -> CONFIG);
    }

    /** As above, with the project's files read again as [again] reads them. */
    private TrackerStore lockable(
            final Tracker tracker,
            final AtomicBoolean locked,
            final java.util.function.Supplier<ProjectConfig> again) {
        return store(tracker, lockedTokens(locked), again, Runnable::run);
    }

    /** Porelo's tokens as the planner holds them for a call, refused while the vault is locked. */
    private static org.fuin.porelo.planner.store.TokenSource lockedTokens(
            final AtomicBoolean locked) {
        return new TokenHold(
                origin -> {
                    if (locked.get()) {
                        throw new StoreException.VaultLocked(FORGE.toString());
                    }
                    return TOKEN;
                },
                Duration.ofSeconds(30));
    }

    /** The store as the opener makes it, with the tokens given. */
    private TrackerStore store(
            final Tracker tracker,
            final org.fuin.porelo.planner.store.TokenSource tokens,
            final java.util.function.Supplier<ProjectConfig> again,
            final java.util.concurrent.Executor copyWrites) {
        return store(tracker, CONFIG, tokens, again, copyWrites);
    }

    /** The reader of the board through the tracker, with the tokens given. */
    private TrackerBoardReader reader(
            final Tracker tracker, final org.fuin.porelo.planner.store.TokenSource tokens) {
        return new TrackerBoardReader(
                tracker.lent(tokens),
                BOARD,
                issueStates -> issueStates.isEmpty() ? null : "Idea",
                clock);
    }

    /** As above, opened with the project's files as its clone here last opened them. */
    private TrackerStore store(
            final Tracker tracker,
            final ProjectConfig opened,
            final org.fuin.porelo.planner.store.TokenSource tokens,
            final java.util.function.Supplier<ProjectConfig> again,
            final java.util.concurrent.Executor copyWrites) {
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final TrackerBoardReader reader = reader(tracker, tokens);
        return new TrackerStore(
                opened,
                again,
                TrackerStore.Parts.reading(reader, states)
                        .probe(reader.probe())
                        .copies(copies())
                        .copyWrites(copyWrites),
                tokens,
                Duration.ofSeconds(2),
                new Touched(),
                Runnable::run);
    }

    @Test
    void aLockedVaultServesTheCopyWithItsFaultAndTheFirstPollAfterTheUnlockDropsIt() {
        // Harm: a service started at boot with the vault locked that serves no board, or one
        // that keeps saying the vault is locked after it was opened.
        final Board before = heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(true);
        final TrackerStore store = lockable(tracker, locked);

        assertThat(store.board())
                .as("the board from the copy at start")
                .usingRecursiveComparison()
                .ignoringFieldsMatchingRegexes(".*version")
                .isEqualTo(before);
        final Board whileLocked = store.poll();
        assertThat(whileLocked.faults())
                .as("the poll's board while the vault is locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(whileLocked.stories())
                .as("the copy's stories")
                .usingRecursiveComparison()
                .ignoringFieldsMatchingRegexes(".*version")
                .isEqualTo(before.stories());
        assertThat(store.board().faults())
                .as("a read between polls says it too")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(copies().read(PROJECT))
                .as("the copy is kept while the vault is locked")
                .isPresent();
        assertThat(store.pollDelay(Duration.ofMinutes(3), Duration.ofSeconds(30)))
                .as("the wait to the next poll while locked, so an unlock is read within 30 s")
                .isEqualTo(Duration.ofSeconds(10));

        locked.set(false);
        final Board open = store.poll();
        assertThat(store.pollDelay(Duration.ofMinutes(3), Duration.ofSeconds(30)))
                .as("the wait once open again")
                .isGreaterThanOrEqualTo(Duration.ofSeconds(30));

        assertThat(open.faults())
                .as("the first poll after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT);
        assertThat(tracker.counting.reads())
                .as("the tracker asked once the vault is open")
                .isNotEmpty();
    }

    @Test
    void aPollWhileTheVaultIsKnownLockedAsksOnlyTheVault() {
        // Harm: every few seconds a poll of a locked planner asks the project's files of the git
        // remote, starts a whole read the token refuses and logs it as begun, for hours.
        heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(true);
        final java.util.concurrent.atomic.AtomicInteger filesRead =
                new java.util.concurrent.atomic.AtomicInteger();
        final TrackerStore store =
                lockable(
                        tracker,
                        locked,
                        () -> {
                            filesRead.incrementAndGet();
                            return CONFIG;
                        });
        store.board();
        store.poll();
        final int files = filesRead.get();
        final int calls = tracker.calls();

        final Board again = store.poll();
        store.poll();

        assertThat(again.faults())
                .as("the board served while locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(filesRead.get())
                .as("the project's files asked again while locked")
                .isEqualTo(files);
        assertThat(tracker.calls()).as("the tracker asked while locked").isEqualTo(calls);

        locked.set(false);
        final Board open = store.poll();

        assertThat(open.faults())
                .as("the first poll after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT);
        assertThat(tracker.calls())
                .as("the tracker asked once the vault is open")
                .isGreaterThan(calls);
    }

    @Test
    void labelsUnreadWhileTheVaultIsLockedAtTheStartAreReadOnceItIsOpen() {
        // Harm: a service started from its copy with the vault locked says every repository's
        // labels could not be read, and keeps saying it long after the vault was opened.
        heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(true);
        final org.fuin.porelo.planner.store.TokenSource tokens = lockedTokens(locked);
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final TrackerBoardReader reader = reader(tracker, tokens);
        final CountingTracker labelTracker =
                new CountingTracker(new MemoryTracker(List.of("Idea")));
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(reader, states)
                                .probe(reader.probe())
                                .copies(copies())
                                .copyWrites(Runnable::run)
                                .labels(
                                        new RepositoryLabels(
                                                labelTracker,
                                                repository ->
                                                        new org.fuin.porelo.issues.api.model
                                                                .ScopeRef(
                                                                FORGE
                                                                        + "/example-org/"
                                                                        + repository))),
                        tokens,
                        Duration.ofSeconds(2),
                        new Touched(),
                        Runnable::run);

        assertThat(store.board().faults())
                .as("the labels unread while the vault is locked")
                .anyMatch(fault -> fault.startsWith("The labels of repository example-project"));
        locked.set(false);
        store.poll();

        assertThat(store.board().faults())
                .as("the labels read once the vault is open")
                .noneMatch(fault -> fault.startsWith("The labels of repository"));
        assertThat(labelTracker.reads(org.fuin.porelo.issues.api.view.View.Labels.class))
                .as("the tracker asked for the labels once the vault is open")
                .hasSize(1);
    }

    @Test
    void aLockedVaultThatGitTellsAsARefusedLoginServesTheCopyAtTheFirstReadAndAReload() {
        // Harm: a window that, after a boot with the vault locked, is told a login problem and
        // shown no board, though its copy is on disk; or a reload that loses the board. The first
        // read asks neither the remote nor the vault; the reload and the poll tell the lock.
        final Board before = heldBefore();
        final AtomicBoolean locked = new AtomicBoolean(true);
        final TrackerStore store =
                lockable(
                        new Tracker(),
                        locked,
                        () -> {
                            if (locked.get()) {
                                // Git runs Porelo's helper itself and is refused the login.
                                throw new StoreException.CredentialRefused("store");
                            }
                            return CONFIG;
                        });

        final Board first = store.board();
        assertThat(first.stories())
                .as("the copy's stories at the first read")
                .usingRecursiveComparison()
                .ignoringFieldsMatchingRegexes(".*version")
                .isEqualTo(before.stories());
        assertThat(store.refresh().faults())
                .as("a reload while locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(store.poll().faults())
                .as("a poll while locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(copies().read(PROJECT)).as("the copy kept").isPresent();

        locked.set(false);
        assertThat(store.poll().faults())
                .as("the first poll after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT);
    }

    @Test
    void aVaultLockedWithinACallThatHeldItsTokenIsToldAsLocked() {
        // Harm: a vault locked while one call runs told as a refused login, because the call
        // answered the vault's state from the token it held since before the lock.
        final Board before = heldBefore();
        final AtomicBoolean locked = new AtomicBoolean(false);
        final org.fuin.porelo.planner.store.TokenSource tokens = lockedTokens(locked);
        final TrackerStore store =
                store(
                        new Tracker(),
                        tokens,
                        () -> {
                            if (locked.get()) {
                                // Git runs Porelo's helper itself and is refused the login.
                                throw new StoreException.CredentialRefused("store");
                            }
                            return CONFIG;
                        },
                        Runnable::run);
        final CallHold call = java.util.Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(FORGE))
                    .as("the call's first forge call holds the token")
                    .isEqualTo(TOKEN);
            assertThat(store.board().stories())
                    .as("the copy's stories")
                    .usingRecursiveComparison()
                    .ignoringFieldsMatchingRegexes(".*version")
                    .isEqualTo(before.stories());
            locked.set(true);

            final Board polled = store.poll();

            assertThat(polled.stories())
                    .as("the copy's stories")
                    .usingRecursiveComparison()
                    .ignoringFieldsMatchingRegexes(".*version")
                    .isEqualTo(before.stories());
            assertThat(polled.faults())
                    .as("the poll within the same call")
                    .contains(StoreException.VaultLocked.FAULT);
        } finally {
            call.close();
        }
    }

    @Test
    void aLockedVaultWithNoBoardHeldOrCopiedIsRefusedAsLocked() {
        final TrackerStore store = lockable(new Tracker(), new AtomicBoolean(true));

        assertThatThrownBy(store::poll)
                .as("a poll with nothing to serve")
                .isInstanceOf(StoreException.VaultLocked.class);
    }

    /** A copy written by a store that read the board from the tracker before. */
    private Board heldBefore() {
        final Board board = store(new Tracker()).refresh();
        assertThat(copies().read(PROJECT)).as("the copy written after the whole read").isPresent();
        return board;
    }

    @Test
    void aStartWithACopyAnswersTheBoardWithoutATrackerRead() {
        // Harm: a start that waits minutes for a whole read while the board is on disk.
        final Board before = heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);

        final Board board = store.board();

        assertThat(board)
                .as("the board from the copy")
                .usingRecursiveComparison()
                .ignoringFieldsMatchingRegexes(".*version")
                .isEqualTo(before);
        assertThat(tracker.calls()).as("the tracker's reads at start").isZero();
    }

    @Test
    void aCopyHeldUnderFilesOfAnotherShapeIsShownAndReadWholeBehindIt() {
        // Harm: a changed workflow drops the copy and the window waits minutes for any board, or
        // the copy's look takes a board mapped under the old workflow as current.
        heldBefore();
        final Tracker tracker = new Tracker();
        final ProjectConfig changed =
                new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.project(),
                        "beef002",
                        new Workflow(
                                List.of("Idea", "Doing", "Finished"),
                                List.of(
                                        new Workflow.Phase(
                                                "All", List.of("Idea", "Doing", "Finished"))),
                                List.of("Finished")),
                        CONFIG.work(),
                        CONFIG.repositories(),
                        Map.of(),
                        Map.of());
        final TrackerStore store =
                store(tracker, changed, origin -> TOKEN, () -> changed, Runnable::run);
        final Instant later = FIRST.plusSeconds(3600);
        now.set(later);

        final Board fromCopy = store.board();
        assertThat(tracker.calls()).as("the tracker's reads before the copy is shown").isZero();
        assertThat(fromCopy.workflow())
                .as("shown under the files as they stand")
                .isEqualTo(changed.workflow());

        final Board polled = store.poll();
        assertThat(store.boardReadAt(polled)).as("read whole behind the copy").contains(later);
    }

    @Test
    void onlyAListOffTheBoardThatChangedIsReadAnewNotTheBoard() {
        // Harm: an issue an agent opens in any repository without placing it on the board costs
        // a whole read of the board, minutes long, at the next poll.
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        store.refresh();
        final org.fuin.porelo.issues.api.model.IssueRef nine = tracker.memory.seed("Nine", null);
        now.set(FIRST.plusSeconds(3600));

        final Board polled = store.poll();

        assertThat(polled.unlisted())
                .as("the issue opened off the board")
                .extracting(org.fuin.porelo.planner.store.UnlistedIssue::id)
                .contains(
                        "example-project#" + nine.value().substring(nine.value().indexOf('#') + 1));
        assertThat(tracker.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads of the board: the refresh's alone, only the list was read anew")
                .hasSize(1);
    }

    @Test
    void theFirstPollAfterARestartAsksWhatChangedSinceThePicturesTokenAndNeverTheWholeBoard() {
        // Harm: every restart costs a whole read of the board, minutes long on a large project,
        // which the tracker's adapter answers by reading the whole project from GitHub again.
        final Tracker tracker = new Tracker();
        store(tracker).refresh();
        tracker.title("One, changed on the tracker while the planner was stopped");
        final TrackerStore restarted = store(tracker);
        restarted.board();

        final Board polled = restarted.poll();

        assertThat(tracker.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads of the board: the first start's alone")
                .hasSize(1);
        assertThat(tracker.counting.reads(org.fuin.porelo.issues.api.view.View.ChangedSince.class))
                .as("the restart's look at what changed since the picture")
                .isNotEmpty();
        assertThat(polled.stories().get(0).title())
                .as("the change made on the tracker while the planner was stopped")
                .isEqualTo("One, changed on the tracker while the planner was stopped");
    }

    @Test
    void aSaveRightAfterARestartOverThePictureIsWrittenWithoutAWholeRead() {
        // Harm: a save right after a restart refused as an unknown issue, since no read of this
        // process gave the issue the board shows.
        final Tracker tracker = new Tracker();
        store(tracker).refresh();
        final TrackerStore restarted = store(tracker);
        restarted.board();

        assertThat(save(restarted, "Finished").commands())
                .as("the save right after the restart")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
        assertThat(tracker.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads of the board: the first start's alone")
                .hasSize(1);
    }

    @Test
    void aSaveAfterARestartJudgedOnTheVersionTheWindowWasShownIsWritten() {
        // Harm: after a restart every save of an item unchanged since is refused as changed,
        // since the window was shown a version the tracker never gave.
        final Tracker tracker = new Tracker();
        store(tracker).refresh();
        final TrackerStore restarted = store(tracker);
        final Board shown = restarted.board();
        restarted.poll();

        assertThat(
                        save(restarted, "Finished", org.fuin.porelo.planner.store.Basis.of(shown))
                                .commands())
                .as("the save judged on the version the window was shown after the restart")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
    }

    @Test
    void aSaveWhileTheTrackerFailsAfterARestartIsRefusedWithTheTrackersFailure() {
        // Harm: a save the tracker could not take is told as an issue that does not exist, so the
        // person looks for a deleted issue instead of waiting for the tracker.
        final Tracker tracker = new Tracker();
        store(tracker).refresh();
        final TrackerStore restarted = store(tracker);
        restarted.board();
        tracker.refuse(
                new org.fuin.porelo.issues.api.Failure.Unreachable("the tracker request failed"));

        assertThatThrownBy(() -> save(restarted, "Finished"))
                .as("the save while the tracker fails")
                .isInstanceOf(StoreException.Unreachable.class)
                .isNotInstanceOf(StoreException.NoSuchIssue.class);
    }

    @Test
    void aFailedWholeReadOfABoardHeldIsNotRepeatedOnEveryPoll() {
        // Harm: while the tracker fails, each poll starts another whole read of minutes, which
        // spends the tracker's rate limit and keeps the failure going.
        heldBefore();
        final BoardCopy written = copies().read(PROJECT).orElseThrow();
        copies().write(
                        new BoardCopy(
                                written.project(),
                                written.shape(),
                                written.repositories(),
                                written.takenAt(),
                                written.board(),
                                written.items(),
                                written.cursor(),
                                written.held(),
                                written.waits(),
                                written.unlisted(),
                                null,
                                written.lists()));
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        final Board shown = store.board();
        tracker.refuse(
                new org.fuin.porelo.issues.api.Failure.Unreachable("the tracker request failed"));
        assertThatThrownBy(store::poll)
                .as("the poll whose whole read failed")
                .isInstanceOf(StoreException.Unreachable.class);
        final int asked = tracker.asked.get();

        final Board next = store.poll();

        assertThat(tracker.asked.get()).as("the tracker's reads at the next poll").isEqualTo(asked);
        assertThat(next.stories())
                .as("the board held, still shown")
                .usingRecursiveComparison()
                .isEqualTo(shown.stories());

        now.set(now.get().plusSeconds(61));
        assertThatThrownBy(store::poll)
                .as("the poll once the wait passed")
                .isInstanceOf(StoreException.Unreachable.class);
        assertThat(tracker.asked.get())
                .as("the tracker's reads once the wait passed: the whole read again")
                .isGreaterThan(asked);
    }

    @Test
    void aSaveFailingBeforeAnyWriteKeepsTheCopy() {
        // Harm: a save the tracker refused before writing anything removes the copy, so the next
        // start waits for a whole read of the project.
        heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        // A save right after a start from the copy is written on the board read whole.
        store.refresh();
        tracker.memory.failNextExecute(
                new org.fuin.porelo.issues.api.Failure.Unreachable("the tracker failed"));

        assertThat(save(store, "Finished").commands())
                .as("the failed save")
                .singleElement()
                .isNotInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
        assertThat(copies().read(PROJECT)).as("the copy after the failed save").isPresent();
    }

    @Test
    void aRefusedAccessRemovesTheCopy() {
        // Harm: a board shown at start from a copy while the tracker refuses the person's access.
        heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        store.board();
        tracker.refuse(new org.fuin.porelo.issues.api.Failure.CredentialRefused("refused"));

        final Board shown = store.board();
        assertThatThrownBy(store::poll)
                .as("the poll the tracker refuses")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThat(store.boardReadAt(shown)).as("no read time once the board is dropped").isEmpty();
        assertThat(copies().read(PROJECT)).as("the copy after the refusal").isEmpty();
    }

    @Test
    void theCopyOfABoardSavedUnderAHeldTokenHoldsNone() {
        // Harm: the person's token kept on disk with the board's copy.
        final TrackerStore store =
                store(
                        new Tracker(),
                        lockedTokens(new AtomicBoolean()),
                        () -> CONFIG,
                        Runnable::run);
        store.board();
        save(store, "Finished");
        store.poll();
        assertThat(copies().read(PROJECT).orElseThrow().toString())
                .as("the copy's text")
                .doesNotContain(TOKEN);
    }

    @Test
    void aSaveWritesTheCopyAtOnce() {
        // Harm: a save made just before the planner stops missing from the board at its start.
        heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        // A save right after a start from the copy is written on the board read whole.
        store.refresh();
        final Instant saved = FIRST.plusSeconds(60);
        now.set(saved);

        save(store, "Finished");

        final BoardCopy copy = copies().read(PROJECT).orElseThrow();
        assertThat(copy.takenAt()).as("when the copy was taken").isEqualTo(saved);
        assertThat(copy.items())
                .as("the saved item in the copy")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).state())
                .containsExactly("CLOSED");
        final Tracker later = new Tracker();
        assertThat(store(later).board().stories())
                .as("the board at the next start, from the copy")
                .extracting(org.fuin.porelo.planner.store.Story::state)
                .containsExactly("Finished");
        assertThat(later.calls()).as("the tracker's reads at the next start").isZero();
    }

    @Test
    void aSaveAnswersBeforeItsCopyIsWrittenAndTheStopWritesTheNewestBoard() {
        // Harm: every save held behind a disk write of the whole board; or a start that shows an
        // older board than the last one held, because an older copy was written after it.
        heldBefore();
        final Tracker tracker = new Tracker();
        final List<Runnable> waiting = new java.util.ArrayList<>();
        final TrackerStore store = store(tracker, waiting::add);
        // A save right after a start from the copy is written on the board read whole.
        store.refresh();
        waiting.forEach(Runnable::run);
        waiting.clear();

        save(store, "Finished");
        save(store, "Idea");
        save(store, "Finished");

        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy while both saves' copies wait to be written")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).state())
                .containsExactly("OPEN");
        assertThat(waiting).as("the copies waiting to be written").isNotEmpty();

        store.retire();

        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy after the store stopped")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).state())
                .containsExactly("CLOSED");
        waiting.forEach(Runnable::run);
        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy after the writer's late turn found nothing older to write")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).state())
                .containsExactly("CLOSED");
    }

    @Test
    void aWholeListShowingTheVersionASaveLeftReleasesItsItemFromTheCopy() {
        // Harm: an item stays held over every list after the list caught up, so a later change of
        // it by another writer is never shown.
        final TrackerStore store = store(new Tracker());
        store.refresh();
        save(store, "Finished");
        assertThat(copies().read(PROJECT).orElseThrow().held())
                .as("items held over the list after the save")
                .hasSize(1);

        store.refresh();

        assertThat(copies().read(PROJECT).orElseThrow().held())
                .as("items held over a list that shows the save")
                .isEmpty();
    }

    @Test
    void aCopysItemHeldOverTheListUnderAnotherVersionThanItShowsIsDroppedAtTheStart() {
        // Harm: an item a planner kept over the list by a version the board does not show stays
        // held, so neither a list nor a read by id judges it against the version it shows.
        heldBefore();
        final TrackedItem story =
                copies().read(PROJECT).orElseThrow().items().stream()
                        .filter(item -> item.id().equals(STORY))
                        .findFirst()
                        .orElseThrow();
        final String shown = story.version();
        assertThat(shown).as("the version the story shows").isNotNull();
        final OwnSaves saves = new OwnSaves();

        saves.load(List.of(new OverlaidItem(STORY, story, false, "kept-otherwise", List.of())));
        assertThat(saves.size()).as("items held, kept under another version").isZero();

        saves.load(List.of(new OverlaidItem(STORY, story, false, shown, List.of())));
        assertThat(saves.size()).as("items held, kept under the version shown").isOne();
    }

    @Test
    void aCopyWhoseHeldItemsAreRefusedServesNoBoardWhileTheTrackerRefusesTheRead() {
        // Harm: a copy refused for a tampered item over the list is still served once the tracker
        // refuses the whole read that should replace it, with none of its held items.
        heldBefore();
        final BoardCopy copy = copies().read(PROJECT).orElseThrow();
        final TrackedItem story =
                copy.items().stream()
                        .filter(item -> item.id().equals(STORY))
                        .findFirst()
                        .orElseThrow();
        copies().write(
                        new BoardCopy(
                                copy.project(),
                                copy.shape(),
                                copy.repositories(),
                                copy.takenAt(),
                                copy.board(),
                                copy.items(),
                                copy.cursor(),
                                // A blank version names no version an item can have.
                                List.of(new OverlaidItem(STORY, story, false, " ", List.of())),
                                copy.waits(),
                                copy.unlisted()));
        final Tracker tracker = new Tracker();
        tracker.refuse(new org.fuin.porelo.issues.api.Failure.Unreachable("unreachable"));
        final TrackerStore store = store(tracker);

        assertThatThrownBy(store::board)
                .as("the board at start, its copy refused and the tracker refusing")
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(store::board)
                .as("the board asked again while the tracker refuses")
                .isInstanceOf(StoreException.class);
    }
}
