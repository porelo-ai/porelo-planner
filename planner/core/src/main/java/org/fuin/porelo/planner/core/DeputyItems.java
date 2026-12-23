package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanWrites;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * Keeps with every write of the work record what the plans' deputies answer by: the mark of each
 * asking issue of a plan, new whenever it asks anew or a task of it moved on, and whether its last
 * answer still stands.
 */
final class DeputyItems {

    private DeputyItems() {}

    /** A write that gives an answer none of the plan's events tells of; it must not stand. */
    static final class Unrecorded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private Unrecorded() {
            super("No event of the plan tells the answer.");
        }
    }

    /**
     * Refuses a write that gives an answer without the event that tells it.
     *
     * @param before the record before the write
     * @param after the record as it would be written
     * @return the record
     * @throws Unrecorded when an answer has no event
     */
    static Snapshot recorded(final Snapshot before, final Snapshot after) {
        for (final String key : after.deputy().keySet()) {
            final DeputyItem.@Nullable Last answer = DeputyItem.given(key, before, after);
            if (answer != null && answer.revision() == 0) {
                throw new Unrecorded();
            }
        }
        return after;
    }

    /**
     * The record a write puts in place with its plans' items brought to it; the items of a plan no
     * run names any more go.
     *
     * @param before the record before the write
     * @param after the record as written
     * @return the record, the same where no item changes
     */
    static Snapshot settled(final Snapshot before, final Snapshot after) {
        final Map<String, DeputyItem> items = new LinkedHashMap<>(after.deputy());
        final Set<String> plans = PlanRecording.named(after);
        items.keySet().removeIf(key -> !plans.contains(DeputyItem.plan(key)));
        final long now = Math.addExact(before.generation(), 1);
        for (final Run run : after.runs().values()) {
            final @Nullable String plan = run.plan();
            final @Nullable Run stood = before.runs().get(RunKeys.of(run));
            if (plan == null || run.equals(stood)) {
                continue;
            }
            final @Nullable Run was = stood != null && stood.id().equals(run.id()) ? stood : null;
            run.issues()
                    .forEach(
                            (issue, progress) -> {
                                if (!progress.needsYou()) {
                                    return;
                                }
                                final String key = DeputyItem.key(plan, issue);
                                final DeputyItem item = items.getOrDefault(key, DeputyItem.NONE);
                                if (was == null || anew(was, run, issue)) {
                                    items.put(key, item.asking(now));
                                } else if (!steps(was, issue).equals(steps(run, issue))) {
                                    items.put(key, item.marked(now));
                                }
                            });
        }
        return items.equals(after.deputy()) ? after : after.withDeputy(items);
    }

    /** Whether an issue asks for something it did not ask for before the write. */
    private static boolean anew(final Run was, final Run run, final String issue) {
        final NextStep.@Nullable Progress then = was.issues().get(issue);
        return then == null
                || !then.needsYou()
                || !then.reason().equals(Objects.requireNonNull(run.issues().get(issue)).reason())
                || !refusals(was, issue).equals(refusals(run, issue));
    }

    private static List<String> refusals(final Run run, final String issue) {
        return offers(run, issue).stream()
                .filter(offer -> offer.startRefusal() != null)
                .map(offer -> offer.id() + offer.startRefusal())
                .toList();
    }

    /** What became of each task of an issue; a take that moves alone changes none of it. */
    private static List<String> steps(final Run run, final String issue) {
        return offers(run, issue).stream()
                .map(offer -> offer.id() + offer.status() + offer.task() + offer.ended())
                .toList();
    }

    private static List<Offer> offers(final Run run, final String issue) {
        return run.offers().stream()
                .filter(offer -> offer.binding().issues().contains(issue))
                .toList();
    }

    /**
     * The answer a write gives, one for each issue it answers for and all by one maker.
     *
     * @param before the record before the write
     * @param after the record as written
     * @return one of them, or null for a write that answers nothing
     */
    static DeputyItem.@Nullable Last given(final Snapshot before, final Snapshot after) {
        return after.deputy().keySet().stream()
                .map(key -> DeputyItem.given(key, before, after))
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * The record with each answer of the write under the revision its event gets.
     *
     * @param after the record as written
     * @param plans the plans before the write, by id
     * @param made the write's events by plan, in the order the record numbers them
     * @return the record
     */
    static Snapshot numbered(
            final Snapshot after,
            final Map<String, Plan> plans,
            final Map<String, List<PlanEvent>> made) {
        final Map<String, DeputyItem> items = new LinkedHashMap<>(after.deputy());
        made.forEach(
                (id, events) -> {
                    final @Nullable Plan plan = plans.get(id);
                    final long base = plan == null ? 0 : plan.revision();
                    for (int at = 0; at < events.size(); at++) {
                        final PlanEvent event = events.get(at);
                        final long revision = base + at + 1;
                        if (event.kind() == EventKind.ATTENTION_ANSWERED
                                && event.change().containsKey(PlanWrites.ANSWER)) {
                            items.computeIfPresent(
                                    DeputyItem.key(id, event.subject()),
                                    (key, item) -> item.at(revision));
                        }
                    }
                });
        return items.equals(after.deputy()) ? after : after.withDeputy(items);
    }
}
