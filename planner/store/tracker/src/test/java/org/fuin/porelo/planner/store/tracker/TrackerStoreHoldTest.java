package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Guards what a project's saves take from what is held: they ask for neither the token nor the
 * project's files, a poll and a read ask for both, and every end of the hold drops them.
 */
class TrackerStoreHoldTest {

    private static final URI GITHUB = URI.create("https://github.com");

    private static final String TOKEN = "invented-token-0123456789";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                            GITHUB,
                            "example-org",
                            "c0ffee0",
                            WORKFLOW,
                            ProjectRepository.named(List.of("example-project")),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private final AtomicLong nanos = new AtomicLong(1_000L);

    private final AtomicInteger tokenAsks = new AtomicInteger();

    private final AtomicInteger filesAsks = new AtomicInteger();

    private final List<Runnable> refreshes = new ArrayList<>();

    private final List<String> carried = new ArrayList<>();

    private final List<String> read = new ArrayList<>();

    private boolean locked;

    private boolean overtaken;

    private @Nullable RuntimeException filesFailure;

    private @Nullable RuntimeException writeFailure;

    private @Nullable Supplier<RuntimeException> readFailure;

    private final TokenHold tokens =
            new TokenHold(
                    origin -> {
                        final int ask = tokenAsks.incrementAndGet();
                        if (locked) {
                            throw new StoreException.VaultLocked(origin.toString());
                        }
                        return TOKEN + "-" + ask;
                    },
                    Duration.ofSeconds(30),
                    nanos::get);

    private final TrackerStore store = store();

    /** The tracker, with the project's one issue. */
    private final MemoryTracker memory =
            new MemoryTracker(
                    WORKFLOW.states(),
                    new org.fuin.porelo.issues.api.model.ScopeRef(
                            GITHUB + "/example-org/example-project"));

    {
        memory.seed("One", "Idea");
    }

    /** The issue's id on the planner's board. */
    private static final String ISSUE = "example-project#1";

    /** The state the next save moves the issue into, each save another. */
    private boolean finished = true;

    private TrackerStore store() {
        // Each call takes the token as the opener's lent tracker takes it.
        final org.fuin.porelo.issues.api.IssueTracker lent =
                new org.fuin.porelo.issues.api.IssueTracker() {
                    @Override
                    public <R> R read(
                            final org.fuin.porelo.issues.api.view.View<R> view,
                            final org.fuin.porelo.issues.api.Progress progress) {
                        read.add(tokens.token(GITHUB));
                        final Supplier<RuntimeException> failure = readFailure;
                        if (failure != null) {
                            throw failure.get();
                        }
                        return memory.read(view, progress);
                    }

                    @Override
                    public List<org.fuin.porelo.issues.api.command.BatchResult> execute(
                            final List<org.fuin.porelo.issues.api.command.Batch> batches,
                            final java.time.Duration within) {
                        carried.add(tokens.token(GITHUB));
                        final RuntimeException failure = writeFailure;
                        if (overtaken) {
                            tokens.locked();
                        }
                        if (failure != null) {
                            throw failure;
                        }
                        return memory.execute(batches, within);
                    }
                };
        final TrackerBoardReader reader =
                new TrackerBoardReader(
                        lent,
                        "https://github.com/orgs/example-org/projects/7",
                        states -> states.isEmpty() ? null : states.get(0));
        return new TrackerStore(
                CONFIG,
                () -> {
                    filesAsks.incrementAndGet();
                    final RuntimeException failure = filesFailure;
                    if (failure != null) {
                        throw failure;
                    }
                    return CONFIG;
                },
                TrackerStore.Parts.reading(reader, states -> null).probe(reader.probe()),
                tokens,
                Duration.ofSeconds(2),
                new Touched(),
                Runnable::run,
                Duration.ofSeconds(2),
                new TrackerStore.Holding(
                        Duration.ofSeconds(30),
                        nanos::get,
                        refreshes::add,
                        length -> nanos.addAndGet(length.toNanos())));
    }

