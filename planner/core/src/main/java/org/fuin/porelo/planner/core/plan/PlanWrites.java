package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReportedTasks;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * The plan's events of one write of the work record, read from what the write changes: a Start that
 * makes a plan, each start, end, stop, gate wait, landing, attention and save of a run of the
 * plan's scope, the groups placed anew, and the plan's end by its time. An end by its issues'
 * review is judged on the board and written by {@link org.fuin.porelo.planner.core.Plans}. Every
 * event is numbered 0; the record numbers it as it writes. Ids of runs, offers, stories, issues and
 * saves only; a task's container, machine or label is never copied.
 */
public final class PlanWrites {

    /** The member of a moved end that names the revision of the event that moved it. */
    static final String MOVED_BY = "movedBy";

    /** The member of an answered attention that names the answer given in the person's place. */
    public static final String ANSWER = "answer";

    private static final String STARTED = "STARTED";
    private static final String ENDED = "ENDED";
    private static final String STOPPED = "STOPPED";
    private static final String OFFERED = "OFFERED";
    private static final String VOID = "VOID";

    private final PlanSetup setup;

    /**
     * Writes events as the setup says.
     *
     * @param setup the plan's setup
     */
    public PlanWrites(final PlanSetup setup) {
        this.setup = setup;
    }

    /**
     * The events of a write by plan id, each numbered 0 for its own journal to number.
     *
     * @param plans the plans before the write, by id
     * @param before the previous record
     * @param after the replacement record
     * @param maker the maker of the write
     * @param now the time of the write as each plan takes it, by its id
     * @param saved whether the write records a save the store wrote
     * @param given the events the writer names itself, by plan id; each comes first in its plan's
     *     events, so what follows is judged on the plan they leave
     * @return each plan's events in order
     */
    public Map<String, List<PlanEvent>> events(
            final Map<String, Plan> plans,
            final Snapshot before,
            final Snapshot after,
            final Maker maker,
            final Function<String, Instant> now,
            final boolean saved,
            final Map<String, List<PlanEvent>> given) {
        final java.util.Set<String> ids = new java.util.TreeSet<>(plans.keySet());
        after.runs()
                .values()
                .forEach(
                        run -> {
                            final @Nullable String id = run.plan();
                            if (id != null) {
                                ids.add(id);
                            }
                        });
        final Map<String, List<PlanEvent>> events = new LinkedHashMap<>();
        for (final String id : ids) {
            final List<PlanEvent> made =
                    events(
                            new Events(plans.get(id), now.apply(id), saved),
                            given.getOrDefault(id, List.of()),
                            id,
                            before,
                            after,
                            maker);
            if (!made.isEmpty()) {
                events.put(id, made);
            }
        }
        return events;
    }

    private List<PlanEvent> events(
            final Events out,
            final List<PlanEvent> given,
            final String id,
            final Snapshot before,
            final Snapshot after,
            final Maker maker) {
        given.forEach(out::add);
        if (out.running() && !out.now.isBefore(out.plan().bounds().end())) {
            out.add(
                    EventKind.PLAN_ENDED,
                    Maker.PLANNER,
                    PlanReasons.ENDED_TIME,
                    null,
                    out.id(),
                    Map.of());
        }
        for (final Run run : after.runs().values()) {
            if (!id.equals(run.plan())) {
                continue;
            }
            final Run was = before.runs().get(RunKeys.of(run));
            if (was != null && was.id().equals(run.id())) {
                continue;
            }
            started(out, was, run, maker);
        }
        final @Nullable Plan current = out.plan;
        if (current == null) {
            return out.events;
        }
        // An ended plan's tasks run on, so their ends, stops, landings and saves are its events
        // too.
        for (final String story : current.scope().byRun().keySet()) {
            final Run run = after.runs().get(RunKeys.key(story, id));
            if (run == null) {
                continue;
            }
            final Run was = before.runs().get(RunKeys.key(story, id));
            changed(
                    out,
                    was != null && was.id().equals(run.id()) ? was : null,
                    run,
                    maker,
                    before,
                    after);
        }
        if (!out.running()) {
            return out.events;
        }
        placed(out, after);
        return out.events;
    }

