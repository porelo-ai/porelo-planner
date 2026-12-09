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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.Revision;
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
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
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
    private static final String STORY = FORGE + "/" + OWNER + "/example-project#1";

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

    /** The tracker as the adapter's issues service answers it, with its one story. */
    private static final class Tracker {

        private final FakeIssues fake = new FakeIssues();

        Tracker() {
            fake.board(BOARD).field(FieldNames.STATUS, BoardField.Kind.SELECT, "Idea", "Finished");
            fake.board(BOARD)
                    .issue(STORY)
                    .title("One")
                    .body("A body")
                    .type(IssueMapping.STORY_TYPE)
                    .field(FieldNames.STATUS, "Idea")
                    .field(FieldNames.PRIORITY, "Medium");
        }

        /** Sets the story's title on the tracker. */
        void title(final String title) {
            fake.board(BOARD).issue(STORY).title(title);
        }

        /** How many calls the tracker received. */
        int calls() {
            return fake.calls();
        }

        /** Whether the board itself was read, beyond the lists of the issues off it. */
        boolean boardRead() {
            return fake.log().stream()
                    .anyMatch(
                            call ->
                                    call.fn() == FakeIssues.Fn.BOARD
                                            && BOARD.equals(call.target()));
        }

        /** The tracker's next calls are refused for this reason. */
        void refuse(final ForgeIssuesRefused.Reason reason) {
            for (int call = 0; call < 20; call++) {
                fake.failNext(FakeIssues.Fn.BOARD, new ForgeIssuesRefused(reason));
            }
        }
    }

    private BoardCopies copies() {
        return new BoardCopies(directory, files);
    }

    /** Marks the story written by the save that runs, as the adapter's writer marks it. */
    private static void written(final Touched touched) {
        touched.add(new Touched.Ids(Set.of(STORY), Set.of(STORY), Set.of(), Set.of()));
    }

    private TrackerStore store(
            final Tracker tracker, final BoardWriter writer, final Touched touched) {
        return store(tracker, writer, touched, Runnable::run);
    }

    private TrackerStore store(
            final Tracker tracker,
            final BoardWriter writer,
            final Touched touched,
            final java.util.concurrent.Executor copyWrites) {
        return store(tracker, origin -> TOKEN, () -> CONFIG, writer, touched, copyWrites);
    }

    private TrackerStore store(final Tracker tracker) {
        return store(tracker, BoardWriter.NONE, new Touched());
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
        return lockable(tracker, locked, again, BoardWriter.NONE, new Touched());
    }

    /** As above, with the writer of its saves and what they record as written. */
    private TrackerStore lockable(
            final Tracker tracker,
            final AtomicBoolean locked,
            final java.util.function.Supplier<ProjectConfig> again,
            final BoardWriter writer,
            final Touched touched) {
        return store(tracker, lockedTokens(locked), again, writer, touched, Runnable::run);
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

    /** The store as the adapter's opener makes it, with the tokens given. */
    private TrackerStore store(
            final Tracker tracker,
            final org.fuin.porelo.planner.store.TokenSource tokens,
            final java.util.function.Supplier<ProjectConfig> again,
            final BoardWriter writer,
            final Touched touched,
            final java.util.concurrent.Executor copyWrites) {
        return store(tracker, CONFIG, tokens, again, writer, touched, copyWrites);
    }

    /** As above, opened with the project's files as its clone here last opened them. */
    private TrackerStore store(
            final Tracker tracker,
            final ProjectConfig opened,
            final org.fuin.porelo.planner.store.TokenSource tokens,
            final java.util.function.Supplier<ProjectConfig> again,
            final BoardWriter writer,
            final Touched touched,
            final java.util.concurrent.Executor copyWrites) {
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final IssuesBoardReader reader =
                new IssuesBoardReader(
                        tracker.fake,
                        () -> new ForgeAccess(FORGE.toString(), tokens.token(FORGE)),
                        BOARD,
                        states,
                        clock);
        return new TrackerStore(
                opened,
                again,
                TrackerStore.Parts.reading(reader, states)
                        .probe(reader.probe())
                        .writer(writer)
                        .refusals(new IssuesRefusals(FORGE))
                        .copies(copies())
                        .copyWrites(copyWrites),
                tokens,
                Duration.ofSeconds(2),
                touched,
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

        assertThat(store.board()).as("the board from the copy at start").isEqualTo(before);
        final Board whileLocked = store.poll();
        assertThat(whileLocked.faults())
                .as("the poll's board while the vault is locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(whileLocked.stories()).as("the copy's stories").isEqualTo(before.stories());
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
        assertThat(tracker.boardRead()).as("the tracker read once the vault is open").isTrue();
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
        assertThat(tracker.boardRead()).as("the tracker read once the vault is open").isTrue();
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
        final IssuesBoardReader reader =
                new IssuesBoardReader(
                        tracker.fake,
                        () -> new ForgeAccess(FORGE.toString(), tokens.token(FORGE)),
                        BOARD,
                        states,
                        clock);
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(reader, states)
                                .probe(reader.probe())
                                .refusals(new IssuesRefusals(FORGE))
                                .copies(copies())
                                .copyWrites(Runnable::run)
                                .labels(
                                        new RepositoryLabels(
                                                new AdapterLabels(tracker.fake, FORGE.toString()))),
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
        assertThat(tracker.fake.calls(FakeIssues.Fn.LABELS))
                .as("the tracker asked for the labels once the vault is open")
                .isEqualTo(1);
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
                        BoardWriter.NONE,
                        new Touched(),
                        Runnable::run);
        final CallHold call = java.util.Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(FORGE))
                    .as("the call's first forge call holds the token")
                    .isEqualTo(TOKEN);
            assertThat(store.board().stories())
                    .as("the copy's stories")
                    .isEqualTo(before.stories());
            locked.set(true);

            final Board polled = store.poll();

            assertThat(polled.stories()).as("the copy's stories").isEqualTo(before.stories());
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

    @Test
    void aLockBetweenASavesWriteAndItsReadBackKeepsTheBoardAndReadsTheWrittenItemOnceOpen() {
        // Harm: a vault that locks while a save runs forgets the board and its copy, so the
        // window shows no board until the unlock and the next start waits for a whole read; or
        // the board kept does not say the vault is locked, or never shows what the save wrote.
        final Board before = heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(false);
        final Touched touched = new Touched();
        final TrackerStore store =
                lockable(
                        tracker,
                        locked,
                        () -> CONFIG,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                written(touched);
                                tracker.title("Saved");
                                locked.set(true);
                            }
                        },
                        touched);
        final Board board = store.board();

        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the save whose read-back the locked vault refused, answered as written")
                .isInstanceOf(StoreException.PartlySaved.class);

        final Board kept = store.board();
        assertThat(kept.revision())
                .as("the board held after the save")
                .isEqualTo(before.revision());
        assertThat(kept.stories()).as("its stories, as held").isEqualTo(before.stories());
        assertThat(kept.faults())
                .as("the board says the vault is locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(kept.faults())
                .as("the board names what the save wrote as not read again")
                .anyMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
        assertThat(copies().read(PROJECT)).as("the copy after the save").isPresent();
        assertThat(tracker.calls()).as("the tracker's reads while the vault is locked").isZero();

        locked.set(false);
        final Board open = store.poll();

        assertThat(tracker.boardRead())
                .as("the board, the written item on it, is read once the vault is open")
                .isTrue();
        assertThat(open.stories())
                .as("the board after the unlock shows what the save wrote")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("Saved");
        assertThat(open.faults())
                .as("the faults after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT)
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void aLockAfterASaveThatNamesNoWrittenItemKeepsTheBoardAndItsCopy() {
        // Harm: a save that tells no item it wrote, read back while the vault is locked, forgets
        // the board and its copy, though only the lock kept it from being read.
        final Board before = heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(false);
        final TrackerStore store =
                lockable(
                        tracker,
                        locked,
                        () -> CONFIG,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                locked.set(true);
                            }
                        },
                        new Touched());
        final Board board = store.board();

        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the save whose read-back the locked vault refused, answered as written")
                .isInstanceOf(StoreException.PartlySaved.class);

        final Board kept = store.board();
        assertThat(kept.revision())
                .as("the board held after the save")
                .isEqualTo(before.revision());
        assertThat(kept.stories()).as("its stories, as held").isEqualTo(before.stories());
        assertThat(kept.faults())
                .as("the board says the vault is locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(kept.faults())
                .as("the board says a save may stand that it does not show")
                .anyMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
        assertThat(copies().read(PROJECT)).as("the copy after the save").isPresent();

        locked.set(false);

        assertThat(store.poll().faults())
                .as("the first poll after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT)
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    /**
     * A writer whose first save writes the story's title on the tracker, naming no item it wrote,
     * while the vault locks; every save tells the title of the story on the board it is given.
     */
    private BoardWriter lockingAtItsFirstSave(
            final Tracker tracker, final AtomicBoolean locked, final List<String> savedOn) {
        return new BoardWriter() {
            @Override
            public void save(final Snapshot current, final Revision revision, final Writes writes) {
                savedOn.add(current.board().stories().getFirst().title());
                if (savedOn.size() == 1) {
                    tracker.title("Saved");
                    locked.set(true);
                }
            }
        };
    }

    @Test
    void aSaveSentRightAfterTheUnlockIsWrittenOnABoardReadWhole() {
        // Harm: a save whose read-back the locked vault refused stands on the tracker, the board
        // kept does not show it, and the same save sent again right after the unlock, before any
        // poll, is taken for unwritten on that board and written a second time.
        heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(false);
        final List<String> savedOn = new ArrayList<>();
        final TrackerStore store =
                lockable(
                        tracker,
                        locked,
                        () -> CONFIG,
                        lockingAtItsFirstSave(tracker, locked, savedOn),
                        new Touched());
        final Board board = store.board();
        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the save whose read-back the locked vault refused")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(tracker.calls()).as("the tracker's reads while the vault is locked").isZero();

        locked.set(false);
        store.save(board.revision(), new Writes(Map.of(), Map.of()));

        assertThat(savedOn)
                .as("the story's title on the board each save was written on")
                .containsExactly("One", "Saved");
    }

    @Test
    void aSaveSentRightAfterTheUnlockIsJudgedOnABoardReadWhole() {
        // Harm: a held save sent again right after the unlock, before any poll, is judged on the
        // board kept, which does not show what its first try wrote, and so is written twice.
        heldBefore();
        final Tracker tracker = new Tracker();
        final AtomicBoolean locked = new AtomicBoolean(false);
        final TrackerStore store =
                lockable(
                        tracker,
                        locked,
                        () -> CONFIG,
                        lockingAtItsFirstSave(tracker, locked, new ArrayList<>()),
                        new Touched());
        final Board board = store.board();
        final String story = board.stories().getFirst().id();
        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the save whose read-back the locked vault refused")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(store.board().stories())
                .as("the board kept while the vault is locked")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("One");

        locked.set(false);
        final int before = tracker.calls();
        store.judge(
                new org.fuin.porelo.planner.store.CommandGroup(
                        "g1",
                        List.of(
                                new org.fuin.porelo.planner.store.Command.Write(
                                        "g1/0",
                                        story,
                                        new Writes(Map.of(), Map.of(story, "Finished")),
                                        org.fuin.porelo.planner.store.Basis.none(),
                                        org.fuin.porelo.planner.store.Recheck.none()))));

        assertThat(tracker.calls())
                .as("the board is read whole before the judgment")
                .isGreaterThan(before);
        assertThat(tracker.boardRead()).as("the board itself read").isTrue();
        assertThat(store.board().stories())
                .as("the board judged on shows what the first try wrote")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("Saved");
        assertThat(store.board().faults())
                .as("the faults once the board was read whole")
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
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

        assertThat(board).as("the board from the copy").isEqualTo(before);
        assertThat(tracker.calls()).as("the tracker's reads at start").isZero();
    }

    @Test
    void theBoardsReadTimeIsTheCopysAtAStartFromItAndMovesWithTheNextRead() {
        // Harm: "Last read" shows a time at which the tracker was not read: the start's,
        // for a board taken from a copy made long before.
        heldBefore();
        final Tracker tracker = new Tracker();
        tracker.title("One, changed on the tracker");
        final Instant later = FIRST.plusSeconds(3600);
        final TrackerStore store = store(tracker);
        now.set(later);

        final Board fromCopy = store.board();
        assertThat(store.boardReadAt(fromCopy)).as("from the copy").contains(FIRST);

        ticking.set(true);
        final Board read = store.poll();
        ticking.set(false);
        final Instant ended = now.get();
        assertThat(store.boardReadAt(read))
                .as("after the look and the whole read: when that read began, not when it ended")
                .hasValueSatisfying(at -> assertThat(at).isAfterOrEqualTo(later).isBefore(ended));
        assertThat(store.boardReadAt(fromCopy))
                .as("for the board held before, which the time no longer describes")
                .isEmpty();
    }

    @Test
    void theFirstPollAfterAStartFromACopyOfTheSameShapeOnlyLooksAtTheTracker() {
        // Harm: every start reads a board of thousands of items whole, for minutes, though the
        // copy holds the tracker's token of the read it was made from and nothing changed since.
        heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        now.set(FIRST.plusSeconds(3600));
        final Board fromCopy = store.board();

        final Board polled = store.poll();

        assertThat(polled).as("the board after the look").isEqualTo(fromCopy);
        assertThat(store.boardReadAt(polled))
                .as("the time of the copy's read: the look read nothing whole")
                .contains(FIRST);
    }

    @Test
    void aCommitThatChangesNothingOfTheBoardKeepsTheCopyAndItsLook() {
        // Harm: every commit to the project's repository, a story's text among them, drops the
        // copy, and the next start waits minutes for a whole read.
        heldBefore();
        final Tracker tracker = new Tracker();
        final ProjectConfig moved =
                new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.project(),
                        "beef001",
                        CONFIG.workflow(),
                        CONFIG.work(),
                        CONFIG.repositories(),
                        Map.of(),
                        Map.of());
        final TrackerStore store =
                store(
                        tracker,
                        origin -> TOKEN,
                        () -> moved,
                        BoardWriter.NONE,
                        new Touched(),
                        Runnable::run);
        now.set(FIRST.plusSeconds(3600));
        final Board fromCopy = store.board();

        final Board polled = store.poll();

        assertThat(tracker.calls() > 0).as("the tracker looked at").isTrue();
        assertThat(polled).as("the board after the look").isEqualTo(fromCopy);
        assertThat(store.boardReadAt(polled))
                .as("the copy's read time: no whole read for a commit of the same shape")
                .contains(FIRST);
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
                store(
                        tracker,
                        changed,
                        origin -> TOKEN,
                        () -> changed,
                        BoardWriter.NONE,
                        new Touched(),
                        Runnable::run);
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
        tracker.fake.repositoryIssue(FORGE + "/" + OWNER + "/example-project#9").title("Nine");
        now.set(FIRST.plusSeconds(3600));

        final Board polled = store.poll();

        assertThat(polled.unlisted())
                .as("the issue opened off the board")
                .extracting(org.fuin.porelo.planner.store.UnlistedIssue::id)
                .contains("example-project#9");
        assertThat(store.boardReadAt(polled))
                .as("the board's read time: only the list was read anew")
                .contains(FIRST);
    }

    @Test
    void theFirstPollAfterAStartFromTheCopyReadsTheTrackerWhole() {
        // Harm: a change made on the tracker while the planner was stopped never shown.
        heldBefore();
        final Tracker tracker = new Tracker();
        tracker.title("One, changed on the tracker");
        final TrackerStore store = store(tracker);
        store.board();

        final Board polled = store.poll();

        assertThat(tracker.fake.log())
                .as("the first poll's reads of the board, the board's own read among them")
                .anyMatch(call -> BOARD.equals(call.target()));
        assertThat(polled.stories().get(0).title())
                .as("the change made on the tracker")
                .isEqualTo("One, changed on the tracker");
    }

    @Test
    void aSaveFailingBeforeAnyWriteKeepsTheCopy() {
        // Harm: a save the tracker refused before writing anything removes the copy, so the next
        // start waits for a whole read of the project. A save that failed halfway reads again what
        // it touched, or forgets the board and its copy where that read fails.
        heldBefore();
        final TrackerStore store =
                store(
                        new Tracker(),
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                throw new IllegalStateException("the tracker failed halfway");
                            }
                        },
                        new Touched());
        final Board board = store.board();

        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the failed save")
                .isInstanceOf(StoreException.class);
        assertThat(copies().read(PROJECT)).as("the copy after the failed save").isPresent();
    }

    @Test
    void aRefusedAccessRemovesTheCopy() {
        // Harm: a board shown at start from a copy while the tracker refuses the person's access.
        heldBefore();
        final Tracker tracker = new Tracker();
        final TrackerStore store = store(tracker);
        store.board();
        tracker.refuse(ForgeIssuesRefused.Reason.CREDENTIAL_REFUSED);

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
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final org.fuin.porelo.planner.store.Revision revision,
                                    final org.fuin.porelo.planner.store.Writes ignored) {}
                        },
                        new Touched(),
                        Runnable::run);
        final Board shown = store.board();
        store.save(
                shown.revision(),
                new org.fuin.porelo.planner.store.Writes(java.util.Map.of(), java.util.Map.of()));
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
        final Touched touched = new Touched();
        final TrackerStore store =
                store(
                        tracker,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                written(touched);
                                tracker.title("Saved");
                            }
                        },
                        touched);
        final Board board = store.board();
        final Instant saved = FIRST.plusSeconds(60);
        now.set(saved);

        store.save(board.revision(), new Writes(Map.of(), Map.of()));

        final BoardCopy copy = copies().read(PROJECT).orElseThrow();
        assertThat(copy.takenAt()).as("when the copy was taken").isEqualTo(saved);
        assertThat(copy.items())
                .as("the saved item in the copy")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved");
        final Tracker later = new Tracker();
        assertThat(store(later).board().stories())
                .as("the board at the next start, from the copy")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("Saved");
        assertThat(later.calls()).as("the tracker's reads at the next start").isZero();
    }

    @Test
    void aSaveAnswersBeforeItsCopyIsWrittenAndTheStopWritesTheNewestBoard() {
        // Harm: every save held behind a disk write of the whole board; or a start that shows an
        // older board than the last one held, because an older copy was written after it.
        heldBefore();
        final Tracker tracker = new Tracker();
        final Touched touched = new Touched();
        final List<Runnable> waiting = new java.util.ArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<String> title =
                new java.util.concurrent.atomic.AtomicReference<>("Saved once");
        final TrackerStore store =
                store(
                        tracker,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                written(touched);
                                tracker.title(title.get());
                            }
                        },
                        touched,
                        waiting::add);
        waiting.forEach(Runnable::run);
        waiting.clear();
        final Board board = store.board();

        final Board once = store.save(board.revision(), new Writes(Map.of(), Map.of()));
        title.set("Saved twice");
        store.save(once.revision(), new Writes(Map.of(), Map.of()));

        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy while both saves' copies wait to be written")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .doesNotContain("Saved once", "Saved twice");

        store.retire();

        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy after the store stopped")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved twice");
        waiting.forEach(Runnable::run);
        assertThat(copies().read(PROJECT).orElseThrow().items())
                .as("the copy after the writer's late turn found nothing older to write")
                .filteredOn(item -> item.id().equals(STORY))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved twice");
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
        tracker.refuse(ForgeIssuesRefused.Reason.UNREACHABLE);
        final TrackerStore store = store(tracker);

        assertThatThrownBy(store::board)
                .as("the board at start, its copy refused and the tracker refusing")
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(store::board)
                .as("the board asked again while the tracker refuses")
                .isInstanceOf(StoreException.class);
    }
}
