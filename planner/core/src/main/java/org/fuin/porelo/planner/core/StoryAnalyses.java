package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The analysis module as the planner runs it for one story at a time: a working state whose rule
 * asks for the story's analysis or estimate makes an analysis instead of a stage task, and the
 * story's issues move on once the person accepts it.
 */
public interface StoryAnalyses {

    /** No analysis module: an order whose rule asks for an analysis is refused. */
    StoryAnalyses NONE =
            new StoryAnalyses() {
                @Override
                public Proposal proposed(final String story, final List<String> issues) {
                    throw none();
                }

                @Override
                public String checked(
                        final String story,
                        final List<String> issues,
                        final @Nullable AnalysisChoices choices) {
                    throw none();
                }

                @Override
                public void make(
                        final String id,
                        final String story,
                        final List<String> issues,
                        final @Nullable AnalysisChoices choices,
                        final String comment,
                        final boolean sized) {
                    throw none();
                }

                @Override
                public State state(final String id) {
                    return State.UNREAD;
                }

                @Override
                public Set<String> ofRuns() {
                    return Set.of();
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

                private WorkRefusal none() {
                    return WorkRefusal.invalidSettings(
                            "This planner runs no analysis, which the story's work rule asks for.");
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
     * The analysis a Start would make, with the work rules' values. It makes nothing.
     *
     * @param story the story
     * @param issues the issues of the story the order names, the only ones it analyzes
     * @return its agents and bounds
     */
    Proposal proposed(String story, List<String> issues);

    /**
     * Checks the person's choices and draws the id of the analysis a Start makes, making nothing
     * yet.
     *
     * @param story the story
     * @param issues the issues of the story its order names
     * @param choices the person's choices, or null for the proposal as it is
     * @return the id
     * @throws WorkRefusal where the choices do not fit the proposal
     * @throws NotOffered where an agent program chosen is none the proposal offers
     */
    String checked(String story, List<String> issues, @Nullable AnalysisChoices choices);

    /**
     * Makes the analysis under the id {@link #checked} drew, of the issues as the board holds them
     * now, and starts none of its agents.
     *
     * @param id the id
     * @param story the story
     * @param issues the issues of the story its order names
     * @param choices the person's choices, or null for the proposal as it is
     * @param comment the person's words to every agent, empty for none
     * @param sized whether its agents give each issue's size and estimate, as an estimation's do
     */
    void make(
            String id,
            String story,
            List<String> issues,
            @Nullable AnalysisChoices choices,
            String comment,
            boolean sized);

    /**
     * Where an analysis stands. One the person accepted stays accepted.
     *
     * @param id the analysis's id
     * @return its state
     */
    State state(String id);

    /**
     * The analyses made for a story's run that are neither accepted nor ended.
     *
     * @return their ids
     */
    Set<String> ofRuns();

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
     * one is left as it is; one being accepted ends only if that acceptance fails.
     *
     * @param id the analysis's id
     */
    void end(String id);

    /** An agent program was chosen that the proposal does not offer. */
    final class NotOffered extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * A choice that is not offered.
         *
         * @param detail which one
         */
        public NotOffered(final String detail) {
            super(detail);
        }
    }

    /** Where an analysis of a run stands. */
    enum State {
        /** Made and neither accepted nor ended, also while it is being accepted. */
        OPEN,
        /** The person accepted it. */
        ACCEPTED,
        /** Ended without an acceptance. */
        ENDED,
        /** Never made. */
        NONE,
        /** It cannot be read, so nothing may rest on it. */
        UNREAD
    }

    /**
     * An analysis as a Start would make it.
     *
     * @param agents its agents, the lanes before the whole-set reviewers
     * @param hours how long it runs
     * @param tokensPerIssue its usage bound per issue
     */
    record Proposal(List<Agent> agents, int hours, long tokensPerIssue) {
        /** Keeps the agents. */
        public Proposal {
            agents = List.copyOf(agents);
        }
    }

    /**
     * One agent of a proposed analysis.
     *
     * @param name its name
     * @param reviewer whether it is a whole-set reviewer, no lane's agent
     * @param repositories its repositories
     * @param wholeProject whether it reads every repository of the project
     * @param agent the agent program
     * @param model the model
     * @param effort the effort, or null for none
     * @param offered the agent programs it may run with, its own first
     */
    record Agent(
            String name,
            boolean reviewer,
            List<String> repositories,
            boolean wholeProject,
            String agent,
            String model,
            @Nullable String effort,
            List<Offered> offered) {
        /** Keeps the repositories and the programs. */
        public Agent {
            repositories = List.copyOf(repositories);
            offered = List.copyOf(offered);
        }
    }

    /**
     * An agent program an analysis's agent may run with.
     *
     * @param agent the agent program
     * @param model the model proposed for it
     */
    record Offered(String agent, String model) {}
}
