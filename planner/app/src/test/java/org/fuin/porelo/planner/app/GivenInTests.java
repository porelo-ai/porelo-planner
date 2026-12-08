package org.fuin.porelo.planner.app;

import tools.jackson.databind.json.JsonMapper;

/** Gives a project to a registry as Porelo's list does, from the body a test used to send. */
final class GivenInTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private GivenInTests() {}

    /**
     * Gives the project its repository, and its branch when the body names one.
     *
     * @param projects the registry
     * @param name the project's name
     * @param body the JSON object naming the repository and, optionally, the branch
     */
    static void give(final Projects projects, final String name, final String body) {
        final tools.jackson.databind.JsonNode node = JSON.readTree(body);
        projects.put(
                name,
                node.path("repository").asString(),
                node.has("branch") ? node.path("branch").asString() : null);
    }
}
