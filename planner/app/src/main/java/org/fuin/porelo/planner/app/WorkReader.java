package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.plan.Steps;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.jspecify.annotations.Nullable;

/**
 * Reads the project's work rules from {@code stories/work.yml}: the roles of its tasks under {@code
 * roles} and the rule per working state under {@code work}, each rule naming the role it offers. A
 * fault never throws, and a role Porelo would refuse at its {@code Start} never loads.
 */
final class WorkReader {

    /** The file the rules stand in, in the project's own repository. */
    public static final String FILE = "stories/work.yml";

    /** Deepest nesting a sound file needs is three levels; anything far deeper is refused. */
    private static final int NESTING = 16;

    private static final ObjectMapper YAML =
            new ObjectMapper(
                    YAMLFactory.builder()
                            .streamReadConstraints(
                                    StreamReadConstraints.builder()
                                            .maxNestingDepth(NESTING)
                                            .build())
                            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                            .build());

    private static final Set<String> KEYS =
            Set.of(
                    "from",
                    "done",
                    "then",
                    "blocked",
                    "per",
                    "modes",
                    "order",
                    "models",
                    "risks",
                    "result",
                    "role",
                    "repository");

    private static final Set<String> RISK_KEYS = Set.of("models", "effort");

    private static final Set<String> ROLE_KEYS =
            Set.of("end", "workspace", "rights", "readLanded", "projectServices");

    /** The name the person at the machine goes by, so no task's role may take it. */
    private static final String OPERATOR = "operator";

    /** Longest part of a parser's message a fault quotes. */
    private static final int MESSAGE = 200;

    private WorkReader() {}

    /** A field that cannot be read; it drops its rule. */
    private static final class Fault extends Exception {

        private static final long serialVersionUID = 1L;

