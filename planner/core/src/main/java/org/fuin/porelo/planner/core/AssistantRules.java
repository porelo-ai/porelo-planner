package org.fuin.porelo.planner.core;

import java.time.Duration;

/**
 * What the work rules say of a plan's assistant.
 *
 * @param every after how long the assistant looks at the whole plan again; whole minutes, 1 to
 *     {@link #MOST_MINUTES}
 * @param afterTasks after how many ended tasks of the plan it does so too; 1 to {@link #MOST_TASKS}
 * @param agent the agent program an assistant's start names, or empty for none: Porelo then picks
 *     the one signed in, and refuses the start where several are
 * @param model the model its start names, or empty for none; named with the agent alone
 */
public record AssistantRules(Duration every, int afterTasks, String agent, String model) {

    /** The longest time between two looks at the whole plan the work rules may give, in minutes. */
    public static final int MOST_MINUTES = 1_440;

    /** The most ended tasks between two looks at the whole plan the work rules may give. */
    public static final int MOST_TASKS = 100;

    /** How often an assistant calls the planner; no work rule changes it. */
    public static final Duration INTERVAL = Duration.ofMinutes(10);

    /** What holds where the work rules say nothing of an assistant. */
    public static final AssistantRules BUILT_IN =
            new AssistantRules(Duration.ofMinutes(60), 5, "", "");

    /** Refuses a time and a number of tasks out of range, and an agent without its model. */
    public AssistantRules {
        if (every.compareTo(Duration.ofMinutes(1)) < 0
                || every.compareTo(Duration.ofMinutes(MOST_MINUTES)) > 0) {
            throw new IllegalArgumentException(
                    "assistant: every is 1 to " + MOST_MINUTES + " minutes");
        }
        if (afterTasks < 1 || afterTasks > MOST_TASKS) {
            throw new IllegalArgumentException("assistant: afterTasks is 1 to " + MOST_TASKS);
        }
        if (agent.isBlank() != model.isBlank()) {
            throw new IllegalArgumentException("assistant: agent and model are named together");
        }
    }
}
