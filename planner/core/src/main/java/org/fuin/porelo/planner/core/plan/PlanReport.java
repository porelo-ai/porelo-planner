package org.fuin.porelo.planner.core.plan;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * One page of what happened under a plan from a revision on, read from the plan's own events and
 * kept nowhere else: each event that tells the person something, in its group.
 *
 * @param since the revision the page starts at
 * @param sinceAt the time of the event before it, the plan's start where the page starts at or
 *     before that, or null where that event is no longer kept
 * @param revision the last revision the page covers, {@code since - 1} when nothing is new
 * @param entries the entries, in revision order
 * @param next the revision the next page starts at, or null on the last
 */
public record PlanReport(
        long since,
        @Nullable Instant sinceAt,
        long revision,
        List<Entry> entries,
        @Nullable Long next) {

    /** The groups a report sorts a plan's events into. */
    public enum Group {
        /** What the person, a task or the planner decided. */
        DECISION,
        /** What still waits for the person. */
        LEFT_FOR_PERSON,
        /** A task that was stopped or ended without finishing. */
        TASK_STOPPED,
        /** Work that came to its gate. */
        AT_GATE,
        /** Work that landed. */
        LANDED,
        /** An issue made in a story of the plan. */
        ISSUE_CREATED,
        /** A story whose forecast end moved. */
        FORECAST_MOVED,
        /** A usage bound or limit reached, or lifted. */
        USAGE,
        /** The time the planner did not run. */
        PLANNER_AWAY
    }

    /**
     * One event of the report.
     *
     * @param group its group
     * @param event the event
     * @param cause for a moved forecast the event that moved it, for a stopped task the attention
     *     its run raised, which says why; null for any other and where it is no longer kept
     */
    public record Entry(Group group, PlanEvent event, @Nullable PlanEvent cause) {}

    private static final String RUN = "run";

    /** The member of an order that names why it was refused. */
    private static final String REFUSED = "refused";

    /** The holds that tell of usage, by their codes. */
    private static final Set<String> USAGE =
            Set.of(PlanHeld.Code.USAGE_REACHED.name(), PlanHeld.Code.PLAN_USAGE_REACHED.name());

    /** Keeps the entries. */
    public PlanReport {
        entries = List.copyOf(entries);
    }

    /**
     * The revision a report of the whole plan starts at: its start, after what it was as a draft.
     *
     * @param kept every event the plan's log keeps, in revision order
     * @return the revision
     * @throws PlanStore.Gone when the plan's start is no longer kept
     */
    public static long start(final List<PlanEvent> kept) {
        for (final PlanEvent event : kept) {
            if (event.kind() == EventKind.PLAN_STARTED) {
                return event.revision();
            }
        }
        if (kept.isEmpty() || kept.getFirst().revision() == 1) {
            return 1;
        }
        throw new PlanStore.Gone(kept.getFirst().revision());
    }

    /**
     * One page from a revision on: whole entries while their sizes and one separator between each
     * two stay within the most, at least one where any is left. What is still left for the person
     * is judged by every event kept, those after the page too.
     *
     * @param kept every event the plan's log keeps, in revision order
     * @param started when the plan started
     * @param since the revision to start at
     * @param most the most the page's entries may measure together
     * @param size measures one entry as its answer writes it
     * @return the page
     * @throws PlanStore.Gone when {@code since} lies below the oldest revision kept
     */
    public static PlanReport page(
            final List<PlanEvent> kept,
            final Instant started,
            final long since,
            final int most,
            final ToIntFunction<Entry> size) {
        if (!kept.isEmpty() && since < kept.getFirst().revision()) {
            throw new PlanStore.Gone(kept.getFirst().revision());
        }
        final @Nullable Instant sinceAt = before(kept, started, since);
        final List<Entry> page = new ArrayList<>();
        long taken = 0;
        for (final Entry entry : entries(kept)) {
            final long revision = entry.event().revision();
            if (revision < since) {
                continue;
            }
            final long measured = size.applyAsInt(entry) + (page.isEmpty() ? 0 : 1);
            if (!page.isEmpty() && taken + measured > most) {
                return new PlanReport(since, sinceAt, revision - 1, page, revision);
            }
            page.add(entry);
            taken += measured;
        }
        final long last = kept.isEmpty() ? 0 : kept.getLast().revision();
        return new PlanReport(since, sinceAt, Math.max(since - 1, last), page, null);
    }

    /** The time of the event before a revision, or the plan's start; null where not kept. */
    private static @Nullable Instant before(
            final List<PlanEvent> kept, final Instant started, final long since) {
        @Nullable Instant at = since <= 1 ? started : null;
        for (final PlanEvent event : kept) {
            if (event.kind() == EventKind.PLAN_STARTED && since <= event.revision()) {
                // What came before the start changed a draft, under which nothing happened.
                return started;
            }
            if (event.revision() == since - 1) {
                at = event.at();
            }
        }
        return at;
    }

    /** The kept events that belong to a group, each with its group and cause. */
    private static List<Entry> entries(final List<PlanEvent> kept) {
        final Set<Long> open = open(kept);
        final Map<Long, PlanEvent> stops = stops(kept);
        final Map<Long, PlanEvent> byRevision = new HashMap<>();
        kept.forEach(event -> byRevision.put(event.revision(), event));
        final Map<String, Instant> ends = new HashMap<>();
        final boolean whole = kept.isEmpty() || kept.getFirst().revision() == 1;
        final List<Entry> entries = new ArrayList<>();
        for (final PlanEvent event : kept) {
            final @Nullable String end =
                    event.kind() == EventKind.PLACED
                            ? event.change().get(PlanFold.END_BY_ESTIMATES)
                            : null;
            if (end != null) {
                final Instant now = Instant.parse(end);
                final @Nullable Instant was = ends.put(event.subject(), now);
                if (moved(event, was, now, whole)) {
                    entries.add(new Entry(Group.FORECAST_MOVED, event, movedBy(byRevision, event)));
                }
                continue;
            }
            final @Nullable Group group = group(event, open);
            if (group != null) {
                entries.add(
                        new Entry(
                                group,
                                event,
                                group == Group.TASK_STOPPED ? stops.get(event.revision()) : null));
            }
        }
        return entries;
    }

    /**
     * Whether a story's end moved by at least a minute. Its first end is none; where the log no
     * longer keeps its beginning, only the first end names the minutes estimated for the story.
     */
    private static boolean moved(
            final PlanEvent event,
            final @Nullable Instant was,
            final Instant now,
            final boolean whole) {
        if (was == null) {
            return !whole && !event.change().containsKey(PlanFold.ESTIMATED_MINUTES);
        }
        return Duration.between(was, now).abs().compareTo(Duration.ofMinutes(1)) >= 0;
    }

    /** The event a moved end names as its cause, or null where it names none or it is not kept. */
    private static @Nullable PlanEvent movedBy(
            final Map<Long, PlanEvent> byRevision, final PlanEvent event) {
        final @Nullable String by = event.change().get(PlanWrites.MOVED_BY);
        return by == null ? null : byRevision.get(Long.parseLong(by));
    }

    /**
     * Whether the planner moved an issue on by a work rule: a take into work and a save told by its
     * count name no states, and a story that follows its issues no rule.
     */
    private static boolean movedOn(final PlanEvent event) {
        return event.maker().kind() == Maker.Kind.PLANNER
                && event.rule() != null
                && event.change().containsKey("from")
                && event.change().containsKey("to");
    }

    /** The group of an event that is no story's end, or null for one that tells nothing. */
    private static @Nullable Group group(final PlanEvent event, final Set<Long> open) {
        return switch (event.kind()) {
            case PLAN_STARTED,
                    INPUT_CHANGED,
                    BOUND_CHANGED,
                    SCOPE_CHANGED,
                    DEPUTY_SWITCHED_ON,
                    DEPUTY_SWITCHED_OFF,
                    REVIEW_REACHED,
                    ATTENTION_ANSWERED ->
                    Group.DECISION;
            case PLAN_ENDED ->
                    event.reason().code().equals(PlanReasons.DRAFT_DELETED.code())
                            ? null
                            : Group.DECISION;
            case RUN_ORDERED ->
                    open.contains(event.revision()) ? Group.LEFT_FOR_PERSON : Group.DECISION;
            case ISSUE_MOVED ->
                    event.maker().kind() == Maker.Kind.TASK
                                    || event.maker().kind() == Maker.Kind.OUTSIDE
                                    || movedOn(event)
                            ? Group.DECISION
                            : null;
            case ATTENTION_RAISED -> open.contains(event.revision()) ? Group.LEFT_FOR_PERSON : null;
            case PLAN_HELD -> {
                if (USAGE.contains(event.reason().code())) {
                    yield Group.USAGE;
                }
                if (event.reason().code().equals(PlanHeld.Code.RECORDS_UNREAD.name())) {
                    yield null;
                }
                yield open.contains(event.revision()) ? Group.LEFT_FOR_PERSON : Group.DECISION;
            }
            case PLAN_RESUMED -> USAGE.contains(event.reason().code()) ? Group.USAGE : null;
            case USAGE_REACHED -> Group.USAGE;
            case TASK_STOPPED -> Group.TASK_STOPPED;
            case TASK_ENDED ->
                    "false".equals(event.change().get("finished")) ? Group.TASK_STOPPED : null;
            case WORK_AT_GATE -> Group.AT_GATE;
            case WORK_LANDED ->
                    // A push is counted once, where it was told first.
                    event.change().containsKey(PlanFold.MORE) ? null : Group.LANDED;
            case ISSUE_CREATED -> Group.ISSUE_CREATED;
            case PLANNER_AWAY -> Group.PLANNER_AWAY;
            case PLAN_RENAMED, DRAFT_CHANGED, PLACED, TASK_STARTED, ATTENTION_LEFT -> null;
        };
    }

    /**
     * The revisions of the attentions, refused orders and holds that still stand after every event
     * kept. An attention is closed by a later answer, leaving or raising for its issue, or by a
     * later order of its story, whichever run they name; a refused order by any later order of the
     * same story; a hold by its lifting, by one of its kind with other words, or by the plan's end,
     * after which nothing is held.
     */
    private static Set<Long> open(final List<PlanEvent> kept) {
        final Map<String, PlanEvent> asked = new HashMap<>();
        final Map<String, PlanEvent> refused = new HashMap<>();
        final Map<String, PlanEvent> held = new HashMap<>();
        for (final PlanEvent event : kept) {
            switch (event.kind()) {
                case ATTENTION_RAISED -> asked.put(event.subject(), event);
                case ATTENTION_ANSWERED -> {
                    // An issue the deputy left to the person goes on asking.
                    if (!DeputyAnswer.LEAVE.name().equals(event.change().get(PlanWrites.ANSWER))) {
                        asked.remove(event.subject());
                    }
                }
                case ATTENTION_LEFT -> asked.remove(event.subject());
                case RUN_ORDERED -> {
                    if (event.change().containsKey(REFUSED)) {
                        refused.put(event.subject(), event);
                    } else {
                        refused.remove(event.subject());
                        asked.values()
                                .removeIf(
                                        raised ->
                                                event.subject()
                                                        .equals(raised.change().get("story")));
                    }
                }
                case PLAN_HELD -> held.put(event.reason().code(), event);
                case PLAN_RESUMED -> held.remove(event.reason().code());
                case PLAN_ENDED -> held.clear();
                default -> {
                    // No other event asks the person or settles what was asked.
                }
            }
        }
        final Set<Long> open = new HashSet<>();
        asked.values().forEach(event -> open.add(event.revision()));
        refused.values().forEach(event -> open.add(event.revision()));
        held.values().forEach(event -> open.add(event.revision()));
        return open;
    }

    /**
     * The attention that says why a task stopped, by the stop's revision: the first its run raised
     * after it, before that run's next task started.
     */
    private static Map<Long, PlanEvent> stops(final List<PlanEvent> kept) {
        final Map<String, List<Long>> waiting = new HashMap<>();
        final Map<Long, PlanEvent> causes = new HashMap<>();
        for (final PlanEvent event : kept) {
            final @Nullable String run = event.change().get(RUN);
            if (run == null) {
                continue;
            }
            switch (event.kind()) {
                case TASK_STOPPED ->
                        waiting.computeIfAbsent(run, none -> new ArrayList<>())
                                .add(event.revision());
                case TASK_ENDED -> {
                    if ("false".equals(event.change().get("finished"))) {
                        waiting.computeIfAbsent(run, none -> new ArrayList<>())
                                .add(event.revision());
                    }
                }
                case TASK_STARTED -> waiting.remove(run);
                case ATTENTION_RAISED -> {
                    final @Nullable List<Long> stopped = waiting.remove(run);
                    if (stopped != null) {
                        stopped.forEach(revision -> causes.put(revision, event));
                    }
                }
                default -> {
                    // No other event tells why a task stopped.
                }
            }
        }
        return causes;
    }
}