        Fault(final String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Reads the roles and the rules.
     *
     * @param text the file's text, or null when the commit has none
     * @return the roles and rules that could be read, and in words why each other one could not
     */
    public static Work read(final @Nullable String text) {
        return read(text, List.of());
    }

    /**
     * Reads the roles and the rules of a project that names the given repositories.
     *
     * @param text the file's text, or null when the commit has none
     * @param repositories the project's repositories by name, its own first; empty where they are
     *     not known, which leaves a rule's {@code repository} unchecked
     * @return the roles and rules that could be read, and in words why each other one could not
     */
    public static Work read(final @Nullable String text, final List<String> repositories) {
        if (text == null) {
            return new Work(Map.of(), List.of(FILE + " is missing, so no work can be started"));
        }
        final JsonNode root;
        try {
            root = YAML.readTree(text);
        } catch (final JacksonException e) {
            return new Work(Map.of(), List.of(FILE + ": not YAML: " + firstLine(e)));
        }
        final JsonNode work = root == null ? null : root.get("work");
        if (work == null || !work.isObject()) {
            return new Work(Map.of(), List.of(FILE + ": no mapping 'work'"));
        }
        final List<String> faults = new ArrayList<>();
        final Map<String, Role> roles = new LinkedHashMap<>();
        final Set<String> refused = new HashSet<>();
        roles(root.get("roles"), roles, refused, faults);
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        work.fields()
                .forEachRemaining(
                        entry -> {
                            try {
                                rules.put(
                                        entry.getKey(),
                                        rule(entry.getValue(), roles, refused, repositories));
                            } catch (final Fault | IllegalArgumentException e) {
                                faults.add(FILE + ": " + entry.getKey() + ": " + e.getMessage());
                            }
                        });
        return new Work(
                rules,
                faults,
                roles,
                plan(root.get("plan"), repositories, faults),
                analysis(root.get("analysis"), roles, refused, faults));
    }

    /**
     * What the rules give an analysis: {@code analysis: {hours, tokensPerIssue, lane: {role, agent,
     * model}, reviewers: [{name, role, agent, model}]}}, each part optional. A bound out of range
     * is a fault and the built-in one holds, the lane and reviewers kept; a lane that cannot be
     * read is a fault and the carried lane holds, a reviewer that cannot be read a fault and left
     * out. Without the key, the built-in bounds and the carried lane hold.
     */
    private static Work.AnalysisRules analysis(
            final @Nullable JsonNode node,
            final Map<String, Role> roles,
            final Set<String> refused,
            final List<String> faults) {
        if (node == null || node.isNull()) {
            return new Work.AnalysisRules(null, null, Carried.LANE, List.of());
        }
        if (!node.isObject()) {
            faults.add(
                    FILE
                            + ": analysis is no mapping of hours, tokensPerIssue, lane and"
                            + " reviewers, so the built-in analysis holds");
            return new Work.AnalysisRules(null, null, Carried.LANE, List.of());
        }
        for (final var names = node.fieldNames(); names.hasNext(); ) {
            final String key = names.next();
            if (!ANALYSIS_KEYS.contains(key)) {
                faults.add(
                        FILE
                                + ": analysis: unknown key '"
                                + key
                                + "', so the built-in analysis holds");
                return new Work.AnalysisRules(null, null, Carried.LANE, List.of());
            }
        }
        final JsonNode hours = node.get("hours");
        Integer hoursRead = null;
        if (hours != null && !hours.isNull()) {
            if (hours.isIntegralNumber()
                    && hours.canConvertToInt()
                    && hours.asInt() >= 1
                    && hours.asInt() <= 168) {
                hoursRead = hours.asInt();
            } else {
                faults.add(
                        FILE
                                + ": analysis: hours is a whole number from 1 to 168, so the"
                                + " built-in 1 hour holds");
            }
        }
        final JsonNode tokens = node.get("tokensPerIssue");
        Long tokensRead = null;
        if (tokens != null && !tokens.isNull()) {
            if (tokens.isIntegralNumber() && tokens.canConvertToLong() && tokens.asLong() >= 1) {
                tokensRead = tokens.asLong();
            } else {
                faults.add(
                        FILE
                                + ": analysis: tokensPerIssue is a whole number above 0, so the"
                                + " built-in 40,000,000 holds");
            }
        }
        Work.Lane lane = Carried.LANE;
        final JsonNode laneNode = node.get("lane");
        if (laneNode != null && !laneNode.isNull()) {
            try {
                final AnalysisAgent read = analysisAgent(laneNode, LANE_KEYS, roles, refused);
                lane = new Work.Lane(read.role(), read.agent(), read.model());
            } catch (final Fault | IllegalArgumentException e) {
                faults.add(
                        FILE
                                + ": analysis: lane: "
                                + e.getMessage()
                                + ", so the carried lane holds");
            }
        }
        final List<Work.Reviewer> reviewers = new ArrayList<>();
        final JsonNode reviewersNode = node.get("reviewers");
        if (reviewersNode != null && !reviewersNode.isNull()) {
            if (!reviewersNode.isArray()) {
                faults.add(FILE + ": analysis: reviewers is no list of reviewers");
            } else {
                final Set<String> names = new HashSet<>();
                for (final JsonNode each : reviewersNode) {
                    final String name =
                            each.isObject()
                                            && each.get("name") != null
                                            && each.get("name").isTextual()
                                    ? each.get("name").textValue()
                                    : "";
                    final String at =
                            FILE
                                    + ": analysis: reviewers: "
                                    + (WorkRule.sound(name)
                                            ? name
                                            : "(a reviewer without a sound name)")
                                    + ": ";
                    try {
                        if (!WorkRule.sound(name) || name.length() > Role.LONGEST) {
                            throw new Fault("name is missing or no sound name");
                        }
                        if (!names.add(name)) {
                            throw new Fault("the name stands twice");
                        }
                        final AnalysisAgent read =
                                analysisAgent(each, REVIEWER_KEYS, roles, refused);
                        reviewers.add(
                                new Work.Reviewer(name, read.role(), read.agent(), read.model()));
                    } catch (final Fault | IllegalArgumentException e) {
                        faults.add(at + e.getMessage() + ", so it is left out");
                    }
                }
            }
        }
        return new Work.AnalysisRules(hoursRead, tokensRead, lane, reviewers);
    }

    /**
     * What an analysis takes where no work rules were read: the built-in bounds and the carried
     * lane, no reviewer.
     *
     * @return the analysis's rules
     */
    static Work.AnalysisRules builtInAnalysis() {
        return new Work.AnalysisRules(null, null, Carried.LANE, List.of());
    }

    private static final Set<String> ANALYSIS_KEYS =
            Set.of("hours", "tokensPerIssue", "lane", "reviewers");

    private static final Set<String> LANE_KEYS = Set.of("role", "agent", "model");

    private static final Set<String> REVIEWER_KEYS = Set.of("name", "role", "agent", "model");

    /** The role, agent program and model of an analysis's agent, as read. */
    private record AnalysisAgent(Role role, String agent, String model) {}

    private static AnalysisAgent analysisAgent(
            final JsonNode node,
            final Set<String> keys,
            final Map<String, Role> roles,
            final Set<String> refused)
            throws Fault {
        if (!node.isObject()) {
            throw new Fault("is no mapping of role, agent and model");
        }
        known(node, keys);
        final Role role = offered(text(node, "role"), roles, refused);
        if (role.workspace() != Role.Workspace.READ_ONLY
                && role.workspace() != Role.Workspace.ALL_REPOSITORIES) {
            throw new Fault(
                    "role '"
                            + role.name()
                            + "' has workspace "
                            + role.workspace().word()
                            + ", and an analysis's agent reads mains alone: readOnly or"
                            + " allRepositories");
        }
        final String agent = text(node, "agent");
        final String model = text(node, "model");
        if (agent.isBlank() || model.isBlank()) {
            throw new Fault("agent and model are each a name");
        }
        return new AnalysisAgent(role, agent, model);
    }

    /**
     * The lane an analysis takes where the rules name none: the carried rules' first role that
     * reads one repository's main, with the agent program and model the first rule offering it
     * names first.
     */
    private static final class Carried {

        static final Work.Lane LANE = lane();

        private static Work.Lane lane() {
            final JsonNode root;
            try {
                root = YAML.readTree(FileRules.CARRIED);
            } catch (final JacksonException e) {
                throw new IllegalStateException("The carried work rules are no YAML", e);
            }
            final Map<String, Role> roles = new LinkedHashMap<>();
            final List<String> faults = new ArrayList<>();
            roles(root.get("roles"), roles, new HashSet<>(), faults);
            final Role role =
                    roles.values().stream()
                            .filter(each -> each.workspace() == Role.Workspace.READ_ONLY)
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new IllegalStateException(
                                                    "The carried work rules name no readOnly role"));
            for (final var rules = root.get("work").fields(); rules.hasNext(); ) {
                final JsonNode rule = rules.next().getValue();
                if (role.name().equals(rule.path("role").asText())) {
                    final var models = rule.path("models").fields();
                    if (models.hasNext()) {
                        final var first = models.next();
                        return new Work.Lane(role, first.getKey(), first.getValue().asText());
                    }
                }
            }
            throw new IllegalStateException(
                    "No carried work rule offers the role " + role.name() + " with a model");
        }
    }

