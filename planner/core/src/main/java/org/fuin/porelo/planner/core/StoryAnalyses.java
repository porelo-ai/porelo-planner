package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The analysis module as the planner runs it for one story at a time: a working state whose rule
 * asks for the story's analysis or estimate makes an analysis instead of a stage task, and the
 * story's issues move on once the person accepts it.
 */
public interface StoryAnalyses {

    /** The reason an issue of a story whose analysis waits for the person asks under Needs you. */
    String WAITS = "ANALYSIS_WAITS";

    /** No analysis module: an order whose rule asks for an analysis is refused. */
    StoryAnalyses NONE =
            new StoryAnalyses() {
                @Override
                public String make(
                        final String story,
                        final List<String> issues,
                        final Map<String, String> seen) {
                    throw WorkRefusal.invalidSettings(
                            "This planner runs no analysis, which the story's work rule asks for.");
                }

                @Override
                public boolean accepted(final String id) {
                    return false;
                }

                @Override
                public Set<String> kept(final String id) {
                    return Set.of();
                }

                @Override
                public void end(final String id) {
                    // No analysis was made.
                }
            };

    /**
     * Whether a working state's rule asks for the story's analysis or estimate, which the analysis
     * module makes; a readiness check stays a stage task, since it has no agents' discussion.
     *
     * @param rule the rule
     * @return true for a rule whose result is an analysis or an estimate
     */
    static boolean asks(final WorkRule rule) {
        return rule.result() == WorkRule.Result.ANALYSIS
                || rule.result() == WorkRule.Result.ESTIMATE;
    }

    /**
     * Makes an analysis of one story at the versions the person saw, and starts nothing: the person
     * starts it, which releases its own keys.
     *
     * @param story the story
     * @param issues the issues of the story its order names
     * @param seen the versions of the story and its issues the person saw, by id
     * @return the analysis's id
     */
    String make(String story, List<String> issues, Map<String, String> seen);

    /**
     * Whether the person accepted the analysis.
     *
     * @param id the analysis's id
     * @return true once accepted
     */
    boolean accepted(String id);

    /**
     * The issues an accepted analysis leaves in their states, since the person rejected their
     * analysis.
     *
     * @param id the analysis's id
     * @return the issues' ids
     */
    Set<String> kept(String id);

    /**
     * Ends an analysis whose run is gone: its agents stop, and it takes no more answers. An ended
     * one is left as it is.
     *
     * @param id the analysis's id
     */
    void end(String id);
}
