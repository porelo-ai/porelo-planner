package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.WatchRules;
import org.jspecify.annotations.Nullable;

/**
 * Reads what the work rules say of the watch of a plan's tasks: {@code watch: {factor,
 * stopsPerHour}}.
 */
final class WatchReader {

    private static final Set<String> KEYS = Set.of("factor", "stopsPerHour");

    private WatchReader() {}

    /**
     * Reads the section; one that cannot be read is a fault, and the built-in rules hold.
     *
     * @param node the section, or null for none
     * @param faults where a fault is added
     * @return the rules
     */
    static WatchRules read(final @Nullable JsonNode node, final List<String> faults) {
        final WatchRules builtIn = WatchRules.BUILT_IN;
        if (node == null || node.isNull()) {
            return builtIn;
        }
        try {
            if (!node.isObject()) {
                throw new Fault("is no mapping of factor and stopsPerHour");
            }
            RuleNodes.known(node, KEYS);
            return new WatchRules(
                    number(node, "factor", WatchRules.MOST_FACTOR, builtIn.factor()),
                    number(node, "stopsPerHour", WatchRules.MOST_STOPS, builtIn.stopsPerHour()));
        } catch (final Fault e) {
            faults.add(
                    WorkReader.FILE
                            + ": watch: "
                            + e.getMessage()
                            + ", so the built-in factor "
                            + builtIn.factor()
                            + " and stopsPerHour "
                            + builtIn.stopsPerHour()
                            + " hold");
            return builtIn;
        }
    }

    /** One number of the section, or the built-in one where it is not given. */
    private static int number(
            final JsonNode node, final String name, final int most, final int builtIn)
            throws Fault {
        final JsonNode given = node.get(name);
        if (given == null || given.isNull()) {
            return builtIn;
        }
        if (!given.isIntegralNumber()
                || !given.canConvertToInt()
                || given.asInt() < 1
                || given.asInt() > most) {
            throw new Fault(name + " is a whole number from 1 to " + most);
        }
        return given.asInt();
    }
}
