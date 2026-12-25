package org.fuin.porelo.planner.app;

import static org.fuin.porelo.planner.app.RuleNodes.flag;
import static org.fuin.porelo.planner.app.RuleNodes.known;
import static org.fuin.porelo.planner.app.RuleNodes.oneOf;
import static org.fuin.porelo.planner.app.RuleNodes.shown;
import static org.fuin.porelo.planner.app.RuleNodes.strings;
import static org.fuin.porelo.planner.app.RuleNodes.text;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.Role;
import org.jspecify.annotations.Nullable;

/** Reads the roles of the work rules; a role Porelo would refuse at its Start never loads. */
final class RoleReader {

    private static final Set<String> ROLE_KEYS =
            Set.of("end", "workspace", "rights", "readLanded", "projectServices", "tools");

    /** The name the person at the machine goes by, so no task's role may take it. */
    private static final String OPERATOR = "operator";

    private RoleReader() {}

    /**
     * Reads every role into {@code roles}, and the name of each one that cannot be read into {@code
     * refused} with its fault, so a rule offering it says why it is dropped.
     */
    static void roles(
            final @Nullable JsonNode node,
            final Map<String, Role> roles,
            final Set<String> refused,
            final List<String> faults) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            faults.add(WorkReader.FILE + ": roles is no mapping of name to role");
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
                                        WorkReader.FILE
                                                + ": role "
                                                + shown(entry.getKey())
                                                + ": "
                                                + e.getMessage());
                            }
                        });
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
                        rights(node),
                        RoleTools.of(node));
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
                    "another task's work with the project's services, push or tools";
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
            case DECIDE_WITH_PUSH -> "decide together with push";
            case DECIDE_WITH_START -> "decide together with start";
            case DECIDE_NEEDS_RESULT -> "decide with an end that hands back no result";
            case DECIDE_WITH_WORKSPACE -> "decide with a workspace";
            case DECIDE_NEEDS_TOOLS ->
                    "decide without the planner's getPlanWatch, getPlanWork, answerNeedsYou and"
                            + " reportTask under tools";
            case PLAN_WITH_PUSH -> "plan together with push";
            case PLAN_WITH_START -> "plan together with start";
            case PLAN_WITH_STOP -> "plan together with stop";
            case PLAN_WITH_DECIDE -> "plan together with decide";
            case PLAN_NEEDS_RESULT -> "plan with an end that hands back no result";
            case PLAN_WITH_WORKSPACE -> "plan with a workspace";
            case PLAN_NEEDS_TOOLS ->
                    "plan without the planner's getPlan, getPlanEvents, changePlanInputs and"
                            + " splitStory under tools";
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

    /** The role a rule offers, which the roles must define and which must have loaded. */
    static Role offered(final String name, final Map<String, Role> roles, final Set<String> refused)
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
}
