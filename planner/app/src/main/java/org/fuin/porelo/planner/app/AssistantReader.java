package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.AssistantRules;
import org.jspecify.annotations.Nullable;

/**
 * Reads what the work rules say of a plan's assistant: {@code assistant: {every, afterTasks, agent,
 * model}}.
 */
final class AssistantReader {

    private static final Set<String> KEYS = Set.of("every", "afterTasks", "agent", "model");

    private static final int MINUTES = (int) AssistantRules.BUILT_IN.every().toMinutes();

    private AssistantReader() {}

    /**
     * Reads the section; one that cannot be read is a fault, and the built-in rules hold.
     *
     * @param node the section, or null for none
     * @param faults where a fault is added
     * @return the rules
     */
    static AssistantRules read(final @Nullable JsonNode node, final List<String> faults) {
        if (node == null || node.isNull()) {
            return AssistantRules.BUILT_IN;
        }
        try {
            if (!node.isObject()) {
                throw new Fault("is no mapping of every, afterTasks, agent and model");
            }
            RuleNodes.known(node, KEYS);
            final RuleNodes.Program program = RuleNodes.program(node);
            return new AssistantRules(
                    Duration.ofMinutes(
                            RuleNodes.whole(
                                    node, "every", 1, AssistantRules.MOST_MINUTES, MINUTES)),
                    RuleNodes.whole(
                            node,
                            "afterTasks",
                            1,
                            AssistantRules.MOST_TASKS,
                            AssistantRules.BUILT_IN.afterTasks()),
                    program.agent(),
                    program.model());
        } catch (final Fault e) {
            faults.add(
                    WorkReader.FILE
                            + ": assistant: "
                            + e.getMessage()
                            + ", so the built-in "
                            + MINUTES
                            + " minutes and "
                            + AssistantRules.BUILT_IN.afterTasks()
                            + " tasks hold and its start names no agent");
            return AssistantRules.BUILT_IN;
        }
    }
}
