package org.fuin.porelo.planner.core;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What the person chose for a story's analysis, whole.
 *
 * @param agents each agent the proposal names, once
 * @param hours how long it runs
 * @param tokensPerIssue its usage bound per issue
 */
public record AnalysisChoices(List<Agent> agents, long hours, long tokensPerIssue) {
    /** Keeps the agents. */
    public AnalysisChoices {
        agents = List.copyOf(agents);
    }

    /**
     * What one agent works with.
     *
     * @param name the agent's name, as the proposal gives it
     * @param agent the agent program
     * @param model the model
     * @param effort the effort, or null for none
     */
    public record Agent(String name, String agent, String model, @Nullable String effort) {}
}
