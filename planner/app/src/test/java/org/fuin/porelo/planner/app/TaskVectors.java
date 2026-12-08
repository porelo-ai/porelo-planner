package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The task request vector a real task certificate signed, as the tests read it. */
final class TaskVectors {

    private TaskVectors() {}

    /**
     * The vector.
     *
     * @return Its tree.
     * @throws IOException when it cannot be read
     */
    static JsonNode vector() throws IOException {
        try (InputStream in = TaskVectors.class.getResourceAsStream("/task-request/vector.json")) {
            if (in == null) {
                throw new IOException("The task request vector is missing");
            }
            return JsonMapper.builder().build().readTree(in);
        }
    }

    /**
     * The planner run the vector's form is bound to.
     *
     * @param hex The run's bytes in hex, the vector's {@code runHex} or another run's.
     * @return The run.
     */
    static PlannerRun run(final String hex) {
        return PlannerRun.of(java.util.HexFormat.of().parseHex(hex));
    }
}
