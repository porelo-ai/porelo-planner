package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.WorkOrder;
import org.jspecify.annotations.Nullable;

/** The roles the app's tests give their rules, as a project's work rules would define them. */
final class Roles {

    /** Builds and pushes its own work. */
    static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    /** Reads a build's landed work and reports findings. */
    static final Role READER =
            new Role(
                    "reader",
                    Role.End.REPORTS_FINDINGS,
                    Role.Workspace.OWN,
                    true,
                    true,
                    List.of(Role.Right.REPORT));

    /** Gives points where another task's work waits. */
    static final Role REVIEWER =
            new Role(
                    "reviewer",
                    Role.End.GIVES_POINTS,
                    Role.Workspace.FOREIGN,
                    false,
                    false,
                    List.of(Role.Right.REPLY, Role.Right.OPEN_THREADS));

    /** A project's own role: reports findings about another task's work, opening threads there. */
    static final Role TESTER =
            new Role(
                    "tester",
                    Role.End.REPORTS_FINDINGS,
                    Role.Workspace.FOREIGN,
                    false,
                    false,
                    List.of(Role.Right.OPEN_THREADS, Role.Right.REPORT));

    /** Hands back a result file. */
    static final Role ANALYST =
            new Role(
                    "analyst",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.READ_ONLY,
                    false,
                    true,
                    List.of(Role.Right.REPORT));

    private Roles() {}

    /**
     * Answers the role a rule of the shape given takes: one that hands back a result where the rule
     * names one, a reader where findings lead somewhere, an author otherwise.
     *
     * @param blocked the rule's blocked state, or null
     * @param result the rule's result, or null
     * @return the role
     */
    static Role forRule(
            final @Nullable String blocked,
            final org.fuin.porelo.planner.core.WorkRule.@Nullable Result result) {
        if (result != null) {
            return ANALYST;
        }
        return blocked == null ? AUTHOR : READER;
    }

    /**
     * Answers the task with the role given at the place given, standing as it stood.
     *
     * @param task the task
     * @param role the role
     * @param place where it works, or null for its own gate push
     * @return the task
     */
    static WorkOrder.Task as(
            final WorkOrder.Task task, final Role role, final @Nullable RunPlace place) {
        return new WorkOrder.Task(
                task.repository(),
                task.issues(),
                role,
                task.agent(),
                task.model(),
                task.effort(),
                task.mode(),
                task.prompt(),
                task.readLanded(),
                task.basis(),
                task.used(),
                task.result(),
                task.given(),
                task.parameters(),
                task.lead(),
                task.again(),
                place,
                null);
    }

    /** The role with the access read of a server among its tools. */
    static Role withTools(final Role role, final String server) {
        return new Role(
                role.name(),
                role.end(),
                role.workspace(),
                role.readLanded(),
                role.projectServices(),
                role.rights(),
                List.of(
                        new org.fuin.porelo.planner.core.ServerTools(
                                server,
                                List.of(),
                                List.of(),
                                org.fuin.porelo.planner.core.ServerTools.Access.READ,
                                org.fuin.porelo.planner.core.ServerTools.Names.NONE,
                                org.fuin.porelo.planner.core.ServerTools.Names.NONE,
                                false)));
    }

    /** The rules whose role at a working state names a server's tools, at each of its states. */
    static org.fuin.porelo.planner.core.Work withTools(
            final org.fuin.porelo.planner.core.Work work, final String state, final String server) {
        final Role named = work.rules().get(state).role();
        final java.util.Map<String, org.fuin.porelo.planner.core.WorkRule> rules =
                new java.util.LinkedHashMap<>(work.rules());
        rules.replaceAll(
                (each, rule) ->
                        rule.role().equals(named)
                                ? new org.fuin.porelo.planner.core.WorkRule(
                                        rule.from(),
                                        rule.done(),
                                        rule.then(),
                                        rule.blocked(),
                                        rule.per(),
                                        rule.modes(),
                                        rule.order(),
                                        rule.models(),
                                        rule.risks(),
                                        rule.result(),
                                        withTools(named, server))
                                : rule);
        return new org.fuin.porelo.planner.core.Work(rules, List.of());
    }
}