    /** The built-in hours of a plan, when the rules name tokens alone. */
    private static final int PLAN_HOURS = 12;

    /** The built-in tokens of a plan, when the rules name hours alone. */
    private static final long PLAN_TOKENS = 600_000_000L;

    /**
     * The bounds of a new plan: {@code plan: {hours, tokens, owners, steps}}, each of them
     * optional; a wrong one is a fault and the plan takes the built-in bounds.
     */
    private static Work.@Nullable PlanBounds plan(
            final @Nullable JsonNode plan,
            final List<String> repositories,
            final List<String> faults) {
        if (plan == null || plan.isNull()) {
            return null;
        }
        if (!plan.isObject()) {
            faults.add(FILE + ": plan is no mapping of hours, tokens, owners and steps");
            return null;
        }
        for (final var names = plan.fieldNames(); names.hasNext(); ) {
            final String key = names.next();
            if (!Set.of("hours", "tokens", "owners", "steps").contains(key)) {
                faults.add(FILE + ": plan: unknown key '" + key + "'");
                return null;
            }
        }
        final JsonNode hours = plan.get("hours");
        final JsonNode tokens = plan.get("tokens");
        if (hours != null
                && (!hours.isIntegralNumber()
                        || !hours.canConvertToInt()
                        || hours.asInt() < 1
                        || hours.asInt() > 168)) {
            faults.add(FILE + ": plan: hours is a whole number from 1 to 168");
            return null;
        }
        if (tokens != null
                && (!tokens.isIntegralNumber()
                        || !tokens.canConvertToLong()
                        || tokens.asLong() < 1)) {
            faults.add(FILE + ": plan: tokens is a whole number above 0");
            return null;
        }
        final @Nullable Map<String, String> owners =
                owners(plan.get("owners"), repositories, faults);
        if (owners == null) {
            return null;
        }
        final @Nullable Map<String, Map<String, Double>> steps = steps(plan.get("steps"), faults);
        if (steps == null) {
            return null;
        }
        return new Work.PlanBounds(
                hours == null ? PLAN_HOURS : hours.asInt(),
                tokens == null ? PLAN_TOKENS : tokens.asLong(),
                owners,
                steps);
    }

