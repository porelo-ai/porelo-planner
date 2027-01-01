package org.fuin.porelo.planner.store.tracker;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.jspecify.annotations.Nullable;

/**
 * A project whose board is kept by a tracker in memory and read through the issues interface, each
 * read counted: one story with one issue under it, in one repository of the project.
 */
final class TrackerBoards {

    static final String FORGE = "https://github.com";

    static final String OWNER = "example-org";

    static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    /** The story's id on the planner's board. */
    static final String STORY_ID = "example-project#1";

    /** The issue's id on the planner's board. */
    static final String ISSUE_ID = "example-project#2";

    static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished", "Rejected"),
                    List.of(
                            new Workflow.Phase(
                                    "All", List.of("Idea", "Backlog", "Finished", "Rejected"))),
                    List.of("Finished", "Rejected"));

    final MemoryTracker memory =
            new MemoryTracker(
                    WORKFLOW.states(), new ScopeRef(FORGE + "/" + OWNER + "/example-project"));

    final CountingTracker counting = new CountingTracker(memory);

    /** Tells the time a tracker's wait is counted from; a test may set its own. */
    java.time.InstantSource clock = java.time.InstantSource.system();

    /** The monotonic clock what is held across calls ages by; a test may set its own. */
    java.util.function.LongSupplier nanos = System::nanoTime;

    /** Runs once before the next read by name the store makes, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable Runnable> beforeIssuesRead =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Thrown once by the next execute in place of sending it, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable RuntimeException> executeThrows =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Runs once right before the next execute is sent, after every read of its save, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable Runnable> beforeExecute =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Rewrites the next execute's answer once, as a tracker that answers otherwise would. */
    final java.util.concurrent.atomic.AtomicReference<
                    java.util.function.@Nullable UnaryOperator<List<BatchResult>>>
            executeAnswered = new java.util.concurrent.atomic.AtomicReference<>();

    /** How many batches the next execute sends, the rest answered without being sent, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable Integer> executeSends =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Refuses the commands it names while the others of the same request stand, as GitHub does
     * where it limits only the making of content.
     */
    java.util.function.Predicate<org.fuin.porelo.issues.api.command.Command> refuses = one -> false;

    /** Runs once after the next look the store makes has been answered, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable Runnable> afterLook =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Runs once after the next whole read the store makes has been answered, when set. */
    final java.util.concurrent.atomic.AtomicReference<@Nullable Runnable> afterWholeRead =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * The tracker the store reads through: the counting one, with the hook before a read by name
     * and the hook after a whole read.
     */
    private final IssueTracker served =
            new IssueTracker() {
                @Override
                public <R> R read(final View<R> view, final Progress progress) {
                    if (view instanceof View.Issues) {
                        final Runnable hook = beforeIssuesRead.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                    }
                    final R answer = counting.read(view, progress);
                    if (view instanceof View.ChangedSince) {
                        final Runnable hook = afterLook.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                    }
                    if (view instanceof View.WholeBoard || view instanceof View.Reload) {
                        final Runnable hook = afterWholeRead.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                    }
                    return answer;
                }

                @Override
                public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
                    final Runnable first = beforeExecute.getAndSet(null);
                    if (first != null) {
                        first.run();
                    }
                    final RuntimeException fails = executeThrows.getAndSet(null);
                    if (fails != null) {
                        throw fails;
                    }
                    final java.util.function.UnaryOperator<List<BatchResult>> answers =
                            executeAnswered.getAndSet(null);
                    final Integer sends = executeSends.getAndSet(null);
                    final List<BatchResult> results = new java.util.ArrayList<>();
                    if (sends == null) {
                        results.addAll(refusing(batches, within));
                    } else {
                        results.addAll(counting.execute(batches.subList(0, sends), within));
                        batches.subList(sends, batches.size())
                                .forEach(
                                        unsent ->
                                                results.add(
                                                        new BatchResult.Conflict(
                                                                unsent.id(), Map.of(), List.of())));
                    }
                    return answers == null ? results : answers.apply(results);
                }
            };

    /** Sends the batches, or each without the commands refused, which are answered so. */
    private List<BatchResult> refusing(final List<Batch> batches, final Duration within) {
        return batches.stream().flatMap(batch -> batch.commands().stream()).noneMatch(refuses)
                ? counting.execute(batches, within)
                : batches.stream().map(batch -> refusing(batch, within)).toList();
    }

    /** Sends a batch without the commands refused, which are answered so. */
    private BatchResult refusing(final Batch batch, final Duration within) {
        final List<org.fuin.porelo.issues.api.command.Command> taken =
                batch.commands().stream().filter(one -> !refuses.test(one)).toList();
        if (taken.size() == batch.commands().size()) {
            return counting.execute(List.of(batch), within).getFirst();
        }
        final Map<org.fuin.porelo.issues.api.model.CommandId, CommandResult> by =
                new java.util.HashMap<>();
        List<org.fuin.porelo.issues.api.model.Issue> issues = List.of();
        if (!taken.isEmpty()) {
            final BatchResult answered =
                    counting.execute(
                                    List.of(new Batch(batch.id(), batch.expectations(), taken)),
                                    within)
                            .getFirst();
            if (!(answered instanceof BatchResult.Written written)) {
                return answered;
            }
            written.commands().forEach(each -> by.put(each.command(), each));
            issues = written.issues();
        }
        return new BatchResult.Written(
                batch.id(),
                batch.commands().stream()
                        .map(
                                one ->
                                        by.getOrDefault(
                                                one.id(),
                                                new CommandResult.Failed(
                                                        one.id(),
                                                        new Failure.RateLimited(
                                                                Duration.ofSeconds(60),
                                                                "was submitted too quickly"))))
                        .toList(),
                Map.of(),
                Map.of(),
                issues);
    }

    final IssueRef story;

    final IssueRef issue;

    /** Seeds the story and its issue. */
    TrackerBoards() {
        story = memory.seed("The story", "Backlog");
        issue = memory.seed("The issue", "Idea");
        memory.asPerson(
                story,
                entry -> {
                    entry.type = IssueMapping.STORY_TYPE;
                    entry.children = new java.util.ArrayList<>(List.of(issue));
                });
        memory.asPerson(issue, entry -> entry.parent = story);
    }

    /**
     * Closes an issue and archives its item, as a tracker does with finished work: the item leaves
     * the board, and the issue tells that it is archived.
     */
    static void archive(final MemoryTracker memory, final IssueRef ref) {
        memory.asPerson(
                ref,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.COMPLETED;
                    entry.onBoard = false;
                    entry.column = null;
                    entry.archived = true;
                });
    }

    /** The project's files as the store opened reads them, for a reader alone. */
    static ProjectConfig config() {
        return new ProjectConfig(
                        URI.create(FORGE),
                        OWNER,
                        "c0ffee0",
                        WORKFLOW,
                        ProjectRepository.named(List.of("example-project")),
                        Map.of(),
                        Map.of())
                .withOptions(MemoryTracker.PRIORITIES);
    }

    /** A reader of the board alone, through the counting tracker. */
    TrackerBoardReader reader() {
        return new TrackerBoardReader(
                counting, BOARD, states -> states.isEmpty() ? null : states.get(0));
    }

    /**
     * Opens the project's store with the opener that reads and writes through the issues interface
     * alone, its board opened on the counting tracker.
     */
    PlanningStore storeThroughInterface() {
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        OWNER,
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of("example-project")),
                        WORKFLOW,
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.get(0),
                        "github",
                        BOARD);
        return new IssuesStoreOpener(
                        new org.fuin.porelo.planner.store.TokenHold(
                                origin -> "invented-token-0123456789", Duration.ofMinutes(1)),
                        (access, board) -> served,
                        Duration.ofSeconds(2))
                // The labels' first read on the answer's thread, so the reads a test counts
                // never meet one running beside them.
                .labelling(Runnable::run)
                .open(project, () -> project);
    }

    /** Opens the project's store, its board read through the counting tracker. */
    PlanningStore store() {
        return store(new java.util.concurrent.atomic.AtomicReference<>());
    }

    /**
     * Opens the project's store, its files as the reference holds them at each read: set to the
     * files it opened with, for a test to change.
     */
    PlanningStore store(final java.util.concurrent.atomic.AtomicReference<TrackedProject> files) {
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        OWNER,
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of("example-project")),
                        WORKFLOW,
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.get(0),
                        "github",
                        BOARD);
        files.set(project);
        final IssuesStoreOpener opener =
                new IssuesStoreOpener(
                        new org.fuin.porelo.planner.store.TokenHold(
                                origin -> "invented-token-0123456789", Duration.ofMinutes(1)),
                        (access, board) -> served,
                        Duration.ofSeconds(2));
        // The labels' first read on the answer's thread, so the reads a test counts never meet
        // one running beside them.
        return opener.labelling(Runnable::run)
                .clocked(() -> clock.instant())
                .timed(() -> nanos.getAsLong())
                .open(project, () -> java.util.Objects.requireNonNull(files.get()));
    }
}