    private void save() {
        final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            final List<org.fuin.porelo.planner.store.Command> move =
                    List.of(
                            new org.fuin.porelo.planner.store.Command.Write(
                                    "move",
                                    ISSUE,
                                    new Writes(
                                            Map.of(ISSUE, finished ? "Finished" : "Idea"),
                                            Map.of()),
                                    org.fuin.porelo.planner.store.Basis.none(),
                                    org.fuin.porelo.planner.store.Recheck.none()));
            final org.fuin.porelo.planner.store.GroupWritten written =
                    store.write(
                            store.judgment(
                                    new org.fuin.porelo.planner.store.CommandGroup("g1", move)),
                            move);
            for (final org.fuin.porelo.planner.store.CommandWritten each : written.commands()) {
                if (each instanceof org.fuin.porelo.planner.store.CommandWritten.Failed failed) {
                    throw failed.why();
                }
                if (each instanceof org.fuin.porelo.planner.store.CommandWritten.Unknown unknown) {
                    throw unknown.why();
                }
                if (each instanceof org.fuin.porelo.planner.store.CommandWritten.NotSent) {
                    throw new IllegalStateException("The move was not sent");
                }
            }
            // Only a move that stood moves the next one back.
            finished = !finished;
        } finally {
            call.close();
        }
    }

    /** Reads the board and saves once, so both values are held; then counts from zero. */
    private void held() {
        store.board();
        save();
        tokenAsks.set(0);
        filesAsks.set(0);
    }

    @Test
    void aSaveAsksNeitherForTheTokenNorForTheProjectsFiles() {
        // Harm: every save waits seconds for the helper and for Git.
        held();
        save();
        assertThat(List.of(tokenAsks.get(), filesAsks.get())).containsExactly(0, 0);
    }

    @Test
    void aSaveAfterTheBoundAsksForBothOnce() {
        // Harm: a save under project files or a token older than the bound.
        held();
        nanos.addAndGet(Duration.ofSeconds(30).toNanos() + 1);
        save();
        assertThat(List.of(tokenAsks.get(), filesAsks.get())).containsExactly(1, 1);
    }

    @Test
    void aPollAReloadAndAnItemReadAskForTheProjectsFilesEvenWithinACall() {
        // Harm: a read answered from what a save held, so a lock or changed files are not seen.
        final List<Supplier<Board>> reads =
                List.of(store::poll, store::refresh, () -> store.refreshItem("PL1"));
        for (final Supplier<Board> read : reads) {
            held();
            final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
            try {
                read.get();
            } catch (final StoreException.NoSuchIssue unknown) {
                // The board holds no item: the files were asked for before it was looked up.
                assertThat(unknown).hasMessageContaining("PL1");
            } finally {
                call.close();
            }
            assertThat(filesAsks.get()).as("the files").isPositive();
        }
    }

    @Test
    void aReloadWithinACallThatSavesSeesTheLock() {
        // Harm: a reload, sent as a POST, answered as open after the vault was locked.
        held();
        locked = true;
        final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            assertThat(store.refresh().faults()).contains(StoreException.VaultLocked.FAULT);
        } finally {
            call.close();
        }
        assertThatThrownBy(this::save).isInstanceOf(StoreException.VaultLocked.class);
    }

    @Test
    void everyLockGitAloneToldDropsTheTokenAlsoWhenAlreadyKnownLocked() {
        // Harm: a lock, an unlock and a second lock within one bound, the second letting writes by.
        held();
        for (int round = 0; round < 2; round++) {
            filesFailure = new StoreException.VaultLocked(GITHUB.toString());
            store.poll();
            filesFailure = null;
            tokenAsks.set(0);
            // No board is read in between, so the store still knows the vault as locked.
            assertThat(store.board().faults()).contains(StoreException.VaultLocked.FAULT);
            taken();
            assertThat(tokenAsks.get()).as("asked anew, round %s", round).isEqualTo(1);
            taken();
            assertThat(tokenAsks.get()).as("then held, round %s", round).isEqualTo(1);
        }
        filesAsks.set(0);
        save();
        assertThat(filesAsks.get()).as("the files asked anew").isPositive();
    }

    /** Takes the token as a save does. */
    private void taken() {
        final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            tokens.token(GITHUB);
        } finally {
            call.close();
        }
    }

    @Test
    void aClosedProjectDropsTheTokenAndItsFiles() {
        // Harm: a token held for a project nobody has open.
        held();
        store.retire();
        final CallHold call = Objects.requireNonNull(CallHold.open(nanos::get));
        try {
            tokens.token(GITHUB);
        } finally {
            call.close();
        }
        assertThat(tokenAsks.get()).as("asked anew").isEqualTo(1);
        refreshes.forEach(Runnable::run);
        assertThat(List.of(tokenAsks.get(), filesAsks.get()))
                .as("no refresh after the closing")
                .containsExactly(1, 0);
    }

    @Test
    void aRefusedTokenIsAskedAgainByTheNextSave() {
        // Harm: a token the tracker refused sent again for the bound.
        held();
        writeFailure =
                new org.fuin.porelo.issues.api.TrackerException(
                        new org.fuin.porelo.issues.api.Failure.CredentialRefused("refused"));
        assertThatThrownBy(this::save).as("the refused save").isInstanceOf(RuntimeException.class);
        writeFailure = null;
        assertThat(tokenAsks.get()).as("the failed save took the token held").isZero();
        save();
        assertThat(tokenAsks.get()).as("asked by the next save, once").isEqualTo(1);
    }

    @Test
    void anIdleProjectAsksNobodyAndASaveIsRefreshedOnce() {
        // Harm: the helper asked for a project nobody saves in.
        store.board();
        assertThat(refreshes).as("a board read alone").isEmpty();
        save();
        save();
        assertThat(refreshes).as("one refresh for two saves").hasSize(1);
        tokenAsks.set(0);
        filesAsks.set(0);
        refreshes.getFirst().run();
        assertThat(List.of(tokenAsks.get(), filesAsks.get())).containsExactly(1, 1);
        assertThat(refreshes).hasSize(1);
        save();
        assertThat(List.of(tokenAsks.get(), filesAsks.get()))
                .as("the save after the refresh asks nobody")
                .containsExactly(1, 1);
    }

    @Test
    void aFailedSavesTokenIsScrubbedWithoutAskingAgainAndIsInNoWordsOrTextForm() {
        // Harm: the token the failed call carried left in its words, as one asked later was
        // scrubbed instead.
        held();
        final List<Throwable> failures = new ArrayList<>();
        final String held = carried.getLast();
        writeFailure =
                new org.fuin.porelo.issues.api.TrackerException(
                        new org.fuin.porelo.issues.api.Failure.Unreachable("echo " + held));
        // Another thread finds the vault locked before the failure is told.
        overtaken = true;
        assertThatThrownBy(this::save).satisfies(failures::add);
        for (Throwable each = failures.getFirst(); each != null; each = each.getCause()) {
            assertThat(String.valueOf(each.getMessage())).doesNotContain(TOKEN);
        }
        assertThat(failures.getFirst().getMessage()).contains("[redacted]");
        assertThat(tokenAsks.get()).as("no ask to scrub").isZero();
        assertThat(Set.of(tokens.toString(), store.toString()))
                .noneMatch(text -> text.contains(TOKEN));
    }

    @Test
    void aFailedReloadScrubsTheTokenItCarriedAndAsksForNoOther() {
        // Harm: a read's own token left in its words, as one asked later was scrubbed instead;
        // or a fault of the planner's own kept for the log with the token its words repeat.
        readFailure = () -> new IllegalStateException("echo " + read.getLast());
        assertThatThrownBy(store::refresh)
                .as("a fault of the planner's own, kept as the cause in scrubbed words")
                .isInstanceOf(StoreException.Fault.class)
                .satisfies(
                        e -> {
                            for (Throwable each = e; each != null; each = each.getCause()) {
                                assertThat(String.valueOf(each.getMessage())).doesNotContain(TOKEN);
                            }
                            assertThat(e.getCause())
                                    .hasMessageStartingWith("IllegalStateException: echo ")
                                    .hasMessageContaining("[redacted]");
                        });
        assertThat(tokenAsks.get()).as("the read's own ask alone").isEqualTo(1);
    }

    @Test
    void aTrackersFailureOfAReloadIsToldInWordsFreeOfTheTokenItCarried() {
        // Harm: the tracker's words for a failed read repeat the token, and the refusal hands
        // them to the window and the log.
        readFailure =
                () ->
                        new org.fuin.porelo.issues.api.TrackerException(
                                new org.fuin.porelo.issues.api.Failure.Unreachable(
                                        "echo " + read.getLast()));
        assertThatThrownBy(store::refresh)
                .isInstanceOf(StoreException.Unreachable.class)
                .hasMessageContaining("[redacted]")
                .satisfies(e -> assertThat(String.valueOf(e.getMessage())).doesNotContain(TOKEN));
    }

    @Test
    void aRateLimitKeptForLaterCallsIsToldToThemInWordsFreeOfTheTokenItCarried() {
        // Harm: the tracker's words for a limit kept raw and told by a later call, which holds
        // another token or none, so the first call's token reaches the window.
        store.refresh();
        readFailure =
                () ->
                        new org.fuin.porelo.issues.api.TrackerException(
                                new org.fuin.porelo.issues.api.Failure.RateLimited(
                                        Duration.ofMinutes(10), "echo " + read.getLast()));
        assertThatThrownBy(store::refresh).isInstanceOf(StoreException.Unreachable.class);
        readFailure = null;

        assertThat(store.board().faults())
                .as("the board a later call serves, beside the limit kept")
                .anySatisfy(fault -> assertThat(fault).contains("[redacted]"))
                .allSatisfy(fault -> assertThat(fault).doesNotContain(TOKEN));
    }

    @Test
    void aTrackersFailureOfAFirstReadOnItsOwnThreadIsToldInWordsFreeOfTheTokenItCarried() {
        // Harm: the thread that loads a board scrubs nothing of the tracker's words.
        readFailure =
                () ->
                        new org.fuin.porelo.issues.api.TrackerException(
                                new org.fuin.porelo.issues.api.Failure.Internal(
                                        "echo " + read.getLast()));
        assertThatThrownBy(store::board)
                .satisfies(
                        e -> {
                            for (Throwable each = e; each != null; each = each.getCause()) {
                                assertThat(String.valueOf(each.getMessage())).doesNotContain(TOKEN);
                            }
                        });
    }

    @Test
    void aFailedFirstReadOnItsOwnThreadScrubsTheTokenItCarried() {
        // Harm: the thread that loads a board has no call, so nothing is known to scrub.
        readFailure = () -> new IllegalStateException("echo " + read.getLast());
        assertThatThrownBy(store::board)
                .satisfies(
                        e -> {
                            for (Throwable each = e; each != null; each = each.getCause()) {
                                assertThat(String.valueOf(each.getMessage())).doesNotContain(TOKEN);
                            }
                        });
        assertThat(tokenAsks.get()).as("the read's own ask alone").isEqualTo(1);
    }

    @Test
    void aReadThatFailsBeforeItTookATokenAsksForNone() {
        // Harm: the helper asked, and its prompt shown, only to clean words that carry no token.
        filesFailure = new IllegalStateException("no files");
        assertThatThrownBy(store::poll).isInstanceOf(StoreException.class);
        assertThat(tokenAsks.get()).isZero();
    }
}
