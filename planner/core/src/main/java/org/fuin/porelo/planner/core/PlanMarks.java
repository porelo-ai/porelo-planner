package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanMark;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The {@code Plan} field on the tracker, which tells every planner which plan holds an issue: a
 * plan is released only once its mark, this planner's host id and the plan's id, stands on each of
 * its issues, written through the store's field write checked against the board the release was
 * judged on; once the plan ended, the mark is cleared on each of its issues not built, and a built
 * issue keeps it. A mark that names another host is never written over nor cleared.
 */
final class PlanMarks {

    private final PlanningStore store;
    private final CommandQueue queue;
    private final Supplier<String> host;
    private final Consumer<String> told;

    /** The ended plans this planner cleared since it started, by id, never looked at again. */
    private final Set<String> cleared = ConcurrentHashMap.newKeySet();

    /**
     * The marks of one planner.
     *
     * @param store the planning store
     * @param queue the project's command queue, which writes the marks
     * @param host gives this planner's host id; it fails when the id cannot be read
     * @param told takes one line per mark that was left on an issue
     */
    PlanMarks(
            final PlanningStore store,
            final CommandQueue queue,
            final Supplier<String> host,
            final Consumer<String> told) {
        this.store = store;
        this.queue = queue;
        this.host = host;
        this.told = told;
    }

    /**
     * Releases a draft behind its marks: the draft's mark is written on each of its issues that
     * lacks it, checked against the board the draft was judged on, and only then the release runs.
     * A mark that cannot be written leaves the draft unreleased: a running plan holds a mark on
     * every one of its issues, so no other planner takes one of them; the person releases again on
     * the board read anew. A release refused after the marks were written clears them again.
     *
     * @param draft the draft as judged
     * @param board the board the draft was judged on
     * @param release starts the draft as a running plan
     * @param <T> what the release answers
     * @return what the release answered
     * @throws StoreException {@code NotSavable} for an issue whose field names another plan, or the
     *     store's refusal of a mark; the draft is not released
     * @throws RuntimeException the release's own refusal, after the marks it wrote were cleared
     */
    <T> T released(final Plan draft, final Board board, final Supplier<T> release) {
        final String mark = new PlanMark(host.get(), draft.id()).text();
        final Map<String, String> marks = new LinkedHashMap<>();
        for (final String id : draft.scope().ids()) {
            final Issue issue =
                    board.issue(id).orElseThrow(() -> new StoreException.NoSuchIssue(id));
            final @Nullable String held = issue.plan();
            if (mark.equals(held)) {
                continue;
            }
            if (held != null && !held.isBlank()) {
                // Never written over: the field is another plan's claim on the issue, or a text
                // no planner wrote.
                throw new StoreException.NotSavable(
                        id, id + ": its Plan field names another plan, " + held);
            }
            marks.put(id, mark);
        }
        @Nullable Board marked = board;
        if (!marks.isEmpty()) {
            try {
                marked = written(Writes.plans(marks), board);
            } catch (final RuntimeException refused) {
                unmark(draft, mark, null, refused);
                throw refused;
            }
        }
        try {
            return release.get();
        } catch (final RuntimeException refused) {
            unmark(draft, mark, marked, refused);
            throw refused;
        }
    }

    /**
     * Clears the mark of this planner on each issue not built of each of its plans that ended: by
     * the person, by its time, built, or as a draft deleted. The plans are read first, and the host
     * id and the board only while an ended plan is left that this planner has not cleared since it
     * started; only the ended plans' own issues are looked up on the board, never the whole board.
     * An issue whose field names another host or another plan, an issue that is built, and the
     * issues of a plan that still runs, is a draft or cannot be read keep their field. Nothing is
     * written while no such mark stands. An ended plan is remembered as cleared once each of its
     * issues was found on the board and none is left to clear, and is not looked at again. It never
     * throws: a clear that failed, or a host id or a board that could not be read, is told, and the
     * next call tries again.
     *
     * @param plans reads each plan of this planner's project as last computed, by its id, null for
     *     none; a read throws {@link PlanStore.Unavailable} when the plan's files cannot be read
     * @return the issues whose mark was cleared; after a clear that failed, those the board read
     *     anew shows cleared
     */
    List<String> clearEnded(final Map<String, Supplier<@Nullable Plan>> plans) {
        final List<Plan> ended = new ArrayList<>();
        plans.forEach(
                (id, read) -> {
                    if (cleared.contains(id)) {
                        return;
                    }
                    final @Nullable Plan plan;
                    try {
                        plan = read.get();
                    } catch (final PlanStore.Unavailable unread) {
                        told.accept(
                                "The Plan field of plan "
                                        + id
                                        + " was not cleared: "
                                        + unread.getMessage());
                        return;
                    }
                    if (plan != null && plan.state() == PlanState.ENDED) {
                        ended.add(plan);
                    }
                });
        if (ended.isEmpty()) {
            return List.of();
        }
        final Board board;
        final String own;
        try {
            own = host.get();
            board = store.board();
        } catch (final RuntimeException unread) {
            told.accept("The Plan field of ended plans was not looked at: " + unread.getMessage());
            return List.of();
        }
        final Built built = new Built(board);
        final Map<String, String> clear = new LinkedHashMap<>();
        final List<String> settled = new ArrayList<>();
        for (final Plan plan : ended) {
            boolean whole = true;
            for (final String issue : plan.scope().ids()) {
                final @Nullable Issue held = board.issue(issue).orElse(null);
                if (held == null) {
                    whole = false;
                } else if (names(held, own, plan.id()) && !built.test(held.state())) {
                    clear.put(issue, "");
                }
            }
            if (whole) {
                settled.add(plan.id());
            }
        }
        if (clear.isEmpty()) {
            cleared.addAll(settled);
            return List.of();
        }
        try {
            written(Writes.plans(clear), board);
        } catch (final RuntimeException failed) {
            final List<String> done = reread(clear.keySet());
            told.accept(
                    "The Plan field of the issues "
                            + clear.keySet()
                            + " was not cleared"
                            + (done.isEmpty() ? "" : ", but on " + done)
                            + ": "
                            + failed.getMessage());
            return done;
        }
        cleared.addAll(settled);
        return List.copyOf(clear.keySet());
    }

