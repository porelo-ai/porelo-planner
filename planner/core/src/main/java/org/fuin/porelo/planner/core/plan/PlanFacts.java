package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.core.Blockers;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.PlanBlockers;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.Takes;
import org.fuin.porelo.planner.core.Velocity;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Wait;
import org.jspecify.annotations.Nullable;

/**
 * Reads what the scheduler needs from the board, the work record, the velocity and the plan's own
 * inputs: per issue of the scope its repository, estimate, 80th percentile, blockers and where its
 * work stands, and per story its priority.
 */
final class PlanFacts {

    private static final String OFFERED = "OFFERED";
    private static final String STARTED = "STARTED";
    private static final String ENDED = "ENDED";
    private static final String VOID = "VOID";

    /** The source of an estimate the board gives, beside those the plan's inputs name. */
    private static final String TRACKER = "TRACKER";

    private PlanFacts() {}

    /**
     * The facts of a plan.
     *
     * @param plan the plan
     * @param work the work record
     * @param board the board as last read
     * @param host this planner's host id: the plan works only an issue whose Plan field names this
     *     host and the plan
     * @param samples the velocity samples by repository, then size
     * @return the facts, without steps beside the builds
     */
    static PlanSchedule.Facts facts(
            final Plan plan,
            final Snapshot work,
            final Board board,
            final String host,
            final Map<String, Map<String, List<Double>>> samples) {
        return facts(plan, work, board, host, samples, Steps.NONE);
    }

    /**
     * The facts of a plan's issues, read from the work record and the board.
     *
     * @param plan the plan
     * @param work the work record
     * @param board the board as last read
     * @param host this planner's host id: the plan works only an issue whose Plan field names this
     *     host and the plan
     * @param samples the velocity samples by repository, then size
     * @param steps the steps each issue takes beside its build
     * @return the facts; an issue the board does not hold is left out
     */
    static PlanSchedule.Facts facts(
            final Plan plan,
            final Snapshot work,
            final Board board,
            final String host,
            final Map<String, Map<String, List<Double>>> samples,
            final Steps steps) {
        final Set<String> inPlan = new LinkedHashSet<>();
        plan.scope().byRun().values().forEach(inPlan::addAll);
        // An open sub-issue of an issue of the plan is placed as a step of that issue, so a blocker
        // naming it is timed by its end.
        final Map<String, List<Issue>> subIssues = new LinkedHashMap<>();
        for (final Issue sub : board.issues()) {
            final @Nullable String parent = sub.parent();
            if (parent != null && inPlan.contains(parent) && !closed(board, sub)) {
                subIssues.computeIfAbsent(parent, k -> new ArrayList<>()).add(sub);
            }
        }
        subIssues.values().forEach(subs -> subs.forEach(sub -> inPlan.add(sub.id())));
        final List<PlanSchedule.Item> items = new ArrayList<>();
        final Map<String, String> priorities = new LinkedHashMap<>();
        for (final Map.Entry<String, List<String>> story : plan.scope().byRun().entrySet()) {
            // An issue of no story weighs by its own priority, as a story by its.
            (plan.scope().noStory(story.getKey())
                            ? board.issue(story.getKey())
                                    .flatMap(alone -> Optional.ofNullable(alone.priority()))
                            : board.story(story.getKey()).map(Story::priority))
                    .ifPresent(priority -> priorities.put(story.getKey(), priority));
            final @Nullable Run run = RunKeys.ofPlan(work, story.getKey(), plan.id());
            for (final String id : story.getValue()) {
                final Optional<Issue> found = board.issue(id);
                if (found.isPresent()) {
                    items.add(
                            item(
                                    plan,
                                    story.getKey(),
                                    found.get(),
                                    run,
                                    work,
                                    board,
                                    host,
                                    inPlan,
                                    samples));
                    for (final Issue sub : subIssues.getOrDefault(id, List.of())) {
                        // A sub-issue the scope holds itself is an item of its own owner alone.
                        if (!plan.scope().holds(sub.id())) {
                            items.add(
                                    item(
                                            plan,
                                            story.getKey(),
                                            sub,
                                            run,
                                            work,
                                            board,
                                            host,
                                            inPlan,
                                            samples));
                        }
                    }
                }
            }
        }
        return new PlanSchedule.Facts(items, priorities, steps);
    }

