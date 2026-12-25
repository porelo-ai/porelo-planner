package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkRule;
import org.jspecify.annotations.Nullable;

/** Reads single values of the work rules, each one that cannot be read as a {@link Fault}. */
final class RuleNodes {

    private RuleNodes() {}

    /** A field that cannot be read; it drops its rule. */
    static final class Fault extends Exception {

        private static final long serialVersionUID = 1L;

        Fault(final String message) {
            super(message, null, false, false);
        }
    }

    static void known(final JsonNode node, final Set<String> keys) throws Fault {
        for (final var names = node.fieldNames(); names.hasNext(); ) {
            final String name = names.next();
            if (!keys.contains(name)) {
                throw new Fault("unknown key '" + name + "'");
            }
        }
    }

    static String text(final JsonNode node, final String key) throws Fault {
        final String value = optional(node, key);
        if (value == null) {
            throw new Fault(key + " is missing");
        }
        return value;
    }

    static @Nullable String optional(final JsonNode node, final String key) throws Fault {
        final JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new Fault(key + " is no text");
        }
        return value.textValue();
    }

    static List<String> strings(final JsonNode node, final String key, final String what)
            throws Fault {
        final JsonNode value = node.get(key);
        if (value == null) {
            throw new Fault(key + " is missing");
        }
        if (!value.isArray()) {
            throw new Fault(key + " is no list of " + what);
        }
        final List<String> result = new ArrayList<>();
        for (final JsonNode item : value) {
            if (!item.isTextual()) {
                throw new Fault(key + " is no list of " + what);
            }
            result.add(item.textValue());
        }
        return result;
    }

    static boolean flag(final JsonNode node, final String key, final boolean absent) throws Fault {
        final JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return absent;
        }
        if (!value.isBoolean()) {
            throw new Fault(key + " is neither true nor false");
        }
        return value.booleanValue();
    }

    /** The whole number of a key, or the built-in one where it is not named. */
    static int whole(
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

    /**
     * The agent program and the model a start names.
     *
     * @param agent the agent program, or empty for none
     * @param model the model, or empty for none
     */
    record Program(String agent, String model) {}

    /** The keys {@code agent} and {@code model}, both named or neither. */
    static Program program(final JsonNode node) throws Fault {
        if (!node.hasNonNull("agent") && !node.hasNonNull("model")) {
            return new Program("", "");
        }
        final Program program = new Program(text(node, "agent"), text(node, "model"));
        if (program.agent().isBlank() || program.model().isBlank()) {
            throw new Fault("agent and model are each a name");
        }
        return program;
    }

    /** Porelo's words in its order, the last joined by "and", for a fault that lists them. */
    static String oneOf(final List<String> words) {
        return String.join(", ", words.subList(0, words.size() - 1))
                + " and "
                + words.get(words.size() - 1);
    }

    /** A role's name as a fault shows it: the name itself only where it is a sound one. */
    static String shown(final String name) {
        return WorkRule.sound(name) && name.length() <= Role.LONGEST ? name : "(an unsound name)";
    }
}
