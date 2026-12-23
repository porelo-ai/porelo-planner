package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.app.RuleNodes.Fault;
import org.fuin.porelo.planner.core.ServerTools;
import org.jspecify.annotations.Nullable;

/**
 * Reads what a role's tasks get of the project's servers: {@code tools: {<server>: {tools,
 * patterns, access, resources, prompts, sampling}}}, the keys of a release in the project's file.
 * It checks the form alone; what a pattern matches and what the project releases is Porelo's to
 * judge.
 */
final class RoleTools {

    private static final Set<String> KEYS =
            Set.of("tools", "patterns", "access", "resources", "prompts", "sampling");

    private static final Set<String> NAMES_KEYS = Set.of("names", "patterns");

    private RoleTools() {}

    /**
     * Reads a role's tools.
     *
     * @param role the role
     * @return one entry a server, in the file's order; empty for a role that names none
     * @throws Fault for the first entry of another form
     */
    static List<ServerTools> of(final JsonNode role) throws Fault {
        final JsonNode tools = role.get("tools");
        if (tools == null || tools.isNull()) {
            return List.of();
        }
        if (!tools.isObject()) {
            throw new Fault("tools is no mapping of server to its tools");
        }
        final List<ServerTools> read = new ArrayList<>();
        for (final Map.Entry<String, JsonNode> entry : tools.properties()) {
            read.add(server(entry.getKey(), entry.getValue()));
        }
        return read;
    }

    private static ServerTools server(final String name, final JsonNode node) throws Fault {
        if (name.isBlank()) {
            throw new Fault("tools names a service or server without a name");
        }
        final String at = "tools of " + RuleNodes.shown(name);
        if (!node.isObject()) {
            throw new Fault(at + " is no mapping");
        }
        final List<String> tools;
        final List<String> patterns;
        final ServerTools.@Nullable Access access;
        final ServerTools.Names resources;
        final ServerTools.Names prompts;
        final boolean sampling;
        try {
            RuleNodes.known(node, KEYS);
            tools = entries(node, "tools", "names");
            patterns = entries(node, "patterns", "patterns");
            access = access(node);
            resources = names(node, "resources");
            prompts = names(node, "prompts");
            sampling = RuleNodes.flag(node, "sampling", false);
        } catch (final Fault wrong) {
            throw new Fault(at + ": " + wrong.getMessage());
        }
        if (tools.isEmpty()
                && patterns.isEmpty()
                && access == null
                && resources.equals(ServerTools.Names.NONE)
                && prompts.equals(ServerTools.Names.NONE)
                && !sampling) {
            throw new Fault(at + " names nothing");
        }
        return new ServerTools(name, tools, patterns, access, resources, prompts, sampling);
    }

    private static ServerTools.@Nullable Access access(final JsonNode node) throws Fault {
        final String word = RuleNodes.optional(node, "access");
        if (word == null) {
            return null;
        }
        return ServerTools.Access.of(word)
                .orElseThrow(() -> new Fault("access '" + word + "' is neither read nor write"));
    }

    private static ServerTools.Names names(final JsonNode node, final String key) throws Fault {
        final JsonNode value = node.get(key);
        if (value == null) {
            return ServerTools.Names.NONE;
        }
        if (!value.isObject()) {
            throw new Fault(key + " is no mapping");
        }
        final ServerTools.Names read;
        try {
            RuleNodes.known(value, NAMES_KEYS);
            read =
                    new ServerTools.Names(
                            entries(value, "names", "names"),
                            entries(value, "patterns", "patterns"));
        } catch (final Fault wrong) {
            throw new Fault(key + ": " + wrong.getMessage());
        }
        if (read.equals(ServerTools.Names.NONE)) {
            throw new Fault(key + " names nothing");
        }
        return read;
    }

    /** A list of entries, each named once and none empty; no list at all names none. */
    private static List<String> entries(final JsonNode node, final String key, final String what)
            throws Fault {
        if (!node.has(key)) {
            return List.of();
        }
        final List<String> entries = RuleNodes.strings(node, key, what);
        if (entries.isEmpty()) {
            throw new Fault(key + " is an empty list");
        }
        final Set<String> seen = new HashSet<>();
        for (final String entry : entries) {
            if (entry.isBlank()) {
                throw new Fault(key + " holds an empty entry");
            }
            if (!seen.add(entry)) {
                throw new Fault(key + " names '" + entry + "' twice");
            }
        }
        return entries;
    }
}
