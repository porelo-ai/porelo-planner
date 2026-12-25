package org.fuin.porelo.planner.core.deputy;

import java.time.Duration;

/**
 * What the work rules say of a plan's standing task, whatever its kind.
 *
 * @param interval how often the task calls the planner: it counts as silent after two of them
 *     without a call, and is started at most once in one
 * @param agent the agent program its start names, or empty for none
 * @param model the model its start names, or empty for none
 */
record PlanTaskRules(Duration interval, String agent, String model) {

    /**
     * The agent whose usage limit keeps the task's next start.
     *
     * @param before the agent of the task it replaces, or empty where Porelo names none
     * @return the agent the rules name, else that one
     */
    String agentAfter(final String before) {
        return agent.isBlank() ? before : agent;
    }
}