    /**
     * The event that ends a plan whose end time passed, for a read that finds it so.
     *
     * @param plan the plan
     * @param now the time
     * @return the event, or null when the plan does not run or its end has not passed
     */
    public static @Nullable PlanEvent expired(final @Nullable Plan plan, final Instant now) {
        if (plan == null || !plan.running() || now.isBefore(plan.bounds().end())) {
            return null;
        }
        return new PlanEvent(
                0,
                now,
                EventKind.PLAN_ENDED,
                Maker.PLANNER,
                PlanReasons.ENDED_TIME,
                null,
                plan.id(),
                Map.of());
    }

    /**
     * A new run starts its own plan; an existing plan keeps its original start. A run that names a
     * running plan its story's run before did not name was ordered into a released plan: it is told
     * as one event with the run, written with the run itself, so an order a crash cut off is found.
     */
    private void started(
            final Events out, final @Nullable Run was, final Run run, final Maker maker) {
        if (out.plan != null) {
            if (out.running() && (was == null || !out.id().equals(was.plan()))) {
                final Map<String, String> change = new LinkedHashMap<>();
                final java.util.Set<String> ordered = new java.util.TreeSet<>(issues(run));
                ordered.addAll(run.heldBack());
                change.put("run", run.id());
                change.put("story", run.story());
                change.put("issues", String.join(",", ordered));
                out.add(
                        EventKind.RUN_ORDERED,
                        maker,
                        PlanReasons.ORDERED,
                        run.to(),
                        run.story(),
                        change);
            }
            return;
        }
        final PlanRules rules = setup.rules().get();
        final Map<String, String> change = new LinkedHashMap<>();
        change.put("end", out.now.plus(rules.duration()).toString());
        change.put("tokens", Long.toString(rules.tokens()));
        if (!rules.owners().isEmpty()) {
            change.put(PlanFold.OWNERS, PlanFold.pairs(rules.owners()));
        }
        change.put("story", run.story());
        change.put("issues", String.join(",", issues(run)));
        change.put("run", run.id());
        setup.placements().calibration().write(change);
        if (run.ofNoStory()) {
            change.put(PlanFold.ALONE, "true");
        }
        out.add(
                EventKind.PLAN_STARTED,
                maker,
                PlanReasons.STARTED_WORK,
                run.to(),
                java.util.Objects.requireNonNull(run.plan()),
                change);
    }

    /**
     * Whether a task an offer started in was made by another offer: one of any run, of another plan
     * too, or the last build of an issue whose run was replaced. A build this very write moved to
     * the offer's new task is none.
     */
    public static boolean stoodAlready(
            final Snapshot before, final Snapshot after, final String offer, final String task) {
        return before.builds().values().stream()
                        .anyMatch(
                                build -> !build.offer().equals(offer) && build.task().equals(task))
                || java.util.stream.Stream.of(before, after)
                        .flatMap(snapshot -> snapshot.runs().values().stream())
                        .flatMap(run -> run.offers().stream())
                        .anyMatch(other -> !other.id().equals(offer) && task.equals(other.task()));
    }

    /**
     * Adds a task's event that also names the issues of its offer, as a run's order names its own.
     * An event is lost with every other of its write when its line is over the size one may have,
     * so issues too many to fit are left out.
     */
    private void naming(
            final Events out,
            final EventKind kind,
            final Maker maker,
            final Reason reason,
            final Offer offer,
            final Map<String, String> change) {
        final Map<String, String> named = new LinkedHashMap<>(change);
        named.put("issues", String.join(",", new java.util.TreeSet<>(offer.binding().issues())));
        final PlanEvent event =
                new PlanEvent(0, out.now, kind, maker, reason, null, offer.id(), named);
        final Map<String, String> without = new LinkedHashMap<>(change);
        without.remove(PlanFold.LANDED);
        out.add(kind, maker, reason, null, offer.id(), fits(event) ? named : without);
    }

