package org.fuin.porelo.planner.core.porelo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * Names the group of the running plan an offer belongs to, and the plans' placements, from one read
 * of the project's plans: the read of the placements fixes the plans the groups are named by, so
 * both rest on the same plans. An offer is a group's of a plan only while its run belongs to that
 * plan, the run's story is in the plan's scope and the plan places the group; an offer of work at
 * its gate, a reading or a rework, goes on as the gate's person ordered it, so it is no group the
 * placements hold back.
 */
public final class PlanGroups implements Supplier<List<Placement>> {

    private final Supplier<Standing> plans;
    private final Function<String, @Nullable String> storyOf;
    private final Function<String, @Nullable String> planOf;

    /**
     * One read of a project's plans.
     *
     * @param plans the plans as last computed, none where the project never had one
     * @param unread the ids of the plans that cannot be read now
     */
    public record Standing(List<Plan> plans, Set<String> unread) {

        /** Keeps the plans and the ids. */
        public Standing {
            plans = List.copyOf(plans);
            unread = Set.copyOf(unread);
        }
    }

    /** The running plans of the last read, by id. */
    private final Map<String, Plan> read = new LinkedHashMap<>();

    /** The plans the last read could not read. */
    private Set<String> unread = Set.of();

    /**
     * @param plans reads the project's plans as last computed, and which of them cannot be read
     * @param storyOf the story of a run by the run's id, or null for a run the record does not hold
     * @param planOf the plan of a run by the run's id, or null for a run of no plan or one the
     *     record does not hold
     */
    public PlanGroups(
            final Supplier<Standing> plans,
            final Function<String, @Nullable String> storyOf,
            final Function<String, @Nullable String> planOf) {
        this.plans = plans;
        this.storyOf = storyOf;
        this.planOf = planOf;
    }

    /**
     * The story of a run in a work record.
     *
     * @param work the work record
     * @param run the run's id
     * @return its story, or null where the record holds no such run
     */
    public static @Nullable String storyOf(final Snapshot work, final String run) {
        for (final Run each : work.runs().values()) {
            if (each.id().equals(run)) {
                return each.story();
            }
        }
        return null;
    }

    /**
     * The plan of a run in a work record.
     *
     * @param work the work record
     * @param run the run's id
     * @return its plan, or null where the record holds no such run or the run belongs to no plan
     */
    public static @Nullable String planOf(final Snapshot work, final String run) {
        for (final Run each : work.runs().values()) {
            if (each.id().equals(run)) {
                return each.plan();
            }
        }
        return null;
    }

    /**
     * Reads the project's running plans anew, leaving those the placements rest on as they are.
     *
     * @return the running plans
     */
    public List<Plan> runningNow() {
        return plans.get().plans().stream().filter(Plan::running).toList();
    }

    /**
     * Reads the project's plans and whether one runs; the placements and groups named until the
     * next read rest on them.
     *
     * @return whether a plan runs
     */
    public synchronized boolean running() {
        read.clear();
        final Standing standing = plans.get();
        unread = standing.unread();
        for (final Plan plan : standing.plans()) {
            if (plan.running()) {
                read.put(plan.id(), plan);
            }
        }
        return !read.isEmpty();
    }

    /**
     * The running plans of the last read.
     *
     * @return their ids
     */
    public synchronized Set<String> runningIds() {
        return Set.copyOf(read.keySet());
    }

    /**
     * The plans the last read could not read, of which nobody can tell whether they run.
     *
     * @return their ids
     */
    public synchronized Set<String> unread() {
        return unread;
    }

    /**
     * The placements of the running plans last read, each plan's in its own order.
     *
     * @return the placements, none while no plan runs
     */
    @Override
    public synchronized List<Placement> get() {
        return read.values().stream().flatMap(each -> each.placements().stream()).toList();
    }

