package org.fuin.porelo.planner.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The project's work rules as the store read them, and what it could not read; a fault never hides
 * the board.
 *
 * @param rules the rule per working state, in the file's order
 * @param faults what could not be read, in words
 * @param roles the roles the project defines for its tasks by name, in the file's order, those no
 *     rule offers among them
 * @param plan the bounds the work rules give a new plan, or null when they name none
 */
public record Work(
        Map<String, WorkRule> rules,
        List<String> faults,
        Map<String, Role> roles,
        @Nullable PlanBounds plan) {

    /**
     * The bounds the work rules give a new plan.
     *
     * @param hours how long a plan runs, 1 to 168 hours
     * @param tokens its usage bound in tokens, above 0
     */
    public record PlanBounds(int hours, long tokens) {

        /** Refuses hours outside 1 to 168 and tokens below 1. */
        public PlanBounds {
            if (hours < 1 || hours > 168) {
                throw new IllegalArgumentException("plan: hours is 1 to 168");
            }
            if (tokens < 1) {
                throw new IllegalArgumentException("plan: tokens is above 0");
            }
        }
    }

    /**
     * Rules without bounds of their own for a plan.
     *
     * @param rules the rules
     * @param faults the faults
     * @param roles the roles
     */
    public Work(
            final Map<String, WorkRule> rules,
            final List<String> faults,
            final Map<String, Role> roles) {
        this(rules, faults, roles, null);
    }

    /**
     * Copies the rules and the roles, keeping their order, and the faults, and refuses a role kept
     * under another name than its own or a rule offering a role the roles do not hold.
     */
    public Work {
        rules = Collections.unmodifiableMap(new LinkedHashMap<>(rules));
        faults = List.copyOf(faults);
        roles = Collections.unmodifiableMap(new LinkedHashMap<>(roles));
        for (final Map.Entry<String, Role> role : roles.entrySet()) {
            if (!role.getKey().equals(role.getValue().name())) {
                throw new IllegalArgumentException(
                        "The role '"
                                + role.getValue().name()
                                + "' is kept as '"
                                + role.getKey()
                                + "'");
            }
        }
        for (final Map.Entry<String, WorkRule> rule : rules.entrySet()) {
            final Role offered = rule.getValue().role();
            if (!offered.equals(roles.get(offered.name()))) {
                throw new IllegalArgumentException(
                        "The rule '"
                                + rule.getKey()
                                + "' offers a role '"
                                + offered.name()
                                + "' the roles do not define so");
            }
        }
    }

    /**
     * Rules and faults, with exactly the roles the rules offer.
     *
     * @param rules the rule per working state, in the file's order
     * @param faults what could not be read, in words
     */
    public Work(final Map<String, WorkRule> rules, final List<String> faults) {
        this(rules, faults, offered(rules));
    }

    private static Map<String, Role> offered(final Map<String, WorkRule> rules) {
        final Map<String, Role> roles = new LinkedHashMap<>();
        rules.values().forEach(rule -> roles.putIfAbsent(rule.role().name(), rule.role()));
        return roles;
    }
}