    /** Whether an event's line fits the size a line may have, with room for its revision. */
    private boolean fits(final PlanEvent event) {
        try {
            new PlanStore.Line(0, setup.codec().line(event));
            return true;
        } catch (final IllegalArgumentException tooLong) {
            return false;
        }
    }

    /**
     * The working state whose work rule a run's save was made under: that of the offer whose issues
     * the save takes into work; null for any other save, as its mark does not name the offer whose
     * rule it follows.
     */
    private static @Nullable String rule(final Run run, final PendingSave save) {
        final PendingSave.@Nullable Taking take = save.take();
        return take == null
                ? null
                : run.offers().stream()
                        .filter(offer -> offer.id().equals(take.offer()))
                        .map(offer -> offer.binding().state())
                        .findFirst()
                        .orElse(null);
    }

    /** What changed in a run of the scope: its offers, places, attentions and save. */
    private void changed(
            final Events out,
            final @Nullable Run was,
            final Run run,
            final Maker maker,
            final Snapshot earlier,
            final Snapshot written) {
        final Map<String, Offer> before = new HashMap<>();
        if (was != null) {
            was.offers().forEach(offer -> before.put(offer.id(), offer));
        }
        for (final Offer offer : run.offers()) {
            final Offer prior = before.get(offer.id());
            final String status = prior == null ? "" : prior.status();
            final Map<String, String> change = new LinkedHashMap<>();
            change.put("run", run.id());
            change.put("offer", offer.id());
            change.put("story", run.story());
            change.put("role", offer.binding().role().name());
            if (!status.equals(offer.status())) {
                switch (offer.status()) {
                    case STARTED -> {
                        final @Nullable String task = offer.task();
                        if (task != null && stoodAlready(earlier, written, offer.id(), task)) {
                            // It has no record of its own: the task's one record is looked for by
                            // the task's name, as its first offer may be in no run of the plan.
                            change.put(PlanFold.AGAIN, "true");
                            change.put(PlanFold.TASK, task);
                        }
                        out.add(
                                EventKind.TASK_STARTED,
                                maker,
                                PlanReasons.TASK_STARTED,
                                null,
                                offer.id(),
                                change);
                    }
                    case ENDED -> {
                        final org.fuin.porelo.planner.core.work.@Nullable Ended ended =
                                offer.ended();
                        change.put("finished", Boolean.toString(ended != null && ended.finished()));
                        if (built(run)) {
                            change.put("built", "true");
                        }
                        if (ended != null && ended.finished()) {
                            out.add(
                                    EventKind.TASK_ENDED,
                                    maker,
                                    PlanReasons.TASK_ENDED,
                                    null,
                                    offer.id(),
                                    change);
                        } else {
                            naming(
                                    out,
                                    EventKind.TASK_ENDED,
                                    maker,
                                    PlanReasons.TASK_ENDED,
                                    offer,
                                    change);
                        }
                        if (ended != null && !ended.landed().isEmpty()) {
                            naming(
                                    out,
                                    EventKind.WORK_LANDED,
                                    maker,
                                    PlanReasons.WORK_LANDED,
                                    offer,
                                    landed(change, run, offer));
                        }
                    }
                    case STOPPED -> {
                        final @Nullable ReportedTask report = written.reported().get(offer.id());
                        if (report != null && report.stopped()) {
                            PlanFold.report(report, change);
                        }
                        naming(
                                out,
                                EventKind.TASK_STOPPED,
                                maker,
                                report != null && report.stopped()
                                        ? new Reason(report.finding().name(), report.reason())
                                        : PlanReasons.TASK_STOPPED,
                                offer,
                                change);
                    }
                    default -> {
                        // An offer made or voided is the plan's placement, not a task's event.
                    }
                }
            } else if (ENDED.equals(offer.status()) && prior != null && landedNow(prior, offer)) {
                naming(
                        out,
                        EventKind.WORK_LANDED,
                        maker,
                        PlanReasons.WORK_LANDED,
                        offer,
                        landed(change, run, offer));
            } else if (prior != null && arrived(offer) && !arrived(prior)) {
                more(out, maker, offer, change, built(run, offer, offer.binding().issues()));
            }
        }
        for (final Map.Entry<String, IssuePlace> place : run.places().entrySet()) {
            final @Nullable IssuePlace prior =
                    was == null ? null : was.places().get(place.getKey());
            if (merged(place.getValue()) && (prior == null || !merged(prior))) {
                merged(out, maker, run, place.getKey(), place.getValue());
            }
        }
        for (final String issue : run.places().keySet()) {
            if (was == null || !was.places().containsKey(issue)) {
                out.add(
                        EventKind.WORK_AT_GATE,
                        maker,
                        PlanReasons.WORK_AT_GATE,
                        null,
                        issue,
                        Map.of("run", run.id(), "story", run.story()));
            }
        }
        for (final Map.Entry<String, NextStep.Progress> issue : run.issues().entrySet()) {
            final NextStep.Progress now = issue.getValue();
            final NextStep.@Nullable Progress then =
                    was == null ? null : was.issues().get(issue.getKey());
            final Map<String, String> change = new LinkedHashMap<>();
            change.put("run", run.id());
            change.put("story", run.story());
            final DeputyItem.@Nullable Last answer =
                    DeputyItem.given(DeputyItem.key(out.id(), issue.getKey()), earlier, written);
            if (answer != null) {
                // Told where the issue goes on asking too, as one left to the person does.
                final Map<String, String> given = new LinkedHashMap<>(change);
                given.put("was", answer.askedFor());
                given.put(ANSWER, answer.answer());
                out.add(
                        EventKind.ATTENTION_ANSWERED,
                        answerer(answer),
                        new Reason(answer.answer(), answer.reason()),
                        null,
                        issue.getKey(),
                        given);
                continue;
            }
            final @Nullable ReportedTask report =
                    ReportedTasks.asking(written, run, issue.getKey(), now);
            if (report != null) {
                PlanFold.report(report, change);
            }
            // A second report of a task past the bound asks anew, though the issue asks already.
            final boolean anew =
                    report != null
                            && !report.stopped()
                            && !report.equals(ReportedTasks.of(earlier, report));
            if (now.needsYou()
                    && (then == null
                            || !then.needsYou()
                            || !then.reason().equals(now.reason())
                            || anew)) {
                out.add(
                        EventKind.ATTENTION_RAISED,
                        maker,
                        report == null
                                ? PlanReasons.attention(now.reason())
                                : new Reason(now.reason(), report.reason()),
                        null,
                        issue.getKey(),
                        change);
            } else if (!now.needsYou() && then != null && then.needsYou()) {
                final boolean answered = maker.kind() == Maker.Kind.PERSON;
                out.add(
                        answered ? EventKind.ATTENTION_ANSWERED : EventKind.ATTENTION_LEFT,
                        maker,
                        answered ? PlanReasons.ANSWERED : PlanReasons.LEFT,
                        null,
                        issue.getKey(),
                        Map.of("run", run.id(), "story", run.story(), "was", then.reason()));
            }
        }
        final @Nullable PendingSave pending = was == null ? null : was.pending();
        if (out.saved
                && was != null
                && pending != null
                && run.pending() == null
                && !run.halted()
                && !pending.id().isEmpty()) {
            out.add(
                    EventKind.ISSUE_MOVED,
                    maker,
                    PlanReasons.SAVED,
                    rule(was, pending),
                    pending.id(),
                    Map.of(
                            "run",
                            run.id(),
                            "story",
                            run.story(),
                            "items",
                            Integer.toString(pending.items().size())));
        }
    }

