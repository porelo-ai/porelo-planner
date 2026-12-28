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
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.SaveTurns;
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

    /** How often blockers are worked out anew when their issues changed right before the write. */
    private static final int MOST_TRIES = 3;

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
     * mark does: the marks are cleared again and nothing starts. Whatever refuses the release, the
     * blockers it added are taken off the board again, once the queue knows how their write ended;
     * one that stood before, or that a person added, stays.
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
        final String second = UUID.randomUUID().toString();
        Marking noted = noted(draft.id(), draft.scope().ids(), List.of(group), null);
        @Nullable Board marked = board;
        if (!marks.isEmpty()) {
            try {
                marked = written(group, Writes.plans(marks), board);
            } catch (final RuntimeException refused) {
                // Whether the queue keeps the marks' group, only the queue can tell.
                unmark(draft.id(), noted, Set.of(), mark, null, refused);
                throw refused;
            }
        }
        final T answer;
        Set<String> over = Set.of(group);
        try {
            final Board now = marked == null ? board : marked;
            final Map<String, List<String>> adds = added(blockers, now);
            if (!adds.isEmpty()) {
                // Noted only now, right before they are sent: until then one of them that stands
                // is a person's.
                final Marking adding = noted.adding(second, adds);
                replaced(draft.id(), noted, adding);
                noted = adding;
                // What is written now changes the issues: their marks are cleared on a new read.
                marked = null;
                blocked(second, adds, now);
                over = Set.of(group, second);
            }
            answer = release.get();
        } catch (final RuntimeException refused) {
            unmark(draft.id(), noted, over, mark, marked, refused);
            throw refused;
        }
        try {
            if (!without(noted.blockers(), blockers).isEmpty()) {
                // An earlier release of the draft was refused and added more than this one needs.
                settled(draft.id(), noted, over, mark, null);
            } else if (draft.scope().ids().containsAll(noted.issues())) {
                replaced(draft.id(), noted, null);
            }
        } catch (final RuntimeException kept) {
            // The plan runs: its note is dropped when the notes are looked at next.
            told.accept(
                    "The note of the marks of plan " + draft.id() + " stays: " + kept.getMessage());
        }
        return answer;
    }

    /**
     * Notes the marks about to be written, before any is sent. What an earlier attempt left is kept
     * with it: its issues, the blockers it added, and its groups that may still be written.
     *
     * @param drawn the ids of the attempt's own groups
     * @param joins what joins the running plan once the marks stand, or null for a release
     */
    Marking noted(
            final String plan,
            final List<String> marked,
            final List<String> drawn,
            final Marking.@Nullable Joining joins) {
        return record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Set<String> issues = new LinkedHashSet<>(marked);
                    final List<String> groups = new ArrayList<>();
                    Map<String, List<String>> blockers = Map.of();
                    final @Nullable Marking before = snapshot.markings().get(plan);
                    if (before != null) {
                        issues.addAll(before.issues());
                        // Before its groups are let go of, as the queue then tells less of them.
                        blockers = addedBy(before);
                        before.groups().stream().filter(id -> !ended(id)).forEach(groups::add);
                    }
                    groups.addAll(drawn);
                    final Marking note = new Marking(groups, List.copyOf(issues), blockers, joins);
                    session.write(with(snapshot, plan, note));
                    return note;
                });
    }

    /**
     * The blockers on the board that are a note's releases': those of the one under way as far as
     * the queue may have written them, never one a person set in their place.
     */
    private Map<String, List<String>> addedBy(final Marking note) {
        final Marking.@Nullable Adding adding = note.adding();
        if (adding == null) {
            return note.blockers();
        }
        final Map<String, List<String>> sent =
                switch (queue.known(adding.group())) {
                    case CommandQueue.Known.NeverTaken _ -> Map.of();
                    case CommandQueue.Known.Untold untold when !untold.changed().isEmpty() -> {
                        // Refused as an issue changed: only what the queue knows as written.
                        final Map<String, List<String>> written =
                                new LinkedHashMap<>(adding.blockers());
                        written.keySet().retainAll(untold.standing());
                        yield written;
                    }
                    default -> adding.blockers();
                };
        return both(note.blockers(), sent);
    }

    /** Puts a note in place of one, or drops it for null, unless another took its place. */
    private void replaced(final String plan, final Marking note, final @Nullable Marking by) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    if (!note.equals(snapshot.markings().get(plan))) {
                        return false;
                    }
                    session.write(with(snapshot, plan, by));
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

    /**
     * Whether a group surely writes nothing any more; one kept refused is let go of, also with a
     * part of it standing.
     */
    private boolean ended(final String group) {
        return switch (queue.known(group)) {
            case CommandQueue.Known.Written _ -> true;
            case CommandQueue.Known.NeverTaken _ -> true;
            case CommandQueue.Known.Waiting _ -> false;
            case CommandQueue.Known.Untold _ -> queue.letGo(group) || queue.ends(group);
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
     * clears the plan's mark on each noted issue, takes the blockers its release added off the
     * board, and drops the note once none is left and no group of it may still be written. An issue
     * of a plan that runs keeps its mark, and so does a built one of an ended plan. A note whose
     * issues still join a running plan is left alone. It does nothing while nothing is noted and
     * never throws: what is left is told and tried again at the next call.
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
                if (!PlanStore.Unavailable.toldAtOpening(left)) {
                    told.accept(
                            "The Plan field of the draft "
                                    + plan
                                    + ", whose release did not end, stays on its issues: "
                                    + left.getMessage());
                }
            } finally {
                busy.remove(plan);
            }
        }
    }

    /** Clears the plan's mark and takes off its blockers on what the plan does not hold. */
    void settled(final String plan, final Marking note) {
        settled(plan, note, Set.of(), mark(plan), null);
    }

    /**
     * Clears the marks of a release that did not come to be, takes its blockers off the board and
     * drops its note where nothing is left of it.
     *
     * @param over the groups known to have ended; the queue is asked of each other one
     * @param known the board the marks left, or null to read the store's
     */
    private void settled(
            final String plan,
            final Marking noted,
            final Set<String> over,
            final String mark,
            final @Nullable Board known) {
        Marking note = noted;
        final Marking.@Nullable Adding adding = noted.adding();
        if (adding != null
                && !(queue.known(adding.group()) instanceof CommandQueue.Known.Waiting)) {
            // Written down before the group is let go of, as the queue then tells less of it.
            note = new Marking(noted.groups(), noted.issues(), addedBy(noted), noted.joins());
            replaced(plan, noted, note);
        }
        // Asked before the board is read: a group that ends between the two stays noted.
        final boolean ended =
                note.groups().stream().allMatch(group -> over.contains(group) || ended(group));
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
        if (!ended || !takenOff(plan, note, now)) {
            return;
        }
        if (whole) {
            replaced(plan, note, null);
        } else if (!note.blockers().isEmpty()) {
            // Off the board: one a person sets from now on is theirs.
            replaced(plan, note, note.withBlockers(Map.of()));
        }
    }

    /**
     * Takes each noted blocker the plan does not need off its issue, on a board read anew; a plan
     * that ever ran keeps its own. It passes no save made before it: while one of the same issues
     * waits, it writes nothing and the next look tries again. What fails is told.
     *
     * @return whether none is left on the board
     */
    private boolean takenOff(final String plan, final Marking note, final Plan now) {
        final boolean ran = now.state() != PlanState.DRAFT && !Plans.deleted(now);
        final Map<String, List<String>> off =
                without(note.blockers(), ran ? now.inputs().blockers() : Map.of());
        if (off.isEmpty()) {
            return true;
        }
        final Set<String> touched = new LinkedHashSet<>(off.keySet());
        off.values().forEach(touched::addAll);
        final SaveOrder.Names names = new SaveOrder.Names(touched, Set.of());
        try (SaveTurns.Turn turn = queue.turns().admit(names)) {
            return turn.start(names) && takenOff(plan, note, off);
        } catch (final RuntimeException left) {
            told.accept(
                    "The blockers a release of plan "
                            + plan
                            + " added stay for now on those of "
                            + off.keySet()
                            + " that show them: "
                            + left.getMessage());
            return false;
        }
    }

    private boolean takenOff(
            final String plan, final Marking note, final Map<String, List<String>> off) {
        for (int tries = 1; ; tries++) {
            final Board board = store.refresh();
            final Basis seen = Basis.of(board);
            final String id = UUID.randomUUID().toString();
            final Map<String, List<String>> stand = new LinkedHashMap<>();
            final List<Command> commands = new ArrayList<>();
            boolean whole = true;
            for (final Map.Entry<String, List<String>> each : off.entrySet()) {
                final @Nullable Issue issue = board.issue(each.getKey()).orElse(null);
                if (issue == null) {
                    whole &= board.faults().isEmpty();
                    continue;
                }
                final List<String> rest = new ArrayList<>(issue.blockedBy());
                if (rest.removeAll(each.getValue())) {
                    final List<String> gone = new ArrayList<>(each.getValue());
                    gone.retainAll(issue.blockedBy());
                    stand.put(issue.id(), gone);
                    commands.add(blockers(id, commands.size(), issue.id(), rest, seen));
                }
            }
            if (commands.isEmpty()) {
                return whole;
            }
            switch (queue.submit(chained(id, commands))) {
                case CommandOutcome.Done _ -> {
                    tellOff(plan, stand, commands);
                    return whole;
                }
                case CommandOutcome.Refused refused -> {
                    tellOff(plan, stand, refused.done());
                    final boolean conflict =
                            refused.cause() instanceof StoreException.Changed
                                    || refused.cause() instanceof StoreException.StaleRevision;
                    if (!conflict || tries == MOST_TRIES) {
                        throw SaveOutcomes.passedOn(refused.cause());
                    }
                }
                case CommandOutcome.Held held -> {
                    tellOff(plan, stand, held.done());
                    // Noted, so nothing is sent beside it before the queue knows how it ended.
                    final List<String> groups = new ArrayList<>(note.groups());
                    groups.add(id);
                    replaced(
                            plan,
                            note,
                            new Marking(groups, note.issues(), note.blockers(), note.joins()));
                    throw held.mayHaveWritten()
                            ? SaveOutcomes.heldInPart(held)
                            : new StoreException.Busy("");
                }
            }
        }
    }

    private void tellOff(
            final String plan, final Map<String, List<String>> stand, final List<Command> written) {
        for (final Command command : written) {
            final String issue = ((Command.SetBlockers) command).issue();
            told.accept(
                    "Issue "
                            + issue
                            + " is no longer blocked by "
                            + String.join(", ", stand.getOrDefault(issue, List.of()))
                            + ", which a refused release of plan "
                            + plan
                            + " had added.");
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
                        if (!PlanStore.Unavailable.toldAtOpening(unread)) {
                            told.accept(
                                    "The Plan field of plan "
                                            + id
                                            + " was not cleared: "
                                            + unread.getMessage());
                        }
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
            final Set<String> over,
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

    /** The blockers of a draft its issues do not hold on the board, by the issue's id. */
    private static Map<String, List<String>> added(
            final Map<String, List<String>> blockers, final Board board) {
        final Map<String, List<String>> held = new LinkedHashMap<>();
        blockers.keySet()
                .forEach(
                        id ->
                                held.put(
                                        id,
                                        board.issue(id).map(Issue::blockedBy).orElse(List.of())));
        return without(blockers, held);
    }

    /** The blockers of the first that the second does not name for the same issue. */
    private static Map<String, List<String>> without(
            final Map<String, List<String>> blockers, final Map<String, List<String>> others) {
        final Map<String, List<String>> left = new LinkedHashMap<>();
        blockers.forEach(
                (issue, by) -> {
                    final Set<String> rest = new LinkedHashSet<>(by);
                    others.getOrDefault(issue, List.of()).forEach(rest::remove);
                    if (!rest.isEmpty()) {
                        left.put(issue, List.copyOf(rest));
                    }
                });
        return left;
    }

    /** The blockers of both, each once. */
    private static Map<String, List<String>> both(
            final Map<String, List<String>> one, final Map<String, List<String>> other) {
        final Map<String, List<String>> all = new LinkedHashMap<>(one);
        without(other, one)
                .forEach(
                        (issue, by) -> {
                            final List<String> joined =
                                    new ArrayList<>(all.getOrDefault(issue, List.of()));
                            joined.addAll(by);
                            all.put(issue, joined);
                        });
        return all;
    }

    /**
     * Writes blockers beside those each issue holds on the board, as one group.
     *
     * @throws StoreException when they are refused or held, also with a part of them written
     */
    private void blocked(final String id, final Map<String, List<String>> adds, final Board board) {
        final Basis seen = Basis.of(board);
        final List<Command> commands = new ArrayList<>();
        adds.forEach(
                (issue, by) -> {
                    final List<String> all =
                            new ArrayList<>(
                                    board.issue(issue).map(Issue::blockedBy).orElse(List.of()));
                    all.addAll(by);
                    commands.add(blockers(id, commands.size(), issue, all, seen));
                });
        switch (queue.submit(chained(id, commands))) {
            case CommandOutcome.Done _ -> {}
            case CommandOutcome.Refused refused -> throw SaveOutcomes.passedOn(refused.cause());
            case CommandOutcome.Held held ->
                    throw held.mayHaveWritten()
                            ? SaveOutcomes.heldInPart(held)
                            : new StoreException.Busy("");
        }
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

    private static Command blockers(
            final String group,
            final int at,
            final String issue,
            final List<String> by,
            final Basis seen) {
        return new Command.SetBlockers(
                group + "/" + at, issue, List.copyOf(by), basis(seen, issue), Recheck.none());
    }

    /**
     * Writes the marks through the queue, holding no lock, checked against the board they were
     * judged on, and answers the board after them, or null where the store could not answer one.
     *
     * @param id the group's id, under which the queue writes it once
     */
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
