package org.fuin.porelo.planner.app;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Waits, through getSave, for a queued save to end, as an agent that follows no stream does. */
final class SaveEnds {

    /** The longest a test waits for a save to end. */
    static final Duration LONGEST = Duration.ofSeconds(10);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private SaveEnds() {}

    /**
     * Reads a save's state until it is SAVED or HELD.
     *
     * @param mvc serves getSave
     * @param project the project's name
     * @param save the save's id
     * @return the state it ended in
     * @throws AssertionError when getSave answers other than 200, or the save did not end within
     *     {@link #LONGEST}
     */
    static JsonNode ended(final MockMvc mvc, final String project, final String save)
            throws Exception {
        final long until = System.nanoTime() + LONGEST.toNanos();
        while (true) {
            final var response =
                    mvc.perform(get("/projects/" + project + "/saves/" + save))
                            .andReturn()
                            .getResponse();
            final String body = response.getContentAsString();
            if (response.getStatus() != 200) {
                throw new AssertionError(
                        "getSave of " + save + " answered " + response.getStatus() + ": " + body);
            }
            final JsonNode state = JSON.readTree(body);
            final String now = state.path("state").asString();
            if (now.equals("SAVED") || now.equals("HELD")) {
                return state;
            }
            if (System.nanoTime() - until > 0) {
                throw new AssertionError("Save " + save + " did not end: " + body);
            }
            Thread.sleep(10);
        }
    }

    /**
     * Reads the save a 202 answer of saveMoves or moveIssues names and waits for its end.
     *
     * @param mvc serves getSave
     * @param project the project's name
     * @param answer the 202 answer's body
     * @return the state it ended in
     */
    static JsonNode endedOf(final MockMvc mvc, final String project, final String answer)
            throws Exception {
        final JsonNode save = JSON.readTree(answer).path("save");
        if (!save.isString()) {
            throw new AssertionError("The answer names no save: " + answer);
        }
        return ended(mvc, project, save.asString());
    }
}