    /**
     * The minutes of the steps beside an issue's build, from {@code steps: {<kind>: {<size>:
     * minutes}}}, {@code *} standing for every size; null with a fault naming what is wrong.
     */
    private static @Nullable Map<String, Map<String, Double>> steps(
            final @Nullable JsonNode node, final List<String> faults) {
        final Map<String, Map<String, Double>> steps = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return steps;
        }
        if (!node.isObject()) {
            faults.add(FILE + ": plan: steps is no mapping of kinds");
            return null;
        }
        final Set<String> names = new LinkedHashSet<>();
        for (final Steps.Kind kind : Steps.Kind.values()) {
            names.add(kind.name());
        }
        for (final var kinds = node.fields(); kinds.hasNext(); ) {
            final var kind = kinds.next();
            if (!names.contains(kind.getKey())) {
                faults.add(
                        FILE
                                + ": plan: steps: unknown step kind '"
                                + kind.getKey()
                                + "', known are "
                                + String.join(", ", names));
                return null;
            }
            if (!kind.getValue().isObject()) {
                faults.add(FILE + ": plan: steps: " + kind.getKey() + " is no mapping of sizes");
                return null;
            }
            final Map<String, Double> sizes = new LinkedHashMap<>();
            for (final var each = kind.getValue().fields(); each.hasNext(); ) {
                final var size = each.next();
                if (!size.getKey().equals(Steps.ANY) && !Steps.SIZES.contains(size.getKey())) {
                    faults.add(
                            FILE
                                    + ": plan: steps: "
                                    + kind.getKey()
                                    + ": unknown size '"
                                    + size.getKey()
                                    + "'");
                    return null;
                }
                if (!size.getValue().isNumber()
                        || !(size.getValue().asDouble() >= 0)
                        || size.getValue().asDouble() > MOST_STEP_MINUTES) {
                    faults.add(
                            FILE
                                    + ": plan: steps: "
                                    + kind.getKey()
                                    + ": "
                                    + size.getKey()
                                    + " is a number of minutes from 0 to "
                                    + MOST_STEP_MINUTES);
                    return null;
                }
                sizes.put(size.getKey(), size.getValue().asDouble());
            }
            steps.put(kind.getKey(), sizes);
        }
        return steps;
    }

    /** The most minutes a step may count: a week. */
    private static final int MOST_STEP_MINUTES = 7 * 24 * 60;

