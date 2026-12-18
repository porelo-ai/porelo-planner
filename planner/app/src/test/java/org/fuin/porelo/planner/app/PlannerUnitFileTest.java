package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.fuin.porelo.planner.core.RestartWatch;
import org.junit.jupiter.api.Test;

/**
 * That the unit starts the planner anew on the exit code the planner ends itself with, and that
 * systemd, the planner and its web server agree on how long a stop may take.
 */
class PlannerUnitFileTest {

    private static final String UNIT = "src/systemd/porelo-planner.service";

    private static final String USER_MANAGER = "src/systemd/zz-porelo-planner.conf";

    private static List<String> codes(final String key) throws IOException {
        return values(UNIT, key);
    }

    private static List<String> values(final String file, final String key) throws IOException {
        return Files.readAllLines(Path.of(System.getProperty("basedir", "."), file)).stream()
                .filter(line -> line.startsWith(key + "="))
                .flatMap(line -> Arrays.stream(line.substring(key.length() + 1).trim().split(" +")))
                .toList();
    }

    @Test
    void theServiceAndTheUserManagerWaitLongerForAStopThanThePlannerDoesItself()
            throws IOException {
        // Harm: systemd kills the planner in the middle of the save it is writing, at a stop by the
        // unit's bound or at the machine's shutdown by the user manager's.
        for (final String file : List.of(UNIT, USER_MANAGER)) {
            assertThat(values(file, "TimeoutStopSec")).as(file).containsExactly("90");
        }
        assertThat(WorkRecord.DRAIN.plusSeconds(15))
                .as("the planner ends its own wait 15 s before systemd's")
                .isLessThanOrEqualTo(Duration.ofSeconds(90));
    }

    @Test
    void theUserManagersDropInIsReadAfterSystemdsOwn() {
        // Harm: drop-ins are read in the order of their names and the last one wins, so a name
        // before systemd's timeout.conf leaves the user manager at its 5 s.
        assertThat(Path.of(USER_MANAGER).getFileName().toString()).isGreaterThan("timeout.conf");
    }

    @Test
    void theWebServerWaitsForAnOpenRequestAsLongAsThePlannerWaitsForASave() throws IOException {
        // Harm: the web server interrupts the request that writes a save after its own 30 s, long
        // before the planner's and systemd's bounds.
        assertThat(
                        values(
                                "src/main/resources/application.properties",
                                "spring.lifecycle.timeout-per-shutdown-phase"))
                .containsExactly(WorkRecord.DRAIN.toSeconds() + "s");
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