    /**
     * The group an offer belongs to under the plans last read, in the plan its run belongs to: of
     * its task's issues, the one that plan places to start now on its agent's own row, else the
     * first placed. A task's offer starts as soon as the agent itself takes up one of its issues;
     * its sub-agents follow inside the task. A blocker the plan's assistant gave one of the issues
     * keeps the whole task, unless the task itself works it.
     *
     * @param candidate the offer
     * @return the group, or null where no running plan places it: the run's plan does not run, the
     *     story is not in its scope, or each issue of its task is done or waits at its gate
     */
    public synchronized @Nullable String group(final OfferStarts.Candidate candidate) {
        final @Nullable String id = planOf.apply(candidate.run());
        final @Nullable Plan now = id == null ? null : read.get(id);
        if (now == null || !now.running()) {
            return null;
        }
        final @Nullable String story = storyOf.apply(candidate.run());
        if (story == null || !now.scope().runs().contains(story)) {
            return null;
        }
        final WorkOrder.Task task = candidate.offered().task();
        @Nullable Placement first = null;
        @Nullable Placement starts = null;
        for (final Placement placement : now.placements()) {
            // A step beside a build is worked inside its issue's task and starts none.
            if (!Placement.GROUP.equals(placement.kind())
                    || !ofTask(placement, story, task)
                    // The work at its gate is the gate's person's; what it asks for goes on.
                    || placement.reason().code().equals(PlanReasons.WAITS_AT_GATE.code())
                    // So does the reading or the rework of work that landed.
                    || Placement.READINGS.equals(placement.subLane())) {
                continue;
            }
            if (keptByPlan(now, placement, task)) {
                return placement.group();
            }
            if (starts == null && placement.startsNow() && placement.subLane() == null) {
                starts = placement;
            }
            if (first == null || placement.order() < first.order()) {
                first = placement;
            }
        }
        if (starts != null) {
            return starts.group();
        }
        // Without one, the plan counts the task's work done: a reading or a rework goes on.
        return first == null ? null : first.group();
    }

    /**
     * Whether a placement is of a task's issues: the group of one of them in its repository, or of
     * a step of one, never of another issue of the story, whose wait would hold back the reading of
     * the very issue it waits for; a task that names no issue is of each in its repository. In a
     * plan written before it named a repository, the group {@code <story>:<repository>} or a later
     * one.
     */
    private static boolean ofTask(
            final Placement placement, final String story, final WorkOrder.Task task) {
        final String group = placement.group();
        if (!group.equals(story) && !group.startsWith(story + ":")) {
            return false;
        }
        final @Nullable String named = placement.repository();
        if (named != null) {
            return named.equals(task.repository())
                    && (task.issues().isEmpty()
                            || task.issues().stream()
                                    .anyMatch(issue -> ofIssue(placement, story, issue)));
        }
        if (group.equals(story)) {
            return false;
        }
        final String base = story + ":" + task.repository();
        return group.equals(base) || group.startsWith(base + ":");
    }

    /**
     * Whether a blocker the assistant added holds a task's issue back: the task was formed without
     * it, so nothing in its order says to wait.
     */
    private static boolean keptByPlan(
            final Plan plan, final Placement placement, final WorkOrder.Task task) {
        return !placement.startsNow()
                && placement.reason().code().equals(PlanReasons.BLOCKED_BY.code())
                && plan.inputs().planBlockers().entrySet().stream()
                        .filter(each -> isIssue(placement.group(), each.getKey()))
                        .flatMap(each -> each.getValue().stream())
                        .filter(blocker -> !task.issues().contains(blocker))
                        .anyMatch(
                                blocker ->
                                        placement.needs().stream()
                                                .anyMatch(need -> isIssue(need, blocker)));
    }

    /** Whether a group is an issue's own, in a story or in none. */
    private static boolean isIssue(final String group, final String issue) {
        return group.equals(issue) || group.endsWith(":" + issue);
    }

    /** Whether a placement is an issue's group, a step of it, or the step the issue itself is. */
    private static boolean ofIssue(
            final Placement placement, final String story, final String issue) {
        final String own = story.equals(issue) ? issue : story + ":" + issue;
        return placement.group().equals(own)
                || placement.group().startsWith(own + ":")
                || issue.equals(placement.step());
    }
}
