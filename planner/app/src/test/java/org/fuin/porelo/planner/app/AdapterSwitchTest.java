package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.adapter.AdapterDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the planner's switch means for the adapter it starts. */
class AdapterSwitchTest {

    /** A process with the switch in its own environment, as the planner has it. */
    public static final class Starting {

        private Starting() {}

        /**
         * Starts the adapter, which notes its switch and ends.
         *
         * @param arguments the folder it lies in
         */
        public static void main(final String[] arguments) {
            final Path home = Path.of(arguments[0]);
            try {
                new InstalledIssueTrackers(
                                "noting",
                                new AdapterDirectory(List.of(home)),
                                home.resolve("a.sock"),
                                LimitFactors.DEFAULT,
                                ClientSpans.adapter())
                        .close();
            } catch (final BuildReaderException ended) {
                // It serves nothing.
            }
        }
    }

    @Test
    void anAdapterOfAPlannerSwitchedOffIsSwitchedOff(@TempDir final Path directory)
            throws IOException, InterruptedException {
        // Harm: a person switches the planner's telemetry off, and its adapter goes on sending.
        assertThat(
                        noted(
                                directory,
                                Map.of(
                                        TelemetrySwitch.DISABLED,
                                        "true",
                                        TelemetrySwitch.ENDPOINT,
                                        "http://127.0.0.1:9")))
                .isEqualTo("true \n");
    }

    @Test
    void anAdapterSendsToTheCollectorThePlannerIsGiven(@TempDir final Path directory)
            throws IOException, InterruptedException {
        // Harm: the adapter is started switched off, and its spans are missing in every trace.
        assertThat(noted(directory, Map.of(TelemetrySwitch.ENDPOINT, "http://127.0.0.1:9")))
                .isEqualTo(" http://127.0.0.1:9\n");
    }

    @Test
    void anAdapterNeverGetsACollectorsAddressThatHoldsAKey(@TempDir final Path directory)
            throws IOException, InterruptedException {
        // Harm: a password in the address reaches every adapter's environment.
        assertThat(
                        noted(
                                directory,
                                Map.of(TelemetrySwitch.ENDPOINT, "http://user:MARK@127.0.0.1:9")))
                .isEqualTo("true \n");
    }

    /** What an adapter notes of its two variables, started by a process with the ones given. */
    private static String noted(final Path directory, final Map<String, String> settings)
            throws IOException, InterruptedException {
        final Path noted = directory.resolve("noted");
        final Path executable =
                Files.createDirectory(directory.resolve("noting"))
                        .resolve(AdapterDirectory.EXECUTABLE);
        Files.writeString(
                executable,
                "#!/bin/sh\necho \"$OTEL_SDK_DISABLED $OTEL_EXPORTER_OTLP_ENDPOINT\" > '"
                        + noted
                        + "'\n");
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        final ProcessBuilder planner =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                Starting.class.getName(),
                                directory.toString())
                        .inheritIO();
        planner.environment().remove(TelemetrySwitch.DISABLED);
        planner.environment().remove(TelemetrySwitch.ENDPOINT);
        planner.environment().putAll(settings);
        final Process started = planner.start();
        try {
            assertThat(started.waitFor(60, TimeUnit.SECONDS)).as("it ended").isTrue();
        } finally {
            started.destroyForcibly();
        }
        return Files.readString(noted);
    }
}
