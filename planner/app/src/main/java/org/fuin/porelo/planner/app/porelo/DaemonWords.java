package org.fuin.porelo.planner.app.porelo;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.contracts.daemon.common.GatePush;
import org.fuin.porelo.contracts.daemon.common.GrantedNames;
import org.fuin.porelo.contracts.daemon.common.Place;
import org.fuin.porelo.contracts.daemon.common.Right;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.fuin.porelo.contracts.daemon.common.ToolGrant;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.ServerTools;
import org.jspecify.annotations.Nullable;

/** The core's rights, tools and places in the words of porelod's contract. */
public final class DaemonWords {

    private DaemonWords() {}

    /**
     * Gives a role's rights as porelod's Start takes them, the planner's own left out.
     *
     * @param rights the rights
     * @return Porelo's among them, in the same order
     */
    static List<Right> rights(final Collection<Role.Right> rights) {
        return rights.stream()
                .filter(Role.Right::porelos)
                .map(right -> Objects.requireNonNull(Right.of(right.word()), right.word()))
                .toList();
    }

    /**
     * Gives the tools of a task's role as porelod takes them.
     *
     * @param role the role, or null for a task without one
     * @return its tools; an empty list, never an absent one, where it names none, since Porelo
     *     gives a start that says nothing of tools everything the project releases
     */
    static List<ToolGrant> grants(final @Nullable Role role) {
        return role == null ? List.of() : grants(role.tools());
    }

    /**
     * Gives tools as porelod takes them.
     *
     * @param tools the tools, server by server
     * @return the same, a member that names nothing absent
     */
    static List<ToolGrant> grants(final List<ServerTools> tools) {
        return tools.stream()
                .map(
                        each ->
                                new ToolGrant(
                                        each.server(),
                                        named(each.tools()),
                                        named(each.patterns()),
                                        access(each.access()),
                                        names(each.resources()),
                                        names(each.prompts()),
                                        each.sampling() ? Boolean.TRUE : null))
                .toList();
    }

    private static @Nullable List<String> named(final List<String> entries) {
        return entries.isEmpty() ? null : entries;
    }

    private static @Nullable ToolAccess access(final ServerTools.@Nullable Access access) {
        return access == null
                ? null
                : Objects.requireNonNull(ToolAccess.of(access.word()), access.word());
    }

    private static @Nullable GrantedNames names(final ServerTools.Names names) {
        return names.equals(ServerTools.Names.NONE)
                ? null
                : new GrantedNames(named(names.names()), named(names.patterns()));
    }

    /**
     * Gives a run's place as porelod takes it.
     *
     * @param place the place
     * @return the same place
     */
    public static Place place(final RunPlace place) {
        final RunPlace.GatePush gate = place.gatePush();
        return new Place(
                gate == null ? null : new GatePush(gate.repository(), gate.name(), null),
                place.pullRequest(),
                place.ownPullRequest());
    }
}
