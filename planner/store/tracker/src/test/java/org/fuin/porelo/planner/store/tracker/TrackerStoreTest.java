package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class TrackerStoreTest {

    private static final String TOKEN = "invented-token-0123456789";

    /** Archived stories still belong in a release, while reopened and rejected ones do not. */
    @Test
    void theReleaseIncludesArchivedCompletionsAndUsesTheCurrentGitHubCloseReason() {
        final Map<String, ItemView> items = new java.util.LinkedHashMap<>();
        items.put(
                "example-project#9",
                releaseItem(9, false, "COMPLETED", false, "2026-01-04T00:00:00Z"));
        items.put(
                "example-project#2",
                releaseItem(2, false, "COMPLETED", true, "2026-01-03T00:00:00Z"));
        items.put(
                "example-project#1",
                releaseItem(1, false, "COMPLETED", true, "2026-01-02T23:59:59Z"));
        items.put(
                "example-project#3",
                releaseItem(3, true, "COMPLETED", true, "2026-01-05T00:00:00Z"));
        items.put(
                "example-project#4",
                releaseItem(4, false, "NOT_PLANNED", true, "2026-01-05T00:00:00Z"));
        items.put(
                "example-project#5",
                releaseItem(5, false, "COMPLETED", true, "2026-01-05T00:00:00Z").typed(null));
        items.put("example-project#6", releaseItem(6, false, null, false, "2026-01-05T00:00:00Z"));
        items.put(
                "example-lib#7",
                new ItemView(
                                "other-item",
                                "other-issue",
                                "example-lib",
                                7,
                                "Outside story",
                                "",
                                false,
                                "COMPLETED",
                                Map.of(),
                                List.of(),
                                null,
                                List.of(),
                                List.of(),
                                URI.create("https://example.org/7"),
                                java.time.Instant.EPOCH,
                                false)
                        .typed(IssueMapping.STORY_TYPE)
                        .withClosedAt(java.time.Instant.parse("2026-01-05T00:00:00Z")));
        final Snapshot read = new Snapshot(snapshot("release").board(), items, CONFIG);
        final TrackerStore store =
                store(TrackerStore.Parts.reading(config -> read, states -> null));
        assertThat(store.finishedStories(java.time.LocalDate.of(2026, 1, 2)))
                .as("all current completed stories, including archived ones hidden from the board")
                .containsExactly(
                        new org.fuin.porelo.planner.store.FinishedStory(
                                "example-project#2",
                                "Story 2",
                                URI.create("https://example.org/2"),
                                java.time.Instant.parse("2026-01-03T00:00:00Z")),
                        new org.fuin.porelo.planner.store.FinishedStory(
                                "example-project#9",
                                "Story 9",
                                URI.create("https://example.org/9"),
                                java.time.Instant.parse("2026-01-04T00:00:00Z")),
                        // Closed with no reason, which the board reads as done, so a release does.
                        new org.fuin.porelo.planner.store.FinishedStory(
                                "example-project#6",
                                "Story 6",
                                URI.create("https://example.org/6"),
                                java.time.Instant.parse("2026-01-05T00:00:00Z")));
        assertThat(store.board().stories())
                .as("the normal board keeps hiding archived stories")
                .isEmpty();
    }

    /** A missing GitHub completion time cannot silently truncate the release. */
    @Test
    void anUnknownGitHubCloseTimeRefusesTheRelease() {
        final Snapshot read =
                new Snapshot(
                        snapshot("release").board(),
                        Map.of(
                                "example-project#1",
                                releaseItem(1, false, "COMPLETED", true, "2026-01-03T00:00:00Z")
                                        .withClosedAt(null)),
                        CONFIG);
        final TrackerStore store =
                store(TrackerStore.Parts.reading(config -> read, states -> null));
        assertThatThrownBy(() -> store.finishedStories(java.time.LocalDate.of(2026, 1, 2)))
                .as("the source did not give a complete release")
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("close time");
    }

    /** Retained tracker items deliberately need no visible board row. */
    private static ItemView releaseItem(
            final int number,
            final boolean open,
            final @Nullable String reason,
            final boolean archived,
            final String at) {
        return new ItemView(
                        "item-" + number,
                        "issue-" + number,
                        "example-project",
                        number,
                        "Story " + number,
                        "",
                        open,
                        reason,
                        Map.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of(),
                        URI.create("https://example.org/" + number),
                        java.time.Instant.EPOCH,
                        archived)
                .typed(IssueMapping.STORY_TYPE)
                .withClosedAt(java.time.Instant.parse(at));
    }

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    private static Snapshot snapshot(final String revision) {
        return new Snapshot(
                new Board(
                        new Revision(revision),
                        WORKFLOW,
                        List.of(),
                        List.of(),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                Map.of(),
                CONFIG);
    }

    private static TrackerStore store(final TrackerStore.Parts parts) {
        return new TrackerStore(
                CONFIG, () -> CONFIG, parts, origin -> TOKEN, Duration.ofMillis(200));
    }

    private static TrackerStore store(
            final TrackerStore.Parts parts,
            final java.util.function.Supplier<ProjectConfig> again) {
        return new TrackerStore(CONFIG, again, parts, origin -> TOKEN, Duration.ofMillis(200));
    }

    @Test
    void aFailureOfGitHubReachesTheWindowWithoutTheToken() {
        // Harm: the person's token shown in the window or written to the log.
        final TokenHold tokens = new TokenHold(origin -> TOKEN, Duration.ofSeconds(30));
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(
                                config -> {
                                    throw new org.fuin.porelo.issues.api.TrackerException(
                                            new org.fuin.porelo.issues.api.Failure.Unreachable(
                                                    "401 for Bearer "
                                                            + tokens.token(config.forge())));
                                },
                                states -> null),
                        tokens,
                        Duration.ofMillis(200));

        assertThatThrownBy(store::refresh)
                .as("a failure that names the token")
                .isInstanceOf(StoreException.Unreachable.class)
                .hasMessageNotContaining(TOKEN)
                .hasMessageContaining(Scrubbed.MARK);
    }

    @Test
    void aReaderDuringTheFirstWholeReadIsToldItLoadsWithinTheBoundAndGetsTheBoardAfterIt()
            throws Exception {
        // Harm: an agent's read waits for the whole read of a large board and is answered that the
        // planner did not answer in time, never how far the read has come.
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final org.fuin.porelo.planner.store.ReadProgress told =
                new org.fuin.porelo.planner.store.ReadProgress(
                        Instant.parse("2026-11-30T08:54:00Z"),
                        400,
                        2322,
                        "example-project#400",
                        "GitHub");
        final BoardReader slow =
                new BoardReader() {
                    @Override
                    public Snapshot read(final ProjectConfig config) {
                        inside.countDown();
                        try {
                            // Bounded, so a read that is never released fails the test instead
                            // of hanging it.
                            release.await(30, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return snapshot("one");
                    }

                    @Override
                    public java.util.Optional<org.fuin.porelo.planner.store.ReadProgress>
                            progress() {
                        return release.getCount() > 0 && inside.getCount() == 0
                                ? java.util.Optional.of(told)
                                : java.util.Optional.empty();
                    }
                };
        final TrackerStore store = store(TrackerStore.Parts.reading(slow, states -> null));
        try {
            final java.util.concurrent.CompletableFuture<Board> first =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () ->
                                    ScopedValue.where(
                                                    org.fuin.porelo.planner.store.PlanningStore
                                                            .BOARD_WAIT,
                                                    org.fuin.porelo.planner.store.PlanningStore
                                                            .BoardWait.READ)
                                            .call(store::board),
                            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            final long asked = System.nanoTime();
            final Throwable answered =
                    org.assertj.core.api.Assertions.catchThrowable(
                            () -> first.get(4, TimeUnit.SECONDS));
            final Duration waited = Duration.ofNanos(System.nanoTime() - asked);

            assertThat(answered)
                    .as("a reader during the read, answered within the bound")
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
            final Throwable loading = answered.getCause();
            assertThat(loading.getClass().getSimpleName()).as("its refusal").isEqualTo("Loading");
            assertThat(loading)
                    .as("the read's progress in its words")
                    .hasMessage("Loading the planning from GitHub: 400 of 2,322 entries");
            assertThat(waited).as("the reader's wait").isLessThan(Duration.ofSeconds(3));

            // A write's read of the board waits as a save does and is refused busy past it.
            assertThatThrownBy(
                            () ->
                                    ScopedValue.where(
                                                    org.fuin.porelo.planner.store.PlanningStore
                                                            .BOARD_WAIT,
                                                    org.fuin.porelo.planner.store.PlanningStore
                                                            .BoardWait.WRITE)
                                            .call(store::board))
                    .as("a write's read of the board during the read")
                    .isInstanceOf(StoreException.Busy.class);
        } finally {
            release.countDown();
        }
        assertThat(store.board().revision().value())
                .as("the board, once the read ended")
                .isEqualTo("one");
    }

    @Test
    void aFirstReadThatFailsAfterTheBoundTellsItsFailureToTheNextReaderBeforeReadingAnew()
            throws Exception {
        // Harm: a reader told the board loads never learns that the read failed, such as GitHub
        // refusing the token, and every ask starts another whole read of the project.
        final AtomicInteger reads = new AtomicInteger();
        final CountDownLatch failing = new CountDownLatch(1);
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(
                                config -> {
                                    final int read = reads.incrementAndGet();
                                    try {
                                        Thread.sleep(600);
                                    } catch (final InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    if (read == 1) {
                                        failing.countDown();
                                        throw new org.fuin.porelo.issues.api.TrackerException(
                                                new org.fuin.porelo.issues.api.Failure.Unreachable(
                                                        "GitHub did not answer"));
                                    }
                                    return snapshot("two");
                                },
                                states -> null),
                        origin -> TOKEN,
                        Duration.ofMillis(200),
                        new Touched(),
                        Runnable::run,
                        Duration.ofMillis(200));
        final java.util.function.Supplier<Object> reader =
                () -> {
                    try {
                        return ScopedValue.where(
                                        org.fuin.porelo.planner.store.PlanningStore.BOARD_WAIT,
                                        org.fuin.porelo.planner.store.PlanningStore.BoardWait.READ)
                                .call(store::board);
                    } catch (final RuntimeException e) {
                        return e;
                    }
                };

        assertThat(reader.get()).as("the first reader").isInstanceOf(StoreException.Loading.class);
        // The next ask comes after the read failed, as an agent asks again after Retry-After.
        assertThat(failing.await(5, TimeUnit.SECONDS)).as("the read failing").isTrue();
        Thread.sleep(300);
        final Object answered = reader.get();

        assertThat(answered)
                .as("the reader after the read failed, told its failure")
                .isInstanceOf(StoreException.Unreachable.class);
        assertThat(reads.get()).as("whole reads started until then").isEqualTo(1);
        assertThat(reader.get())
                .as("the reader after that, whose ask starts a new read")
                .isInstanceOf(StoreException.Loading.class);
        assertThat(reads.get()).as("whole reads started after the failure was told").isEqualTo(2);
    }

    @Test
    void aStoreGivenAnewReadsNothingMore() {
        // Harm: a project given anew still read or written through its old store.
        final AtomicInteger reads = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                config -> {
                                    reads.incrementAndGet();
                                    return snapshot("one");
                                },
                                states -> null));
        store.retire();

        assertThatThrownBy(store::refresh)
                .as("a refresh after the store was retired")
                .isInstanceOf(StoreException.Unreadable.class);
        assertThat(reads.get()).as("GitHub reads after the retirement").isZero();
    }

    private static Snapshot withIssue(final String id, final String node) {
        final Board board =
                new Board(
                        new Revision("one"),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        id,
                                        "example-project",
                                        "One",
                                        "Idea",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "# One")),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project")));
        final ItemView item =
                new ItemView(
                        "PVTI_one",
                        node,
                        "example-org/example-project",
                        1,
                        "One",
                        "# One",
                        true,
                        null,
                        Map.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of(),
                        URI.create("https://github.com/example-org/example-project/issues/1"),
                        java.time.Instant.EPOCH,
                        false);
        return new Snapshot(board, Map.of(id, item), CONFIG);
    }

    @Test
    void anUnchangedProjectIsNotReadAgain() {
        // Harm: every look at the board spends the person's rate limit on a full read.
        final AtomicInteger reads = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        config -> {
                                            reads.incrementAndGet();
                                            return snapshot("one");
                                        },
                                        states -> null)
                                .probe(current -> true));
        store.refresh();
        store.poll();
        store.poll();

        assertThat(reads.get())
                .as("full reads for a reload and two polls of an unchanged project")
                .isEqualTo(1);
    }

    @Test
    void aStoreThatOnlyReadsRefusesAMoveWithoutWritingAnything() {
        // Harm: a move answered as saved while nothing reached GitHub.
        final TrackerStore store =
                store(TrackerStore.Parts.reading(config -> snapshot("one"), states -> null));

        final List<org.fuin.porelo.planner.store.Command> move =
                List.of(
                        new org.fuin.porelo.planner.store.Command.Write(
                                "move",
                                "PL1",
                                new Writes(Map.of("PL1", "Finished"), Map.of()),
                                org.fuin.porelo.planner.store.Basis.none(),
                                org.fuin.porelo.planner.store.Recheck.none()));
        assertThatThrownBy(
                        () ->
                                store.write(
                                        new org.fuin.porelo.planner.store.Judgment.Held(
                                                new org.fuin.porelo.planner.store.CommandGroup(
                                                        "g1", move)),
                                        move))
                .as("a move on a store that reads its board another way than the tracker's")
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(store.textFormat())
                .as("the text format GitHub keeps")
                .isEqualTo(TextFormat.MARKDOWN);
    }

    @Test
    void aStoreWhoseAccessIsRefusedReadsAgainInsteadOfAnsweringTheBoardItKept() {
        // Harm: the window shown the board kept while the person's access is gone, never offered
        // a token, its changes ending again at every poll.
        final AtomicInteger reads = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                config -> {
                                    if (reads.incrementAndGet() == 1) {
                                        return snapshot("one");
                                    }
                                    throw new StoreException.NoForgeAccess(
                                            "https://github.com", null);
                                },
                                states -> null));
        store.board();

        assertThatThrownBy(store::refresh)
                .as("the refresh GitHub refused")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThatThrownBy(store::board)
                .as("the board asked for after the refusal")
                .isInstanceOf(StoreException.NoForgeAccess.class);
        assertThat(reads.get()).as("the board was read again").isEqualTo(3);
    }

    /** The next board read must use renewed access without replacing the store. */
    @Test
    void theSameStoreReadsWithTheRenewedTokenAfterAccessWasMissing() {
        // Harm: the running store keeps a missing login and requires a planner restart.
        final AtomicInteger calls = new AtomicInteger();
        final TokenSource tokens =
                origin -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new StoreException.NoForgeAccess(origin.toString(), null);
                    }
                    return TOKEN;
                };
        final List<String> carried = new java.util.ArrayList<>();
        final MemoryTracker memory = new MemoryTracker(List.of("Backlog"));
        final org.fuin.porelo.issues.api.IssueTracker lent =
                new org.fuin.porelo.issues.api.IssueTracker() {
                    @Override
                    public <R> R read(
                            final org.fuin.porelo.issues.api.view.View<R> view,
                            final org.fuin.porelo.issues.api.Progress progress) {
                        carried.add(tokens.token(URI.create("https://github.com")));
                        return memory.read(view, progress);
                    }

                    @Override
                    public List<org.fuin.porelo.issues.api.command.BatchResult> execute(
                            final List<org.fuin.porelo.issues.api.command.Batch> batches) {
                        carried.add(tokens.token(URI.create("https://github.com")));
                        return memory.execute(batches);
                    }
                };
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(
                                new TrackerBoardReader(
                                        lent,
                                        "https://github.com/orgs/example-org/projects/7",
                                        states -> null),
                                states -> null),
                        tokens,
                        Duration.ofMillis(200));

        assertThatThrownBy(store::board)
                .as("the first read has no forge access")
                .isInstanceOf(StoreException.NoForgeAccess.class);

        final Board renewed = store.board();
        assertThat(renewed.names())
                .as("the next call on the same store returns the configured project's board")
                .containsExactly("example-project");
        assertThat(renewed.revision().value())
                .as("the board read anew has a revision")
                .isNotEmpty();
        assertThat(carried)
                .as("the renewed token reaches every call of the tracker's reader")
                .isNotEmpty()
                .containsOnly(TOKEN);
        assertThat(calls.get())
                .as("the token source is asked again after the refused read")
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void workRulesWhoseFaultsChangedAtTheSameCommitHaveTheBoardReadAgain() {
        // Harm: rules read unchecked while the vault was locked keep refusing every move into a
        // working state after the unlock, since the project's files stand at the same commit.
        final ProjectConfig unchecked =
                new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.project(),
                        CONFIG.commit(),
                        CONFIG.workflow(),
                        new Work(
                                CONFIG.work().rules(),
                                List.of("stories/work.yml could not be checked"),
                                CONFIG.work().roles()),
                        CONFIG.repositories(),
                        Map.of(),
                        Map.of());
        final java.util.concurrent.atomic.AtomicReference<ProjectConfig> files =
                new java.util.concurrent.atomic.AtomicReference<>(unchecked);
        final List<ProjectConfig> read = new java.util.ArrayList<>();
        final TrackerStore store =
                new TrackerStore(
                        unchecked,
                        files::get,
                        TrackerStore.Parts.reading(
                                        config -> {
                                            read.add(config);
                                            return new Snapshot(
                                                    snapshot("one").board(), Map.of(), config);
                                        },
                                        states -> null)
                                .probe(current -> true),
                        origin -> TOKEN,
                        Duration.ofMillis(200));
        store.poll();
        files.set(CONFIG);
        store.poll();

        assertThat(read)
                .as("the board read again under the checked rules")
                .extracting(config -> config.work().faults())
                .containsExactly(List.of("stories/work.yml could not be checked"), List.of());
    }

    @Test
    void projectFilesChangedAtTheOwnHeadAreReadThoughGitHubSawNoChange() {
        // Harm: a workflow or work rule changed in the own repository never reaches the board,
        // as GitHub's items stayed as they were.
        final ProjectConfig moved =
                new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.project(),
                        "d00d1e5",
                        new Workflow(
                                List.of("Idea", "Doing", "Finished"),
                                List.of(),
                                List.of("Finished")),
                        CONFIG.work(),
                        CONFIG.repositories(),
                        Map.of(),
                        Map.of());
        final java.util.concurrent.atomic.AtomicReference<ProjectConfig> files =
                new java.util.concurrent.atomic.AtomicReference<>(CONFIG);
        final List<ProjectConfig> read = new java.util.ArrayList<>();
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        files::get,
                        TrackerStore.Parts.reading(
                                        config -> {
                                            read.add(config);
                                            return new Snapshot(
                                                    snapshot("one").board(), Map.of(), config);
                                        },
                                        states -> null)
                                .probe(current -> true),
                        origin -> TOKEN,
                        Duration.ofMillis(200));
        store.refresh();
        files.set(moved);
        store.refresh();

        assertThat(read)
                .as("the project read with the files of each head")
                .extracting(ProjectConfig::commit)
                .containsExactly("c0ffee0", "d00d1e5");
    }

    // ------------------------------------------------------------------ through the issues
    // interface

    @Test
    void refreshItemReadsOneIssuesViewNeverTheWholeBoard() {
        // Harm: a person's refresh of one item reads the whole board, minutes on a large one, and
        // spends the tracker's rate limit on thousands of items nobody asked for.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        store.board();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        boards.counting.reset();

        final Board read = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads for one item")
                .isEmpty();
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.Issues.class))
                .as("reads by name for one item")
                .hasSize(1);
        assertThat(read.issue(TrackerBoards.ISSUE_ID).map(Issue::title))
                .as("the item as the tracker holds it now")
                .contains("Renamed at the tracker");
    }

    @Test
    void refreshItemUnderChangedProjectFilesFailsWithoutReadingTheWholeBoard() {
        // Harm: a refresh of one item after the project's files changed falls back to a whole
        // read of the board, as costly as a reload the person never asked for.
        final TrackerBoards boards = new TrackerBoards();
        final java.util.concurrent.atomic.AtomicReference<
                        org.fuin.porelo.planner.store.TrackedProject>
                files = new java.util.concurrent.atomic.AtomicReference<>();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store(files);
        store.board();
        final org.fuin.porelo.planner.store.TrackedProject opened = files.get();
        files.set(
                new org.fuin.porelo.planner.store.TrackedProject(
                        opened.forge(),
                        opened.owner(),
                        opened.kind(),
                        opened.project(),
                        opened.repositories(),
                        new Workflow(
                                List.of("Idea", "Backlog", "Ready", "Finished", "Rejected"),
                                List.of(
                                        new Workflow.Phase(
                                                "All",
                                                List.of(
                                                        "Idea",
                                                        "Backlog",
                                                        "Ready",
                                                        "Finished",
                                                        "Rejected"))),
                                List.of("Finished", "Rejected")),
                        opened.work(),
                        "d00d1e5",
                        opened.storyStates(),
                        opened.adapter(),
                        opened.board()));
        boards.counting.reset();

        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .as("a refresh of one item under changed files")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("project's files changed");
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads for one item")
                .isEmpty();
    }

    @Test
    void openingReadsTheBoardsSchemaAndTheWholeBoardAndNothingByName() {
        // Harm: opening a board reads its issues one by one, or never learns the board's columns
        // and fields, so a state the board lacks is not named.
        final TrackerBoards boards = new TrackerBoards();

        boards.store().board();

        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.BoardSchema.class))
                .as("schema reads at opening")
                .hasSize(1);
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads at opening")
                .hasSize(1);
        // Harm: opening a board throws the tracker's cache away, minutes on a large project.
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.Reload.class))
                .as("reads anew at opening")
                .isEmpty();
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.Issues.class))
                .as("reads by name at opening")
                .isEmpty();
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.ChangedSince.class))
                .as("change questions at opening")
                .isEmpty();
    }

    @Test
    void aReloadReadsTheWholeBoardAnewAndNotTheSchemaAgain() {
        // Harm: a person's reload asks only what changed and misses a change the token does not
        // cover, is answered from the tracker's cache it asked to throw away, or reads the schema
        // again on every reload.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        store.board();
        boards.counting.reset();

        store.refresh();

        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.Reload.class))
                .as("reads anew at a reload")
                .hasSize(1);
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads from the cache at a reload")
                .isEmpty();
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.BoardSchema.class))
                .as("schema reads at a reload")
                .isEmpty();
    }

    @Test
    void aQuietPollAsksOnlyWhatChangedSinceTheBoardsToken() {
        // Harm: every poll reads the whole board, seconds to minutes each, though nothing changed.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        final Board before = store.board();
        boards.counting.reset();

        final Board polled = store.poll();

        assertThat(boards.counting.reads())
                .as("the reads of a quiet poll")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.issues.api.view.View.ChangedSince.class);
        assertThat(polled.revision())
                .as("the board after a quiet poll")
                .isEqualTo(before.revision());
    }

    @Test
    void aPersonsChangeAtTheTrackerShowsAfterTheNextPollWithoutAWholeRead() {
        // Harm: a change made at the tracker never reaches the board, or reaches it only by a
        // whole read of the board at each change.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        store.board();
        boards.counting.reset();
        boards.memory.asPerson(boards.issue, entry -> entry.column = "Backlog");

        final Board polled = store.poll();

        assertThat(polled.issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue's state after the poll")
                .contains("Backlog");
        assertThat(boards.counting.reads(org.fuin.porelo.issues.api.view.View.WholeBoard.class))
                .as("whole reads for one change")
                .isEmpty();
        boards.counting.reset();
        assertThat(store.poll().issue(TrackerBoards.ISSUE_ID).map(Issue::state))
                .as("the issue's state at the poll after")
                .contains("Backlog");
        assertThat(boards.counting.reads())
                .as("the next poll asks from the token of the board laid")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.issues.api.view.View.ChangedSince.class);
    }

    @Test
    void anItemsVersionOnTheBoardStandsForTheTrackersOwnVersionAlone() {
        // Harm: the window sends back a version that does not stand for the tracker's own, so a
        // write cannot be judged against what the person saw and is refused or unguarded.
        final TrackerBoards boards = new TrackerBoards();

        final Board board = boards.store().board();

        final org.fuin.porelo.issues.api.view.IssueSet read =
                boards.memory.read(
                        new org.fuin.porelo.issues.api.view.View.Issues(
                                boards.story, boards.issue));
        assertThat(board.issue(TrackerBoards.ISSUE_ID).map(issue -> issue.version().value()))
                .as("the issue's version")
                .contains(
                        TrackerBoardReader.shown(read.issue(boards.issue).orElseThrow().version()));
        assertThat(board.story(TrackerBoards.STORY_ID).map(story -> story.version().value()))
                .as("the story's version")
                .contains(
                        TrackerBoardReader.shown(read.issue(boards.story).orElseThrow().version()));
    }

    @Test
    void aRateLimitTheTrackerNamesHoldsThePollsForItsWait() {
        // Harm: the planner asks again at its usual interval while the tracker asked to wait,
        // and the limit is spent for longer.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        store.board();
        boards.memory.failNextRead(
                new org.fuin.porelo.issues.api.Failure.RateLimited(
                        Duration.ofMinutes(5), "The rate limit is spent."));

        assertThatThrownBy(store::poll)
                .as("the poll the tracker limited")
                .isInstanceOf(StoreException.Unreachable.class);

        assertThat(store.pollDelay(Duration.ofSeconds(30), Duration.ofSeconds(30)))
                .as("the wait before the next poll")
                .isGreaterThan(Duration.ofMinutes(4));
    }

    @Test
    void aStartSeesABlockerOffTheBoardClosedAtTheTrackerSinceTheBoardWasRead() {
        // Harm: a blocker off the board closed by a person still holds its issue at a Start, since
        // the poll asks only what changed on the board, and the work never starts.
        final TrackerBoards boards = new TrackerBoards();
        final org.fuin.porelo.issues.api.model.IssueRef blocker =
                boards.memory.seed("Off the board", null);
        boards.memory.asPerson(
                boards.issue,
                entry -> entry.blockedBy = new java.util.ArrayList<>(List.of(blocker)));
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store();
        store.board();
        assertThat(store.waitsNow(List.of(TrackerBoards.ISSUE_ID)).get(TrackerBoards.ISSUE_ID))
                .as("the waits at a Start while the blocker is open")
                .anyMatch(org.fuin.porelo.planner.store.Wait::holds);
        boards.memory.asPerson(
                blocker,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.COMPLETED;
                });
        store.poll();
        boards.counting.reset();

        final Map<String, List<org.fuin.porelo.planner.store.Wait>> waits =
                store.waitsNow(List.of(TrackerBoards.ISSUE_ID));

        assertThat(waits.get(TrackerBoards.ISSUE_ID))
                .as("the waits at a Start after the blocker was closed")
                .noneMatch(org.fuin.porelo.planner.store.Wait::holds);
        assertThat(boards.counting.reads())
                .as("a Start reads the blockers by name in one read")
                .singleElement()
                .isInstanceOf(org.fuin.porelo.issues.api.view.View.Issues.class);
    }

    @Test
    void anItemReadAgainOntoANewerBoardIsRefusedWhenTheFilesChangedSinceThatBoard() {
        // Harm: a refresh of one item lays it onto a newer board read under files that changed
        // again since, so the board answered mixes two versions of the project's files.
        final TrackerBoards boards = new TrackerBoards();
        final java.util.concurrent.atomic.AtomicReference<
                        org.fuin.porelo.planner.store.TrackedProject>
                files = new java.util.concurrent.atomic.AtomicReference<>();
        final org.fuin.porelo.planner.store.PlanningStore store = boards.store(files);
        store.board();
        final org.fuin.porelo.planner.store.TrackedProject opened = files.get();
        boards.beforeIssuesRead.set(
                () -> {
                    // A reload under new files holds a newer board while the item is read, and
                    // the files change once more before the item is laid on it.
                    files.set(withState(opened, "d00d1e5", "Ready"));
                    store.refresh();
                    files.set(withState(opened, "e11e1e7", "Waiting"));
                });

        assertThatThrownBy(() -> store.refreshItem(TrackerBoards.ISSUE_ID))
                .as("a refresh of one item onto a board under files changed since")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("project's files changed");
    }

    /** The project's files with one state more in its workflow, at another commit. */
    private static org.fuin.porelo.planner.store.TrackedProject withState(
            final org.fuin.porelo.planner.store.TrackedProject opened,
            final String commit,
            final String state) {
        final List<String> states = List.of("Idea", "Backlog", state, "Finished", "Rejected");
        return new org.fuin.porelo.planner.store.TrackedProject(
                opened.forge(),
                opened.owner(),
                opened.kind(),
                opened.project(),
                opened.repositories(),
                new Workflow(
                        states,
                        List.of(new Workflow.Phase("All", states)),
                        List.of("Finished", "Rejected")),
                opened.work(),
                commit,
                opened.storyStates(),
                opened.adapter(),
                opened.board());
    }
}
