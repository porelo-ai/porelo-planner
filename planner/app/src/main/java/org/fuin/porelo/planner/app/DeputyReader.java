package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.DeputyRules;
import org.jspecify.annotations.Nullable;

/** Reads what the work rules say of a plan's deputy: {@code deputy: {retries}}. */
final class DeputyReader {

    private static final Set<String> KEYS = Set.of("retries");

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
                throw new Fault("is no mapping of retries");
            }
            RuleNodes.known(node, KEYS);
            final JsonNode retries = node.get("retries");
            if (retries == null || retries.isNull()) {
                return DeputyRules.BUILT_IN;
            }
            if (!retries.isIntegralNumber()
                    || !retries.canConvertToInt()
                    || retries.asInt() < 0
                    || retries.asInt() > DeputyRules.MOST_RETRIES) {
                throw new Fault("retries is a whole number from 0 to " + DeputyRules.MOST_RETRIES);
            }
            return new DeputyRules(retries.asInt());
        } catch (final Fault e) {
            faults.add(
                    WorkReader.FILE
                            + ": deputy: "
                            + e.getMessage()
                            + ", so the built-in "
                            + DeputyRules.BUILT_IN.retries()
                            + " retry holds");
            return DeputyRules.BUILT_IN;
        }
    }
}