    /**
     * Who gave an answer: the deputy's task by its role and offer, else the person.
     *
     * @param answer the answer
     * @return the maker
     */
    public static Maker answerer(final DeputyItem.Last answer) {
        final @Nullable String role = answer.role();
        final @Nullable String offer = answer.offer();
        return role == null || offer == null ? Maker.PERSON : Maker.task(role, offer);
    }

    /**
     * A PLACED event for each group placed anew, moved or no longer placed, and one per story whose
     * ends moved, naming the event of this write that moved them.
     */
    private void placed(final Events out, final Snapshot after) {
        final long movedBy = movedBy(out.events, out.base);
        final Plan plan = out.plan();
        for (final PlanEvent event :
                placements(
                        plan,
                        setup.placements().place(plan, after, setup.host(), out.now),
                        movedBy,
                        out.now)) {
            out.add(event);
        }
    }

    /**
     * The revision the record gives the last event of a write that is not a placement, as it
     * numbers a write's events in order after the plan's last one; 0 when the write has none, so no
     * older event is named as the cause.
     *
     * @param events the write's events so far, in order
     * @param base the plan's revision before the write
     * @return the revision, or 0 for none
     */
    static long movedBy(final List<PlanEvent> events, final long base) {
        long movedBy = 0;
        for (int at = 0; at < events.size(); at++) {
            if (events.get(at).kind() != EventKind.PLACED) {
                movedBy = base + at + 1;
            }
        }
        return movedBy;
    }

