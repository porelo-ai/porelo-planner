package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * Places a plan's issues by deterministic list scheduling on the lanes of the agents responsible
 * for their repositories, each lane a row for its agent and one per sub-agent, and a further row
 * for each issue at work beyond those, so no two issues stand on one row at once.
 */
public final class PlanSchedule implements PlanPlacements {

    /** The most sub-agents a lane may be given. */
    public static final int MOST_SUB_AGENTS = 4;

    /** How much longer a sub-agent takes for an issue than the agent itself. */
    static final double SUB_AGENT_FACTOR = 1.1;

    private final Supplier<Board> board;
    private final Supplier<@Nullable Map<String, Map<String, List<Double>>>> samples;

    /**
     * A scheduler over a board and the velocity samples.
     *
     * @param board the board as last read
     * @param samples the velocity samples by repository, then size, or null while none was read
     */
    public PlanSchedule(
            final Supplier<Board> board,
            final Supplier<@Nullable Map<String, Map<String, List<Double>>>> samples) {
        this.board = board;
        this.samples = samples;
    }

    /** Where an issue's work stands. */
    public enum State {
        /** Not started. */
        OPEN,
        /** A task works it. */
        RUNNING,
        /** Its work waits at its gate. */
        AT_GATE,
        /** Built or closed. */
        DONE,
        /** No run of this planner works it. */
        ELSEWHERE
    }

    /**
     * An issue as the scheduler sees it.
     *
     * @param issue its id
     * @param story its story's id; for an issue of no story, and a sub-issue of one, that issue's
     *     id, as it owns its group
     * @param repository its repository, whose task works it
     * @param minutes its minutes, or null when it has no estimate
     * @param remaining whether the minutes are what is left from now on, as the person set them,
     *     rather than the whole estimate, counted from its task's start
     * @param p80 its minutes at the 80th percentile of its size, or null where not measured
     * @param blockers the issues of the plan it waits on
     * @param state where its work stands
     * @param since when its task started, for a running one
     * @param held whether a wait the person named or an issue outside the plan holds it
     * @param parent for a sub-issue of an issue of the plan, that issue's id; it is placed as a
     *     step of that issue, before the issue's remaining work; null for any other issue
     */
    public record Item(
            String issue,
            String story,
            String repository,
            @Nullable Double minutes,
            boolean remaining,
            @Nullable Double p80,
            List<String> blockers,
            State state,
            @Nullable Instant since,
            boolean held,
            @Nullable String parent) {

        /**
         * An issue that is no sub-issue of the plan's.
         *
         * @param issue its id
         * @param story its story's id
         * @param repository its repository
         * @param minutes its minutes, or null
         * @param remaining whether the minutes are what is left
         * @param p80 its minutes at the 80th percentile, or null
         * @param blockers the issues of the plan it waits on
         * @param state where its work stands
         * @param since when its task started, or null
         * @param held whether something outside the plan holds it
         */
        public Item(
                final String issue,
                final String story,
                final String repository,
                final @Nullable Double minutes,
                final boolean remaining,
                final @Nullable Double p80,
                final List<String> blockers,
                final State state,
                final @Nullable Instant since,
                final boolean held) {
            this(
                    issue,
                    story,
                    repository,
                    minutes,
                    remaining,
                    p80,
                    blockers,
                    state,
                    since,
                    held,
                    null);
        }

        /** Keeps the blockers. */
        public Item {
            blockers = List.copyOf(blockers);
        }

        /** This issue with its minutes, and its minutes at p80, as given. */
        Item withMinutes(final @Nullable Double left, final @Nullable Double left80) {
            return new Item(
                    issue,
                    story,
                    repository,
                    left,
                    remaining,
                    left80,
                    blockers,
                    state,
                    since,
                    held,
                    parent);
        }
    }

    /**
     * What a schedule is computed from beside the plan.
     *
     * @param items the plan's issues
     * @param priorities each story's priority on the board, by the story's id
     */
    public record Facts(List<Item> items, Map<String, String> priorities) {

        /** Keeps the list and the map. */
        public Facts {
            items = List.copyOf(items);
            priorities = Map.copyOf(priorities);
        }
    }

