package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/** What the issues of a plan wait for, and whether they wait for each other in a circle. */
public final class PlanBlockers {

    private PlanBlockers() {}

    /**
     * What an issue waits for in a plan: its blockers on the board, those of the plan alone, and
     * those its run still waits for, whose link the board may hold no more.
     *
     * @param id the issue's id
     * @param issue the issue on the board, or null where the board lacks it
     * @param inputs the plan's inputs
     * @param run the plan's run that works the issue, or null for none
     * @return the blockers' ids, done ones too
     */
    public static Set<String> inPlan(
            final String id,
            final @Nullable Issue issue,
            final Inputs inputs,
            final @Nullable Run run) {
        final Set<String> named = new LinkedHashSet<>();
        if (issue != null) {
            named.addAll(issue.blockedBy());
        }
        named.addAll(inputs.blockersOf(id));
        if (run != null && run.heldBack().contains(id)) {
            // A blocker sent back from review holds the issue again, though its link is gone.
            named.addAll(run.waitedFor().getOrDefault(id, List.of()));
        }
        return named;
    }

    /**
     * An issue that waits for itself through its blockers.
     *
     * @param blockers each issue's blockers, by the issue's id
     * @return the first such issue, or null where the blockers make no circle
     */
    public static @Nullable String circle(final Map<String, List<String>> blockers) {
        return blockers.keySet().stream()
                .filter(id -> waitsFor(id, id, each -> blockers.getOrDefault(each, List.of())))
                .findFirst()
                .orElse(null);
    }

    /**
     * Whether an issue waits for another, through whatever it waits for.
     *
     * @param issue the issue that waits
     * @param other the issue waited for
     * @param blockers an issue's blockers, by its id
     * @return true where a chain of blockers leads from the one to the other
     */
    static boolean waitsFor(
            final String issue,
            final String other,
            final Function<String, ? extends Collection<String>> blockers) {
        final Deque<String> open = new ArrayDeque<>(blockers.apply(issue));
        final Set<String> passed = new HashSet<>();
        while (!open.isEmpty()) {
            final String next = open.pop();
            if (next.equals(other)) {
                return true;
            }
            if (passed.add(next)) {
                open.addAll(blockers.apply(next));
            }
        }
        return false;
    }
}
