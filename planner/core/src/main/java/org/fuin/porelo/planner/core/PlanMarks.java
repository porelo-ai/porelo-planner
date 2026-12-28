package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanMark;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The {@code Plan} field on the tracker, which tells every planner which plan holds an issue: a
 * plan is released only once its mark, this planner's host id and the plan's id, stands on each of
 * its issues, written through the store's field write checked against the board the release was
 * judged on; once the plan ended, the mark is cleared on each of its issues not built, and a built
 * issue keeps it. A mark that names another host is never written over nor cleared.
 *
 * <p>Marks are ordinary saves of a plain text field, noted in the work record before they are sent:
 * the note names the group that writes them, under an id drawn anew for each attempt, since a save
 * made a second time under the same id is answered as written and never sent. A note whose release
 * did not come to be, as after a stop of the planner, is settled by {@link #settle()}; one whose
 * issues still join a running plan is {@link PlanJoins}' to finish first.
 */
final class PlanMarks {

    private final PlanningStore store;
    private final WorkRun.Record record;
    private final CommandQueue queue;
    private final Supplier<String> host;
    private final Function<String, @Nullable Plan> plans;
    private final Consumer<String> told;

    /** The ended plans this planner cleared since it started, by id, never looked at again. */
    private final Set<String> cleared = ConcurrentHashMap.newKeySet();

    /** The plans whose marks this process writes or settles now, by id: one thread at a time. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    /**
     * The marks of one planner.
     *
     * @param store the planning store
     * @param record the project's work record, which notes the marks being written
     * @param queue the project's command queue, which writes the marks
     * @param host gives this planner's host id; it fails when the id cannot be read
     * @param plans reads a plan as its journal keeps it by its id, null where nothing tells of it,
     *     which clears no mark; a read throws {@link PlanStore.Unavailable} when the plan's files
     *     cannot be read
     * @param told takes one line per mark that was left on an issue
     */
    PlanMarks(
            final PlanningStore store,
            final WorkRun.Record record,
            final CommandQueue queue,
            final Supplier<String> host,
            final Function<String, @Nullable Plan> plans,
            final Consumer<String> told) {
        this.store = store;
        this.record = record;
        this.queue = queue;
        this.host = host;
        this.plans = plans;
        this.told = told;
    }

    /**
     * Releases a draft behind its marks: the draft's mark is written on each of its issues that
     * lacks it, checked against the board the draft was judged on, and only then the release runs.
     * A mark that cannot be written leaves the draft unreleased: a running plan holds a mark on
     * every one of its issues, so no other planner takes one of them; the person releases again on
     * the board read anew. A release refused after the marks were written clears them again. The
     * marks are noted in the work record first, so a stop at any point leaves none unknown.
     *
     * @param draft the draft as judged
     * @param board the board the draft was judged on
     * @param release starts the draft as a running plan
     * @param <T> what the release answers
     * @return what the release answered
     * @throws StoreException {@code NotSavable} for an issue whose field names another plan, or the
     *     store's refusal of a mark, or {@code Busy} while the same draft is released or its marks
     *     are settled; the draft is not released
     * @throws WorkRefusal when the marks cannot be noted; nothing is written
     * @throws RuntimeException the release's own refusal, after the marks it wrote were cleared
     */
    <T> T released(final Plan draft, final Board board, final Supplier<T> release) {
        return released(draft, board, Map.of(), release);
    }

    /**
     * Releases a draft behind its marks as {@link #released(Plan, Board, Supplier)} does, and
     * writes the blockers its analysis set to the board after the marks and before the release
     * runs, each issue's blockers on the board and the draft's together, so every reader of the
     * board holds the issue back. A blocker write that is refused refuses the release as a refused
     * mark does: the marks are cleared again and nothing starts; a write refused part-way may leave
     * some of the blockers on the board.
     *
     * @param draft the draft as judged
     * @param board the board the draft was judged on
     * @param blockers the draft's blockers, by the issue's id
     * @param release starts the draft as a running plan
     * @param <T> what the release answers
     * @return what the release answered
     */
    <T> T released(
            final Plan draft,
            final Board board,
            final Map<String, List<String>> blockers,
            final Supplier<T> release) {
        final String mark = mark(draft.id());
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
        return alone(draft.id(), () -> released(draft, board, mark, marks, blockers, release));
    }

    /**
     * Runs an action as the only one of this process that writes or settles a plan's marks.
     *
     * @throws StoreException {@code Busy} while another does; nothing ran
     */
    <T> T alone(final String plan, final Supplier<T> action) {
        if (!busy.add(plan)) {
            throw new StoreException.Busy("");
        }
        try {
            return action.get();
        } finally {
            busy.remove(plan);
        }
    }

    /** The mark a plan of this planner writes on its issues. */
    String mark(final String plan) {
        return new PlanMark(host.get(), plan).text();
    }

    private <T> T released(
            final Plan draft,
            final Board board,
            final String mark,
            final Map<String, String> marks,
            final Map<String, List<String>> blockers,
            final Supplier<T> release) {
        final String group = UUID.randomUUID().toString();
        final Marking noted = noted(draft.id(), draft.scope().ids(), group, null);
        @Nullable Board marked = board;
        if (!marks.isEmpty()) {
            try {
                marked = written(group, Writes.plans(marks), board);
            } catch (final RuntimeException refused) {
                // Whether the queue keeps the group, only the queue can tell.
                unmark(draft.id(), noted, null, mark, null, refused);
                throw refused;
            }
        }
        final T answer;
        @Nullable Blocked written = null;
        try {
            written = blocked(draft.id(), blockers, marked == null ? board : marked);
            answer = release.get();
        } catch (final RuntimeException refused) {
            if (written != null) {
                unblocked(draft.id(), written, refused);
            }
            unmark(draft.id(), noted, group, mark, marked, refused);
            throw refused;
        }
        if (draft.scope().ids().containsAll(noted.issues())) {
            try {
                forget(draft.id(), noted);
            } catch (final RuntimeException kept) {
                // The plan runs: its note is dropped when the notes are looked at next.
                told.accept(
                        "The note of the marks of plan "
                                + draft.id()
                                + " stays: "
                                + kept.getMessage());
            }
        }
        return answer;
    }

    /**
     * Notes the marks about to be written, before any is sent. What an earlier attempt left is kept
     * with it: its issues, and its groups that may still be written.
     *
     * @param joins what joins the running plan once the marks stand, or null for a release
     */
    Marking noted(
            final String plan,
            final List<String> marked,
            final String group,
            final Marking.@Nullable Joining joins) {
        return record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Set<String> issues = new LinkedHashSet<>(marked);
                    final List<String> groups = new ArrayList<>();
                    final @Nullable Marking before = snapshot.markings().get(plan);
                    if (before != null) {
                        issues.addAll(before.issues());
                        before.groups().stream().filter(id -> !ended(id)).forEach(groups::add);
                    }
                    groups.add(group);
                    final Marking note = new Marking(groups, List.copyOf(issues), joins);
                    session.write(with(snapshot, plan, note));
                    return note;
                });
    }

    /** Drops a note, unless another took its place. */
    private void forget(final String plan, final Marking note) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    if (!note.equals(snapshot.markings().get(plan))) {
                        return false;
                    }
                    session.write(with(snapshot, plan, null));
                    return true;
                });
    }

    /** The record at its next generation with a plan's note, or null for none. */
    static Snapshot with(final Snapshot snapshot, final String plan, final @Nullable Marking note) {
        final Map<String, Marking> markings = new LinkedHashMap<>(snapshot.markings());
        if (note == null) {
            markings.remove(plan);
        } else {
            markings.put(plan, note);
        }
        return snapshot.withMarkings(Math.addExact(snapshot.generation(), 1), markings);
    }

    /** Whether a group surely writes nothing any more; one kept refused is let go of. */
    private boolean ended(final String group) {
        return switch (queue.known(group)) {
            case CommandQueue.Known.Written _ -> true;
            case CommandQueue.Known.NeverTaken _ -> true;
            case CommandQueue.Known.Waiting _ -> false;
            case CommandQueue.Known.Untold _ -> queue.letGo(group);
        };
    }

    /** Whether a group of a noted release still waits for its turn. */
    boolean waits() {
        return record.latest().markings().values().stream()
                .flatMap(note -> note.groups().stream())
                .anyMatch(group -> queue.known(group) instanceof CommandQueue.Known.Waiting);
    }

    /**
     * Settles each noted release that did not come to be, as one a stop of the planner cut off:
     * clears the plan's mark on each noted issue, and drops the note once none is left and no group
     * of it may still be written. An issue of a plan that runs keeps its mark, and so does a built
     * one of an ended plan. A note whose issues still join a running plan is left alone. It does
     * nothing while nothing is noted and never throws: what is left is told and tried again at the
     * next call.
     */
    void settle() {
        for (final String plan : record.latest().markings().keySet()) {
            if (!busy.add(plan)) {
                continue;
            }
            try {
                final @Nullable Marking note = record.latest().markings().get(plan);
                if (note != null && note.joins() == null) {
                    settled(plan, note);
                }
            } catch (final RuntimeException left) {
                told.accept(
                        "The Plan field of the draft "
                                + plan
                                + ", whose release did not end, stays on its issues: "
                                + left.getMessage());
            } finally {
                busy.remove(plan);
            }
        }
    }

    /** Clears the plan's mark on each noted issue the plan does not hold. */
    void settled(final String plan, final Marking note) {
        settled(plan, note, null, mark(plan), null);
    }

    /**
     * Clears the marks of a release that did not come to be and drops its note where nothing is
     * left of it.
     *
     * @param over the group known to have ended, or null to ask the queue of each
     * @param known the board the marks left, or null to read the store's
     */
    private void settled(
            final String plan,
            final Marking note,
            final @Nullable String over,
            final String mark,
            final @Nullable Board known) {
        // Asked before the board is read: a group that ends between the two stays noted.
        final boolean ended =
                note.groups().stream().allMatch(group -> group.equals(over) || ended(group));
        // The note is dropped only on a board read anew: the one held after a start can be older
        // than the marks written right before the stop.
        final Board board = known != null ? known : ended ? store.refresh() : store.board();
        final @Nullable Plan now = plans.apply(plan);
        if (now == null) {
            // It may run: a mark is cleared only on knowing that its plan does not.
            throw new IllegalStateException("whether the plan runs is not known");
        }
        final Set<String> kept =
                now.state() == PlanState.RUNNING ? Set.copyOf(now.scope().ids()) : Set.of();
        final Built built = new Built(board);
        final Map<String, String> clear = new LinkedHashMap<>();
        boolean whole = true;
        for (final String id : note.issues()) {
            if (kept.contains(id)) {
                continue;
            }
            final @Nullable Issue issue = board.issue(id).orElse(null);
            if (issue == null) {
                whole &= board.faults().isEmpty();
            } else if (mark.equals(issue.plan())
                    && (now.state() != PlanState.ENDED || !built.test(issue.state()))) {
                clear.put(id, "");
            }
        }
        if (!clear.isEmpty()) {
            written(UUID.randomUUID().toString(), Writes.plans(clear), board);
        }
        if (whole && ended) {
            forget(plan, note);
        }
    }

    /**
     * Clears the mark of this planner on each issue not built of each of its plans that ended: by
     * the person, by its time, by its issues' review, or as a draft deleted. The plans are read
     * first, and the host id and the board only while an ended plan is left that this planner has
     * not cleared since it started; only the ended plans' own issues are looked up on the board,
     * never the whole board. An issue whose field names another host or another plan, an issue that
     * is built, and the issues of a plan that still runs, is a draft or cannot be read keep their
     * field. Nothing is written while no such mark stands. An ended plan is remembered as cleared
     * once each of its issues was found on the board and none is left to clear, and is not looked
     * at again. It never throws: a clear that failed, or a host id or a board that could not be
     * read, is told, and the next call tries again.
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
            written(UUID.randomUUID().toString(), Writes.plans(clear), board);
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
     * Settles a release that failed, on the board the marks left or else the store's; what fails is
     * added to the failure and told, and the note stays for the next look.
     */
    private void unmark(
            final String plan,
            final Marking note,
            final @Nullable String over,
            final String mark,
            final @Nullable Board known,
            final RuntimeException failure) {
        try {
            settled(plan, note, over, mark, known);
        } catch (final RuntimeException left) {
            failure.addSuppressed(left);
            told.accept(
                    "The Plan field of the draft "
                            + plan
                            + " stays on those of "
                            + note.issues()
                            + " that show it: "
                            + left.getMessage());
        }
    }

    /**
     * Writes the marks through the queue, holding no lock, checked against the board they were
     * judged on, and answers the board after them, or null where the store could not answer one.
     *
     * @param id the group's id, under which the queue writes it once
     */
    /**
     * The blockers a release wrote: each issue's blockers as they stood before, and the board after
     * the write.
     */
    private record Blocked(Map<String, List<String>> before, Board after) {}

    /**
     * Writes the draft's blockers beside those each issue holds on the board, as one group, and
     * answers what they were before, or null where nothing was written.
     */
    private @Nullable Blocked blocked(
            final String plan, final Map<String, List<String>> blockers, final Board board) {
        final Basis seen = Basis.of(board);
        final String id = "blockers-" + plan + "-" + UUID.randomUUID();
        final List<Command> commands = new ArrayList<>();
        final Map<String, List<String>> before = new java.util.LinkedHashMap<>();
        blockers.forEach(
                (issue, by) -> {
                    final List<String> held =
                            board.issue(issue).map(Issue::blockedBy).orElse(List.of());
                    final Set<String> all = new LinkedHashSet<>(held);
                    all.addAll(by);
                    if (all.size() != held.size()) {
                        before.put(issue, List.copyOf(held));
                        commands.add(
                                new Command.SetBlockers(
                                        id + "/" + commands.size(),
                                        issue,
                                        List.copyOf(all),
                                        basis(seen, issue),
                                        Recheck.none()));
                    }
                });
        if (commands.isEmpty()) {
            return null;
        }
        return switch (queue.submit(chained(id, commands))) {
            case CommandOutcome.Done done ->
                    new Blocked(before, java.util.Objects.requireNonNullElse(done.board(), board));
            case CommandOutcome.Refused refused -> throw SaveOutcomes.passedOn(refused.cause());
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten()
                            ? SaveOutcomes.heldInPart(held)
                            : new StoreException.Busy("");
        };
    }

    /**
     * The version of the one issue a command writes: the outbox keeps each command with its basis,
     * so the whole board's in each would leave a large draft no room.
     */
    private static Basis basis(final Basis all, final String issue) {
        final @Nullable Version version = all.of(issue);
        return version == null ? Basis.none() : new Basis(Map.of(issue, version));
    }

    /**
     * A group each command of which names only the one before it as needed: that one names its own,
     * so a refusal still stops every later one, and a large draft's group has room in the outbox.
     */
    private static CommandGroup chained(final String id, final List<Command> commands) {
        final Map<String, List<String>> needs = new java.util.HashMap<>();
        for (int at = 1; at < commands.size(); at++) {
            needs.put(commands.get(at).id(), List.of(commands.get(at - 1).id()));
        }
        return new CommandGroup(id, commands, false).needing(needs);
    }

    /**
     * Writes back the blockers a refused release wrote, as each issue held them before, as one
     * group; what fails is added to the refusal and told.
     */
    private void unblocked(
            final String plan, final Blocked written, final RuntimeException refused) {
        final Basis seen = Basis.of(written.after());
        final String id = "unblockers-" + plan + "-" + UUID.randomUUID();
        final List<Command> commands = new ArrayList<>();
        written.before()
                .forEach(
                        (issue, by) ->
                                commands.add(
                                        new Command.SetBlockers(
                                                id + "/" + commands.size(),
                                                issue,
                                                by,
                                                basis(seen, issue),
                                                Recheck.none())));
        try {
            if (!(queue.submit(chained(id, commands)) instanceof CommandOutcome.Done)) {
                throw new StoreException.Busy("");
            }
        } catch (final RuntimeException left) {
            refused.addSuppressed(left);
            told.accept(
                    "The blockers the release of plan "
                            + plan
                            + " wrote stay on "
                            + written.before().keySet()
                            + ": "
                            + left.getMessage());
        }
    }

    @Nullable Board written(final String id, final Writes writes, final Board board) {
        final Basis seen = Basis.of(board);
        final List<Command> commands = new ArrayList<>();
        writes.plans()
                .keySet()
                .forEach(
                        issue ->
                                commands.add(
                                        new Command.Write(
                                                id + "/" + commands.size(),
                                                issue,
                                                writes.only(issue),
                                                basis(seen, issue),
                                                Recheck.none())));
        return switch (queue.submit(chained(id, commands))) {
            case CommandOutcome.Done done -> done.board();
            case CommandOutcome.Refused refused -> throw SaveOutcomes.passedOn(refused.cause());
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten()
                            ? SaveOutcomes.heldInPart(held)
                            : new StoreException.Busy("");
        };
    }

    /**
     * Whether an issue is built: it stands in a state {@link Blockers#doneStates} names that is not
     * a rejection; with no rule from the workflow, in its first closed state alone.
     */
    private static final class Built {

        private final Workflow workflow;
        private final java.util.Set<String> done;
        private final @Nullable StoryState rule;

        Built(final Board board) {
            this.workflow = board.workflow();
            this.done = Blockers.doneStates(board);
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
                return done.contains(state) && given.reviewOrLater(state);
            }
            return !workflow.closed().isEmpty() && workflow.closed().getFirst().equals(state);
        }
    }
}