    /**
     * The PLACED events a schedule makes against the plan as it stands: one per group placed anew,
     * moved or no longer placed, then, when any was, one per story whose forecast ends moved by a
     * minute or more, each naming the baseline and the event that moved it. Time passing alone
     * moves nothing: a group not started shifts with the time and keeps its place, order, reason
     * and length, so it is not placed again; a group at work past its estimate grows and is.
     *
     * @param plan the plan as it stands
     * @param schedule the schedule computed now
     * @param movedBy the revision of the event that caused the recompute, 0 for none
     * @param now the time
     * @return the events, each numbered 0
     */
    public static List<PlanEvent> placements(
            final Plan plan,
            final PlanPlacements.Schedule schedule,
            final long movedBy,
            final Instant now) {
        final List<PlanEvent> events = new ArrayList<>();
        final Map<String, Placement> then = new LinkedHashMap<>();
        plan.placements().forEach(placement -> then.put(placement.group(), placement));
        for (final Placement placement : schedule.placements()) {
            if (moved(then.remove(placement.group()), placement)) {
                final Map<String, String> change = new LinkedHashMap<>();
                change.put("lane", placement.lane());
                final @Nullable String subLane = placement.subLane();
                final @Nullable String repository = placement.repository();
                if (subLane != null) {
                    change.put(PlanFold.SUB_LANE, subLane);
                }
                if (repository != null) {
                    change.put(PlanFold.REPOSITORY, repository);
                }
                change.put("kind", placement.kind());
                change.put("order", Integer.toString(placement.order()));
                change.put("startsNow", Boolean.toString(placement.startsNow()));
                final @Nullable Instant start = placement.start();
                final @Nullable Instant end = placement.end();
                if (start != null) {
                    change.put("start", start.toString());
                }
                if (end != null) {
                    change.put("end", end.toString());
                }
                PlanFold.steps(placement, change);
                events.add(placed(now, placement.reason(), placement.group(), change));
            }
        }
        for (final Placement gone : then.values()) {
            events.add(placed(now, gone.reason(), gone.group(), Map.of(PlanFold.REMOVED, "true")));
        }
        final boolean groupsMoved = !events.isEmpty();
        for (final Map.Entry<String, PlanPlacements.Ends> ends : schedule.ends().entrySet()) {
            final String story = ends.getKey();
            final @Nullable Forecast forecast = plan.forecasts().get(story);
            final PlanPlacements.Ends computed = ends.getValue();
            if (forecast == null) {
                continue;
            }
            final @Nullable Instant p80 = computed.withEveryIssueAtP80();
            final @Nullable Baseline first = plan.baselines().get(story);
            // The first end after joining is the promise a result measures, however close it is.
            final boolean needsFirst = first != null && first.planned() == null;
            // A size measured or no longer measured moves no group, and a stale end would stay.
            final boolean measuredAnew =
                    (forecast.endWithEveryIssueAtP80() == null) != (p80 == null);
            final boolean moved =
                    measuredAnew
                            || groupsMoved
                                    && !(sameMinute(
                                                    forecast.endByEstimates(),
                                                    computed.byEstimates())
                                            && sameMinute(forecast.endWithEveryIssueAtP80(), p80));
            if (!needsFirst && !moved) {
                continue;
            }
            final Map<String, String> change = new LinkedHashMap<>();
            change.put(PlanFold.END_BY_ESTIMATES, computed.byEstimates().toString());
            final @Nullable Double estimated = schedule.estimatedMinutes().get(story);
            if (needsFirst && estimated != null) {
                change.put(PlanFold.ESTIMATED_MINUTES, Double.toString(estimated));
            }
            if (p80 != null) {
                change.put(PlanFold.END_AT_P80, p80.toString());
            }
            final @Nullable Baseline baseline = plan.baselines().get(story);
            if (baseline != null) {
                change.put("baseline", baseline.end().toString());
                change.put(
                        "againstBaseline",
                        Long.toString(
                                java.time.Duration.between(baseline.end(), computed.byEstimates())
                                        .toMinutes()));
            }
            if (movedBy > 0) {
                change.put(MOVED_BY, Long.toString(movedBy));
            }
            events.add(placed(now, PlanReasons.ENDS_MOVED, story, change));
        }
        return events;
    }

