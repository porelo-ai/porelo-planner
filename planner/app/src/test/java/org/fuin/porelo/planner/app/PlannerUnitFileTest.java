package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.fuin.porelo.planner.core.RestartWatch;
import org.junit.jupiter.api.Test;

/** That the unit starts the planner anew on the exit code the planner ends itself with. */
class PlannerUnitFileTest {

    private static List<String> codes(final String key) throws IOException {
        final Path unit =
                Path.of(System.getProperty("basedir", "."), "src/systemd/porelo-planner.service");
        return Files.readAllLines(unit).stream()
                .filter(line -> line.startsWith(key + "="))
                .flatMap(line -> Arrays.stream(line.substring(key.length() + 1).trim().split(" +")))
                .toList();
    }

    // Harm: the exit code changes in one place only, so the planner ends for an update and nothing
    // starts it again, or a refusal or a stop starts it in a loop.
    @Test
    void theUnitRestartsOnTheExitCodeTheWatchEndsWithAndOnNoCodeThatMeansStopOrRefusal()
            throws IOException {
        final String code = String.valueOf(RestartWatch.EXIT_CODE);

        assertThat(codes("Restart")).as("restarts after a failure").containsExactly("on-failure");
        assertThat(codes("RestartForceExitStatus"))
                .as("forced to restart on the watch's code")
                .contains(code);
        assertThat(codes("RestartPreventExitStatus"))
                .as("the watch's code is no refusal")
                .doesNotContain(code);
        assertThat(codes("SuccessExitStatus"))
                .as("the watch's code is no clean end")
                .doesNotContain(code);
    }
}
