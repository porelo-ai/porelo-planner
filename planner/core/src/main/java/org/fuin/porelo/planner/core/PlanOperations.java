package org.fuin.porelo.planner.core;

import java.util.List;

/**
 * The planner's operations a plan's deputy and its assistant work with, which a role has to name.
 */
final class PlanOperations {

    /** The planner's name among a project's services. */
    private static final String SERVER = "planner";

    /** Read what the plan's tasks do, and what asks with the answers it takes. */
    private static final List<String> DEPUTY_READS = List.of("getPlanWatch", "getPlanWork");

    /** Answer what asks, and report a task. */
    private static final List<String> DEPUTY_WRITES = List.of("answerNeedsYou", "reportTask");

    /** Read the plan and what happened in it. */
    private static final List<String> ASSISTANT_READS = List.of("getPlan", "getPlanEvents");

    /** Change an input of the plan, and split a story. */
    private static final List<String> ASSISTANT_WRITES = List.of("changePlanInputs", "splitStory");

    private PlanOperations() {}

    /**
     * Whether tools name each operation a deputy works with.
     *
     * @param tools a role's tools
     * @return whether a task with them can do a deputy's work
     */
    static boolean ofDeputy(final List<ServerTools> tools) {
        return named(tools, DEPUTY_READS, DEPUTY_WRITES);
    }

    /**
     * Whether tools name each operation an assistant works with.
     *
     * @param tools a role's tools
     * @return whether a task with them can do an assistant's work
     */
    static boolean ofAssistant(final List<ServerTools> tools) {
        return named(tools, ASSISTANT_READS, ASSISTANT_WRITES);
    }

    /**
     * Each by its exact name or by an access that holds it. A pattern does not count: what it
     * matches is Porelo's to judge.
     */
    private static boolean named(
            final List<ServerTools> tools, final List<String> reads, final List<String> writes) {
        return tools.stream()
                .filter(each -> SERVER.equals(each.server()))
                .anyMatch(
                        each ->
                                each.access() == ServerTools.Access.WRITE
                                        || (each.access() == ServerTools.Access.READ
                                                        || each.tools().containsAll(reads))
                                                && each.tools().containsAll(writes));
    }
}
