package org.fuin.porelo.planner.core;

/** Where a task finds the planner's tools, said in every prompt that names one of them. */
public final class PlannerTools {

    /**
     * The words, which end in an empty line. An agent told a tool's name alone looks for it in its
     * own tool list, where it is not, and gives up.
     */
    public static final String WHERE =
            "The planner's tools are on this task's MCP endpoint, and your own tool list does not"
                    + " show them. Call them with curl as your guide describes under \"This task's"
                    + " MCP endpoint\": the variable PORELO_URL_PORELO_MCP holds its address, and"
                    + " tools/list names each tool with its parameters.\n\n";

    private PlannerTools() {}
}
