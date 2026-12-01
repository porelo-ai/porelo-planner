package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A planner started as the system's service: with no limits line on its command line, and beside
 * another planner of the account.
 */
@Tag("linux")
class PlannerServiceStartTest {

    @TempDir Path folder;

    @Test
    void withoutTheOptionTheLinePoreloPrintsIsTaken() throws IOException {
        // Harm: a service that runs every limit at 1.0 though the person slowed Porelo's down.
        final Path porelo = porelo("printf 'services=2.0,machines=1.0,polling=2.5,retries=1.0\\n'");

        assertThat(PoreloLimits.asked(porelo.toString(), Duration.ofSeconds(5)))
                .as("the factors of Porelo's line")
                .isEqualTo(LimitFactors.parse("services=2.0,machines=1.0,polling=2.5,retries=1.0"));
    }

    @Test
    void aPoreloThatFailsOrPrintsNoLineIsRefusedAsTheLimitsLine() throws IOException {
        // Harm: a service that starts at factors nobody set because Porelo could not answer.
        for (final String body :
                new String[] {
                    "echo 'porelo limits: polling: not a number' >&2; exit 78",
                    "exit 0",
                    "printf 'services=1.0,machines=1.0,polling=1.0,retries=1.0'",
                    "printf 'services=1.0,machines=1.0,polling=1.0,retries=1.0\\nmore\\n'",
                    "printf 'not a line\\n'"
                }) {
            final Path porelo = porelo(body);
            assertThatThrownBy(() -> PoreloLimits.asked(porelo.toString(), Duration.ofSeconds(5)))
                    .as("Porelo answering: %s", body)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("--limits: ");
        }
    }

