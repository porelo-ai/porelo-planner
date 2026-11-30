package org.fuin.porelo.planner.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The project's work rules as the store read them, and what it could not read; a fault never hides
 * the board.
 *
 * @param rules the rule per working state, in the file's order
 * @param faults what could not be read, in words
 * @param roles the roles the project defines for its tasks by name, in the file's order, those no
 *     rule offers among them
 */
public record Work(Map<String, WorkRule> rules, List<String> faults, Map<String, Role> roles) {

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