    /** Whether a placement changed beyond shifting with the time, by the minute. */
    private static boolean moved(final @Nullable Placement then, final Placement now) {
        if (then == null
                || !then.lane().equals(now.lane())
                || !java.util.Objects.equals(then.subLane(), now.subLane())
                || !java.util.Objects.equals(then.repository(), now.repository())
                || !then.kind().equals(now.kind())
                || then.order() != now.order()
                || !then.reason().equals(now.reason())
                || then.startsNow() != now.startsNow()
                || !java.util.Objects.equals(then.parent(), now.parent())
                || !java.util.Objects.equals(then.step(), now.step())
                || !then.needs().equals(now.needs())
                || then.critical() != now.critical()
                || then.unestimated() != now.unestimated()) {
            return true;
        }
        final @Nullable Instant start = now.start();
        final @Nullable Instant end = now.end();
        final @Nullable Instant thenStart = then.start();
        final @Nullable Instant thenEnd = then.end();
        if (start == null || end == null || thenStart == null || thenEnd == null) {
            return (start == null) != (thenStart == null) || (end == null) != (thenEnd == null);
        }
        final boolean sameLength =
                java.time.Duration.between(start, end).toMinutes()
                        == java.time.Duration.between(thenStart, thenEnd).toMinutes();
        return !sameLength && !(sameMinute(thenStart, start) && sameMinute(thenEnd, end));
    }

    private static boolean sameMinute(final @Nullable Instant one, final @Nullable Instant other) {
        if (one == null || other == null) {
            return one == other;
        }
        return java.time.Duration.between(one, other).abs().toMinutes() < 1;
    }

    private static PlanEvent placed(
            final Instant now,
            final Reason reason,
            final String subject,
            final Map<String, String> change) {
        return new PlanEvent(
                0, now, EventKind.PLACED, Maker.PLANNER, reason, null, subject, change);
    }

