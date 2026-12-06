package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GraphQlCost;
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
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.cache.OverlaidItem;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.fuin.porelo.planner.store.cache.TrackerBoard;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrackerStoreCopyTest {

    private static final String TOKEN = "invented-token-copy-0123456789";

    private static final String OWNER = "example-org";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef(OWNER, 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    private static final BoardCopy.Project PROJECT = new BoardCopy.Project("github.com", OWNER, 7);

    private static final GraphQlCost COST = new GraphQlCost(1, 4999, Instant.EPOCH);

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

    /** GitHub's project as the fake answers it, and every read sent to it. */
    private static final class GitHub implements ProjectQueries {

        private final List<String> calls = new ArrayList<>();

        private String title = "One";

        private @Nullable RuntimeException failure;

        /** Runs as GitHub answers the project's items, as time passes during a whole read. */
        private Runnable onItems = () -> {};

        @Override
        public GitHubGraphQl.ProjectFields projectFields(
                final String token, final String owner, final int number, final String after) {
            answer("projectFields");
            return new GitHubGraphQl.ProjectFields(
                    "PVT_7",
                    "Plan",
                    Instant.EPOCH,
                    List.of(
                            new GitHubGraphQl.ProjectField(
                                    "F_status",
                                    FieldNames.STATUS,
                                    "SINGLE_SELECT",
                                    List.of(
                                            new GitHubGraphQl.FieldOption(
                                                    "O_idea", "Idea", "GRAY", ""),
                                            new GitHubGraphQl.FieldOption(
                                                    "O_finished", "Finished", "GRAY", "")),
                                    1L)),
                    new GitHubGraphQl.PageInfo(false, null),
                    COST);
        }

        @Override
        public GitHubGraphQl.ProjectItems projectItems(
                final String token, final String owner, final int number, final String after) {
            answer("projectItems");
            onItems.run();
            return new GitHubGraphQl.ProjectItems(
                    List.of(
                            item(),
                            new GitHubGraphQl.ProjectItem(
                                    "PVTI_draft",
                                    false,
                                    null,
                                    List.of(),
                                    new GitHubGraphQl.PageInfo(false, null),
                                    0)),
                    new GitHubGraphQl.PageInfo(false, null),
                    COST,
                    2);
        }

        @Override
        public GitHubGraphQl.IssueBoard issueBoard(
                final String token, final List<String> issueIds, final String projectId) {
            answer("issueBoard of " + issueIds);
            final GitHubGraphQl.ProjectItem item = item();
            return new GitHubGraphQl.IssueBoard(
                    List.of(
                            new GitHubGraphQl.IssueOnBoard(
                                    item.issue(),
                                    item.id(),
                                    item.values(),
                                    new GitHubGraphQl.PageInfo(false, null),
                                    item.valueCount(),
                                    false)),
                    COST);
        }

        /** The project's one item, a story. */
        private GitHubGraphQl.ProjectItem item() {
            final GitHubGraphQl.IssueRefs none =
                    new GitHubGraphQl.IssueRefs(
                            List.of(), new GitHubGraphQl.PageInfo(false, null), 0);
            return new GitHubGraphQl.ProjectItem(
                    "PVTI_1",
                    false,
                    new GitHubGraphQl.BoardIssue(
                            "I_1",
                            11L,
                            1,
                            title,
                            "A body",
                            "OPEN",
                            null,
                            Instant.parse("2026-11-20T10:00:00Z"),
                            OWNER + "/example-project",
                            List.of(),
                            null,
                            none,
                            none,
                            new GitHubGraphQl.PageInfo(false, null),
                            IssueMapping.STORY_TYPE,
                            null,
                            List.of(new GitHubGraphQl.IssueFieldOption("Priority", "Medium")),
                            0,
                            List.of(),
                            null,
                            "NONE"),
                    List.of(
                            new GitHubGraphQl.ItemValue(
                                    "F_status", "O_idea", "Idea", null, null, null)),
                    new GitHubGraphQl.PageInfo(false, null),
                    0);
        }

        private void answer(final String call) {
            calls.add(call);
            final RuntimeException refused = failure;
            if (refused != null) {
                throw refused;
            }
        }
    }

    private BoardCopies copies() {
        return new BoardCopies(directory, files);
    }

    private TrackerStore store(
            final GitHub github, final BoardWriter writer, final AccessRefusals refusals) {
        return store(github, writer, refusals, TrackerChanges.NONE);
    }

    private TrackerStore store(
            final GitHub github,
            final BoardWriter writer,
            final AccessRefusals refusals,
            final TrackerChanges changes) {
        return store(github, writer, refusals, changes, new Touched());
    }

    private TrackerStore store(
            final GitHub github,
            final BoardWriter writer,
            final AccessRefusals refusals,
            final TrackerChanges changes,
            final Touched touched) {
        return store(github, writer, refusals, changes, touched, Runnable::run);
    }

    private TrackerStore store(
            final GitHub github,
            final BoardWriter writer,
            final AccessRefusals refusals,
            final TrackerChanges changes,
            final Touched touched,
            final java.util.concurrent.Executor copyWrites) {
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final ItemsBoardReader reader =
                new ItemsBoardReader(
                        github,
                        origin -> TOKEN,
                        refusals,
                        states,
                        now::get,
                        ItemsBoardReader.DEADLINE,
                        length -> {});
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reader, states)
                        .writer(writer)
                        .refusals(refusals)
                        .copies(copies())
                        .changes(changes)
                        .copyWrites(copyWrites),
                origin -> TOKEN,
                Duration.ofSeconds(2),
                touched,
                Runnable::run);
    }

    private TrackerStore store(final GitHub github) {
        return store(github, BoardWriter.NONE, AccessRefusals.DEFAULT);
    }

    /** A store whose token source answers as Porelo does for a shut vault while [locked] holds. */
    private TrackerStore lockable(
            final GitHub github, final java.util.concurrent.atomic.AtomicBoolean locked) {
        return lockable(github, locked, () -> CONFIG);
    }

    /** As above, with the project's files read again as [again] reads them. */
    private TrackerStore lockable(
            final GitHub github,
            final java.util.concurrent.atomic.AtomicBoolean locked,
            final java.util.function.Supplier<ProjectConfig> again) {
        return lockable(github, locked, again, BoardWriter.NONE, new Touched());
    }

    /** As above, with the writer of its saves and what they record as written. */
    private TrackerStore lockable(
            final GitHub github,
            final java.util.concurrent.atomic.AtomicBoolean locked,
            final java.util.function.Supplier<ProjectConfig> again,
            final BoardWriter writer,
            final Touched touched) {
        return lockable(github, lockedTokens(locked), again, writer, touched);
    }

    /** Porelo's tokens as the planner holds them for a call, refused while the vault is locked. */
    private static org.fuin.porelo.planner.store.TokenSource lockedTokens(
            final java.util.concurrent.atomic.AtomicBoolean locked) {
        return new TokenHold(
                origin -> {
                    if (locked.get()) {
                        throw new StoreException.VaultLocked("https://github.com");
                    }
                    return TOKEN;
                },
                Duration.ofSeconds(30));
    }

    /** As above, with the tokens given. */
    private TrackerStore lockable(
            final GitHub github,
            final org.fuin.porelo.planner.store.TokenSource tokens,
            final java.util.function.Supplier<ProjectConfig> again,
            final BoardWriter writer,
            final Touched touched) {
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final ItemsBoardReader reader =
                new ItemsBoardReader(
                        github,
                        tokens,
                        AccessRefusals.DEFAULT,
                        states,
                        now::get,
                        ItemsBoardReader.DEADLINE,
                        length -> {});
        return new TrackerStore(
                CONFIG,
                again,
                TrackerStore.Parts.reading(reader, states)
                        .writer(writer)
                        .refusals(AccessRefusals.DEFAULT)
                        .copies(copies())
                        .changes(TrackerChanges.NONE)
                        .copyWrites(Runnable::run),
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
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final TrackerStore store = lockable(github, locked);

        assertThat(store.board()).as("the board from the copy at start").isEqualTo(before);
        final Board whileLocked = store.poll();
        assertThat(whileLocked.faults())
                .as("the poll's board while the vault is locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(whileLocked.stories()).as("the copy's stories").isEqualTo(before.stories());
        assertThat(store.board().faults())
                .as("a read between polls says it too")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(copies().read(PROJECT, CONFIG.commit()))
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
        assertThat(github.calls).as("GitHub read once the vault is open").isNotEmpty();
    }

    @Test
    void aLockedVaultThatGitTellsAsARefusedLoginServesTheCopyAtTheFirstReadAndAReload() {
        // Harm: a window that, after a boot with the vault locked, is told a login problem and
        // shown no board, though its copy is on disk; or a reload that loses the board.
        final Board before = heldBefore();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final TrackerStore store =
                lockable(
                        new GitHub(),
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
        assertThat(first.faults())
                .as("the first read's board")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(store.refresh().faults())
                .as("a reload while locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(store.poll().faults())
                .as("a poll while locked")
                .contains(StoreException.VaultLocked.FAULT);
        assertThat(copies().read(PROJECT, CONFIG.commit())).as("the copy kept").isPresent();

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
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final org.fuin.porelo.planner.store.TokenSource tokens = lockedTokens(locked);
        final TrackerStore store =
                lockable(
                        new GitHub(),
                        tokens,
                        () -> {
                            if (locked.get()) {
                                // Git runs Porelo's helper itself and is refused the login.
                                throw new StoreException.CredentialRefused("store");
                            }
                            return CONFIG;
                        },
                        BoardWriter.NONE,
                        new Touched());
        final CallHold call = java.util.Objects.requireNonNull(CallHold.open());
        try {
            assertThat(tokens.token(URI.create("https://github.com")))
                    .as("the call's first forge call holds the token")
                    .isEqualTo(TOKEN);
            locked.set(true);

            final Board first = store.board();

            assertThat(first.stories()).as("the copy's stories").isEqualTo(before.stories());
            assertThat(first.faults())
                    .as("the read within the same call")
                    .contains(StoreException.VaultLocked.FAULT);
        } finally {
            call.close();
        }
    }

    @Test
    void aLockedVaultWithNoBoardHeldOrCopiedIsRefusedAsLocked() {
        final TrackerStore store =
                lockable(new GitHub(), new java.util.concurrent.atomic.AtomicBoolean(true));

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
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Touched touched = new Touched();
        final ProjectWrites recorded =
                touched.recording(
                        (ProjectWrites)
                                java.lang.reflect.Proxy.newProxyInstance(
                                        ProjectWrites.class.getClassLoader(),
                                        new Class<?>[] {ProjectWrites.class},
                                        (proxy, method, args) -> null));
        final TrackerStore store =
                lockable(
                        github,
                        locked,
                        () -> CONFIG,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                recorded.updateIssue(
                                        TOKEN, OWNER, "example-project", 1, "Saved", null, null);
                                github.title = "Saved";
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
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy after the save")
                .isPresent();
        assertThat(github.calls).as("GitHub's reads while the vault is locked").isEmpty();

        locked.set(false);
        final Board open = store.poll();

        assertThat(github.calls)
                .as("the written item is read by id once the vault is open")
                .contains("issueBoard of [I_1]");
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
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final TrackerStore store =
                lockable(
                        github,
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
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy after the save")
                .isPresent();

        locked.set(false);

        assertThat(store.poll().faults())
                .as("the first poll after the unlock")
                .doesNotContain(StoreException.VaultLocked.FAULT)
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    /**
     * A writer whose first save writes the story's title on GitHub, naming no item it wrote, while
     * the vault locks; every save tells the title of the story on the board it is given.
     */
    private BoardWriter lockingAtItsFirstSave(
            final GitHub github,
            final java.util.concurrent.atomic.AtomicBoolean locked,
            final List<String> savedOn) {
        return new BoardWriter() {
            @Override
            public void save(final Snapshot current, final Revision revision, final Writes writes) {
                savedOn.add(current.board().stories().getFirst().title());
                if (savedOn.size() == 1) {
                    github.title = "Saved";
                    locked.set(true);
                }
            }
        };
    }

    @Test
    void aSaveSentRightAfterTheUnlockIsWrittenOnABoardReadWhole() {
        // Harm: a save whose read-back the locked vault refused stands on GitHub, the board kept
        // does not show it, and the same save sent again right after the unlock, before any poll,
        // is taken for unwritten on that board and written a second time.
        heldBefore();
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final List<String> savedOn = new ArrayList<>();
        final TrackerStore store =
                lockable(
                        github,
                        locked,
                        () -> CONFIG,
                        lockingAtItsFirstSave(github, locked, savedOn),
                        new Touched());
        final Board board = store.board();
        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the save whose read-back the locked vault refused")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(github.calls).as("GitHub's reads while the vault is locked").isEmpty();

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
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean locked =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final TrackerStore store =
                lockable(
                        github,
                        locked,
                        () -> CONFIG,
                        lockingAtItsFirstSave(github, locked, new ArrayList<>()),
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

        assertThat(github.calls)
                .as("the board is read whole before the judgment")
                .contains("projectItems");
        assertThat(store.board().stories())
                .as("the board judged on shows what the first try wrote")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("Saved");
        assertThat(store.board().faults())
                .as("the faults once the board was read whole")
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    /** A copy written by a store that read the board from GitHub before. */
    private Board heldBefore() {
        final Board board = store(new GitHub()).refresh();
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy written after the whole read")
                .isPresent();
        return board;
    }

    @Test
    void aStartWithACopyAnswersTheBoardWithoutAGraphQlRead() {
        // Harm: a start that waits minutes for a whole read while the board is on disk.
        final Board before = heldBefore();
        final GitHub github = new GitHub();
        final TrackerStore store = store(github);

        final Board board = store.board();

        assertThat(board).as("the board from the copy").isEqualTo(before);
        assertThat(github.calls).as("GitHub's reads at start").isEmpty();
    }

    @Test
    void theBoardsReadTimeIsTheCopysAtAStartFromItAndMovesWithTheNextRead() {
        // Harm: "Last read on GitHub" shows a time at which GitHub was not read: the start's,
        // for a board taken from a copy made long before.
        heldBefore();
        final GitHub github = new GitHub();
        github.title = "One, changed on GitHub";
        final Instant later = FIRST.plusSeconds(3600);
        github.onItems = () -> now.set(later.plusSeconds(30));
        final TrackerStore store = store(github);
        now.set(later);

        final Board fromCopy = store.board();
        assertThat(store.boardReadAt(fromCopy)).as("from the copy").contains(FIRST);

        final Board read = store.poll();
        assertThat(store.boardReadAt(read))
                .as("after GitHub was read whole: when that read began, not when it ended")
                .contains(later);
        assertThat(store.boardReadAt(fromCopy))
                .as("for the board held before, which the time no longer describes")
                .isEmpty();
    }

    @Test
    void aReadOfSomeItemsLeavesTheTimeOfTheLastWholeRead() {
        // Harm: a look that read one item makes every other item, unread since the copy was
        // taken, look read now, so the person trusts a value hours old.
        heldBefore();
        final GitHub github = new GitHub();
        github.title = "One, changed on GitHub";
        final TrackerStore store =
                store(
                        github,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) ->
                                Optional.of(
                                        new TrackerChanges.Changed(
                                                Set.of("PVTI_1"), Set.of(), Set.of(), LOOKED)));
        store.board();
        now.set(FIRST.plusSeconds(3600));

        final Board polled = store.poll();

        assertThat(github.calls).as("one item read by id").containsExactly("issueBoard of [I_1]");
        assertThat(store.boardReadAt(polled)).as("the copy's time still").contains(FIRST);
    }

    @Test
    void theFirstPollAfterAStartFromTheCopyReadsGitHubWhole() {
        // Harm: a change made on GitHub while the planner was stopped never shown.
        heldBefore();
        final GitHub github = new GitHub();
        github.title = "One, changed on GitHub";
        final TrackerStore store = store(github);
        store.board();

        final Board polled = store.poll();

        assertThat(github.calls)
                .as("the first poll's reads")
                .containsExactly("projectFields", "projectItems");
        assertThat(polled.stories().get(0).title())
                .as("the change made on GitHub")
                .isEqualTo("One, changed on GitHub");
    }

    @Test
    void aSaveFailingBeforeAnyWriteKeepsTheCopy() {
        // Harm: a save GitHub refused before writing anything removes the copy, so the next start
        // waits for a whole read of the project. A save that failed halfway reads again what it
        // touched, or forgets the board and its copy where that read fails.
        heldBefore();
        final TrackerStore store =
                store(
                        new GitHub(),
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                throw new IllegalStateException("GitHub failed halfway");
                            }
                        },
                        AccessRefusals.DEFAULT);
        final Board board = store.board();

        assertThatThrownBy(() -> store.save(board.revision(), new Writes(Map.of(), Map.of())))
                .as("the failed save")
                .isInstanceOf(StoreException.class);
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy after the failed save")
                .isPresent();
    }

    @Test
    void aRefusedAccessRemovesTheCopy() {
        // Harm: a board shown at start from a copy while GitHub refuses the person's access.
        heldBefore();
        final GitHub github = new GitHub();
        final TrackerStore store =
                store(
                        github,
                        BoardWriter.NONE,
                        (repository, failure, token) ->
                                new StoreException.NoForgeAccess("https://github.com", null));
        store.board();
        github.failure = new IllegalStateException("401 Bad credentials");

        final Board shown = store.board();
        assertThatThrownBy(store::poll)
                .as("the poll GitHub refuses")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThat(store.boardReadAt(shown)).as("no read time once the board is dropped").isEmpty();
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy after the refusal")
                .isEmpty();
    }

    @Test
    void theCopyOfABoardSavedUnderAHeldTokenHoldsNone() {
        // Harm: the person's token kept on disk with the board's copy.
        final TrackerStore store =
                lockable(
                        new GitHub(),
                        lockedTokens(new java.util.concurrent.atomic.AtomicBoolean()),
                        () -> CONFIG,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final org.fuin.porelo.planner.store.Revision revision,
                                    final org.fuin.porelo.planner.store.Writes ignored) {}
                        },
                        new Touched());
        final Board shown = store.board();
        store.save(
                shown.revision(),
                new org.fuin.porelo.planner.store.Writes(java.util.Map.of(), java.util.Map.of()));
        store.poll();
        assertThat(copies().read(PROJECT, CONFIG.commit()).orElseThrow().toString())
                .as("the copy's text")
                .doesNotContain(TOKEN);
    }

    @Test
    void aSaveWritesTheCopyAtOnce() {
        // Harm: a save made just before the planner stops missing from the board at its start.
        heldBefore();
        final GitHub github = new GitHub();
        final Touched touched = new Touched();
        final ProjectWrites recorded =
                touched.recording(
                        (ProjectWrites)
                                java.lang.reflect.Proxy.newProxyInstance(
                                        ProjectWrites.class.getClassLoader(),
                                        new Class<?>[] {ProjectWrites.class},
                                        (proxy, method, args) -> null));
        final TrackerStore store =
                store(
                        github,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                recorded.updateIssue(
                                        TOKEN, OWNER, "example-project", 1, "Saved", null, null);
                                github.title = "Saved";
                            }
                        },
                        AccessRefusals.DEFAULT,
                        TrackerChanges.NONE,
                        touched);
        final Board board = store.board();
        final Instant saved = FIRST.plusSeconds(60);
        now.set(saved);

        store.save(board.revision(), new Writes(Map.of(), Map.of()));

        final BoardCopy copy = copies().read(PROJECT, CONFIG.commit()).orElseThrow();
        assertThat(copy.takenAt()).as("when the copy was taken").isEqualTo(saved);
        assertThat(copy.items())
                .as("the saved item in the copy")
                .filteredOn(item -> item.id().equals("PVTI_1"))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved");
        final GitHub later = new GitHub();
        assertThat(store(later).board().stories())
                .as("the board at the next start, from the copy")
                .extracting(org.fuin.porelo.planner.store.Story::title)
                .containsExactly("Saved");
        assertThat(later.calls).as("GitHub's reads at the next start").isEmpty();
    }

    @Test
    void aSaveAnswersBeforeItsCopyIsWrittenAndTheStopWritesTheNewestBoard() {
        // Harm: every save held behind a disk write of the whole board; or a start that shows an
        // older board than the last one held, because an older copy was written after it.
        heldBefore();
        final GitHub github = new GitHub();
        final Touched touched = new Touched();
        final ProjectWrites recorded =
                touched.recording(
                        (ProjectWrites)
                                java.lang.reflect.Proxy.newProxyInstance(
                                        ProjectWrites.class.getClassLoader(),
                                        new Class<?>[] {ProjectWrites.class},
                                        (proxy, method, args) -> null));
        final List<Runnable> waiting = new java.util.ArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<String> title =
                new java.util.concurrent.atomic.AtomicReference<>("Saved once");
        final TrackerStore store =
                store(
                        github,
                        new BoardWriter() {
                            @Override
                            public void save(
                                    final Snapshot current,
                                    final Revision revision,
                                    final Writes writes) {
                                recorded.updateIssue(
                                        TOKEN,
                                        OWNER,
                                        "example-project",
                                        1,
                                        title.get(),
                                        null,
                                        null);
                                github.title = title.get();
                            }
                        },
                        AccessRefusals.DEFAULT,
                        TrackerChanges.NONE,
                        touched,
                        waiting::add);
        waiting.forEach(Runnable::run);
        waiting.clear();
        final Board board = store.board();

        final Board once = store.save(board.revision(), new Writes(Map.of(), Map.of()));
        title.set("Saved twice");
        store.save(once.revision(), new Writes(Map.of(), Map.of()));

        assertThat(copies().read(PROJECT, CONFIG.commit()).orElseThrow().items())
                .as("the copy while both saves' copies wait to be written")
                .filteredOn(item -> item.id().equals("PVTI_1"))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .doesNotContain("Saved once", "Saved twice");

        store.retire();

        assertThat(copies().read(PROJECT, CONFIG.commit()).orElseThrow().items())
                .as("the copy after the store stopped")
                .filteredOn(item -> item.id().equals("PVTI_1"))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved twice");
        waiting.forEach(Runnable::run);
        assertThat(copies().read(PROJECT, CONFIG.commit()).orElseThrow().items())
                .as("the copy after the writer's late turn found nothing older to write")
                .filteredOn(item -> item.id().equals("PVTI_1"))
                .extracting(item -> java.util.Objects.requireNonNull(item.issue()).title())
                .containsExactly("Saved twice");
    }

    private static final ChangeCursor LOOKED =
            new ChangeCursor(
                    Instant.parse("2026-11-21T10:30:00Z"),
                    List.of(new ChangeCursor.Page(null, "W/\"page-1\"", false, List.of("PVTI_1"))));

    @Test
    void aPollAfterAStartFromTheCopyReadsAgainOnlyWhatTheTrackerSaysChanged() {
        // Harm: a start from the copy that still reads the whole project at its first poll, or
        // folds a change in without keeping where the look stood.
        heldBefore();
        final GitHub github = new GitHub();
        github.title = "One, changed on GitHub";
        final List<ChangeCursor> asked = new ArrayList<>();
        final TrackerStore store =
                store(
                        github,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) -> {
                            asked.add(cursor);
                            assertThat(known).as("the items the copy holds").containsKey("PVTI_1");
                            return Optional.of(
                                    new TrackerChanges.Changed(
                                            Set.of("PVTI_1"), Set.of(), Set.of(), LOOKED));
                        });
        store.board();

        final Board polled = store.poll();

        assertThat(asked)
                .as("the cursors the look was asked from")
                .containsExactly(ChangeCursor.NONE);
        assertThat(github.calls)
                .as("GitHub's reads at the first poll")
                .containsExactly("issueBoard of [I_1]");
        assertThat(polled.stories().get(0).title())
                .as("the change folded in")
                .isEqualTo("One, changed on GitHub");
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy after the fold")
                .map(BoardCopy::cursor)
                .contains(LOOKED);
    }

    @Test
    void aGoneItemIsDroppedAndANewOneReadsTheBoardWhole() {
        // Harm: an item removed on GitHub still shown, or a new one never shown.
        heldBefore();
        final GitHub github = new GitHub();
        final TrackerStore gone =
                store(
                        github,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) ->
                                Optional.of(
                                        new TrackerChanges.Changed(
                                                Set.of(), Set.of(), Set.of("PVTI_draft"), LOOKED)));
        gone.board();
        gone.poll();

        assertThat(github.calls).as("GitHub's reads for a gone item").isEmpty();
        assertThat(copies().read(PROJECT, CONFIG.commit()))
                .as("the copy's items after the fold")
                .map(copy -> copy.items().stream().map(TrackedItem::id).toList())
                .contains(List.of("PVTI_1"));

        heldBefore();
        final GitHub again = new GitHub();
        final TrackerStore added =
                store(
                        again,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) ->
                                Optional.of(
                                        new TrackerChanges.Changed(
                                                Set.of(), Set.of("PVTI_2"), Set.of(), LOOKED)));
        added.board();
        added.poll();

        assertThat(again.calls)
                .as("the reads for an item the copy lacks")
                .containsExactly("projectFields", "projectItems");
    }

    /** A copy whose board carries the fault a read of the other repositories' lists cut short. */
    private void heldWithListsCutShort(final boolean cut) {
        heldBefore();
        final BoardCopy copy = copies().read(PROJECT, CONFIG.commit()).orElseThrow();
        final TrackerBoard board = copy.board();
        final List<String> faults = new ArrayList<>(board.faults());
        if (cut) {
            faults.add(
                    RepositoryIssues.CUT_SHORT
                            + " within 20 s; the list last read is shown for example-project");
        }
        copies().write(
                        new BoardCopy(
                                copy.project(),
                                copy.filesCommit(),
                                copy.repositories(),
                                copy.takenAt(),
                                new TrackerBoard(
                                        board.id(),
                                        board.fieldIds(),
                                        board.fieldNames(),
                                        board.optionIds(),
                                        faults,
                                        board.restFieldIds(),
                                        board.priorities()),
                                copy.items(),
                                copy.cursor(),
                                copy.held(),
                                copy.waits(),
                                copy.unlisted()));
    }

    @Test
    void aCopyHoldingListsCutShortReadsTheBoardWholeAtItsFirstPollInsteadOfLooking() {
        // Harm: a board shown with the lists of a read cut short, and no look ever reads them
        // again, since a look sees only what changed on the project.
        heldWithListsCutShort(true);
        final GitHub github = new GitHub();
        final List<ChangeCursor> asked = new ArrayList<>();
        final TrackerStore store =
                store(
                        github,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) -> {
                            asked.add(cursor);
                            return Optional.of(
                                    new TrackerChanges.Changed(
                                            Set.of(), Set.of(), Set.of(), LOOKED));
                        });
        store.board();

        store.poll();

        assertThat(asked).as("the looks for changes asked").isEmpty();
        assertThat(github.calls)
                .as("the first poll's reads")
                .containsExactly("projectFields", "projectItems");
    }

    @Test
    void aCopyWithoutListsCutShortTakesTheLookAtItsFirstPoll() {
        // Harm: every start from a copy reads the whole board again, though nothing was cut short.
        heldWithListsCutShort(false);
        final GitHub github = new GitHub();
        final List<ChangeCursor> asked = new ArrayList<>();
        final TrackerStore store =
                store(
                        github,
                        BoardWriter.NONE,
                        AccessRefusals.DEFAULT,
                        (config, token, cursor, known) -> {
                            asked.add(cursor);
                            return Optional.of(
                                    new TrackerChanges.Changed(
                                            Set.of("PVTI_1"), Set.of(), Set.of(), LOOKED));
                        });
        store.board();

        store.poll();

        assertThat(asked).as("the looks for changes asked").hasSize(1);
        assertThat(github.calls)
                .as("only the item the look named is read at the first poll")
                .containsExactly("issueBoard of [I_1]");
    }

    @Test
    void aCopyWhoseHeldItemsAreRefusedServesNoBoardWhileGitHubRefusesTheRead() {
        // Harm: a copy refused for a tampered item over the list is still served once GitHub
        // refuses the whole read that should replace it, with none of its held items.
        heldBefore();
        final BoardCopy copy = copies().read(PROJECT, CONFIG.commit()).orElseThrow();
        final TrackedItem story =
                copy.items().stream()
                        .filter(item -> item.id().equals("PVTI_1"))
                        .findFirst()
                        .orElseThrow();
        copies().write(
                        new BoardCopy(
                                copy.project(),
                                copy.filesCommit(),
                                copy.repositories(),
                                copy.takenAt(),
                                copy.board(),
                                copy.items(),
                                copy.cursor(),
                                // A blank version names no version an item can have.
                                List.of(new OverlaidItem("PVTI_1", story, false, " ", List.of())),
                                copy.waits(),
                                copy.unlisted()));
        final GitHub github = new GitHub();
        github.failure = new IllegalStateException("502 Bad gateway");
        final TrackerStore store = store(github);

        assertThatThrownBy(store::board)
                .as("the board at start, its copy refused and GitHub refusing")
                .isInstanceOf(StoreException.class);
        assertThatThrownBy(store::board)
                .as("the board asked again while GitHub refuses")
                .isInstanceOf(StoreException.class);
    }
}
