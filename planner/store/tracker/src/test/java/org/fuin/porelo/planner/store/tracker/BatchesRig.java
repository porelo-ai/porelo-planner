package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.PriorityOptions;

/**
 * A memory tracker, a workflow and the planner's commands made short, for the tests of the mapping
 * from commands to batches; the planner's id of an issue is its tracker reference.
 */
final class BatchesRig {

    static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Backlog", "Doing", "Done", "Rejected"),
                    List.of(),
                    List.of("Done", "Rejected"));

    final MemoryTracker tracker = new MemoryTracker(WORKFLOW.states());

    /** The rank every new item is given, so a test knows what to expect. */
    static final int RANK = 7;

    /** Seeds a story on the board, of the issue type Story. */
    IssueRef story(final String title) {
        final IssueRef ref = tracker.seed(title, null);
        tracker.asPerson(
                ref,
                entry -> {
                    entry.type = IssueMapping.STORY_TYPE;
                    entry.onBoard = true;
                });
        return ref;
    }

    /**
     * The board a store would hold of what the window saw: each issue on the tracker's board in its
     * column, the first state for none, each story with its sub-issues; an issue off the board is
     * no item of it.
     */
    static Board board(final Seen seen) {
        final List<Story> stories = new ArrayList<>();
        final List<org.fuin.porelo.planner.store.Issue> issues = new ArrayList<>();
        for (final String id : new java.util.TreeSet<>(seen.ids())) {
            final Issue item = seen.issue(id);
            if (!item.onBoard()) {
                continue;
            }
            if (IssueMapping.STORY_TYPE.equals(item.type())) {
                final String state =
                        item.open()
                                ? WORKFLOW.states().getFirst()
                                : item.closeReason() == CloseReason.NOT_PLANNED
                                        ? WORKFLOW.closed().getLast()
                                        : WORKFLOW.closed().getFirst();
                stories.add(
                        new Story(
                                id,
                                item.title(),
                                state,
                                "Medium",
                                null,
                                seen.childrenOf(id),
                                "",
                                null));
            } else {
                final List<String> blockers = new ArrayList<>();
                item.blockedBy().forEach(ref -> blockers.add(seen.idOf(ref)));
                final IssueRef parent = item.parent();
                issues.add(
                        new org.fuin.porelo.planner.store.Issue(
                                id,
                                "memory",
                                item.title(),
                                item.column() == null
                                        ? WORKFLOW.states().getFirst()
                                        : item.column(),
                                null,
                                blockers.stream().filter(java.util.Objects::nonNull).toList(),
                                parent == null ? null : seen.idOf(parent),
                                null,
                                "Text"));
            }
        }
        return new Board(
                new Revision("r"),
                WORKFLOW,
                stories,
                issues,
                ProjectRepository.named(List.of("memory", "other")));
    }

    /** Reads the issues as the window would have seen them. */
    Seen seen(final IssueRef... refs) {
        return Seen.byReference(tracker.read(new View.Issues(List.of(refs), Set.of())));
    }

    Batches batches(final Seen seen) {
        return batches(seen, true);
    }

    /** The mapping on a tracker that keeps the priorities given as its options. */
    Batches batches(final Seen seen, final PriorityOptions options) {
        return new Batches(
                seen,
                WORKFLOW,
                repository -> tracker.scope(),
                tracker.scope(),
                (story, priority) -> RANK,
                options);
    }

    /** The mapping on a board that holds the field Plan or not. */
    Batches batches(final Seen seen, final boolean planField) {
        return new Batches(
                seen,
                WORKFLOW,
                repository -> tracker.scope(),
                tracker.scope(),
                (story, priority) -> RANK,
                MemoryTracker.PRIORITIES,
                planField,
                org.fuin.porelo.planner.store.Takes.ALL.withPriorities(
                        MemoryTracker.PRIORITIES.words()),
                StoryColumns.NONE);
    }

    /** The one batch a plan holds. */
    static Batch only(final Batches.Plan plan) {
        if (plan.batches().size() != 1) {
            throw new AssertionError("Expected one batch, found " + plan.batches().size());
        }
        return plan.batches().getFirst().batch();
    }

    /** The parts a batch expects, by issue. */
    static Map<IssueRef, Set<Part>> expected(final Batch batch) {
        final Map<IssueRef, Set<Part>> parts = new java.util.LinkedHashMap<>();
        for (final Expectation expectation : batch.expectations()) {
            parts.put(expectation.issue(), expectation.parts());
        }
        return parts;
    }

    static Set<Part> parts(final Part... parts) {
        return Set.of(parts);
    }

    static Issue issue(final MemoryTracker tracker, final IssueRef ref) {
        return tracker.read(new View.Issues(ref)).issue(ref).orElseThrow();
    }

    static Command.Write move(final String id, final String state) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                Basis.none(),
                Recheck.none());
    }

    static Command.Write moveReading(final String id, final String state, final String... from) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                Basis.none(),
                new Recheck(
                        Set.of(Recheck.Need.BLOCKERS),
                        Set.copyOf(Arrays.asList(from)),
                        dependencies -> {}));
    }

    static Command.Write worker(final String id, final Worker worker) {
        return new Command.Write(
                "worker-" + id,
                id,
                new Writes(Map.of(), Map.of(), Map.of(id, worker), Map.of()),
                Basis.none(),
                Recheck.none());
    }

    /** The comments of the issues named, each read alone as the tracker answers them. */
    static Map<IssueRef, List<org.fuin.porelo.issues.api.model.Comment>> comments(
            final BatchesRig rig, final Set<IssueRef> refs) {
        final Map<IssueRef, List<org.fuin.porelo.issues.api.model.Comment>> read =
                new java.util.LinkedHashMap<>();
        for (final IssueRef ref : refs) {
            read.put(ref, rig.tracker.read(new View.Comments(ref)));
        }
        return read;
    }

    /** A plan's tools: what the window saw of some issues and the mapping built on it. */
    static final class Plans {

        final Seen seen;

        final Batches batches;

        Plans(final BatchesRig rig, final IssueRef... refs) {
            this.rig = rig;
            this.seen = rig.seen(refs);
            this.batches = rig.batches(seen);
        }

        /** The board the store holds; null for the one {@link BatchesRig#board} gives. */
        @org.jspecify.annotations.Nullable Board held;

        Board board() {
            final Board given = held;
            return given == null ? BatchesRig.board(seen) : given;
        }

        /** Plans the commands, with the comments they need read as a store would read them. */
        Batches.Plan plan(final Command... commands) {
            final List<Command> list = List.of(commands);
            return batches.plan(list, board(), comments(rig, batches.commentsNeeded(list)));
        }

        Batches.Plan planResult(
                final StageResult result,
                final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable StageEntry
                        entry) {
            final String issue = result.ids().getFirst();
            return plan(
                    new Command.SaveResult(
                            "result", issue, result, entry, Basis.none(), Recheck.none()));
        }

        private final BatchesRig rig;
    }
}