    /**
     * Whether a run's work is built: no offer offered or at work, every other ended done, none
     * voided alone, nothing asks, nothing is held back, no save is in flight and no work waits at a
     * place.
     */
    private static boolean built(final Run run) {
        if (run.stopped()
                || run.halted()
                || run.pending() != null
                || !run.heldBack().isEmpty()
                || !run.places().isEmpty()
                || !run.placeOffers().isEmpty()) {
            return false;
        }
        boolean ended = false;
        for (final Offer offer : run.offers()) {
            final org.fuin.porelo.planner.core.work.@Nullable Ended end = offer.ended();
            if (ENDED.equals(offer.status()) && end != null && end.finished()) {
                ended = true;
            } else if (!VOID.equals(offer.status())) {
                return false;
            }
        }
        return ended && run.issues().values().stream().noneMatch(NextStep.Progress::needsYou);
    }

    private static boolean landedNow(final Offer prior, final Offer offer) {
        final org.fuin.porelo.planner.core.work.@Nullable Ended was = prior.ended();
        final org.fuin.porelo.planner.core.work.@Nullable Ended now = offer.ended();
        return (was == null || was.landed().isEmpty()) && now != null && !now.landed().isEmpty();
    }

    private static Map<String, String> landed(
            final Map<String, String> change, final Run run, final Offer offer) {
        final Map<String, String> landed = new LinkedHashMap<>(change);
        landed.remove("finished");
        landed.remove("built");
        if (arrived(offer)) {
            landed.putAll(built(run, offer, offer.binding().issues()));
        }
        return landed;
    }

    /** Whether a task that pushes work ended done and its push landed. */
    private static boolean arrived(final Offer offer) {
        final @Nullable Ended ended = offer.ended();
        return authored(offer) && ended != null && !ended.landed().isEmpty();
    }

    private static boolean authored(final Offer offer) {
        return ENDED.equals(offer.status()) && worked(offer);
    }

    /**
     * Whether an offer another run of the story left void for its work was built in this plan: work
     * started before the plan is another's.
     */
    private static boolean carried(final Offer offer, final Plan plan) {
        final @Nullable String since = offer.since();
        try {
            return "VOID".equals(offer.status())
                    && worked(offer)
                    && since != null
                    && !Instant.parse(since).isBefore(plan.started());
        } catch (final java.time.format.DateTimeParseException unreadable) {
            return false;
        }
    }

    private static boolean worked(final Offer offer) {
        final @Nullable Ended ended = offer.ended();
        return ended != null
                && offer.binding().role().pushesWork()
                && WorkEnds.Outcome.of(ended) == WorkEnds.Outcome.DONE;
    }

    /** Whether the pull request of a place's own task is read as merged or landed. */
    public static boolean merged(final IssuePlace place) {
        return RunPlace.own().equals(place.place()) && PlanFacts.merged(place.last());
    }

    /**
     * The events of merges whose places the write that tells them forgets.
     *
     * @param plan the plan
     * @param run the run as it kept the places
     * @param places the places read as merged, by issue
     * @param maker the maker of the write
     * @param now the time of the write
     * @return the events in order
     */
    public List<PlanEvent> merged(
            final Plan plan,
            final Run run,
            final Map<String, IssuePlace> places,
            final Maker maker,
            final Instant now) {
        final Events out = new Events(plan, now, false);
        places.forEach((issue, place) -> merged(out, maker, run, issue, place));
        return out.events;
    }

    /**
     * Tells of each task whose work went into a pull request that merged, once: a move that was not
     * written has the merge read again.
     */
    private void merged(
            final Events out,
            final Maker maker,
            final Run run,
            final String issue,
            final IssuePlace place) {
        for (final Offer offer : run.offers()) {
            if (place.authorRuns().contains(offer.id())
                    && (authored(offer) || carried(offer, out.plan()))
                    && out.plan().done().stream()
                            .noneMatch(
                                    done ->
                                            done.offer().equals(offer.id())
                                                    && done.issue().equals(issue))) {
                final Map<String, String> change = new LinkedHashMap<>();
                change.put("run", run.id());
                change.put("offer", offer.id());
                change.put("story", run.story());
                change.put("role", offer.binding().role().name());
                more(out, maker, offer, change, built(null, offer, List.of(issue)));
            }
        }
    }

