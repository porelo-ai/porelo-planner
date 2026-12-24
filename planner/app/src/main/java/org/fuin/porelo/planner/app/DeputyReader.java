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
            final boolean named = node.hasNonNull("agent") || node.hasNonNull("model");
            final String agent = named ? RuleNodes.text(node, "agent") : "";
            final String model = named ? RuleNodes.text(node, "model") : "";
            if (named && (agent.isBlank() || model.isBlank())) {
                throw new Fault("agent and model are each a name");
            }
            return new DeputyRules(
                    whole(
                            node,
                            "retries",
                            0,
                            DeputyRules.MOST_RETRIES,
                            DeputyRules.BUILT_IN.retries()),
                    Duration.ofMinutes(
                            whole(
                                    node,
                                    "interval",
                                    1,
                                    DeputyRules.MOST_MINUTES,
                                    (int) DeputyRules.BUILT_IN.interval().toMinutes())),
                    agent,
                    model);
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

    /** The whole number of a key, or the built-in one where it is not named. */
    private static int whole(
            final JsonNode node,
            final String key,
            final int least,
            final int most,
            final int builtIn)
            throws Fault {
        final @Nullable JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return builtIn;
        }
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.asInt() < least
                || value.asInt() > most) {
            throw new Fault(key + " is a whole number from " + least + " to " + most);
        }
        return value.asInt();
    }
}