    /**
     * Each run's whole estimate before calibration, where every issue of it has one: what a result
     * keeps of the story as it joined, which a partial sum would understate.
     */
    static Map<String, Double> estimates(final Plan plan, final PlanSchedule.Facts facts) {
        final Map<String, PlanSchedule.Item> byIssue = new java.util.HashMap<>();
        facts.items().forEach(item -> byIssue.putIfAbsent(item.issue(), item));
        final Map<String, Double> estimates = new LinkedHashMap<>();
        for (final Map.Entry<String, List<String>> run : plan.scope().byRun().entrySet()) {
            double minutes = 0;
            boolean complete = true;
            for (final String issue : run.getValue()) {
                final PlanSchedule.@Nullable Item item = byIssue.get(issue);
                final @Nullable Double given = item == null ? null : item.minutes();
                if (given == null) {
                    complete = false;
                    break;
                }
                minutes += given;
            }
            if (complete) {
                estimates.put(run.getKey(), minutes);
            }
        }
        return estimates;
    }

    /** The estimate each issue is placed with, by its id, from where {@link #minutes} took it. */
    static Map<String, Inputs.Estimate> used(final Inputs inputs, final PlanSchedule.Facts facts) {
        final Map<String, Inputs.Estimate> used = new LinkedHashMap<>();
        for (final PlanSchedule.Item item : facts.items()) {
            final @Nullable Double minutes = item.minutes();
            final Inputs.@Nullable Estimate set = inputs.estimates().get(item.issue());
            final Inputs.@Nullable Remaining left = inputs.remaining().get(item.issue());
            if (left != null) {
                used.put(item.issue(), new Inputs.Estimate(null, left.minutes(), TRACKER));
                continue;
            }
            used.put(
                    item.issue(),
                    set != null && (set.remaining() != null || set.estimate() != null)
                            ? set
                            : new Inputs.Estimate(
                                    minutes == null ? null : Math.toIntExact(Math.round(minutes)),
                                    null,
                                    TRACKER));
        }
        return used;
    }

    private static PlanSchedule.Item item(
            final Plan plan,
            final String story,
            final Issue issue,
            final @Nullable Run run,
            final Snapshot work,
            final Board board,
            final String host,
            final Set<String> inPlan,
            final Map<String, Map<String, List<Double>>> samples) {
        final String id = issue.id();
        final @Nullable Double minutes = minutes(plan.inputs(), issue);
        final Inputs.@Nullable Remaining left = plan.inputs().remaining().get(id);
        final List<String> blockers = new ArrayList<>();
        final boolean draft = plan.state() == PlanState.DRAFT;
        boolean held = plan.inputs().waits().containsKey(id);
        final Set<String> named = PlanBlockers.inPlan(id, issue, plan.inputs(), run);
        final boolean waits = run != null && run.heldBack().contains(id);
        final Set<String> done = Blockers.doneStates(board);
        for (final String blocker : named) {
            final @Nullable Issue by = board.issue(blocker).orElse(null);
            if (by != null && done.contains(by.state())) {
                // Done, it holds nothing, whether or not its link still stands.
                continue;
            }
            // Unknown to the board and still named, it keeps the issue from being offered.
            held |= by == null && issue.blockedBy().contains(blocker);
            if (inPlan.contains(blocker)) {
                blockers.add(blocker);
                // Built, it has no end left to time the wait for its review by.
                held |= waits && by != null && built(work, blocker);
            } else if (board.issue(blocker)
                    .map(b -> !closed(board, b))
                    // Unknown to the board, it holds a draft's issue, as the draft's check says.
                    .orElse(draft)) {
                held = true;
            }
        }
        for (final Wait wait : issue.waitsOn()) {
            held |= !Boolean.TRUE.equals(wait.done());
        }
        // Held back by its run for what the board does not name, it is not offered and takes no
        // lane.
        held |= waits && blockers.isEmpty();
        final Instant[] since = new Instant[1];
        // A draft's issue carries no mark and has no run yet: it counts as its release leaves it,
        // ordered and not started.
        final PlanSchedule.State state =
                draft
                        ? closed(board, issue) ? PlanSchedule.State.DONE : PlanSchedule.State.OPEN
                        : state(board, issue, run, marked(plan, board, host, issue), since);
        return new PlanSchedule.Item(
                id,
                story,
                issue.repository(),
                minutes,
                remaining(plan.inputs(), issue),
                p80(samples, issue, minutes),
                blockers,
                state,
                since[0],
                held,
                issue.parent() != null && inPlan.contains(issue.parent()) ? issue.parent() : null,
                issue.size(),
                left == null ? null : left.at());
    }