    @Test
    void aPoreloThatHangsIsRefusedWithinTheWait() throws IOException {
        final Path porelo = porelo("exec sleep 30");
        final long start = System.nanoTime();

        assertThatThrownBy(() -> PoreloLimits.asked(porelo.toString(), Duration.ofMillis(500)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("did not print the limits line");
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("how long the planner waited")
                .isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void theStartSaysWhereItsLimitsCameFrom() throws IOException {
        // Harm: a service's journal that cannot tell whether the person's limits were taken.
        // Porelo's executable is taken only from a folder no other account may change, as the
        // check demands; a shared temporary folder is one others may write.
        final Path bin =
                Files.createTempDirectory(Path.of("target").toAbsolutePath(), "limits-from-");
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwx------"));
        final Path script =
                Files.move(
                        porelo("printf 'services=1.0,machines=1.0,polling=1.0,retries=1.0\\n'"),
                        bin.resolve("porelo"));
        final Map<String, String> named = Map.of("PORELO_EXECUTABLE", script.toString());
        final PlannerApplication.Launch plain = PlannerApplication.Launch.of();
        final PlannerApplication.Launch given =
                PlannerApplication.Launch.of("--limits", "services=2.0");

        assertThat(PlannerApplication.limitsFrom(plain, PlannerApplication.limits(plain, named)))
                .as("Porelo's line, even when it names the defaults")
                .isEqualTo("'porelo limits --line'");
        assertThat(PlannerApplication.limitsFrom(plain, PlannerApplication.limits(plain, Map.of())))
                .isEqualTo("the defaults");
        assertThat(PlannerApplication.limitsFrom(given, PlannerApplication.limits(given, named)))
                .isEqualTo("the command line");
    }

    @Test
    void theOptionOrTheMockModeIsNeverAskedOfPoreloAndNoPoreloMeansTheDefaults() {
        // A Porelo named that does not exist would refuse the start if it were asked.
        final Map<String, String> missing =
                Map.of("PORELO_EXECUTABLE", folder.resolve("no-porelo").toString());

        assertThat(
                        PlannerApplication.limits(
                                PlannerApplication.Launch.of("--limits", "services=2.0"), missing))
                .as("the command line's line wins")
                .isEqualTo(LimitFactors.parse("services=2.0"));
        assertThat(PlannerApplication.limits(PlannerApplication.Launch.of("--mock"), missing))
                .as("the mock mode reaches no Porelo")
                .isEqualTo(LimitFactors.DEFAULT);
        assertThat(PlannerApplication.limits(PlannerApplication.Launch.of(), Map.of()))
                .as("no Porelo named: every limit at its default")
                .isEqualTo(LimitFactors.DEFAULT);
        assertThatThrownBy(() -> PlannerApplication.limits(PlannerApplication.Launch.of(), missing))
                .as("a Porelo named that cannot be asked")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("--limits: ");
    }

    @Test
    void aSecondStartBesideARunningPlannerIsToldApartForItsOwnExitCode() throws IOException {
        // Harm: a second start that ends like any failed start, so the unit starts it again and
        // again while the first planner runs.
        final Path runtime = RuntimeDirectories.create();
        try (ConfigurableApplicationContext first = start(runtime)) {
            assertThat(first.isRunning()).isTrue();
            assertThatThrownBy(() -> start(runtime).close())
                    .as("a second start in the same runtime directory")
                    .satisfies(
                            failed ->
                                    assertThat(PlannerApplication.alreadyRuns(failed))
                                            .as("the refusal found in what Spring threw")
                                            .isNotNull()
                                            .hasMessageContaining("already runs"));
        } finally {
            RuntimeDirectories.delete(runtime);
        }
        assertThat(PlannerApplication.alreadyRuns(new IllegalStateException("another failure")))
                .as("any other failed start")
                .isNull();
        assertThat(PlannerApplication.ALREADY_RUNS)
                .as("the unit's RestartPreventExitStatus")
                .isEqualTo(75);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSecondStartWritesNoneOfSpringsLines(final CapturedOutput output) throws IOException {
        // Harm: a person who starts the planner by hand while the service runs reads a page of
        // Spring's failure and a stack trace, instead of the one line saying a planner runs.
        final Path runtime = RuntimeDirectories.create();
        try (ConfigurableApplicationContext first = start(runtime)) {
            final int before = output.length();
            assertThatThrownBy(() -> start(runtime).close())
                    .satisfies(
                            failed ->
                                    assertThat(PlannerApplication.alreadyRuns(failed)).isNotNull());
            final String second = output.toString().substring(before);
            assertThat(second)
                    .as("what the second start wrote")
                    .doesNotContain("Application run failed")
                    .doesNotContain("cancelling refresh attempt")
                    .doesNotContain("Starting PlannerApplication")
                    .doesNotContain("\tat ");
        } finally {
            RuntimeDirectories.delete(runtime);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"--end-with-input", "--end-with-input=true"})
    void theRemovedEndWithInputOptionIsRefusedInEveryForm(final String option) {
        // Harm: a window still handing the option on, whose planner starts as a Spring property
        // and then outlives what the window expects of it.
        final java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        final java.io.PrintStream err = new java.io.PrintStream(said, true, UTF_8);

        assertThat(
                        PlannerApplication.work(
                                new String[] {option},
                                new java.io.PrintStream(java.io.OutputStream.nullOutputStream()),
                                err))
                .as("the start refused as a bad command line")
                .hasValue(PlannerApplication.REFUSED_LINE);
        assertThat(said.toString(UTF_8)).contains("--end-with-input: unknown option");
    }

    @Test
    void theUserUnitNeitherRestartsNorFailsOnAnEndThatAsksForIt() throws IOException {
        // Harm: a unit left failed after every stop or sign-out, or restarted in a loop on a
        // refusal no restart heals.
        final String unit = Files.readString(Path.of("src/systemd/porelo-planner.service"), UTF_8);

        assertThat(unit.lines())
                .as("the unit's exit codes")
                .contains(
                        "Restart=on-failure",
                        "RestartPreventExitStatus=64 75",
                        "SuccessExitStatus=143");
        assertThat(PlannerApplication.REFUSED_LINE).isEqualTo(64);
        assertThat(PlannerApplication.ALREADY_RUNS).isEqualTo(75);
    }

    private static ConfigurableApplicationContext start(final Path runtime) {
        return PlannerApplication.run(
                LimitFactors.DEFAULT,
                "--mock",
                "--server.port=0",
                "--planner.runtime-directory=" + runtime,
                "--planner.log.base=" + runtime);
    }

    private Path porelo(final String body) throws IOException {
        final Path script = Files.createTempFile(folder, "porelo", ".sh");
        Files.writeString(
                script,
                "#!/bin/sh\n[ \"$1 $2\" = 'limits --line' ] || exit 64\n" + body + "\n",
                UTF_8);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }
}
