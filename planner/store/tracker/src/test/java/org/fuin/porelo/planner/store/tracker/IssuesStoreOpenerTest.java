package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IssuesStoreOpenerTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    /** How often the person's token was asked of its source. */
    private final AtomicInteger asked = new AtomicInteger();

    private final TokenHold tokens =
            new TokenHold(
                    origin -> {
                        asked.incrementAndGet();
                        return "invented-token-0123456789";
                    },
                    Duration.ofMinutes(1));

    private final MemoryTracker memory = new MemoryTracker(List.of("Idea", "Finished"));

    private final CountingTracker counting = new CountingTracker(memory);

    /** How often a board's tracker was opened. */
    private final AtomicInteger opened = new AtomicInteger();

    private final IssuesStoreOpener opener =
            new IssuesStoreOpener(
                    tokens,
                    (access, board) -> {
                        opened.incrementAndGet();
                        return counting;
                    },
                    Duration.ofSeconds(1));

    private static TrackedProject project(final String board) {
        return project(URI.create("https://github.com"), board);
    }

    private static TrackedProject project(final URI forge, final String board) {
        return new TrackedProject(
                forge,
                "example-org",
                IssuesStoreOpener.KIND,
                ProjectRepository.named(List.of("example-project")),
                WORKFLOW,
                "c0ffee0",
                states -> null,
                "github",
                board);
    }

    // Harm: a planner.yml in a repository sends the person's token for the forge to a board on
    // another host, which reads it from the call.
    @Test
    void aBoardOnAnotherHostThanTheForgeIsRefused() {
        for (final String board :
                List.of(
                        "https://example.org/orgs/example-org/projects/7",
                        "https://github.com:8443/orgs/example-org/projects/7",
                        "https://github.com")) {
            final TrackedProject project = project(board);
            assertThatThrownBy(() -> opener.open(project, () -> project))
                    .as(board)
                    .isInstanceOf(StoreException.Unreadable.class)
                    .hasMessageContaining("another host");
        }
        assertThat(opened.get()).as("no tracker was opened").isZero();
        assertThat(asked.get()).as("no token was asked").isZero();
    }

    // Harm: a project on an Enterprise Server answering on a port of its own is refused as a
    // board on another host, though board and forge share the origin, port included.
    @Test
    void aBoardOnTheForgesOwnPortIsTaken() {
        final TrackedProject project =
                project(
                        URI.create("https://ghes.example:8443"),
                        "https://ghes.example:8443/orgs/example-org/projects/7");

        assertThatCode(() -> opener.open(project, () -> project)).doesNotThrowAnyException();
    }

    // Harm: a locked vault leaves the person's token held for adapter projects, so calls go on
    // with a token the person locked away.
    @Test
    void aLockedVaultDropsTheTokenHeld() {
        final URI forge = URI.create("https://github.com");
        tokens.token(forge);

        opener.vaultLocked();
        tokens.token(forge);

        assertThat(asked.get()).as("the token asked again after the vault was locked").isEqualTo(2);
    }

    // Harm: on a forge that names its repositories in another form than owner/name, the board opens
    // empty, a new issue is made in a scope the tracker does not have, and a link leads nowhere.
    @Test
    void aBoardWhoseScopesHaveAnotherFormOpensWithEveryIssue() {
        final ScopeRef scope =
                new ScopeRef("https://forge.example/projects/ORG/repos/example-project");
        final MemoryTracker other = new MemoryTracker(List.of("Idea", "Finished"), scope);
        other.seed("On the board", "Idea");
        other.seed("Off the board", null);
        final TrackedProject project =
                project(URI.create("https://forge.example"), "https://forge.example/boards/7");
        final PlanningStore store =
                new IssuesStoreOpener(tokens, (access, board) -> other, Duration.ofSeconds(1))
                        .labelling(task -> {})
                        .refreshing(task -> {})
                        .open(project, () -> project);

        final org.fuin.porelo.planner.store.Board board = store.board();

        assertThat(board.issues())
                .as("the issue on the board, by its repository of the project")
                .singleElement()
                .satisfies(
                        issue -> {
                            assertThat(issue.id()).isEqualTo("example-project#1");
                            assertThat(issue.link())
                                    .isEqualTo(URI.create(scope.value() + "/issues/1"));
                        });
        assertThat(board.unlisted())
                .as("the open issue off the board")
                .singleElement()
                .satisfies(
                        issue -> {
                            assertThat(issue.id()).isEqualTo("example-project#2");
                            assertThat(issue.link())
                                    .isEqualTo(URI.create(scope.value() + "/issues/2"));
                        });
        final List<Command> commands =
                List.of(
                        new Command.CreateIssue(
                                "make",
                                new NewIssue(
                                        "example-project",
                                        "Made here",
                                        "It is so.",
                                        null,
                                        Worker.AGENT,
                                        null,
                                        null,
                                        null,
                                        null,
                                        List.of(),
                                        null,
                                        Map.of()),
                                Basis.none(),
                                Recheck.none()));
        assertThat(
                        store.write(store.judgment(new CommandGroup("group", commands)), commands)
                                .commands())
                .as("an issue is made in the scope the tracker names")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(store.board().issue("example-project#3"))
                .as("the issue made, on the board")
                .isPresent();
    }

    /** The tracker whose issues lie in the project's own repository. */
    private final MemoryTracker ours =
            new MemoryTracker(
                    List.of("Idea", "Finished"),
                    new ScopeRef("https://github.com/example-org/example-project"));

    private final CountingTracker boarded = new CountingTracker(ours);

    /** The store over the memory tracker, whose limits name attachments or none. */
    private PlanningStore attaching(
            final IssueTracker tracker, final Schema.@Nullable Attachment attachment) {
        ours.declares(
                new Schema.Limits(256, 65536, 65536, 100, 50, 100, 50, attachment), null, null);
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        return new IssuesStoreOpener(tokens, (access, board) -> tracker, Duration.ofSeconds(1))
                .labelling(task -> {})
                .refreshing(task -> {})
                .open(project, () -> project);
    }

    private static final Schema.Attachment PICTURES =
            new Schema.Attachment(
                    Map.of("image/png", 10L),
                    10,
                    10,
                    List.of("image/png"),
                    List.of("https://files.example.org/a/"),
                    null);

    // Harm: a wrapper between the store and the adapter falls to the interface's default, so every
    // file is refused as not offered.
    @Test
    void anAttachmentGoesUpAndComesBackThroughEveryWrapper(@TempDir final Path folder)
            throws IOException {
        ours.seed("The issue", "Idea");
        final PlanningStore store = attaching(boarded, PICTURES);
        final Path file = Files.write(folder.resolve("up"), new byte[] {1, 0, -1});

        final String address = store.upload("example-project#1", file, "a.png", "image/png");
        final Path back = folder.resolve("back");
        final org.fuin.porelo.planner.store.FetchedAttachment fetched =
                store.fetch("example-project#1", address, back);

        assertThat(address).as("the tracker's address").startsWith("https://files.example.org/a/");
        assertThat(ours.attached)
                .as("the issue, name and type the tracker was given")
                .singleElement()
                .asString()
                .isEqualTo("example-org/example-project#1 a.png image/png");
        assertThat(back).as("the bytes").hasBinaryContent(new byte[] {1, 0, -1});
        assertThat(fetched)
                .isEqualTo(
                        new org.fuin.porelo.planner.store.FetchedAttachment("a.png", "image/png"));
        assertThat(store.attachmentLimits()).as("what it takes").isPresent();
        assertThat(store.fetch("example-project#1", address + "9", folder.resolve("none")))
                .as("one the tracker does not hold")
                .isNull();
    }

    // Harm: a tracker without attachments answers an internal error instead of not offered.
    @Test
    void aTrackerWithoutAttachmentsOffersNone(@TempDir final Path folder) throws IOException {
        ours.seed("The issue", "Idea");
        final PlanningStore store = attaching(boarded, null);
        final Path file = Files.write(folder.resolve("up"), new byte[] {1});

        assertThat(store.attachmentLimits()).isEmpty();
        assertThatThrownBy(() -> store.upload("example-project#1", file, "a.png", "image/png"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(
                        () ->
                                store.fetch(
                                        "example-project#1",
                                        "https://files.example.org/a/1",
                                        folder.resolve("back")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    // Harm: while 25 MB go up, no save is written and no change is seen on the board.
    @Test
    void aTransferHoldsUpNoOtherCallOfTheBoard(@TempDir final Path folder) throws Exception {
        ours.seed("The issue", "Idea");
        final java.util.concurrent.CountDownLatch began =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch goesOn =
                new java.util.concurrent.CountDownLatch(1);
        final IssueTracker slow =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        return boarded.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        return boarded.execute(batches, within);
                    }

                    @Override
                    public URI attach(
                            final org.fuin.porelo.issues.api.model.IssueRef issue,
                            final Path file,
                            final String name,
                            final String contentType) {
                        began.countDown();
                        try {
                            goesOn.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return URI.create("https://files.example.org/a/1");
                    }
                };
        final PlanningStore store = attaching(slow, PICTURES);
        store.board();
        final Path file = Files.write(folder.resolve("up"), new byte[] {1});
        final java.util.concurrent.CompletableFuture<String> upload =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> store.upload("example-project#1", file, "a.png", "image/png"));
        try {
            assertThat(began.await(20, java.util.concurrent.TimeUnit.SECONDS))
                    .as("the upload is under way")
                    .isTrue();
            assertThat(java.util.concurrent.CompletableFuture.supplyAsync(store::refresh))
                    .as("a read of the board meanwhile")
                    .succeedsWithin(Duration.ofSeconds(20));
        } finally {
            goesOn.countDown();
        }
        assertThat(upload)
                .succeedsWithin(Duration.ofSeconds(20))
                .isEqualTo("https://files.example.org/a/1");
    }

    /** A write's real tracker boundary supplies timing without help from the tracker. */
    @Test
    void aWriteSeparatesItsFilesReadAndItsTrackerCallsWithoutAddingCalls() {
        // Harm: a real adapter's calls disappear from the log even though a timed fake logs them.
        final AtomicLong nanos = new AtomicLong();
        final MemoryTracker tracker =
                new MemoryTracker(
                        List.of("Idea", "Finished"),
                        new ScopeRef("https://github.com/example-org/example-project"));
        final CountingTracker adapter = new CountingTracker(tracker);
        final IssueTracker timed =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        nanos.addAndGet(7_000);
                        return adapter.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        nanos.addAndGet(13_000);
                        return adapter.execute(batches, within);
                    }
                };
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        tracker.seed("The issue", "Idea");
        final PlanningStore store =
                new IssuesStoreOpener(tokens, (access, board) -> timed, Duration.ofSeconds(1))
                        .timed(nanos::get)
                        .refreshing(task -> {})
                        .labelling(Runnable::run)
                        .open(
                                project,
                                () -> {
                                    nanos.addAndGet(11_000);
                                    return project;
                                });
        store.board();
        adapter.reset();
        nanos.addAndGet(TrackerStore.HOLD_BOUND.toNanos() + 1);
        final String id = "example-project#1";
        final List<Command> commands =
                List.of(
                        new Command.Write(
                                "move",
                                id,
                                new Writes(Map.of(id, "Finished"), Map.of(), Map.of(), Map.of()),
                                Basis.none(),
                                new Recheck(
                                        Set.of(Recheck.Need.BLOCKERS), Set.of(id), read -> {})));
        final CallPhases phases = CallPhases.open(nanos::get);
        final String line;
        try {
            final GroupWritten written =
                    store.write(store.judgment(new CommandGroup("group", commands)), commands);
            assertThat(written.commands())
                    .as("the write succeeds through the actual opener")
                    .singleElement()
                    .isInstanceOf(CommandWritten.Done.class);
        } finally {
            line = phases.end();
        }

        assertThat(adapter.reads())
                .as("one rules read, with no timing-only request")
                .singleElement()
                .isInstanceOf(View.Issues.class);
        assertThat(adapter.executes()).as("one execute, with no timing-only write").hasSize(1);
        assertThat(line)
                .as("the files and both operations have their own measured times")
                .contains(
                        "took 31 us",
                        "files helper 1 in 11 us",
                        "reads before 1 in 7 us",
                        "writes 1 in 13 us",
                        "tracker 2 calls 20 us [Issues 1 calls 7 us, execute 1 calls 13 us]")
                .endsWith("not named 0 us");

        tracker.failNextRead(new org.fuin.porelo.issues.api.Failure.Unreachable("No answer"));
        final CallPhases failed = CallPhases.open(nanos::get);
        final String failureLine;
        try {
            assertThatThrownBy(() -> store.refreshItem(id))
                    .as("timing preserves the tracker's refusal")
                    .isInstanceOf(StoreException.Unreachable.class)
                    .hasMessageContaining("No answer");
        } finally {
            failureLine = failed.end();
        }
        assertThat(failureLine)
                .as("a failed tracker call has its duration in this call alone")
                .contains("tracker 1 calls 7 us [Issues 1 calls 7 us]");
        assertThat(CallPhases.open(nanos::get).end())
                .as("a later call inherits no tracker totals")
                .contains("tracker 0 calls 0 us");
    }

    @Test
    void aPollOnAnAdapterThatLostItsCacheFillsItAndAsksAgain() throws InterruptedException {
        // Harm: after the adapter restarts, every poll fails on its empty cache and the board
        // stays unconfirmed until the person reloads it.
        final ColdCache restarting = new ColdCache(memory);
        final CountingTracker adapter = new CountingTracker(restarting);
        final IssuesStoreOpener cold =
                new IssuesStoreOpener(tokens, (access, board) -> adapter, Duration.ofSeconds(1));
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        final org.fuin.porelo.planner.store.PlanningStore store = cold.open(project, () -> project);
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        store.whenChanged(read::countDown);
        store.board();
        assertThat(read.await(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the labels read after the first board")
                .isTrue();
        restarting.drop();
        adapter.reset();

        store.poll();

        assertThat(adapter.reads())
                .as("the poll's reads: its question, the fill, its question again")
                .extracting(view -> view.getClass().getSimpleName())
                .containsExactly("ChangedSince", "WholeBoard", "ChangedSince");
    }

    @Test
    void anOpenerKeepsTheLabelsAndReadsThemOnceAtTheFirstReadThroughTheTracker()
            throws InterruptedException {
        // Harm: a project over the issues interface keeps no repository's labels, so no label
        // warning is shown, or reads them of another scope than the repository's, or at every
        // read of the board.
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        final org.fuin.porelo.planner.store.PlanningStore store =
                opener.open(project, () -> project);
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        store.whenChanged(read::countDown);

        store.board();
        assertThat(read.await(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the labels read after the first board")
                .isTrue();
        store.board();

        assertThat(store.keepsRepositoryLabels()).as("the repositories' labels kept").isTrue();
        assertThat(counting.reads(org.fuin.porelo.issues.api.view.View.Labels.class))
                .as("the labels read once, of the repository's own scope")
                .containsExactly(
                        new org.fuin.porelo.issues.api.view.View.Labels(
                                new org.fuin.porelo.issues.api.model.ScopeRef(
                                        "https://github.com/example-org/example-project")));
    }

    /**
     * A tracker whose board is read whole only once {@code go} is counted down.
     *
     * @param tracker what answers
     * @param reading counted down as the whole board is asked
     * @param go lets it answer
     */
    private record Hanging(
            IssueTracker tracker,
            java.util.concurrent.CountDownLatch reading,
            java.util.concurrent.CountDownLatch go)
            implements IssueTracker {

        @Override
        public <R> R read(final View<R> view, final Progress progress) {
            if (view instanceof View.WholeBoard) {
                reading.countDown();
                try {
                    if (!go.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new AssertionError("The read was never let go");
                    }
                } catch (final InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            return tracker.read(view, progress);
        }

        @Override
        public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
            return tracker.execute(batches, within);
        }
    }

    @Test
    void aReadOfOneBoardThatHangsHoldsUpNoSaveOfAnother() throws Exception {
        // Harm: one project's slow board stops the saves of every other project of the person.
        final String slow = "https://github.com/orgs/example-org/projects/7";
        final String other = "https://github.com/orgs/example-org/projects/8";
        final var reading = new java.util.concurrent.CountDownLatch(1);
        final var go = new java.util.concurrent.CountDownLatch(1);
        final MemoryTracker written =
                new MemoryTracker(
                        List.of("Idea", "Finished"),
                        new ScopeRef("https://github.com/example-org/example-project"));
        written.seed("The issue", "Idea");
        final IssuesStoreOpener both =
                new IssuesStoreOpener(
                        tokens,
                        (access, board) ->
                                board.value().equals(slow)
                                        ? new Hanging(memory, reading, go)
                                        : written,
                        Duration.ofSeconds(1));
        final TrackedProject first = project(slow);
        final TrackedProject second = project(other);
        final PlanningStore hanging = both.open(first, () -> first);
        final PlanningStore store = both.open(second, () -> second);
        final Thread read = new Thread(hanging::board);
        read.start();
        try {
            assertThat(reading.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    .as("the slow board is being read")
                    .isTrue();
            store.board();
            final String id = "example-project#1";
            final List<Command> commands =
                    List.of(
                            new Command.Write(
                                    "move",
                                    id,
                                    new Writes(
                                            Map.of(id, "Finished"), Map.of(), Map.of(), Map.of()),
                                    Basis.none(),
                                    Recheck.none()));

            final GroupWritten saved =
                    store.write(store.judgment(new CommandGroup("group", commands)), commands);

            assertThat(saved.commands())
                    .as("the other board's save, the slow one still being read")
                    .singleElement()
                    .isInstanceOf(CommandWritten.Done.class);
            assertThat(read.isAlive()).as("the slow read still stands").isTrue();
        } finally {
            go.countDown();
            read.join(Duration.ofSeconds(30));
        }
    }
}
