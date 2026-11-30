package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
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
     * The planner token the vector's form is bound to, as a planner run that holds it.
     *
     * @param text The token's text, the vector's {@code plannerToken} or another run's.
     * @return The token.
     * @throws ReflectiveOperationException when the token cannot be made
     */
    static AccessToken token(final String text) throws ReflectiveOperationException {
        // A real run's token is random; the vector pins one, so it is made as the run holds it.
        final Constructor<AccessToken> made =
                AccessToken.class.getDeclaredConstructor(byte[].class);
        made.setAccessible(true);
        return made.newInstance((Object) text.getBytes(StandardCharsets.US_ASCII));
    }
}
