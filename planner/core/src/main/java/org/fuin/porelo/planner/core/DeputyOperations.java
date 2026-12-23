package org.fuin.porelo.planner.core;

import java.util.List;

/** The planner's operations a plan's deputy works with, which its role has to name. */
final class DeputyOperations {

    /** The planner's name among a project's services. */
    private static final String SERVER = "planner";

    /** Read what the plan's tasks do, and what asks with the answers it takes. */
    private static final List<String> READS = List.of("getPlanWatch", "getPlanWork");

    /** Answer what asks, and report a task. */
    private static final List<String> WRITES = List.of("answerNeedsYou", "reportTask");

    private DeputyOperations() {}

    /**
     * Whether tools name each of the operations, by its exact name or by an access that holds it. A
     * pattern does not count: what it matches is Porelo's to judge.
     *
     * @param tools a role's tools
     * @return whether a task with them can do a deputy's work
     */
    static boolean named(final List<ServerTools> tools) {
        return tools.stream()
                .filter(each -> SERVER.equals(each.server()))
                .anyMatch(
                        each ->
                                each.access() == ServerTools.Access.WRITE
                                        || (each.access() == ServerTools.Access.READ
                                                        || each.tools().containsAll(READS))
                                                && each.tools().containsAll(WRITES));
    }
}