    /** Whether the building of an issue ended, as {@link #state} reads it, whatever came after. */
    private static boolean built(final Snapshot work, final String issue) {
        for (final Run run : work.runs().values()) {
            if (afterLanding(run, issue) != null) {
                // Its reading or its rework has an end to time the wait by.
                return false;
            }
            for (final Offer offer : run.offers()) {
                if (!offer.binding().issues().contains(issue)) {
                    continue;
                }
                if (STARTED.equals(offer.status())) {
                    return false;
                }
                final @Nullable Ended end = offer.ended();
                if (ENDED.equals(offer.status()) && end != null && end.finished()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the minutes are what was set as left, not a whole estimate. */
    private static boolean remaining(final Inputs inputs, final Issue issue) {
        if (inputs.remaining().containsKey(issue.id())) {
            return true;
        }
        final Inputs.@Nullable Estimate set = inputs.estimates().get(issue.id());
        return set != null && set.remaining() != null;
    }

    /**
     * What the assistant said is left, else the person's estimate, what is left of it first, else
     * the board's.
     */
    private static @Nullable Double minutes(final Inputs inputs, final Issue issue) {
        final Inputs.@Nullable Remaining said = inputs.remaining().get(issue.id());
        if (said != null) {
            return (double) said.minutes();
        }
        final Inputs.@Nullable Estimate set = inputs.estimates().get(issue.id());
        if (set != null) {
            final @Nullable Integer left =
                    set.remaining() != null ? set.remaining() : set.estimate();
            if (left != null) {
                return left.doubleValue();
            }
        }
        return issue.estimate();
    }

    /** The estimate times the 80th percentile over the median of its size, where measured. */
    private static @Nullable Double p80(
            final Map<String, Map<String, List<Double>>> samples,
            final Issue issue,
            final @Nullable Double minutes) {
        final @Nullable String size = issue.size();
        if (minutes == null || size == null) {
            return null;
        }
        final Velocity.Figures figures = Velocity.figures(samples, issue.repository(), size);
        final @Nullable Double median = figures.median();
        final @Nullable Double p80 = figures.p80();
        if (median == null || p80 == null || median <= 0) {
            return null;
        }
        return minutes * p80 / median;
    }

    private static PlanSchedule.State state(
            final Board board,
            final Issue issue,
            final @Nullable Run run,
            final boolean marked,
            final Instant[] since) {
        if (closed(board, issue)) {
            return PlanSchedule.State.DONE;
        }
        // An issue whose Plan field names no plan, another plan or another computer is never
        // started by this plan, whatever its run holds: someone else works it, or nobody may.
        if (!marked || run == null) {
            return PlanSchedule.State.ELSEWHERE;
        }
        if (run.stopped() || run.halted()) {
            // Work that landed before the run stopped is done, unless a task works on it again.
            return !waits(run, issue.id())
                            && landed(run, issue.id(), false)
                            && run.offers().stream()
                                    .noneMatch(
                                            offer ->
                                                    STARTED.equals(offer.status())
                                                            && offer.binding()
                                                                    .issues()
                                                                    .contains(issue.id()))
                    ? PlanSchedule.State.DONE
                    : PlanSchedule.State.ELSEWHERE;
        }
        if (waits(run, issue.id())) {
            return PlanSchedule.State.AT_GATE;
        }
        final @Nullable Offer after = afterLanding(run, issue.id());
        if (after != null) {
            since[0] = instant(after.since());
            return PlanSchedule.State.AFTER_LANDING;
        }
        // A task at work counts before any that ended earlier.
        for (final Offer offer : run.offers()) {
            if (STARTED.equals(offer.status()) && offer.binding().issues().contains(issue.id())) {
                since[0] = instant(offer.since());
                return PlanSchedule.State.RUNNING;
            }
        }
        if (landed(run, issue.id(), false)) {
            return PlanSchedule.State.DONE;
        }
        for (final Offer offer : run.offers()) {
            final @Nullable Ended ended = offer.ended();
            if (ENDED.equals(offer.status())
                    && offer.binding().issues().contains(issue.id())
                    && ended != null
                    && ended.finished()) {
                return PlanSchedule.State.DONE;
            }
        }
        for (final Offer offer : run.offers()) {
            // Another planner's take beat the run's offer, or a person moved the issue by hand: it
            // stands where the offer's rule does not take it from, and no take of the run holds it.
            if (VOID.equals(offer.status())
                    && offer.binding().issues().contains(issue.id())
                    && !offer.binding().rule().from().contains(issue.state())
                    && !Takes.held(board, run.offers(), issue.id())
                    && !Takes.owed(board, run.offers(), issue.id())) {
                return PlanSchedule.State.ELSEWHERE;
            }
        }
        return PlanSchedule.State.OPEN;
    }

    /**
     * Whether an issue's work waits at the place its run keeps: the push of the author run the
     * place names did not land, or its task's own pull request did not merge. The place itself is
     * kept longer, so it alone says nothing.
     */
    private static boolean waits(final Run run, final String issue) {
        final @Nullable IssuePlace place = run.places().get(issue);
        if (place == null) {
            return false;
        }
        final IssuePlace.@Nullable Review last = place.last();
        if (RunPlace.own().equals(place.place())) {
            // The push's forwarding to that pull request is kept as a landing.
            return !merged(last);
        }
        final @Nullable Offer bound = bound(run, place);
        return bound == null || !landed(bound);
    }

    /** Whether the last answer read at a place says that the work there merged or landed. */
    static boolean merged(final IssuePlace.@Nullable Review last) {
        return last != null
                && (last.decision() == ReviewOpen.Decision.MERGED
                        || last.decision() == ReviewOpen.Decision.LANDED);
    }

    /** The offer of the last author run a place names, void too where an earlier run held it. */
    private static @Nullable Offer bound(final Run run, final IssuePlace place) {
        final String id = place.authorRuns().getLast();
        return run.offers().stream().filter(o -> o.id().equals(id)).findFirst().orElse(null);
    }

    private static boolean landed(final Offer offer) {
        final @Nullable Ended ended = offer.ended();
        return ended != null && !ended.landed().isEmpty();
    }

    /**
     * Whether work of an issue landed. An offer carried void from an earlier run counts only where
     * the issue's place names it or a task reads it, since an issue built afresh starts anew.
     */
    private static boolean landed(final Run run, final String issue, final boolean read) {
        final @Nullable IssuePlace place = run.places().get(issue);
        final @Nullable Offer bound = place == null ? null : bound(run, place);
        return run.offers().stream()
                .anyMatch(
                        offer ->
                                offer.binding().issues().contains(issue)
                                        && landed(offer)
                                        && (read
                                                || offer == bound
                                                || !VOID.equals(offer.status())));
    }

    /**
     * The task that reads an issue's landed work or reworks it, one at work before one offered;
     * null where there is none or nothing of the issue landed.
     */
    private static @Nullable Offer afterLanding(final Run run, final String issue) {
        @Nullable Offer after = null;
        for (final Offer offer : run.offers()) {
            final boolean started = STARTED.equals(offer.status());
            if (offer.binding().issues().contains(issue)
                    && (started || OFFERED.equals(offer.status()))
                    && landed(run, issue, offer.binding().reading())
                    && (after == null || started)) {
                after = offer;
            }
        }
        return after;
    }

    /**
     * Whether an issue's Plan field names this host and the plan; a step's own empty field counts
     * as its issue's, as the step is a part of that issue.
     */
    private static boolean marked(
            final Plan plan, final Board board, final String host, final Issue issue) {
        final @Nullable PlanMark own = PlanMark.of(issue.plan());
        if (own != null) {
            return own.names(host, plan.id());
        }
        final @Nullable String parent = issue.parent();
        if (parent == null || !plan.scope().holds(parent)) {
            return false;
        }
        final @Nullable Issue of = board.issue(parent).orElse(null);
        final @Nullable PlanMark its = of == null ? null : PlanMark.of(of.plan());
        return its != null && its.names(host, plan.id());
    }

    private static boolean closed(final Board board, final Issue issue) {
        return board.workflow().closed().contains(issue.state());
    }

    private static @Nullable Instant instant(final @Nullable String text) {
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (final DateTimeParseException unreadable) {
            // A start the record cannot name counts from now.
            return null;
        }
    }
}
