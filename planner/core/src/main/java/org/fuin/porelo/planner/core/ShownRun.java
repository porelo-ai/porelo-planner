package org.fuin.porelo.planner.core;

import java.util.List;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/**
 * What a person saw of a run before they had it stopped: the stop ends nothing beside it.
 *
 * @param run the run's id, or null for whichever stands
 * @param tasks the tasks at work, or null when they were not named
 * @param offers the offers not yet started, or null when they were not named
 */
public record ShownRun(
        @Nullable String run, @Nullable List<String> tasks, @Nullable List<String> offers) {

    /** Copies the lists. */
    public ShownRun {
        tasks = tasks == null ? null : List.copyOf(tasks);
        offers = offers == null ? null : List.copyOf(offers);
    }

    /**
     * Refuses a run that is not the one shown or has more at work; what ended since is no harm.
     *
     * @param story the story
     * @param now its run as it stands, or null for none
     * @throws WorkRefusal {@code RunChanged}
     */
    void check(final String story, final @Nullable Run now) {
        if (run != null && (now == null || !now.id().equals(run))) {
            throw WorkRefusal.runChanged(story, "The run named is not the one standing.");
        }
        if (now == null) {
            return;
        }
        if (tasks != null && !tasks.containsAll(named(now, "STARTED"))
                || offers != null && !offers.containsAll(named(now, "OFFERED"))) {
            throw WorkRefusal.runChanged(
                    story, "The run has work that was not shown before its stop.");
        }
    }

    private static List<String> named(final Run now, final String status) {
        return now.offers().stream()
                .filter(offer -> offer.status().equals(status))
                .map(offer -> status.equals("STARTED") ? String.valueOf(offer.task()) : offer.id())
                .toList();
    }
}
