package org.fuin.porelo.planner.analysis;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One agent of an analysis, as it is made: an agent per lane and each whole-set reviewer.
 *
 * @param name its name, unique in the analysis
 * @param kind a lane's agent or a whole-set reviewer
 * @param repositories the repositories it works in, sorted; for a reviewer those of the analysis
 * @param wholeProject whether it reads every repository of the project
 * @param role its role
 * @param agent the agent program it runs, as a run's work rule names it
 * @param model its model
 * @param effort the effort it works with, or null for none
 */
public record Agent(
        String name,
        Kind kind,
        List<String> repositories,
        boolean wholeProject,
        String role,
        String agent,
        String model,
        @Nullable String effort) {

    /** Keeps its list as it is. */
    public Agent {
        repositories = List.copyOf(repositories);
    }

    /**
     * An agent that names no effort.
     *
     * @param name its name
     * @param kind a lane's agent or a whole-set reviewer
     * @param repositories the repositories it works in
     * @param wholeProject whether it reads every repository of the project
     * @param role its role
     * @param agent the agent program it runs
     * @param model its model
     */
    public Agent(
            final String name,
            final Kind kind,
            final List<String> repositories,
            final boolean wholeProject,
            final String role,
            final String agent,
            final String model) {
        this(name, kind, repositories, wholeProject, role, agent, model, null);
    }

    /** What an agent is. */
    public enum Kind {
        /** The agent of a lane: the repositories one owner is responsible for. */
        LANE,
        /** A whole-set reviewer. */
        REVIEWER
    }
}
