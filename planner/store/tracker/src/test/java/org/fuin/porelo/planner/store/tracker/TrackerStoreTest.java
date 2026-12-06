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
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubRefusals;
import org.fuin.porelo.forge.github.GraphQlCost;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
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
                                    throw new IllegalStateException(
                                            "401 for Bearer " + tokens.token(config.forge()));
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
    void aSaveWaitingTooLongForTheFirstReadIsRefusedAsBusy() throws Exception {
        // Harm: two saves on one project interleaving and overwriting each other's fields.
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                config -> {
                                    inside.countDown();
                                    try {
                                        // Bounded, so a broken lock fails the test instead of
                                        // hanging it.
                                        release.await(5, TimeUnit.SECONDS);
                                    } catch (final InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return snapshot("one");
                                },
                                states -> null));
        final Thread first = Thread.ofVirtual().start(store::refresh);
        inside.await();
        try {
            // A reader joins the read and waits for it; a save waits only as long as for the lock.
            assertThatThrownBy(
                            () -> store.save(new Revision("one"), new Writes(Map.of(), Map.of())))
                    .as("the save while the first read holds the project")
                    .isInstanceOf(StoreException.Busy.class);
        } finally {
            release.countDown();
            first.join();
        }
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
            // A save keeps its own wait for the read and is refused busy past it.
            assertThatThrownBy(
                            () -> store.save(new Revision("one"), new Writes(Map.of(), Map.of())))
                    .as("a save during the read")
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
                                        throw new IllegalStateException("GitHub did not answer");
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
    void aBoardHeldWhileTheFirstReadWaitedToBeginIsAnsweredWithoutASecondWholeRead()
            throws Exception {
        // Harm: a save's read and the store's own first read both read a large board whole, one
        // after the other, doubling the wait and GitHub's cost.
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger asked = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                config -> {
                                    reads.incrementAndGet();
                                    return snapshot("one");
                                },
                                states -> null),
                        () -> {
                            if (asked.getAndIncrement() == 0) {
                                // The store's own read waits here, before it reads anything.
                                entered.countDown();
                                try {
                                    go.await(5, TimeUnit.SECONDS);
                                } catch (final InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return CONFIG;
                        });
        final java.util.concurrent.CompletableFuture<Board> first =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        store::board,
                        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        assertThat(entered.await(5, TimeUnit.SECONDS)).as("the store's own read begun").isTrue();
        try {
            // A save's own read reads the board meanwhile; its write itself is not what is shown.
            store.save(new Revision("one"), new Writes(Map.of(), Map.of()));
        } catch (final RuntimeException e) {
            // Only its read counts here.
        }
        assertThat(reads.get()).as("the save's whole read").isEqualTo(1);
        go.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS).revision().value())
                .as("the board the save's read holds")
                .isEqualTo("one");
        assertThat(reads.get()).as("whole reads in all").isEqualTo(1);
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

    @Test
    void aStageResultReadsOnlyItsIssuesAgainNotTheWholeBoard() {
        // Harm: every stage result a task hands in reads the whole board, minutes on a large
        // project, while the person's moves wait behind it.
        final AtomicInteger wholeReads = new AtomicInteger();
        final List<Touched.Ids> rereads = new java.util.ArrayList<>();
        final Snapshot board = withIssue("PL1", "I_one");
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        new BoardReader() {
                                            @Override
                                            public Snapshot read(final ProjectConfig config) {
                                                wholeReads.incrementAndGet();
                                                return board;
                                            }

                                            @Override
                                            public Snapshot reread(
                                                    final ProjectConfig config,
                                                    final Snapshot held,
                                                    final Touched.Ids touched) {
                                                rereads.add(touched);
                                                return held;
                                            }
                                        },
                                        states -> null)
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void saveResult(
                                                    final Snapshot current,
                                                    final StageResult result,
                                                    final @org.jspecify.annotations.Nullable
                                                            StageEntry stage) {
                                                // Written; what GitHub holds is read after it.
                                            }
                                        }));
        store.refresh();

        store.saveResult(
                new StageResult(
                        WorkRule.Result.ANALYSIS,
                        List.of(
                                new StageResult.ForIssue(
                                        "PL1",
                                        "Analysis",
                                        "Backlog",
                                        "- a step",
                                        "S",
                                        "small",
                                        null,
                                        List.of(),
                                        List.of()))));

        assertThat(wholeReads.get()).as("whole reads after the board was read").isEqualTo(1);
        assertThat(rereads)
                .as("the issues read again before the result is written")
                .first()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
    }

    @Test
    void aReadinessVerdictOfOneIssueReadsOnlyThatIssueAndCarriesItsStage() {
        // Harm: a readiness check's verdicts, which name no issue in the result's issues, read the
        // whole board or none of it again, or a check of one issue loses its stage's minutes and
        // tokens.
        final List<Touched.Ids> rereads = new java.util.ArrayList<>();
        final List<String> asked = new java.util.ArrayList<>();
        final List<@org.jspecify.annotations.Nullable StageEntry> written =
                new java.util.ArrayList<>();
        final AtomicInteger wholeReads = new AtomicInteger();
        final Snapshot board = withIssue("PL1", "I_one");
        final StageEntry entry =
                new StageEntry(
                        "task-1:4", "check", "done", "agent", null, null, 2.0, 0.0, Map.of());
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        new BoardReader() {
                                            @Override
                                            public Snapshot read(final ProjectConfig config) {
                                                wholeReads.incrementAndGet();
                                                return board;
                                            }

                                            @Override
                                            public Snapshot reread(
                                                    final ProjectConfig config,
                                                    final Snapshot held,
                                                    final Touched.Ids touched) {
                                                rereads.add(touched);
                                                return held;
                                            }
                                        },
                                        states -> null)
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void saveResult(
                                                    final Snapshot current,
                                                    final StageResult result,
                                                    final @org.jspecify.annotations.Nullable
                                                            StageEntry stage) {
                                                written.add(stage);
                                            }
                                        })
                                .metrics(
                                        (issue, result) -> {
                                            asked.add(issue);
                                            return java.util.Optional.of(entry);
                                        }));
        store.refresh();

        store.saveResult(
                new StageResult(
                        WorkRule.Result.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict("PL1", "Idea", "Finished", null))));

        assertThat(wholeReads.get()).as("whole reads after the board was read").isEqualTo(1);
        assertThat(rereads)
                .as("the verdict's issue read again before the result is written")
                .first()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
        assertThat(asked).as("the stage's numbers asked for the one issue").containsExactly("PL1");
        assertThat(written).as("the stage written with the verdict").containsExactly(entry);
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

        assertThatThrownBy(() -> store.save(new Revision("one"), new Writes(Map.of(), Map.of())))
                .as("a move on a store without a writer")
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
        final List<String> readWith = new java.util.ArrayList<>();
        final GitHubGraphQl.PageInfo last = new GitHubGraphQl.PageInfo(false, null);
        final GraphQlCost cost = new GraphQlCost(1, 4999, Instant.EPOCH);
        final ProjectQueries queries =
                new ProjectQueries() {
                    /** Records the credential that reaches the project's field read. */
                    @Override
                    public GitHubGraphQl.ProjectFields projectFields(
                            final String token,
                            final String owner,
                            final int number,
                            final @Nullable String after) {
                        readWith.add(token);
                        return new GitHubGraphQl.ProjectFields(
                                "PVT_7", "Plan", Instant.EPOCH, List.of(), last, cost);
                    }

                    /** Records the credential that reaches the project's item read. */
                    @Override
                    public GitHubGraphQl.ProjectItems projectItems(
                            final String token,
                            final String owner,
                            final int number,
                            final @Nullable String after) {
                        readWith.add(token);
                        return new GitHubGraphQl.ProjectItems(List.of(), last, cost, 0);
                    }

                    /** An empty project has no issues whose board must be read separately. */
                    @Override
                    public GitHubGraphQl.IssueBoard issueBoard(
                            final String token,
                            final List<String> issueIds,
                            final String projectId) {
                        throw new AssertionError("An empty project needs no issue read");
                    }
                };
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(
                                new ItemsBoardReader(
                                        queries, tokens, AccessRefusals.DEFAULT, states -> null),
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
        assertThat(readWith)
                .as("the renewed token reaches both GitHub reads through the production reader")
                .containsExactly(TOKEN, TOKEN);
        assertThat(calls.get()).as("the token source is asked on both reads").isEqualTo(2);
    }

    @Test
    void aSaveRefusedAfterAPartWasWrittenReadsTheBoardAgainInsteadOfAnsweringTheBoardItKept() {
        // Harm: the window shown the board from before the save, as if nothing of it was written.
        final AtomicInteger reads = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        config -> snapshot("r" + reads.incrementAndGet()),
                                        states -> null)
                                .refusals(new ForgeAccessRefusals(URI.create("https://github.com")))
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void save(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final Writes writes) {
                                                throw new BoardWriter.AfterWriting(
                                                        GitHubRefusals.answered(
                                                                403,
                                                                "refused",
                                                                false,
                                                                "issues=write"));
                                            }
                                        }));
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), new Writes(Map.of(), Map.of())))
                .as("a save refused after its first part was written")
                .isInstanceOf(StoreException.PartlySaved.class);
        assertThat(store.board().revision())
                .as("the board asked for after the partly saved write")
                .isEqualTo(new Revision("r2"));
    }

    @Test
    void anEditThatWroteIsAnsweredWithTheBoardReadAgainAndOneThatWroteNothingIsNot() {
        // Harm: the window shown the board from before a written edit, or the person's rate
        // limit spent on a full read after an edit or a comment that changed no board.
        final AtomicInteger reads = new AtomicInteger();
        final java.util.List<String> written = new java.util.ArrayList<>();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        config -> snapshot("r" + reads.incrementAndGet()),
                                        states -> null)
                                .probe(current -> true)
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public boolean setBlockedBy(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final String issue,
                                                    final List<String> blockedBy) {
                                                return !blockedBy.isEmpty();
                                            }

                                            @Override
                                            public boolean setText(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final String id,
                                                    final TextEdit edit) {
                                                written.add(edit.title());
                                                return true;
                                            }

                                            @Override
                                            public void comment(
                                                    final Snapshot current,
                                                    final String issue,
                                                    final String text) {
                                                written.add(text);
                                            }
                                        }));
        store.board();

        assertThat(store.setBlockedBy(new Revision("r1"), "AB1", List.of()).revision())
                .as("the board after an edit that wrote nothing")
                .isEqualTo(new Revision("r1"));
        store.comment("AB1", "A note.");
        assertThat(reads.get()).as("full reads before anything was written").isEqualTo(1);
        assertThat(written).as("the comment written").containsExactly("A note.");

        assertThat(store.setBlockedBy(new Revision("r1"), "AB1", List.of("AB2")).revision())
                .as("the board after an edit that wrote")
                .isEqualTo(new Revision("r2"));
        assertThat(
                        store.setText(
                                        new Revision("r2"),
                                        "AB1",
                                        new TextEdit(
                                                TextEdit.Kind.ISSUE,
                                                "A title",
                                                java.util.Map.of(),
                                                java.util.Set.of()))
                                .revision())
                .as("the board after a text written")
                .isEqualTo(new Revision("r3"));
        assertThat(written).as("the text written").endsWith("A title");
    }

    @Test
    void aTextTheWriterRefusesIsTheRefusalNotAnUnreachableRepository() {
        // Harm: a text refused before any call answered as GitHub unreachable, so the caller
        // tries the same text again and again instead of correcting it.
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(config -> snapshot("r1"), states -> null)
                                .probe(current -> true)
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public boolean setText(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final String id,
                                                    final TextEdit edit) {
                                                throw new TextEdit.Refused(id, "A fixed reason.");
                                            }
                                        }));
        store.board();

        assertThatThrownBy(
                        () ->
                                store.setText(
                                        new Revision("r1"),
                                        "AB1",
                                        new TextEdit(
                                                TextEdit.Kind.ISSUE,
                                                "A title",
                                                Map.of(),
                                                java.util.Set.of())))
                .as("a text the writer refused")
                .isInstanceOf(TextEdit.Refused.class)
                .hasMessageContaining("A fixed reason.");
    }

    @Test
    void aReadRefusedAfterAWriteIsPartlySavedNeverAMissingAccess() {
        // Harm: a write that reached GitHub answered as refused before writing, so the window or
        // a stage's hand-in makes it again once a token is handed on, writing it twice.
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        config -> {
                                            if (reads.incrementAndGet() == 1) {
                                                return snapshot("r1");
                                            }
                                            throw GitHubRefusals.answered(
                                                    403,
                                                    "refused",
                                                    false,
                                                    "organization_projects=read");
                                        },
                                        states -> null)
                                .refusals(new ForgeAccessRefusals(URI.create("https://github.com")))
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void save(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final Writes what) {
                                                writes.incrementAndGet();
                                            }
                                        }));
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), new Writes(Map.of(), Map.of())))
                .as("a save written whose following read GitHub refused")
                .isInstanceOf(StoreException.PartlySaved.class)
                .isNotInstanceOf(StoreException.NoForgeAccess.class);
        assertThat(writes.get()).as("the writes made").isEqualTo(1);
    }

    /** A store that makes the given items, then fails to read the board after the first read. */
    private static TrackerStore failingReadAfterMaking(
            final String issue, final BoardWriter.IdeaIds idea) {
        final AtomicInteger reads = new AtomicInteger();
        return store(
                TrackerStore.Parts.reading(
                                config -> {
                                    if (reads.incrementAndGet() == 1) {
                                        return snapshot("r1");
                                    }
                                    throw new IllegalStateException("GitHub went away");
                                },
                                states -> null)
                        .writer(
                                new BoardWriter() {
                                    @Override
                                    public String createIssue(
                                            final Snapshot current,
                                            final Revision revision,
                                            final NewIssue added) {
                                        return issue;
                                    }

                                    @Override
                                    public BoardWriter.IdeaIds createIdea(
                                            final Snapshot current,
                                            final Revision revision,
                                            final NewIdea added) {
                                        return idea;
                                    }
                                }));
    }

    @Test
    void aBoardReadFailingAfterAWholeCreateIsPartlySavedNamingWhatWasMade() {
        // Harm: an issue or an idea GitHub holds answered as if nothing was made, so the window
        // records nothing pushed and the same idea is handed in and made again.
        final NewIssue issue =
                new NewIssue("example-lib", "A new thing", "It works.", "S", Worker.AGENT, null);
        final BoardWriter.IdeaIds made =
                new BoardWriter.IdeaIds(
                        "example-project#5", List.of("example-lib#6", "example-other#7"));
        final TrackerStore issues = failingReadAfterMaking("example-lib#100", made);
        issues.board();
        final TrackerStore ideas = failingReadAfterMaking("example-lib#100", made);
        ideas.board();

        assertThatThrownBy(() -> issues.createIssue(new Revision("r1"), issue))
                .as("an issue made whose following read failed")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly.pushed())
                                    .as("the repositories written")
                                    .containsExactly("example-lib");
                            assertThat(partly.getMessage())
                                    .as("the refusal's words")
                                    .contains("example-lib#100");
                        });
        assertThatThrownBy(
                        () ->
                                ideas.createIdea(
                                        new Revision("r1"),
                                        new NewIdea(
                                                "A story",
                                                "A gain",
                                                "A test",
                                                "High",
                                                List.of(issue))))
                .as("an idea made whose following read failed")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly.pushed())
                                    .as("the repositories written")
                                    .containsExactly(
                                            "example-project", "example-lib", "example-other");
                            assertThat(partly.getMessage())
                                    .as("the refusal's words")
                                    .contains(
                                            "example-project#5",
                                            "example-lib#6",
                                            "example-other#7");
                        });
    }

    @Test
    void aChangeByAPersonIsRefusedNamingTheRevisionGitHubHoldsNow() {
        // Harm: the window told the revision it showed is still current, so it saves against it
        // again and is refused again without end.
        final AtomicInteger reads = new AtomicInteger();
        final TrackerStore store =
                store(
                        TrackerStore.Parts.reading(
                                        config -> snapshot("r" + reads.incrementAndGet()),
                                        states -> null)
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void save(
                                                    final Snapshot current,
                                                    final Revision revision,
                                                    final Writes writes) {
                                                throw new StoreException.StaleRevision(
                                                        current.board().revision().value(), "PL1");
                                            }
                                        }));
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), new Writes(Map.of(), Map.of())))
                .as("a save over an item a person changed")
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale -> {
                            assertThat(stale.current()).as("the revision named").isEqualTo("r2");
                            assertThat(stale.changed()).as("the item named").isEqualTo("PL1");
                        });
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
}
