package org.fuin.porelo.planner.core;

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
 * @param analysis what the work rules give an analysis of stories, or null where no rules were read
 * @param deputy what the work rules say of a plan's deputy, the built-in rules where they say
 *     nothing
 * @param watch what the work rules say of the watch of a plan's tasks, the built-in rules where
 *     they say nothing
 * @param assistant what the work rules say of a plan's assistant, the built-in rules where they say
 *     nothing
 * @param preAnalysisWords the words the pre-analysis of a story starts with, {@code {story}}
 *     standing for its id, or null where the work rules give none
 */
public record Work(
        Map<String, WorkRule> rules,
        List<String> faults,
        Map<String, Role> roles,
        @Nullable PlanBounds plan,
        @Nullable AnalysisRules analysis,
        DeputyRules deputy,
        WatchRules watch,
        AssistantRules assistant,
        @Nullable String preAnalysisWords) {

    /**
     * What the work rules give an analysis of stories.
     *
     * @param hours how long an analysis runs, 1 to 168, or null for the built-in hours
     * @param tokensPerIssue its usage bound per issue of its scope, above 0, or null for the
     *     built-in bound
     * @param lane the role, agent program and model of each lane's agent
     * @param reviewers the whole-set reviewers, each reading every repository of the project
     */
    public record AnalysisRules(
            @Nullable Integer hours,
            @Nullable Long tokensPerIssue,
            Lane lane,
            List<Reviewer> reviewers) {

        /** Refuses bounds out of range and keeps the reviewers in order. */
        public AnalysisRules {
            if (hours != null && (hours < 1 || hours > 168)) {
                throw new IllegalArgumentException("analysis: hours is 1 to 168");
            }
            if (tokensPerIssue != null && tokensPerIssue < 1) {
                throw new IllegalArgumentException("analysis: tokensPerIssue is above 0");
            }
            reviewers = List.copyOf(reviewers);
        }
    }

    /**
     * The agent of each lane of an analysis.
     *
     * @param role its role, which reads one repository's or every repository's main alone
     * @param agent the agent program, as a run's work rule names it
     * @param model the model
     */
    public record Lane(Role role, String agent, String model) {

        /** Refuses a role that works anywhere but on mains, read only. */
        public Lane {
            readsMainsOnly(role);
        }
    }

    /**
     * A whole-set reviewer of an analysis.
     *
     * @param name its name, unique among the reviewers
     * @param role its role, which reads one repository's or every repository's main alone
     * @param agent the agent program, as a run's work rule names it
     * @param model the model
     */
    public record Reviewer(String name, Role role, String agent, String model) {

        /** Refuses a role that works anywhere but on mains, read only. */
        public Reviewer {
            readsMainsOnly(role);
        }
    }

    private static void readsMainsOnly(final Role role) {
        if (role.workspace() != Role.Workspace.READ_ONLY
                && role.workspace() != Role.Workspace.ALL_REPOSITORIES) {
            throw new IllegalArgumentException(
                    "The role '" + role.name() + "' reads no main alone, read only");
        }
    }

    /**
     * Rules that say nothing of a plan's assistant and of a pre-analysis's words.
     *
     * @param rules the rules
     * @param faults the faults
     * @param roles the roles
     * @param plan the bounds of a new plan, or null
     * @param analysis what the work rules give an analysis, or null
     * @param deputy what they say of a plan's deputy
     * @param watch what they say of the watch
     */
    public Work(
            final Map<String, WorkRule> rules,
            final List<String> faults,
            final Map<String, Role> roles,
            final @Nullable PlanBounds plan,
            final @Nullable AnalysisRules analysis,
            final DeputyRules deputy,
            final WatchRules watch) {
        this(rules, faults, roles, plan, analysis, deputy, watch, AssistantRules.BUILT_IN, null);
    }

    /**
     * Rules that say nothing of a plan's deputy and of the watch.
     *
     * @param rules the rules
     * @param faults the faults
     * @param roles the roles
     * @param plan the bounds of a new plan, or null
     * @param analysis what the work rules give an analysis, or null
     */
    public Work(
            final Map<String, WorkRule> rules,
            final List<String> faults,
            final Map<String, Role> roles,
            final @Nullable PlanBounds plan,
            final @Nullable AnalysisRules analysis) {
        this(rules, faults, roles, plan, analysis, DeputyRules.BUILT_IN, WatchRules.BUILT_IN);
    }

    /**
     * Rules without rules of their own for an analysis.
     *
     * @param rules the rules
     * @param faults the faults
     * @param roles the roles
     * @param plan the bounds of a new plan, or null
     */
    public Work(
            final Map<String, WorkRule> rules,
            final List<String> faults,
            final Map<String, Role> roles,
            final @Nullable PlanBounds plan) {
        this(rules, faults, roles, plan, null);
    }

    /**
     * The bounds the work rules give a new plan.
     *
     * @param hours how long a plan runs, 1 to 168 hours
     * @param tokens its usage bound in tokens, above 0
     * @param owners the agent responsible for each repository, by the repository's name; a
     *     repository it does not name is a lane of its own
     * @param steps the minutes of each step an issue takes beside its build, by the step's kind,
     *     then the issue's size; a kind it names replaces the built-in one, none names none
     */
    public record PlanBounds(
            int hours,
            long tokens,
            Map<String, String> owners,
            Map<String, Map<String, Double>> steps) {

        /** Refuses hours outside 1 to 168 and tokens below 1, and keeps the owners in order. */
        public PlanBounds {
            final Map<String, Map<String, Double>> kept = new LinkedHashMap<>();
            steps.forEach(
                    (kind, sizes) ->
                            kept.put(
                                    kind, Collections.unmodifiableMap(new LinkedHashMap<>(sizes))));
            steps = Collections.unmodifiableMap(kept);
            if (hours < 1 || hours > 168) {
                throw new IllegalArgumentException("plan: hours is 1 to 168");
            }
            if (tokens < 1) {
                throw new IllegalArgumentException("plan: tokens is above 0");
            }
            owners = Collections.unmodifiableMap(new LinkedHashMap<>(owners));
        }

        /**
         * Bounds without owners: each repository is a lane of its own.
         *
         * @param hours how long a plan runs
         * @param tokens its usage bound in tokens
         */
        public PlanBounds(final int hours, final long tokens) {
            this(hours, tokens, Map.of());
        }

        /**
         * Bounds whose issues take the built-in steps.
         *
         * @param hours how long a plan runs
         * @param tokens its usage bound in tokens
         * @param owners the agent responsible for each repository
         */
        public PlanBounds(final int hours, final long tokens, final Map<String, String> owners) {
            this(hours, tokens, owners, Map.of());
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
