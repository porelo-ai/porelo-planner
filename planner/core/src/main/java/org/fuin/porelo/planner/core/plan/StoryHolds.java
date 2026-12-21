package org.fuin.porelo.planner.core.plan;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * Which running plan holds each story, or each issue of no story: one whose scope names it, its run
 * ordered or not yet, and one whose run of it stands in the work record. A plan holds what it holds
 * until it ends; a run of no plan, or of an ended plan, holds nothing.
 */
public final class StoryHolds {

    private StoryHolds() {}

    /**
     * The running plan that holds each story or issue of no story.
     *
     * @param plans the project's plans, of every state
     * @param work the work record
     * @return the plan's id by the story's, or the issue's, id
     */
    public static Map<String, String> of(final Collection<Plan> plans, final Snapshot work) {
        final Map<String, String> held = new TreeMap<>();
        final Set<String> running = new HashSet<>();
        for (final Plan plan : plans) {
            if (plan.running()) {
                running.add(plan.id());
                plan.scope().runs().forEach(story -> held.putIfAbsent(story, plan.id()));
            }
        }
        for (final Run run : work.runs().values()) {
            final @Nullable String plan = run.plan();
            if (plan != null && running.contains(plan)) {
                held.putIfAbsent(run.story(), plan);
            }
        }
        return held;
    }
}
