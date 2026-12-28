package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanCodec;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Marking;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * Joins the issues a split made in a story to the running plan that works the story: each gets the
 * plan's mark, then one write of the work record puts them into the plan's scope and the story's
 * run, which places and starts them like its others.
 *
 * <p>A join is noted in the work record with its marks and stays noted until that write, so one a
 * stop cut off is finished by {@link #finish()} before anything clears its marks.
 */
public final class PlanJoins implements SplitJoins {

    private final RunParts parts;
    private final PlanningStore store;
    private final ProjectRules rules;
    private final WorkRun.Record record;
    private final PlanMarks marks;
    private final Function<String, Plans> plans;
    private final PlanCodec codec;
    private final Consumer<String> told;

    PlanJoins(
            final RunParts parts,
            final PlanningStore store,
            final ProjectRules rules,
            final WorkRun.Record record,
            final PlanMarks marks,
            final Function<String, Plans> plans,
            final PlanCodec codec,
            final Consumer<String> told) {
        this.parts = parts;
        this.store = store;
        this.rules = rules;
        this.record = record;
        this.marks = marks;
        this.plans = plans;
        this.codec = codec;
        this.told = told;
    }

    /**
     * Refuses a story whose new issues the plan would not start, asked before they are made.
     *
     * @param plan the plan's id
     * @param story the story
     * @throws WorkRefusal {@code PlanNotRunning} when the plan does not run, {@code NotInPlan} when
     *     no building run of the story goes on in it
     * @throws StoreException {@code Busy} while a save of the run is in flight; ask again
     */
    @Override
    public void refuseUnlessTakes(final String plan, final String story) {
        final Snapshot work = record.standing();
        final @Nullable WorkRefusal refusal = refusal(work, plan, story);
        if (refusal != null) {
            throw refusal;
        }
        final @Nullable Run run = RunKeys.ofPlan(work, story, plan);
        if (run != null && OfferStarts.spent(run, store.board(), rules.current())) {
            throw WorkRefusal.storyNotWorked(plan, story);
        }
    }

    /**
     * Joins new issues of a story to the running plan. Called again for the same issues it only
     * finishes what is missing. An issue the plan can no longer take is left without the plan's
     * mark: the plan ended or the run stopped meanwhile, another plan holds the issue, the story
     * does not, or they are too many for one event.
     *
     * @param plan the plan's id
     * @param story the story
     * @param issues the new issues, whose estimates the board tells
     * @return which issues the plan holds and which not
     * @throws StoreException {@code Busy} while a save of the run is in flight or the plan's marks
     *     are written, or the store's refusal of a mark; ask again, a join begun goes on by itself
     */
    @Override
    public Joined join(final String plan, final String story, final Set<String> issues) {
        return marks.alone(
                plan,
                () -> {
                    finish(plan);
                    begin(plan, story, issues);
                    return answer(plan, issues);
                });
    }

    /**
     * Finishes each join a stop or a failure cut off. It never throws: what is left is told and
     * tried again at the next call; one that only waits for a save is not told.
     */
    void finish() {
        record.latest()
                .markings()
                .forEach(
                        (plan, note) -> {
                            if (note.joins() == null) {
                                return;
                            }
                            try {
                                marks.alone(
                                        plan,
                                        () -> {
                                            finish(plan);
                                            return true;
                                        });
                            } catch (final StoreException.Busy _) {
                                // The next pass finds the save ended.
                            } catch (final RuntimeException left) {
                                if (!PlanStore.Unavailable.toldAtOpening(left)) {
                                    told.accept(
                                            "New issues do not stand in plan "
                                                    + plan
                                                    + " yet: "
                                                    + left.getMessage());
                                }
                            }
                        });
    }

    private void finish(final String plan) {
        final @Nullable Marking note = record.latest().markings().get(plan);
        final Marking.@Nullable Joining joining = note == null ? null : note.joins();
        if (joining == null) {
            return;
        }
        final boolean takes = refusal(record.standing(), plan, joining.story()) == null;
        // Read anew: the board held after a start can be older than the marks.
        final @Nullable Board board = takes ? store.refresh() : null;
        if (board == null || !misses(board, joining.story(), joining.issues())) {
            complete(plan, joining, board);
        }
    }

    private void begin(final String plan, final String story, final Set<String> issues) {
        final List<String> open = new ArrayList<>(issues);
        open.removeAll(answer(plan, issues).joined());
        if (open.isEmpty() || refusal(record.standing(), plan, story) != null) {
            return;
        }
        final Board held = store.board();
        final Board board =
                open.stream().allMatch(id -> held.issue(id).isPresent()) ? held : store.refresh();
        if (misses(board, story, open)) {
            // The issues were made just now: a look that misses one says nothing of it.
            throw new StoreException.Busy("");
        }
        final List<String> free = free(board, story, open, marks.mark(plan));
        if (free.isEmpty()) {
            return;
        }
        if (!fits(plan, story, free)) {
            told.accept(
                    "The new issues of story "
                            + story
                            + " stay outside plan "
                            + plan
                            + ": they are too many for one event of the plan.");
            return;
        }
        complete(plan, new Marking.Joining(story, free), board);
    }

    /** Whether the board lacks an issue under any story because it was not read whole. */
    private static boolean misses(
            final Board board, final String story, final List<String> issues) {
        final boolean whole =
                board.faults().isEmpty() && board.story(story).map(Story::issuesWhole).orElse(true);
        return !whole && issues.stream().anyMatch(id -> BoardIndex.of(board).stories(id).isEmpty());
    }

    /** The issues of the story on the board that no other plan holds. */
    private static List<String> free(
            final Board board, final String story, final List<String> issues, final String mark) {
        final List<String> its = board.story(story).map(Story::issues).orElse(List.of());
        return issues.stream()
                .filter(its::contains)
                .filter(
                        id ->
                                board.issue(id)
                                        .filter(
                                                issue ->
                                                        unmarked(issue)
                                                                || mark.equals(issue.plan()))
                                        .isPresent())
                .toList();
    }

    private static boolean unmarked(final Issue issue) {
        final @Nullable String held = issue.plan();
        return held == null || held.isBlank();
    }

    /**
     * Writes the marks still missing and joins the issues, or leaves them outside where the plan
     * takes none any more.
     *
     * @param board the board the marks are judged on, or null where the plan takes no issue
     */
    private void complete(
            final String plan, final Marking.Joining joining, final @Nullable Board board) {
        final List<String> free =
                board == null
                        ? List.of()
                        : free(board, joining.story(), joining.issues(), marks.mark(plan));
        if (board != null) {
            mark(plan, joining, free, board);
        }
        final ReadingPlaces.Asked asked =
                free.isEmpty() ? ReadingPlaces.Asked.NOTHING : asked(plan, joining.story(), free);
        record.locked(session -> written(session, plan, joining.story(), free, asked))
                .ifPresent(left -> settle(plan, left));
    }

    /** Notes the join and writes the plan's mark on each issue that lacks it. */
    private void mark(
            final String plan,
            final Marking.Joining joining,
            final List<String> free,
            final Board board) {
        final Map<String, String> lacking = new LinkedHashMap<>();
        for (final String id : free) {
            board.issue(id)
                    .filter(PlanJoins::unmarked)
                    .ifPresent(_ -> lacking.put(id, marks.mark(plan)));
        }
        if (!lacking.isEmpty()) {
            final String group = UUID.randomUUID().toString();
            marks.noted(plan, joining.issues(), List.of(group), joining);
            marks.written(group, Writes.plans(lacking), board);
        }
    }

    /** Asks the waits of the issues outside the lock; without an answer the next pass offers. */
    private ReadingPlaces.Asked asked(
            final String plan, final String story, final List<String> issues) {
        try {
            return parts.places.asked(
                    held(record.latest(), plan, story, issues), RunKeys.key(story, plan));
        } catch (final RuntimeException failed) {
            told.accept(
                    "The new issues of story "
                            + story
                            + " are offered at the next pass: "
                            + NextStep.said(failed));
            return ReadingPlaces.Asked.NOTHING;
        }
    }

    /**
     * Joins the issues in one write, judged again under the lock, and answers the note left to
     * settle, or none.
     */
    private Optional<Marking> written(
            final WorkRun.Session session,
            final String plan,
            final String story,
            final List<String> issues,
            final ReadingPlaces.Asked asked) {
        final Snapshot before = parts.saves.read(session);
        final boolean takes = !issues.isEmpty() && refusal(before, plan, story) == null;
        final @Nullable Marking note = before.markings().get(plan);
        if (!takes && note == null) {
            return Optional.empty();
        }
        Snapshot after = before;
        final Set<String> in = new LinkedHashSet<>();
        if (takes) {
            final Plan now = running(plan);
            after = held(before, plan, story, issues);
            final @Nullable Snapshot offered =
                    parts.places.freed(after, RunKeys.key(story, plan), asked);
            after = with(offered == null ? after : offered, now, event(now, before, story, issues));
            in.addAll(now.scope().ids());
            in.addAll(issues);
        }
        final @Nullable Marking left =
                note == null || in.containsAll(note.issues()) && note.blockers().isEmpty()
                        ? null
                        : new Marking(note.groups(), note.issues(), note.blockers(), null);
        final Snapshot next = PlanMarks.with(after.withGeneration(before.generation()), plan, left);
        session.preflight(next);
        session.write(next);
        return Optional.ofNullable(left);
    }

    /** The record with the issues held back in the story's run, at the generation it has. */
    private static Snapshot held(
            final Snapshot work, final String plan, final String story, final List<String> issues) {
        final @Nullable Run run = RunKeys.ofPlan(work, story, plan);
        if (run == null) {
            return work;
        }
        final Draft draft = new Draft(run);
        issues.stream()
                .filter(id -> !draft.heldBack.contains(id) && !draft.progress.containsKey(id))
                .forEach(draft.heldBack::add);
        return RunSaves.replace(work, draft.freeze()).withGeneration(work.generation());
    }

    private Snapshot with(final Snapshot work, final Plan plan, final PlanEvent event) {
        final Map<String, List<PlanStore.Line>> events = new LinkedHashMap<>(work.planEvents());
        final List<PlanStore.Line> pending =
                new ArrayList<>(events.getOrDefault(plan.id(), List.of()));
        pending.add(new PlanStore.Line(0, codec.line(event)));
        events.put(plan.id(), pending);
        return work.withPlanEvents(events);
    }

    /** The change of the scope, which names the story's issues whole, as it replaces them. */
    private PlanEvent event(
            final Plan plan, final Snapshot work, final String story, final List<String> issues) {
        final Set<String> its = new LinkedHashSet<>(plan.scope().issuesOf(story));
        its.addAll(issues);
        return new PlanEvent(
                0,
                plans.apply(plan.id()).now(plan, work),
                EventKind.SCOPE_CHANGED,
                Maker.PLANNER,
                PlanReasons.SPLIT_JOINED,
                null,
                story,
                Map.of("issues", String.join(",", its)));
    }

    /** Whether the event of a join has a size the plan's log takes. */
    private boolean fits(final String plan, final String story, final List<String> issues) {
        final PlanEvent event = event(running(plan), record.latest(), story, issues);
        try {
            new PlanStore.Line(0, codec.line(event));
            return true;
        } catch (final IllegalArgumentException tooLong) {
            return false;
        }
    }

    private Plan running(final String plan) {
        final @Nullable Plan now = plans.apply(plan).recorded();
        if (now == null || !now.running()) {
            throw WorkRefusal.planNotRunning(plan, "ENDED");
        }
        return now;
    }

    /** Clears the marks of what stays outside; what fails is told and tried at the next pass. */
    private void settle(final String plan, final Marking left) {
        try {
            marks.settled(plan, left);
        } catch (final RuntimeException failed) {
            told.accept(
                    "The Plan field of issues outside plan "
                            + plan
                            + " stays for now: "
                            + failed.getMessage());
        }
    }

    private Joined answer(final String plan, final Set<String> issues) {
        final @Nullable Plan now = plans.apply(plan).recorded();
        final Set<String> joined = new LinkedHashSet<>(issues);
        joined.retainAll(now == null ? Set.of() : Set.copyOf(now.scope().ids()));
        final Set<String> outside = new LinkedHashSet<>(issues);
        outside.removeAll(joined);
        return new Joined(joined, outside);
    }

    /**
     * Why the plan takes no new issue of the story, or null where it does.
     *
     * @throws StoreException {@code Busy} while a save of the run is in flight
     */
    private @Nullable WorkRefusal refusal(
            final Snapshot work, final String plan, final String story) {
        final @Nullable Plan now = plans.apply(plan).recorded();
        if (now == null || !now.running()) {
            return WorkRefusal.planNotRunning(plan, "ENDED");
        }
        final @Nullable Run run = RunKeys.ofPlan(work, story, plan);
        if (run == null || run.stopped() || run.halted()) {
            return WorkRefusal.storyNotWorked(plan, story);
        }
        if (run.pending() != null) {
            throw new StoreException.Busy("");
        }
        return StartAcceptance.building(store.board(), rules.current(), run.to()) == null
                ? WorkRefusal.storyNotWorked(plan, story)
                : null;
    }
}