    /**
     * The issues of a clear that failed whose field the board read anew shows empty, as a clear
     * held in part leaves some; none where the board cannot be read.
     */
    private List<String> reread(final java.util.Collection<String> issues) {
        final Board now;
        try {
            now = store.board();
        } catch (final RuntimeException unread) {
            return List.of();
        }
        final List<String> done = new ArrayList<>();
        for (final String id : issues) {
            now.issue(id).filter(issue -> issue.plan() == null).ifPresent(issue -> done.add(id));
        }
        return List.copyOf(done);
    }

    /**
     * Clears the mark of this planner on each issue not built of each of the plans given that
     * ended, as {@link #clearEnded(Map)} does.
     *
     * @param plans the plans of this planner's project
     * @return the issues whose mark was cleared
     */
    List<String> clearEnded(final List<Plans> plans) {
        final Map<String, Supplier<@Nullable Plan>> each = new LinkedHashMap<>();
        for (final Plans one : plans) {
            each.put(one.id(), one::plan);
        }
        return clearEnded(each);
    }

    /** Whether an issue's field names this host and the plan. */
    private static boolean names(final Issue issue, final String host, final String plan) {
        final @Nullable PlanMark mark = PlanMark.of(issue.plan());
        return mark != null && mark.names(host, plan);
    }

    /**
     * Clears a draft's mark on each of its issues that shows it, after its release failed, on the
     * board the marks left or else the store's; a clear that fails is added to the failure and
     * told, and the issues keep the mark of the draft.
     */
    private void unmark(
            final Plan draft,
            final String mark,
            final @Nullable Board known,
            final RuntimeException failure) {
        final Map<String, String> clear = new LinkedHashMap<>();
        try {
            final Board board = known != null ? known : store.board();
            for (final String id : draft.scope().ids()) {
                board.issue(id)
                        .filter(issue -> mark.equals(issue.plan()))
                        .ifPresent(issue -> clear.put(id, ""));
            }
            if (!clear.isEmpty()) {
                written(Writes.plans(clear), board);
            }
        } catch (final RuntimeException left) {
            failure.addSuppressed(left);
            told.accept(
                    "The Plan field of the draft "
                            + draft.id()
                            + " stays on "
                            + clear.keySet()
                            + ": "
                            + left.getMessage());
        }
    }

    /**
     * Writes the marks through the queue, holding no lock, checked against the board they were
     * judged on, and answers the board after them, or null where the store could not answer one.
     */
    private @Nullable Board written(final Writes writes, final Board board) {
        final CommandGroup group =
                RunCommands.group(
                        UUID.randomUUID().toString(),
                        "",
                        writes,
                        Basis.of(board),
                        Recheck.none(),
                        board,
                        // A mark moves no issue, so it ends no building.
                        java.util.Map.of());
        return switch (queue.submit(group)) {
            case CommandOutcome.Done done -> done.board();
            case CommandOutcome.Refused refused -> throw RunSaves.passedOn(refused.cause());
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten()
                            ? RunSaves.heldInPart(held)
                            : new StoreException.Busy("");
        };
    }

    /**
     * Whether an issue is built: it stands in the review state or later, a closed state that is not
     * a rejection included; with no rule from the workflow, in its first closed state alone.
     */
    private static final class Built {

        private final Workflow workflow;
        private final @Nullable StoryState rule;

        Built(final Board board) {
            this.workflow = board.workflow();
            final List<String> closed = workflow.closed();
            this.rule =
                    StoryState.of(
                                    workflow,
                                    closed.isEmpty() ? List.of() : closed.subList(1, closed.size()))
                            .orElse(null);
        }

        boolean test(final String state) {
            final @Nullable StoryState given = rule;
            if (given != null) {
                return given.reviewOrLater(state);
            }
            return !workflow.closed().isEmpty() && workflow.closed().getFirst().equals(state);
        }
    }
}