    /**
     * The agent responsible for each repository, from {@code owners: {<agent>: [<repository>]}}, by
     * the repository; null with a fault where a repository is not the project's or under two
     * agents.
     */
    private static @Nullable Map<String, String> owners(
            final @Nullable JsonNode node,
            final List<String> repositories,
            final List<String> faults) {
        final Map<String, String> owners = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return owners;
        }
        if (!node.isObject()) {
            faults.add(FILE + ": plan: owners is no mapping of agents to their repositories");
            return null;
        }
        for (final var entries = node.fields(); entries.hasNext(); ) {
            final var entry = entries.next();
            final String agent = entry.getKey();
            if (agent.isBlank()
                    || agent.contains(",")
                    || agent.contains("=")
                    || !entry.getValue().isArray()) {
                faults.add(FILE + ": plan: owners: '" + agent + "' names no list of repositories");
                return null;
            }
            for (final JsonNode each : entry.getValue()) {
                final String repository = each.isTextual() ? each.asText() : "";
                if (repository.isBlank()
                        || !repositories.isEmpty() && !repositories.contains(repository)) {
                    faults.add(
                            FILE
                                    + ": plan: owners: '"
                                    + agent
                                    + "' names '"
                                    + (each.isTextual() ? repository : each.toString())
                                    + "', which is no repository of the project");
                    return null;
                }
                final @Nullable String other = owners.putIfAbsent(repository, agent);
                if (other != null) {
                    faults.add(
                            FILE
                                    + ": plan: owners: '"
                                    + repository
                                    + "' stands under both '"
                                    + other
                                    + "' and '"
                                    + agent
                                    + "'");
                    return null;
                }
            }
        }
        return owners;
    }

    /**
     * Reads every role into {@code roles}, and the name of each one that cannot be read into {@code
     * refused} with its fault, so a rule offering it says why it is dropped.
     */
    private static void roles(
            final @Nullable JsonNode node,
            final Map<String, Role> roles,
            final Set<String> refused,
            final List<String> faults) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            faults.add(FILE + ": roles is no mapping of name to role");
            return;
        }
        node.fields()
                .forEachRemaining(
                        entry -> {
                            try {
                                roles.put(entry.getKey(), role(entry.getKey(), entry.getValue()));
                            } catch (final Fault | IllegalArgumentException e) {
                                refused.add(entry.getKey());
                                faults.add(
                                        FILE
                                                + ": role "
                                                + shown(entry.getKey())
                                                + ": "
                                                + e.getMessage());
                            }
                        });
    }

    /** A role's name as a fault shows it: the name itself only where it is a sound one. */
    private static String shown(final String name) {
        return WorkRule.sound(name) && name.length() <= Role.LONGEST ? name : "(an unsound name)";
    }

    private static Role role(final String name, final JsonNode node) throws Fault {
        if (OPERATOR.equalsIgnoreCase(name)) {
            throw new Fault("the name " + OPERATOR + " is taken by the person at the machine");
        }
        if (!node.isObject()) {
            throw new Fault("is no mapping");
        }
        known(node, ROLE_KEYS);
        final Role.End end = end(text(node, "end"));
        final Role.Workspace workspace = workspace(text(node, "workspace"));
        final Role role =
                new Role(
                        name,
                        end,
                        workspace,
                        flag(node, "readLanded", false),
                        // Another task's work is read without the services, which would lead out.
                        flag(node, "projectServices", workspace != Role.Workspace.FOREIGN),
                        rights(node));
        final List<Role.Broken> broken = role.broken();
        if (!broken.isEmpty()) {
            throw new Fault(
                    "breaks "
                            + broken.stream()
                                    .map(rule -> rule.word() + " (" + words(rule) + ")")
                                    .collect(Collectors.joining(", ")));
        }
        return role;
    }

    /** A rule broken in plain words, beside its word, for the person who wrote the role. */
    private static String words(final Role.Broken broken) {
        return switch (broken) {
            case FOREIGN_WORK_LEADS_OUT ->
                    "another task's work with the project's services or push";
            case FOREIGN_WORK_NAMES_NO_RIGHTS -> "another task's work with no right at all";
            case REJECT_WITH_PUSH -> "reject together with push";
            case REJECT_OVER_OWN_WORK -> "reject without another task's work";
            case PUSH_WITHOUT_OWN_WORK -> "push outside own work";
            case END_NEEDS_PUSH -> "an end that pushes work without push";
            case PUSH_NEEDS_END -> "push with an end that pushes no work";
            case POINTS_NEED_ANOTHERS_WORK ->
                    "an end that gives points without another task's work";
            case REJECT_NEEDS_POINTS -> "reject with an end that gives no points";
            case FINDINGS_NEED_THREADS -> "findings at another task's work without openThreads";
            case FOREIGN_WORK_NEEDS_READING ->
                    "another task's work with an end that neither reports findings nor gives"
                            + " points";
            case FINDINGS_NEED_LANDED_WORK -> "findings in its answer without readLanded";
            case READ_LANDED_NEEDS_WORKSPACE ->
                    "readLanded at readOnly, allRepositories or none, which hold no landed work";
            case POINTS_NEED_THREADS -> "points without openThreads and without reject";
            case END_NEEDS_REPORT ->
                    "an end that reports findings or hands back a result without report";
        };
    }

    private static Role.End end(final String end) throws Fault {
        return switch (end) {
            case "push" -> Role.End.PUSHES_WORK;
            case "findings" -> Role.End.REPORTS_FINDINGS;
            case "points" -> Role.End.GIVES_POINTS;
            case "result" -> Role.End.HANDS_BACK_RESULT;
            default ->
                    throw new Fault(
                            "end '" + end + "' is none of push, findings, points and result");
        };
    }

    private static Role.Workspace workspace(final String word) throws Fault {
        return Role.Workspace.of(word)
                .orElseThrow(
                        () ->
                                new Fault(
                                        "workspace '"
                                                + word
                                                + "' is none of "
                                                + oneOf(
                                                        Arrays.stream(Role.Workspace.values())
                                                                .map(Role.Workspace::word)
                                                                .toList())));
    }

    private static List<Role.Right> rights(final JsonNode node) throws Fault {
        final List<Role.Right> rights = new ArrayList<>();
        for (final String word : strings(node, "rights", "rights")) {
            rights.add(
                    Role.Right.of(word)
                            .orElseThrow(
                                    () ->
                                            new Fault(
                                                    "right '"
                                                            + word
                                                            + "' is none of "
                                                            + oneOf(
                                                                    Arrays.stream(
                                                                                    Role.Right
                                                                                            .values())
                                                                            .map(Role.Right::word)
                                                                            .toList()))));
        }
        return rights;
    }

    /** Porelo's words in its order, the last joined by "and", for a fault that lists them. */
    private static String oneOf(final List<String> words) {
        return String.join(", ", words.subList(0, words.size() - 1))
                + " and "
                + words.get(words.size() - 1);
    }

    private static boolean flag(final JsonNode node, final String key, final boolean absent)
            throws Fault {
        final JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return absent;
        }
        if (!value.isBoolean()) {
            throw new Fault(key + " is neither true nor false");
        }
        return value.booleanValue();
    }

    private static WorkRule rule(
            final JsonNode node,
            final Map<String, Role> roles,
            final Set<String> refused,
            final List<String> repositories)
            throws Fault {
        if (!node.isObject()) {
            throw new Fault("is no mapping");
        }
        known(node, KEYS);
        final WorkRule.Per per = per(text(node, "per"));
        final String repository = optional(node, "repository");
        if (repository != null && per != WorkRule.Per.STORY) {
            throw new Fault(
                    "repository '"
                            + shown(repository)
                            + "' names the repository of a task per story, and this rule's tasks are"
                            + " not per story");
        }
        return new WorkRule(
                strings(node, "from", "states"),
                text(node, "done"),
                optional(node, "then"),
                optional(node, "blocked"),
                per,
                strings(node, "modes", "modes"),
                text(node, "order"),
                models(node),
                risks(node),
                result(optional(node, "result")),
                offered(text(node, "role"), roles, refused),
                repository(repository, repositories));
    }

    /**
     * The repository a rule names for its task per story, which the project must name and which is
     * not the project's own where the project names others, since Porelo refuses a task there.
     */
    private static @Nullable String repository(
            final @Nullable String name, final List<String> repositories) throws Fault {
        if (name == null || repositories.isEmpty()) {
            return name;
        }
        if (!repositories.contains(name)) {
            throw new Fault(
                    "repository '"
                            + shown(name)
                            + "' is none of the project's repositories ("
                            + String.join(", ", repositories)
                            + ")");
        }
        if (repositories.size() > 1 && name.equals(repositories.getFirst())) {
            throw new Fault(
                    "repository '"
                            + shown(name)
                            + "' is the project's own repository, where no task works once the"
                            + " project names other repositories");
        }
        return name;
    }

    /** The role a rule offers, which the roles must define and which must have loaded. */
    private static Role offered(
            final String name, final Map<String, Role> roles, final Set<String> refused)
            throws Fault {
        final Role role = roles.get(name);
        if (role != null) {
            return role;
        }
        throw new Fault(
                refused.contains(name)
                        ? "role '" + name + "' did not load"
                        : "role '" + name + "' is not defined under roles");
    }

    private static void known(final JsonNode node, final Set<String> keys) throws Fault {
        for (final var names = node.fieldNames(); names.hasNext(); ) {
            final String name = names.next();
            if (!keys.contains(name)) {
                throw new Fault("unknown key '" + name + "'");
            }
        }
    }

    /** A rule's risks, each read whole or failing with the risk's name. */
    private static Map<Risk, WorkRule.ForRisk> risks(final JsonNode node) throws Fault {
        final JsonNode value = node.get("risks");
        if (value == null) {
            return Map.of();
        }
        if (!value.isObject()) {
            throw new Fault("risks is no mapping of risk to models and effort");
        }
        final Map<Risk, WorkRule.ForRisk> result = new LinkedHashMap<>();
        for (final var entries = value.fields(); entries.hasNext(); ) {
            final Map.Entry<String, JsonNode> entry = entries.next();
            final Risk risk;
            try {
                risk = Risk.of(entry.getKey());
            } catch (final IllegalArgumentException e) {
                throw new Fault("risks: " + e.getMessage());
            }
            result.put(risk, forRisk(entry.getValue(), "risks: " + entry.getKey() + ": "));
        }
        return result;
    }

    private static WorkRule.ForRisk forRisk(final JsonNode node, final String at) throws Fault {
        try {
            if (!node.isObject()) {
                throw new Fault("is no mapping of models and effort");
            }
            known(node, RISK_KEYS);
            return new WorkRule.ForRisk(
                    node.has("models") ? models(node) : Map.of(), optional(node, "effort"));
        } catch (final Fault e) {
            throw new Fault(at + e.getMessage());
        } catch (final IllegalArgumentException e) {
            throw new Fault(at + e.getMessage());
        }
    }

    private static StageResult.@Nullable Kind result(final @Nullable String result) throws Fault {
        if (result == null) {
            return null;
        }
        return switch (result) {
            case "ANALYSIS" -> StageResult.Kind.ANALYSIS;
            case "ESTIMATE" -> StageResult.Kind.ESTIMATE;
            case "READINESS" -> StageResult.Kind.READINESS;
            default ->
                    throw new Fault(
                            "result '" + result + "' is none of ANALYSIS, ESTIMATE and READINESS");
        };
    }

    private static WorkRule.Per per(final String per) throws Fault {
        return switch (per) {
            case "story" -> WorkRule.Per.STORY;
            case "repository" -> WorkRule.Per.REPOSITORY;
            default -> throw new Fault("per '" + per + "' is neither story nor repository");
        };
    }

    private static String text(final JsonNode node, final String key) throws Fault {
        final String value = optional(node, key);
        if (value == null) {
            throw new Fault(key + " is missing");
        }
        return value;
    }

    private static @Nullable String optional(final JsonNode node, final String key) throws Fault {
        final JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new Fault(key + " is no text");
        }
        return value.textValue();
    }

    private static List<String> strings(final JsonNode node, final String key, final String what)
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

    private static Map<String, String> models(final JsonNode node) throws Fault {
        final JsonNode value = node.get("models");
        if (value == null) {
            throw new Fault("models is missing");
        }
        if (!value.isObject()) {
            throw new Fault("models is no mapping of agent to model");
        }
        final Map<String, String> result = new LinkedHashMap<>();
        for (final var entries = value.fields(); entries.hasNext(); ) {
            final Map.Entry<String, JsonNode> entry = entries.next();
            if (!entry.getValue().isTextual()) {
                throw new Fault("models is no mapping of agent to model");
            }
            result.put(entry.getKey(), entry.getValue().textValue());
        }
        return result;
    }

    private static String firstLine(final JacksonException e) {
        final String message = String.valueOf(e.getOriginalMessage());
        final int end = message.indexOf('\n');
        final String line = end < 0 ? message : message.substring(0, end);
        return line.length() > MESSAGE ? line.substring(0, MESSAGE) : line;
    }
}