    /** Tells when an offer's work was built, of a push the log named as landed before. */
    private void more(
            final Events out,
            final Maker maker,
            final Offer offer,
            final Map<String, String> change,
            final Map<String, String> built) {
        if (built.isEmpty()) {
            return;
        }
        final Map<String, String> more = new LinkedHashMap<>(change);
        more.putAll(built);
        more.put("issues", String.valueOf(built.get(PlanFold.LANDED)));
        more.put(PlanFold.MORE, "true");
        final PlanEvent event =
                new PlanEvent(
                        0,
                        out.now,
                        EventKind.WORK_LANDED,
                        maker,
                        PlanReasons.WORK_LANDED,
                        null,
                        offer.id(),
                        more);
        if (fits(event)) {
            out.add(event);
        }
    }

    /**
     * What a landing tells of the issues built by an offer's task: which, where and from when to
     * when; empty where its start or end is not known or none of them landed with it.
     *
     * @param run the run whose places tell which issue's work waits elsewhere, or null where the
     *     issues are known to have landed
     */
    private static Map<String, String> built(
            final @Nullable Run run, final Offer offer, final List<String> of) {
        final String issues =
                of.stream()
                        .filter(issue -> run == null || !waits(run, issue, offer))
                        .sorted()
                        .collect(java.util.stream.Collectors.joining(","));
        final @Nullable String since = offer.since();
        final @Nullable Ended ended = offer.ended();
        if (issues.isEmpty() || since == null || ended == null) {
            return Map.of();
        }
        final Instant start;
        final Instant end;
        try {
            start = Instant.parse(since);
            end = WorkInputs.reportedAt(ended.at());
        } catch (final java.time.format.DateTimeParseException unreadable) {
            return Map.of();
        }
        return start.isBefore(end)
                ? Map.of(
                        PlanFold.LANDED, issues,
                        PlanFold.REPOSITORY, offer.binding().repository(),
                        PlanFold.START, start.toString(),
                        PlanFold.END, end.toString())
                : Map.of();
    }

    /**
     * Whether an issue's work still waits though a push of the offer's task landed: at another
     * task's place, or at the pull request the push was forwarded to. Where no place waits at that
     * pull request the plan takes the work as landed, as nobody looks there again.
     */
    private static boolean waits(final Run run, final String issue, final Offer offer) {
        final @Nullable IssuePlace place = run.places().get(issue);
        return place != null
                && (!place.authorRuns().contains(offer.id())
                        || RunPlace.own().equals(place.place()) && !merged(place));
    }

    private static List<String> issues(final Run run) {
        final List<String> issues = new ArrayList<>(run.issues().keySet());
        java.util.Collections.sort(issues);
        return issues;
    }

    /** The events so far, with the plan as they leave it. */
    private static final class Events {
        private final List<PlanEvent> events = new ArrayList<>();
        private final Instant now;
        private final long base;
        private @Nullable Plan plan;

        /** Whether the write records a save the store wrote. */
        private final boolean saved;

        Events(final @Nullable Plan plan, final Instant now, final boolean saved) {
            this.plan = plan;
            this.now = now;
            this.saved = saved;
            this.base = plan == null ? 0 : plan.revision();
        }

        void add(final PlanEvent event) {
            events.add(event);
            plan = PlanFold.apply(plan, event);
        }

        boolean running() {
            return plan != null && plan.running();
        }

        Plan plan() {
            return java.util.Objects.requireNonNull(plan, "plan");
        }

        String id() {
            return plan().id();
        }

        void add(
                final EventKind kind,
                final Maker maker,
                final Reason reason,
                final @Nullable String rule,
                final String subject,
                final Map<String, String> change) {
            add(new PlanEvent(0, now, kind, maker, reason, rule, subject, change));
        }
    }
}
