package org.fuin.porelo.planner.core.work;

import java.util.Comparator;
import java.util.List;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * The key a run stands under in the work record: its story, or its issue of no story, for a run of
 * no plan, and that followed by {@code @} and the plan's id for a run of a plan. A story so runs in
 * a plan beside the work of no plan or of another plan, and an order replaces the run under its own
 * key alone. Neither a story nor an issue id nor a plan id holds {@code @}.
 */
public final class RunKeys {

    private static final char SEPARATOR = '@';

    private RunKeys() {}

    /**
     * The key of a run.
     *
     * @param run the run
     * @return its key
     */
    public static String of(final Run run) {
        return key(run.story(), run.plan());
    }

    /**
     * The key of a story's run in a plan, or of no plan.
     *
     * @param story the story, or the issue of no story
     * @param plan the plan's id, or null for none
     * @return the key
     */
    public static String key(final String story, final @Nullable String plan) {
        return plan == null ? story : story + SEPARATOR + plan;
    }

    /**
     * The story, or the issue of no story, a key names.
     *
     * @param key the key
     * @return the story
     */
    public static String story(final String key) {
        final int at = key.indexOf(SEPARATOR);
        return at < 0 ? key : key.substring(0, at);
    }

    /**
     * The plan a key names, or null for a run of no plan.
     *
     * @param key the key
     * @return the plan's id, or null
     */
    public static @Nullable String plan(final String key) {
        final int at = key.indexOf(SEPARATOR);
        return at < 0 ? null : key.substring(at + 1);
    }

    /**
     * Refuses a key that is no story or issue, optionally followed by a plan's id.
     *
     * @param key the key
     * @return the key
     */
    public static String checked(final String key) {
        final String story = story(key);
        if (!Ids.isIssue(story)) {
            Ids.story(story);
        }
        final @Nullable String plan = plan(key);
        if (plan != null && !PlanIds.valid(plan)) {
            throw new IllegalArgumentException("a run's key names no plan id");
        }
        return key;
    }

    /**
     * The runs of a story, the run of no plan first, then by the plan's id.
     *
     * @param snapshot the work record
     * @param story the story, or the issue of no story
     * @return the runs
     */
    public static List<Run> ofStory(final Snapshot snapshot, final String story) {
        return snapshot.runs().values().stream()
                .filter(run -> run.story().equals(story))
                .sorted(
                        Comparator.comparing(
                                (Run run) -> run.plan() == null ? "" : "@" + run.plan()))
                .toList();
    }

    /**
     * The run of a story in a plan.
     *
     * @param snapshot the work record
     * @param story the story, or the issue of no story
     * @param plan the plan's id, or null for the run of no plan
     * @return the run, or null for none
     */
    public static @Nullable Run ofPlan(
            final Snapshot snapshot, final String story, final @Nullable String plan) {
        return snapshot.runs().get(key(story, plan));
    }

    /**
     * The key of the story's run a person sees and acts on by the story: the run named where one of
     * the story's runs is; else the one that runs, or of two that run the run of no plan; else,
     * where none runs, the newest.
     *
     * @param snapshot the work record
     * @param story the story, or the issue of no story
     * @param named the run's id the person saw, or null for none
     * @return the key; the story itself where it has no run
     */
    public static String shown(
            final Snapshot snapshot, final String story, final @Nullable String named) {
        final List<Run> runs = ofStory(snapshot, story);
        if (named != null) {
            for (final Run run : runs) {
                if (run.id().equals(named)) {
                    return of(run);
                }
            }
        }
        // The run of no plan comes first, so of two that run it is the one shown.
        for (final Run run : runs) {
            if (running(run)) {
                return of(run);
            }
        }
        return runs.stream()
                .max(Comparator.comparing((Run run) -> java.time.Instant.parse(run.since())))
                .map(RunKeys::of)
                .orElse(story);
    }

    /**
     * Whether a run is neither stopped nor halted and has work offered or at work, or issues held
     * back or waiting that it offers once freed.
     */
    private static boolean running(final Run run) {
        return !run.stopped()
                && !run.halted()
                && (!run.heldBack().isEmpty()
                        || !run.waitedFor().isEmpty()
                        || run.offers().stream()
                                .anyMatch(
                                        o ->
                                                o.status().equals("OFFERED")
                                                        || o.status().equals("STARTED")));
    }
}
