package org.fuin.porelo.planner.app.porelo;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.ServerTools;

/** A role's tools and the grant Porelo is to get for them, member by member. */
final class Tools {

    /** Every member of one server, and one member alone of another. */
    static final List<ServerTools> NAMED =
            List.of(
                    new ServerTools(
                            "tracker",
                            List.of("getStory"),
                            List.of("list.*"),
                            ServerTools.Access.WRITE,
                            new ServerTools.Names(List.of("board"), List.of("doc/.*")),
                            new ServerTools.Names(List.of("greet"), List.of()),
                            true),
                    new ServerTools(
                            "planner",
                            List.of(),
                            List.of(),
                            ServerTools.Access.READ,
                            ServerTools.Names.NONE,
                            ServerTools.Names.NONE,
                            false));

    /** The same on the wire: a member that names nothing is absent. */
    static final List<Map<String, Object>> SENT =
            List.of(
                    Map.of(
                            "service",
                            "tracker",
                            "tools",
                            List.of("getStory"),
                            "patterns",
                            List.of("list.*"),
                            "access",
                            "write",
                            "resources",
                            Map.of("names", List.of("board"), "patterns", List.of("doc/.*")),
                            "prompts",
                            Map.of("names", List.of("greet")),
                            "sampling",
                            true),
                    Map.of("service", "planner", "access", "read"));

    private Tools() {}

    static Role role(final List<ServerTools> tools) {
        return new Role(
                "author",
                Role.End.PUSHES_WORK,
                Role.Workspace.OWN,
                false,
                true,
                List.of(Role.Right.PUSH),
                tools);
    }

    /** Porelo's answer of Info with a version of TaskControl. */
    static Map<String, Object> info(final String version) {
        return Map.of(
                "contracts",
                List.of(
                        Map.of("contract", "Agent", "version", "8.1"),
                        Map.of("contract", "TaskControl", "version", version)));
    }
}
