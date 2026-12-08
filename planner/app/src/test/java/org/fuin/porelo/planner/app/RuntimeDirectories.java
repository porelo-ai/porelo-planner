package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runtime directories of the tests' own, as the system makes them, and reading what is in them. */
final class RuntimeDirectories {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private RuntimeDirectories() {}

    /** A new directory apart from the account's real one and a running planner, {@code 0700}. */
    static Path create() throws IOException {
        return Files.createTempDirectory(
                "porelo-planner-runtime",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /** What points a planner at a test's directory for its sockets, log and work record. */
    static Map<String, String> environment(final Path runtime) {
        return Map.of("XDG_RUNTIME_DIR", runtime.toString(), "XDG_STATE_HOME", runtime.toString());
    }

    /** The system's own variables a planner started with an empty environment needs. */
    static Map<String, String> system() {
        return Map.of("PATH", "/usr/bin:/bin");
    }

    /**
     * The sockets of the planner a test started, once they are bound.
     *
     * @param runtime The runtime directory it was started with.
     * @return Its sockets.
     */
    static Address read(final Path runtime) throws Exception {
        final org.fuin.porelo.planner.client.PlannerSockets sockets = Sockets.of(runtime);
        return new Address(sockets.planner(), sockets.tasks());
    }

    /**
     * Where the planner a test started keeps its log, as its health answer says.
     *
     * @param runtime The runtime directory it was started with.
     * @return The log's path, or {@code null} where it keeps none.
     */
    static @Nullable String log(final Path runtime) throws Exception {
        final JsonNode log = health(runtime).path("log");
        return log.isString() ? log.asString() : null;
    }

    /**
     * The planner's health answer.
     *
     * @param runtime The runtime directory it was started with.
     * @return The answer's JSON.
     */
    static JsonNode health(final Path runtime) throws Exception {
        return JSON.readTree(
                PersonCalls.call(read(runtime), "GET", "/health", null, null).send().body());
    }

    /** Deletes a test's runtime directory and everything in it. */
    static void delete(final Path runtime) throws IOException {
        try (var paths = Files.walk(runtime)) {
            for (final Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** The planner's two sockets. */
    record Address(Path planner, Path tasks) {}
}
