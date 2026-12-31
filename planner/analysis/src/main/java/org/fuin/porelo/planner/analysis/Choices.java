package org.fuin.porelo.planner.analysis;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What the person chose for the analysis of a story's run, whole.
 *
 * @param agents each agent the proposal names, exactly once, in any order
 * @param hours how long each start of its agents runs, 1 to 168
 * @param tokensPerIssue its usage bound per issue, above 0
 */
public record Choices(List<Choice> agents, int hours, long tokensPerIssue) {

    /** Keeps its list as it is. */
    public Choices {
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
    public record Choice(String name, String agent, String model, @Nullable String effort) {}
}
