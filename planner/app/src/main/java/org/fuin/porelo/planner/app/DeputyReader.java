package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.DeputyRules;
import org.jspecify.annotations.Nullable;

/**
 * Reads what the work rules say of a plan's deputy: {@code deputy: {retries, interval, agent,
 * model}}.
 */
final class DeputyReader {

    private static final Set<String> KEYS = Set.of("retries", "interval", "agent", "model");

    private DeputyReader() {}

    /**
     * Reads the section; one that cannot be read is a fault, and the built-in rules hold.
     *
     * @param node the section, or null for none
     * @param faults where a fault is added
     * @return the rules
     */
    static DeputyRules read(final @Nullable JsonNode node, final List<String> faults) {
        if (node == null || node.isNull()) {
            return DeputyRules.BUILT_IN;
        }
        try {
            if (!node.isObject()) {
                throw new Fault("is no mapping of retries, interval, agent and model");
            }
            RuleNodes.known(node, KEYS);
            final RuleNodes.Program program = RuleNodes.program(node);
            return new DeputyRules(
                    RuleNodes.whole(
                            node,
                            "retries",
                            0,
                            DeputyRules.MOST_RETRIES,
                            DeputyRules.BUILT_IN.retries()),
                    Duration.ofMinutes(
                            RuleNodes.whole(
                                    node,
                                    "interval",
                                    1,
                                    DeputyRules.MOST_MINUTES,
                                    (int) DeputyRules.BUILT_IN.interval().toMinutes())),
                    program.agent(),
                    program.model());
        } catch (final Fault e) {
            faults.add(
                    WorkReader.FILE
                            + ": deputy: "
                            + e.getMessage()
                            + ", so the built-in "
                            + DeputyRules.BUILT_IN.retries()
                            + " retry and "
                            + DeputyRules.BUILT_IN.interval().toMinutes()
                            + " minutes hold and its start names no agent");
            return DeputyRules.BUILT_IN;
        }
    }
}