    @Override
    public Schedule place(
            final Plan plan, final Snapshot work, final String host, final Instant now) {
        return placeOn(board.get(), plan, work, host, now);
    }

    @Override
    public Schedule placeOn(
            final Board on,
            final Plan plan,
            final Snapshot work,
            final String host,
            final Instant now) {
        final @Nullable Map<String, Map<String, List<Double>>> read = samples.get();
        if (read == null) {
            return schedule(plan, PlanFacts.facts(plan, work, on, host, Map.of()), now)
                    .withVelocityUnread();
        }
        return schedule(plan, PlanFacts.facts(plan, work, on, host, read), now);
    }

    /**
     * The schedule of a plan: its issues placed by list scheduling, one task per lane at a time,
     * blockers first, then the plan's order of its issues, the board's priority, the longest chain
     * of work that waits, and the lower issue id; the groups at work and those starting now first.
     *
     * @param plan the plan, with its scope and inputs
     * @param facts its issues and its stories' priorities
     * @param now the time
     * @return the schedule
     */
    public static Schedule schedule(final Plan plan, final Facts facts, final Instant now) {
        final List<Group> groups = groups(plan, facts);
        final Map<String, Integer> paths = paths(groups);
        final Comparator<Group> first = first(plan, facts, paths);
        final Decider decider = (chosen, other) -> decided(plan, facts, paths, chosen, other);
        final Simulation byEstimates = simulate(plan, groups, first, decider, now, false);
        final Simulation atP80 = simulate(plan, groups, first, decider, now, true);
        final List<Group> placed = new ArrayList<>(groups);
        // The order reads no clock: at work, then starting now, then later, then without a time.
        placed.sort(
                Comparator.comparingInt((Group group) -> phase(byEstimates, group))
                        .thenComparing(
                                group -> byEstimates.start.get(group.id),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(first));
        final Set<String> critical = critical(groups, byEstimates);
        final List<Placement> placements = new ArrayList<>();
        for (final Group group : placed) {
            final @Nullable Integer row = byEstimates.row.get(group.id);
            final List<String> needs = new ArrayList<>(group.blockers);
            needs.removeAll(group.steps);
            placements.add(
                    new Placement(
                            group.id,
                            group.lane,
                            row == null || row == 0 ? null : Placement.SUB_AGENT + row,
                            group.repository,
                            Placement.GROUP,
                            placements.size() + 1,
                            java.util.Objects.requireNonNull(
                                    byEstimates.reasons.get(group.id), group.id),
                            byEstimates.now.contains(group.id),
                            byEstimates.start.get(group.id),
                            byEstimates.end.get(group.id),
                            group.parent,
                            group.step,
                            needs,
                            critical.contains(group.id),
                            !group.estimated));
        }
        final Map<String, Ends> ends = new LinkedHashMap<>();
        for (final String story : plan.scope().byRun().keySet()) {
            Instant end = null;
            Instant end80 = null;
            boolean timed = true;
            boolean measured = true;
            for (final Group group : groups) {
                if (!group.story.equals(story)
                        || group.state == State.AT_GATE
                        // It counts zero minutes: its turn says nothing of the story's end.
                        || !group.estimated) {
                    continue;
                }
                final Instant last = byEstimates.end.get(group.id);
                final Instant last80 = atP80.end.get(group.id);
                if (last == null || last80 == null) {
                    timed = false;
                    continue;
                }
                end = end == null || last.isAfter(end) ? last : end;
                end80 = end80 == null || last80.isAfter(end80) ? last80 : end80;
                measured &= group.measured;
            }
            if (end != null && timed) {
                ends.put(story, new Ends(end, measured ? end80 : null));
            }
        }
        return new Schedule(placements, ends, true);
    }

    private static int phase(final Simulation out, final Group group) {
        if (group.state == State.RUNNING) {
            return 0;
        }
        if (out.now.contains(group.id)) {
            return 1;
        }
        return out.start.containsKey(group.id) ? 2 : 3;
    }

    /** One group: an issue, which the task of its story and repository works on its lane. */
    private static final class Group {
        private final String id;
        private final String story;
        // The issue of the plan it is, or for a step the issue it is a step of: its place in the
        // plan's order is the group's.
        private final String issue;
        private final String repository;
        private final String task;
        private final String lane;
        private final List<Item> items;
        private final State state;
        private final @Nullable Instant since;
        private final boolean held;
        private final boolean estimated;
        private final boolean measured;
        private final boolean onlyLeft;
        private final Set<String> blockers = new TreeSet<>();
        private final Set<String> waiting = new TreeSet<>();
        // The groups of its issue's own steps, which it waits for without needing them.
        private final Set<String> steps = new TreeSet<>();
        private @Nullable String parent;
        private @Nullable String step;
        private double minutes;
        private double minutes80;
        private double whole;
        private double whole80;
        private double left;
        private double left80;

        Group(final String id, final String lane, final Item item) {
            this(
                    id,
                    item.issue(),
                    lane,
                    item.repository(),
                    item.story() + ":" + item.repository(),
                    item);
        }

        /**
         * A step of an issue's group: its issue's task works it, on its issue's lane and in its
         * issue's repository, wherever the sub-issue itself lies.
         */
        Group(final String id, final Group of, final Item item) {
            this(id, of.issue, of.lane, of.repository, of.task, item);
        }

        private Group(
                final String id,
                final String issue,
                final String lane,
                final String repository,
                final String task,
                final Item item) {
            this.id = id;
            this.issue = issue;
            this.story = item.story();
            this.repository = repository;
            this.task = task;
            this.lane = lane;
            this.state = item.state();
            this.items = List.of(item);
            this.since = item.since();
            this.held = item.held();
            this.estimated = item.minutes() != null;
            this.measured = item.minutes() == null || item.p80() != null;
            this.onlyLeft = item.minutes() != null && item.remaining();
        }

        String firstIssue() {
            return items.stream().map(Item::issue).min(Comparator.naturalOrder()).orElse(id);
        }
    }

    /** Whether a blocker is the issue given or waits for it, through whatever it waits for. */
    private static boolean leadsTo(
            final Map<String, Item> all,
            final String blocker,
            final String issue,
            final Set<String> passed) {
        final @Nullable Item by = all.get(blocker);
        return blocker.equals(issue)
                || by != null
                        && passed.add(blocker)
                        && by.blockers().stream()
                                .anyMatch(next -> leadsTo(all, next, issue, passed));
    }

    /**
     * The groups: each open issue of the plan's scope, {@code <story>:<issue>}, or {@code <issue>}
     * for an issue of no story, on the lane of the agent responsible for its repository, and each
     * open sub-issue of one as a step of it, {@code <story>:<issue>:<sub-issue>} or {@code
     * <issue>:<sub-issue>}, in its issue's task on its issue's lane. A sub-issue whose issue the
     * story does not list, or which the scope holds under another owner, is a group of its own, as
     * is one the story lists that waits for its issue.
     */
    private static List<Group> groups(final Plan plan, final Facts facts) {
        final Map<String, Item> all = new TreeMap<>();
        for (final Item item : facts.items()) {
            if (plan.scope().runs().contains(item.story())) {
                all.put(item.issue(), item);
            }
        }
        // The issues each story lists as its own, and each issue of no story, which alone get a
        // group of their own.
        final Set<String> listed = new TreeSet<>();
        for (final Map.Entry<String, List<String>> story : plan.scope().byRun().entrySet()) {
            for (final String issue : story.getValue()) {
                final Item item = all.get(issue);
                if (item != null && item.story().equals(story.getKey())) {
                    listed.add(issue);
                }
            }
        }
        // An open sub-issue of an open issue its story lists is a step of that issue, placed
        // before it; the issue keeps what is left of its minutes after its steps, so its whole
        // time holds. A sub-issue of another owner, held on its own in another story or as an
        // issue of no story, is a group of its own, as its own run works it; so is one the story
        // lists that waits for its issue, as it gets a task of its own after the issue's.
        final Map<String, List<Item>> stepsOf = new TreeMap<>();
        for (final Item item : all.values()) {
            final @Nullable String parent = item.parent();
            final @Nullable Item of = parent == null ? null : all.get(parent);
            if (parent != null
                    && of != null
                    && listed.contains(parent)
                    && item.story().equals(of.story())
                    && item.state() != State.DONE
                    && of.state() != State.DONE
                    && of.parent() == null
                    && !(listed.contains(item.issue())
                            && item.blockers().stream()
                                    .anyMatch(by -> leadsTo(all, by, parent, new TreeSet<>())))) {
                stepsOf.computeIfAbsent(parent, k -> new ArrayList<>()).add(item);
            }
        }
        final Set<String> asSteps = new TreeSet<>();
        for (final Map.Entry<String, List<Item>> parent : stepsOf.entrySet()) {
            final Item of = java.util.Objects.requireNonNull(all.get(parent.getKey()));
            double less = 0;
            double less80 = 0;
            for (final Item step : parent.getValue()) {
                asSteps.add(step.issue());
                final @Nullable Double minutes = step.minutes();
                final @Nullable Double minutes80 = step.p80() != null ? step.p80() : minutes;
                less += minutes == null ? 0 : minutes;
                less80 += minutes80 == null ? 0 : minutes80;
            }
            final @Nullable Double minutes = of.minutes();
            final @Nullable Double minutes80 = of.p80();
            all.put(
                    of.issue(),
                    of.withMinutes(
                            minutes == null ? null : Math.max(0, minutes - less),
                            minutes80 == null ? null : Math.max(0, minutes80 - less80)));
        }
        final List<Group> groups = new ArrayList<>();
        final Map<String, Group> byIssue = new TreeMap<>();
        for (final Map.Entry<String, List<String>> story : plan.scope().byRun().entrySet()) {
            for (final String issue : story.getValue()) {
                final Item item = all.get(issue);
                if (item == null
                        || !item.story().equals(story.getKey())
                        || item.state() == State.DONE
                        || asSteps.contains(issue)) {
                    continue;
                }
                final Group group =
                        new Group(
                                key(item.story(), issue),
                                plan.bounds().laneOf(item.repository()),
                                item);
                groups.add(group);
                byIssue.put(issue, group);
            }
        }
        for (final Map.Entry<String, List<Item>> parent : stepsOf.entrySet()) {
            final @Nullable Group of = byIssue.get(parent.getKey());
            if (of == null) {
                continue;
            }
            for (final Item item : parent.getValue()) {
                // A step works in its issue's task, on its issue's lane.
                final Group step = new Group(of.id + ":" + item.issue(), of, item);
                step.parent = of.id;
                step.step = item.issue();
                groups.add(step);
                byIssue.put(item.issue(), step);
                // The issue waits for its own steps, which are a part of it, not a need.
                of.blockers.add(step.id);
                of.steps.add(step.id);
                step.waiting.add(of.id);
            }
        }
        for (final Group group : groups) {
            for (final Item item : group.items) {
                for (final String blocker : item.blockers()) {
                    final Group by = byIssue.get(blocker);
                    // A step is worked in its issue's task, so it never waits for that issue.
                    final @Nullable String of = group.parent == null ? null : item.parent();
                    if (by != null
                            && by != group
                            && (of == null || !leadsTo(all, blocker, of, new TreeSet<>()))) {
                        group.blockers.add(by.id);
                        by.waiting.add(group.id);
                    }
                }
            }
            group.minutes = duration(group.items, false);
            group.minutes80 = duration(group.items, true);
            final List<Item> whole = group.items.stream().filter(i -> !i.remaining()).toList();
            final List<Item> left = group.items.stream().filter(Item::remaining).toList();
            group.whole = duration(whole, false);
            group.whole80 = duration(whole, true);
            group.left = duration(left, false);
            group.left80 = duration(left, true);
        }
        return groups;
    }

    /**
     * The key of an issue's group: {@code <story>:<issue>}, or the issue's own id for an issue of
     * no story, which owns its group itself.
     */
    static String key(final String owner, final String issue) {
        return owner.equals(issue) ? issue : owner + ":" + issue;
    }

    /** An issue's minutes on the agent's own row; one without an estimate counts zero. */
    private static double duration(final List<Item> of, final boolean p80) {
        double sum = 0;
        for (final Item item : of) {
            final Double measured = p80 && item.p80() != null ? item.p80() : item.minutes();
            sum += measured == null ? 0 : measured;
        }
        return sum;
    }

    /** The rows a lane has: its agent's own and one per sub-agent the plan's inputs give it. */
    private static int rows(final Plan plan, final String lane) {
        return 1 + Math.max(0, plan.inputs().subAgents().getOrDefault(lane, 0));
    }

    /** Each group's longest chain of work in minutes, itself and what waits on it. */
    private static Map<String, Integer> paths(final List<Group> groups) {
        final Map<String, Group> byId = new TreeMap<>();
        groups.forEach(group -> byId.put(group.id, group));
        final Map<String, Integer> paths = new TreeMap<>();
        for (final Group group : groups) {
            path(group, byId, paths, new java.util.HashSet<>());
        }
        return paths;
    }

    private static int path(
            final Group group,
            final Map<String, Group> byId,
            final Map<String, Integer> paths,
            final Set<String> visiting) {
        final Integer known = paths.get(group.id);
        if (known != null) {
            return known;
        }
        int longest = 0;
        if (visiting.add(group.id)) {
            for (final String waiting : group.waiting) {
                final Group next = byId.get(waiting);
                if (next != null && !visiting.contains(waiting)) {
                    longest = Math.max(longest, path(next, byId, paths, visiting));
                }
            }
            visiting.remove(group.id);
        }
        final int path = (int) Math.round(group.minutes) + longest;
        paths.put(group.id, path);
        return path;
    }

    /**
     * The order groups are chosen in: their issue's place in the plan's order, priority, critical
     * path, lower issue id. A step takes its issue's place.
     */
    private static Comparator<Group> first(
            final Plan plan, final Facts facts, final Map<String, Integer> paths) {
        return Comparator.comparingInt((Group group) -> orderRank(plan, group))
                .thenComparingInt(group -> priorityRank(facts, group))
                .thenComparing(group -> -paths.getOrDefault(group.id, 0))
                .thenComparing(Group::firstIssue)
                .thenComparing(group -> group.id);
    }

    private static int orderRank(final Plan plan, final Group group) {
        final int at = plan.inputs().order().indexOf(group.issue);
        return at < 0 ? plan.inputs().order().size() : at;
    }

    private static int priorityRank(final Facts facts, final Group group) {
        final String priority = facts.priorities().get(group.story);
        final int at = priority == null ? -1 : Story.PRIORITIES.indexOf(priority);
        return at < 0 ? Story.PRIORITIES.size() : at;
    }

    /** What decided between a group chosen and one it was chosen before, or null for the id. */
    private static @Nullable Reason decided(
            final Plan plan,
            final Facts facts,
            final Map<String, Integer> paths,
            final Group chosen,
            final Group other) {
        if (orderRank(plan, chosen) != orderRank(plan, other)) {
            return PlanReasons.STORY_ORDER;
        }
        if (priorityRank(facts, chosen) != priorityRank(facts, other)) {
            return PlanReasons.PRIORITY;
        }
        if (!paths.getOrDefault(chosen.id, 0).equals(paths.getOrDefault(other.id, 0))) {
            return PlanReasons.CRITICAL_PATH;
        }
        return null;
    }

    /** Says what decided between two groups of one lane, or null when the id alone did. */
    @FunctionalInterface
    private interface Decider {
        @Nullable Reason decided(Group chosen, Group other);
    }

    /** One run of the scheduler: each group's start, end, hold, row and reason, those now. */
    private static final class Simulation {
        private final Map<String, Instant> start = new TreeMap<>();
        private final Map<String, Instant> end = new TreeMap<>();
        private final Map<String, Instant> hold = new TreeMap<>();
        private final Map<String, Integer> row = new TreeMap<>();
        private final Map<String, String> task = new TreeMap<>();
        private final Map<String, Reason> reasons = new TreeMap<>();
        private final Set<String> now = new TreeSet<>();
    }

    /**
     * One lane: the task its agent runs and when each of its rows is free. Past the lane's own
     * rows, its agent's and one per sub-agent, it holds a further row for each issue at work that
     * finds every row taken by another at work: a task's issues at work cannot be refused, and no
     * two issues stand on one row at once. Work not yet started takes only the lane's own rows.
     */
    private static final class Lane {
        private @Nullable String task;
        private final int rows;
        private Instant[] free;

        Lane(final int rows, final Instant now) {
            this.rows = rows;
            free = new Instant[rows];
            java.util.Arrays.fill(free, now);
        }

        /** The row an issue at work takes now: its lane's first free, else a further one. */
        int rowAtWork(final Instant now) {
            final int row = row(now);
            if (row >= 0) {
                return row;
            }
            free = java.util.Arrays.copyOf(free, free.length + 1);
            free[free.length - 1] = now;
            return free.length - 1;
        }

        /** Whether every row is free at a time, so the agent may take up another task. */
        boolean idle(final Instant t) {
            for (final Instant each : free) {
                if (each.isAfter(t)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * The lane's own row free at a time that was free first, the agent's own on a tie, or -1.
         */
        int row(final Instant t) {
            int best = -1;
            for (int at = 0; at < rows; at++) {
                if (!free[at].isAfter(t) && (best < 0 || free[at].isBefore(free[best]))) {
                    best = at;
                }
            }
            return best;
        }
    }

    /** The least time a task at work or started holds its lane and a place under the WIP limit. */
    private static final Duration LEAST_HOLD = Duration.ofMinutes(1);

    private static Simulation simulate(
            final Plan plan,
            final List<Group> groups,
            final Comparator<Group> first,
            final Decider decider,
            final Instant now,
            final boolean p80) {
        final Simulation out = new Simulation();
        final @Nullable Integer wip = plan.inputs().wip();
        final Map<String, Lane> lanes = new TreeMap<>();
        for (final Group group : groups) {
            lanes.computeIfAbsent(group.lane, lane -> new Lane(rows(plan, lane), now));
        }
        final Set<String> busyNow = new TreeSet<>();
        final List<Group> pending = new ArrayList<>();
        for (final Group group : groups) {
            if (group.state == State.RUNNING) {
                final Instant since =
                        group.since == null || group.since.isAfter(now) ? now : group.since;
                final Instant start;
                Instant end;
                if (group.onlyLeft) {
                    // What is left counts from now; the time spent is not counted again.
                    start = now;
                    end = now.plus(minutes(p80 ? group.left80 : group.left));
                } else {
                    start = since;
                    end = since.plus(minutes(p80 ? group.whole80 : group.whole));
                    final Instant rest = now.plus(minutes(p80 ? group.left80 : group.left));
                    end = rest.isAfter(end) ? rest : end;
                    end = end.isBefore(now) ? now : end;
                }
                final Instant hold = later(end, now.plus(LEAST_HOLD));
                final Lane lane = java.util.Objects.requireNonNull(lanes.get(group.lane));
                // A running issue holds a row of its own: the lane's first free, else a further
                // one past the lane's rows.
                final int row = lane.rowAtWork(now);
                out.start.put(group.id, start);
                out.end.put(group.id, end);
                out.hold.put(group.id, hold);
                out.row.put(group.id, row);
                out.task.put(group.id, group.task);
                out.now.add(group.id);
                out.reasons.put(group.id, PlanReasons.AT_WORK);
                lane.free[row] = hold;
                lane.task = group.task;
                busyNow.add(group.lane);
            } else if (group.state == State.AT_GATE) {
                out.reasons.put(group.id, PlanReasons.WAITS_AT_GATE);
            } else if (group.held) {
                // A wait the person named or an outside issue has no time: no start, no lane.
                out.reasons.put(group.id, PlanReasons.BLOCKED_BY);
            } else {
                pending.add(group);
            }
        }
        pending.sort(first);
        final Map<String, Group> chosenNow = new TreeMap<>();
        // Now: only an issue whose every blocker is done, whose lane has a row free and runs no
        // other task, and that no other planner works starts; the WIP limit counts as below.
        final Map<String, Group> beaten = new TreeMap<>();
        for (final Group group : pending) {
            if (group.state == State.ELSEWHERE || !group.blockers.isEmpty()) {
                continue;
            }
            final Lane lane = java.util.Objects.requireNonNull(lanes.get(group.lane));
            final Group chosen = chosenNow.get(group.lane);
            if (chosen != null && !chosen.task.equals(group.task)) {
                beaten.putIfAbsent(chosen.id, group);
                final Reason why = decider.decided(chosen, group);
                out.reasons.put(
                        group.id,
                        group.estimated
                                ? why == null ? PlanReasons.ISSUE_ID : why
                                : PlanReasons.UNESTIMATED);
                continue;
            }
            final int row = row(out, lane, group, pending, now);
            if (row < 0 || !underWip(out, wip, group, now)) {
                continue;
            }
            chosenNow.putIfAbsent(group.lane, group);
            out.now.add(group.id);
            schedule(out, group, lane, row, now, p80);
        }
        for (final Group group : pending) {
            final Group chosen = chosenNow.get(group.lane);
            if (chosen == null || !out.now.contains(group.id)) {
                continue;
            }
            final Group other = beaten.get(chosen.id);
            final Reason why = other == null ? null : decider.decided(chosen, other);
            out.reasons.put(
                    group.id,
                    other == null
                            ? PlanReasons.LANE_FREE
                            : why == null ? PlanReasons.ISSUE_ID : why);
        }
        busyNow.addAll(chosenNow.keySet());
        pending.removeIf(group -> out.start.containsKey(group.id));
        Instant t = now;
        while (!pending.isEmpty()) {
            boolean placed = true;
            while (placed) {
                placed = false;
                // An issue whose steps have ended goes on with its rest before any other group of
                // its lane, so it stands on its steps' row and keeps its whole time.
                final List<Group> inTurn = new ArrayList<>(pending);
                inTurn.sort(
                        Comparator.comparingInt(
                                (Group group) ->
                                        !group.steps.isEmpty()
                                                        && group.steps.stream()
                                                                .allMatch(out.end::containsKey)
                                                ? 0
                                                : 1));
                for (final Group group : inTurn) {
                    if (!ready(out, group, t) || !underWip(out, wip, group, t)) {
                        continue;
                    }
                    final Lane lane = java.util.Objects.requireNonNull(lanes.get(group.lane));
                    final int row = row(out, lane, group, pending, t);
                    if (row >= 0) {
                        schedule(out, group, lane, row, t, p80);
                        pending.remove(group);
                        placed = true;
                        break;
                    }
                }
            }
            Instant next = null;
            for (final Map<String, Instant> times : List.of(out.end, out.hold)) {
                for (final Instant time : times.values()) {
                    if (time.isAfter(t) && (next == null || time.isBefore(next))) {
                        next = time;
                    }
                }
            }
            if (next == null) {
                // What waits on work of no time, or on a cycle of blockers, has no time either.
                break;
            }
            t = next;
        }
        for (final Group group : groups) {
            out.reasons.computeIfAbsent(group.id, id -> waits(group, busyNow));
        }
        return out;
    }

    /**
     * The row of its lane an issue takes at a time, or -1: the lane works its task, or is idle and
     * no ready issue of the task it ran waits, so a task's issues stay together on the lane.
     */
    private static int row(
            final Simulation out,
            final Lane lane,
            final Group group,
            final List<Group> pending,
            final Instant t) {
        final @Nullable String task = lane.task;
        if (task != null && !task.equals(group.task)) {
            if (!lane.idle(t)) {
                return -1;
            }
            for (final Group other : pending) {
                if (other != group
                        && other.task.equals(task)
                        && !out.start.containsKey(other.id)
                        && other.state != State.ELSEWHERE
                        && ready(out, other, t)) {
                    return -1;
                }
            }
        }
        // An issue's rest follows its steps on the row the last of them ended on, if that row is
        // one of the lane's own.
        int stepRow = -1;
        @Nullable Instant last = null;
        for (final String step : group.steps) {
            final @Nullable Instant end = out.end.get(step);
            final @Nullable Integer row = out.row.get(step);
            if (end != null && row != null && (last == null || end.isAfter(last))) {
                last = end;
                stepRow = row;
            }
        }
        if (stepRow >= 0 && stepRow < lane.rows && !lane.free[stepRow].isAfter(t)) {
            return stepRow;
        }
        return lane.row(t);
    }

    /** Whether an issue may start under the WIP limit: its task is at work, or a place is free. */
    private static boolean underWip(
            final Simulation out, final @Nullable Integer wip, final Group group, final Instant t) {
        if (wip == null) {
            return true;
        }
        final Set<String> tasks = atWork(out, t);
        return tasks.contains(group.task) || tasks.size() < wip;
    }

    private static Instant later(final Instant one, final Instant other) {
        return one.isAfter(other) ? one : other;
    }

    private static Duration minutes(final double minutes) {
        return Duration.ofSeconds(Math.round(minutes * 60));
    }

    private static void schedule(
            final Simulation out,
            final Group group,
            final Lane lane,
            final int row,
            final Instant at,
            final boolean p80) {
        final double factor = row == 0 ? 1 : SUB_AGENT_FACTOR;
        final Instant end = at.plus(minutes(factor * (p80 ? group.minutes80 : group.minutes)));
        final Instant hold = later(end, at.plus(LEAST_HOLD));
        out.start.put(group.id, at);
        out.end.put(group.id, end);
        out.hold.put(group.id, hold);
        out.row.put(group.id, row);
        out.task.put(group.id, group.task);
        lane.free[row] = hold;
        lane.task = group.task;
    }

    /**
     * The groups on the chain of waits that sets the plan's last end: from the group that ends
     * last, back through what each waited for at its start, the blocker or step that ended then,
     * else the group before it on its lane.
     */
    private static Set<String> critical(final List<Group> groups, final Simulation out) {
        final Map<String, Group> byId = new TreeMap<>();
        groups.forEach(group -> byId.put(group.id, group));
        String last = null;
        for (final Map.Entry<String, Instant> end : out.end.entrySet()) {
            if (last == null
                    || end.getValue()
                            .isAfter(java.util.Objects.requireNonNull(out.end.get(last)))) {
                last = end.getKey();
            }
        }
        final Set<String> chain = new TreeSet<>();
        String at = last;
        while (at != null && chain.add(at)) {
            final Group group = java.util.Objects.requireNonNull(byId.get(at));
            final @Nullable Instant start = out.start.get(at);
            String before = null;
            if (start != null && group.state != State.RUNNING) {
                for (final String blocker : group.blockers) {
                    if (start.equals(out.end.get(blocker))) {
                        before = blocker;
                    }
                }
                if (before == null) {
                    for (final Group other : groups) {
                        final @Nullable Instant hold = out.hold.get(other.id);
                        if (other != group
                                && other.lane.equals(group.lane)
                                && hold != null
                                && start.equals(hold)) {
                            before = other.id;
                        }
                    }
                }
            }
            at = before;
        }
        return chain;
    }

    /** Whether every blocker of a group has a time and has ended by a time. */
    private static boolean ready(final Simulation out, final Group group, final Instant t) {
        for (final String blocker : group.blockers) {
            final Instant end = out.end.get(blocker);
            if (end == null || end.isAfter(t)) {
                return false;
            }
        }
        return true;
    }

    /** The tasks at work at a time: those with an issue started by then and still held. */
    private static Set<String> atWork(final Simulation out, final Instant t) {
        final Set<String> tasks = new TreeSet<>();
        for (final Map.Entry<String, Instant> start : out.start.entrySet()) {
            final Instant hold = out.hold.get(start.getKey());
            if (!start.getValue().isAfter(t) && hold != null && hold.isAfter(t)) {
                tasks.add(java.util.Objects.requireNonNull(out.task.get(start.getKey())));
            }
        }
        return tasks;
    }

    /** Why a group that no group of its lane beat now does not start now: what holds it. */
    private static Reason waits(final Group group, final Set<String> busyNow) {
        if (group.state == State.ELSEWHERE) {
            return PlanReasons.ELSEWHERE;
        }
        if (group.held || !group.blockers.isEmpty()) {
            return PlanReasons.BLOCKED_BY;
        }
        // A busy lane is what keeps it now, whatever its estimate counts.
        if (busyNow.contains(group.lane)) {
            return PlanReasons.LANE_BUSY;
        }
        // Past a busy lane, only the WIP limit or a missing estimate keeps a ready group back.
        return group.estimated ? PlanReasons.WIP_LIMIT : PlanReasons.UNESTIMATED;
    }
}
