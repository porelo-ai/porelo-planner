package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.WatchRules;
import org.jspecify.annotations.Nullable;

/** Reads what the work rules say of the watch of a plan's tasks: {@code watch: {factor}}. */
final class WatchReader {

    private static final Set<String> KEYS = Set.of("factor");

    private WatchReader() {}

    /**
     * Reads the section; one that cannot be read is a fault, and the built-in rules hold.
     *
     * @param node the section, or null for none
     * @param faults where a fault is added
     * @return the rules
     */
    static WatchRules read(final @Nullable JsonNode node, final List<String> faults) {
        if (node == null || node.isNull()) {
            return WatchRules.BUILT_IN;
        }
        try {
            if (!node.isObject()) {
                throw new Fault("is no mapping of factor");
            }
            RuleNodes.known(node, KEYS);
            final JsonNode factor = node.get("factor");
            if (factor == null || factor.isNull()) {
                return WatchRules.BUILT_IN;
            }
            if (!factor.isIntegralNumber()
                    || !factor.canConvertToInt()
                    || factor.asInt() < 1
                    || factor.asInt() > WatchRules.MOST_FACTOR) {
                throw new Fault("factor is a whole number from 1 to " + WatchRules.MOST_FACTOR);
            }
            return new WatchRules(factor.asInt());
        } catch (final Fault e) {
            faults.add(
                    WorkReader.FILE
                            + ": watch: "
                            + e.getMessage()
                            + ", so the built-in factor "
                            + WatchRules.BUILT_IN.factor()
                            + " holds");
            return WatchRules.BUILT_IN;
        }
    }
}
