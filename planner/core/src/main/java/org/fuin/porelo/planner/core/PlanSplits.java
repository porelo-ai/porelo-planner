package org.fuin.porelo.planner.core;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * Splits a story of a running plan into new issues for the plan's assistant, within what the person
 * allows the story. A split is noted in the work record before its first issue is saved and goes on
 * from there: each issue is made once, the plan's events of them are written once, and only then
 * the plan takes them. What a stop or a lost answer leaves is finished by {@link #resume()}.
 */
public final class PlanSplits {

    private final Function<String, Plans> plans;
    private final WorkRun.Record record;
    private final CommandQueue queue;
    private final Consumer<String> told;

    private volatile @Nullable SplitSaves saves;
    private volatile @Nullable SplitJoins joins;

    /** The splits this process works on now, by id: one thread at a time. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    /**
     * The splits of one project's plans.
     *
     * @param plans reads a plan by its id
     * @param record the project's work record
     * @param queue the project's command queue, asked what became of a save
     * @param told takes one line per split that could not go on
     */
    PlanSplits(
            final Function<String, Plans> plans,
            final WorkRun.Record record,
            final CommandQueue queue,
            final Consumer<String> told) {
        this.plans = plans;
        this.record = record;
        this.queue = queue;
        this.told = told;
    }

    /**
     * Gives what makes the issues.
     *
     * @param by makes them
     */
    public void saves(final SplitSaves by) {
        saves = by;
    }

    /**
     * Gives what takes the issues into the plan.
     *
     * @param by takes them
     */
    public void joins(final SplitJoins by) {
        joins = by;
    }

    /**
     * Splits a story: everything is judged in the hold of the work record that notes the split, so
     * past the person's bound nothing is made. The same call of the same task counts once and is
     * judged by nothing but who calls; sent again it answers what is known by then.
     *
     * @param plan the plan's id
     * @param asked the split
     * @param caller judges who calls
     * @param held whether the plan starts nothing now
     * @param project the project's name, for a refusal
     * @return the split with what is known of each issue by now
     * @throws WorkRefusal as {@link Plans#changeInputs} does, {@code NotInPlan} for a story that is
     *     none of the plan's, {@code BoundReached} past the person's bound or without one, or what
     *     the plan's join refuses
     * @throws StoreException.Busy while another split of the plan is under way, or while it is not
     *     known whether the plan is held
     */
    public StorySplit split(
            final String plan,
            final SplitCall asked,
            final DeputyReports.Caller caller,
            final DeputyAnswers.Hold held,
            final String project) {
        final String id = UUID.randomUUID().toString();
        final @Nullable RuntimeException joinsNot = refusalOfJoin(plan, asked.story());
        // Claimed before it is noted, so no look at the noted splits makes its issues beside this.
        busy.add(id);
        try {
            final StorySplit noted =
                    record.locked(
                            session -> {
                                final Snapshot work = session.read();
                                final TaskRole task = caller.judge(work);
                                final Plans of = plans.apply(plan);
                                final Plan now = of.released(work, project);
                                final @Nullable StorySplit same = same(work, plan, task, asked);
                                if (same != null) {
                                    return same;
                                }
                                DeputyAnswers.refuseAtRest(
                                        project,
                                        plan,
                                        !now.running(),
                                        Plans.holds(now, held),
                                        true);
                                if (work.splits().values().stream()
                                        .anyMatch(e -> !e.done() && e.plan().equals(plan))) {
                                    throw new StoreException.Busy(project);
                                }
                                of.judge(asked, now, project);
                                refusePastBound(asked, now);
                                if (joinsNot != null) {
                                    throw joinsNot;
                                }
                                final StorySplit split = drawn(id, plan, task, asked);
                                session.write(with(work, split));
                                return split;
                            });
            return noted.id().equals(id) ? started(noted) : noted;
        } finally {
            busy.remove(id);
        }
    }

    /** Why the plan would not take new issues, asked outside the lock, as it reads the board. */
    private @Nullable RuntimeException refusalOfJoin(final String plan, final String story) {
        try {
            joins().refuseUnlessTakes(plan, story);
            return null;
        } catch (final WorkRefusal | StoreException refused) {
            return refused;
        }
    }

    private SplitJoins joins() {
        return Objects.requireNonNull(joins, "what takes a split's issues into the plan");
    }

    /** The split the same call of the same task made, or null. */
    private static @Nullable StorySplit same(
            final Snapshot work, final String plan, final TaskRole task, final SplitCall asked) {
        final String digest = asked.digest();
        return work.splits().values().stream()
                .filter(split -> split.plan().equals(plan))
                .filter(split -> split.key().equals(task.offer()))
                .filter(split -> split.digest().equals(digest))
                .findFirst()
                .orElse(null);
    }

    private static void refusePastBound(final SplitCall asked, final Plan plan) {
        final String story = asked.story();
        if (!plan.scope().touches(story)) {
            throw WorkRefusal.storyNotInPlan(plan.id(), story);
        }
        final Bounds.@Nullable StoryBound bound = plan.bounds().storyBounds().get(story);
        if (bound == null) {
            throw WorkRefusal.boundReached(story);
        }
        final Bounds.StoryUsed used = plan.bounds().usedOf(story);
        final Bounds.StoryUsed after = used.plus(asked.issues().size(), asked.minutes());
        if (after.issues() > bound.issues() || after.minutes() > bound.minutes()) {
            throw WorkRefusal.boundReached(
                    story, bound.issues(), bound.minutes(), used.issues(), used.minutes());
        }
    }

    private static StorySplit drawn(
            final String id, final String plan, final TaskRole task, final SplitCall asked) {
        return new StorySplit(
                id,
                plan,
                asked.story(),
                task.role().name(),
                task.offer(),
                asked.reason(),
                asked.seen(),
                asked.digest(),
                asked.issues().stream()
                        .map(
                                issue ->
                                        new StorySplit.Part(
                                                SplitGroups.drawn(plan),
                                                issue.title(),
                                                issue.mustBeTrue(),
                                                issue.repository(),
                                                Math.toIntExact(issue.minutes()),
                                                null,
                                                null,
                                                false))
                        .toList(),
                null,
                false);
    }

    /** The record with a split, and without the answers that no task can ask for again. */
    private Snapshot with(final Snapshot work, final StorySplit split) {
        final Map<String, StorySplit> splits = new LinkedHashMap<>(work.splits());
        splits.values().removeIf(each -> each.done() && forgotten(each, split));
        splits.put(split.id(), split);
        return work.withSplits(Math.addExact(work.generation(), 1), splits);
    }

    /**
     * Whether the task that asked for a split is replaced by the one asking now, or its plan ended.
     */
    private boolean forgotten(final StorySplit old, final StorySplit now) {
        return old.plan().equals(now.plan())
                ? !old.key().equals(now.key())
                : plans.apply(old.plan()).over();
    }

    /** Makes the issues of a split just noted; what fails is told and tried again by a resume. */
    private StorySplit started(final StorySplit split) {
        try {
            return goesOn(split, true).split();
        } catch (final RuntimeException failed) {
            tell(split, failed);
            return Objects.requireNonNullElse(record.standing().splits().get(split.id()), split);
        }
    }

    private void tell(final StorySplit split, final RuntimeException failed) {
        if (PlanStore.Unavailable.toldAtOpening(failed)) {
            return;
        }
        told.accept(
                "The split of story "
                        + split.story()
                        + " in plan "
                        + split.plan()
                        + " did not go on: "
                        + failed.getMessage());
    }

    /**
     * Goes on with each split a stop, a lost answer or a failure left.
     *
     * @return whether one is left that no end of a save will tell of
     */
    public boolean resume() {
        boolean again = false;
        for (final StorySplit found : record.latest().splits().values()) {
            if (found.done() || !busy.add(found.id())) {
                continue;
            }
            try {
                // Read anew, as the call that made it may have gone on until now.
                final @Nullable StorySplit split = record.standing().splits().get(found.id());
                again |= split != null && !split.done() && goesOn(split, false).again();
            } catch (final StoreException.Busy _) {
                // A save of the run is in flight, or the board misses an issue: the next look.
                again = true;
            } catch (final RuntimeException failed) {
                tell(found, failed);
                again = true;
            } finally {
                busy.remove(found.id());
            }
        }
        return again;
    }

    /**
     * How far a split came.
     *
     * @param split the split as noted
     * @param again whether it has to be looked at again without an end of a save telling so
     */
    private record Step(StorySplit split, boolean again) {}

    private Step goesOn(final StorySplit from, final boolean first) {
        final SplitSaves by = Objects.requireNonNull(saves, "what makes a split's issues");
        StorySplit split = from;
        boolean again = false;
        for (int at = 0; at < split.parts().size(); at++) {
            boolean madeNow = false;
            if (!split.parts().get(at).known()) {
                final StorySplit.Part part = split.parts().get(at);
                final CommandQueue.@Nullable Known known = first ? null : queue.known(part.group());
                madeNow = known == null || known instanceof CommandQueue.Known.NeverTaken;
                final SplitSaves.Fate fate = fate(by, split, part, known);
                split =
                        switch (fate) {
                            case SplitSaves.Fate.Made made ->
                                    kept(split.with(at, part.made(made.issue())));
                            case SplitSaves.Fate.Refused refused ->
                                    kept(split.with(at, part.refused(refused.problem())));
                            case SplitSaves.Fate.Open open -> {
                                again |= !open.queued();
                                yield split;
                            }
                        };
            }
            final StorySplit.Part part = split.parts().get(at);
            final @Nullable String issue = part.issue();
            if (issue != null && !part.placed()) {
                final String move = SplitGroups.move(split.plan(), part.group());
                if (by.placed(move, issue, madeNow) instanceof SplitSaves.Fate.Open open) {
                    again |= !open.queued();
                } else {
                    split = kept(split.with(at, part.settled()));
                }
            }
        }
        final boolean settled =
                split.parts().stream().allMatch(part -> part.placed() || part.refusal() != null);
        return new Step(settled ? held(split) : split, again);
    }

    /** What became of an issue's save, which is made only where the queue surely never took it. */
    private SplitSaves.Fate fate(
            final SplitSaves by,
            final StorySplit split,
            final StorySplit.Part part,
            final CommandQueue.@Nullable Known known) {
        final SplitSaves.NewIssue issue =
                new SplitSaves.NewIssue(
                        split.story(),
                        part.title(),
                        part.mustBeTrue(),
                        part.repository(),
                        part.minutes());
        return switch (known) {
            case null -> by.make(part.group(), issue);
            case CommandQueue.Known.NeverTaken _ -> by.make(part.group(), issue);
            case CommandQueue.Known.Written written ->
                    new SplitSaves.Fate.Made(written.items().getFirst());
            case CommandQueue.Known.Waiting _ -> new SplitSaves.Fate.Open(true);
            case CommandQueue.Known.Untold _ -> by.found(part.group(), issue, others(split));
        };
    }

    /** The issues that are none of an unknown save: those of other saves and the plan's own. */
    private Set<String> others(final StorySplit split) {
        final Set<String> others = new HashSet<>();
        final @Nullable Plan now = plans.apply(split.plan()).recorded();
        if (now != null) {
            others.addAll(now.scope().ids());
        }
        record.standing().splits().values().stream()
                .flatMap(each -> each.parts().stream())
                .map(StorySplit.Part::issue)
                .filter(Objects::nonNull)
                .forEach(others::add);
        return others;
    }

    /** Ends a split of which each issue is known: its events, then the join, then its answer. */
    private StorySplit held(final StorySplit split) {
        final Plans of = plans.apply(split.plan());
        final StorySplit held =
                split.revision() != null ? split : kept(split.heldAt(of.splitMade(split)));
        final Set<String> issues = new LinkedHashSet<>();
        held.made().forEach(part -> issues.add(Objects.requireNonNull(part.issue())));
        // A plan that ended meanwhile takes nothing: the issues stay in the backlog.
        if (!issues.isEmpty() && of.works(split.story())) {
            final Set<String> outside = joins().join(split.plan(), split.story(), issues).outside();
            if (!outside.isEmpty()) {
                told.accept(
                        "New issues of story "
                                + split.story()
                                + " stay outside plan "
                                + split.plan()
                                + ": "
                                + String.join(", ", outside));
            }
        }
        return kept(held.ended());
    }

    private StorySplit kept(final StorySplit split) {
        return record.locked(
                session -> {
                    session.write(with(session.read(), split));
                    return split;
                });
    }

    /**
     * Whether a split is under way.
     *
     * @return whether one is
     */
    public boolean pending() {
        return record.latest().splits().values().stream().anyMatch(split -> !split.done());
    }
}
