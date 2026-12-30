package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A planner started as the system's service: with no limits line on its command line, and beside
 * another planner of the account.
 */
class PlannerServiceStartTest {

    private static final String SLOW = "services=2.0,machines=1.0,polling=2.5,retries=1.0";

    private KeptLimits kept() {
        return new KeptLimits(PrivateFiles.ofSystem(), state(), "");
    }

    private Map<String, String> state() {
        return Map.of("XDG_STATE_HOME", runtime.resolve("state").toString());
    }

    private Path runtime;

    @BeforeEach
    void ownDirectory() throws IOException {
        runtime = RuntimeDirectories.create();
    }

    @AfterEach
    void delete() throws IOException {
        RuntimeDirectories.delete(runtime);
    }

    @Test
    void aStartWithoutTheOptionTakesTheLinePorelodLastGave() throws IOException {
        // Harm: a service that runs every limit at 1.0 though the person slowed Porelo's down, or
        // that does not start at all because porelod is not up.
        final PrivateFiles files = PrivateFiles.ofSystem();
        final PlannerApplication.Launch plain = PlannerApplication.Launch.of();

        final LimitFactors before = PlannerApplication.limits(plain, files, state(), "");
        assertThat(before).as("nothing kept yet").isEqualTo(LimitFactors.DEFAULT);
        assertThat(PlannerApplication.limitsFrom(plain, before)).isEqualTo("the defaults");

        kept().take(SLOW);

        final LimitFactors after = PlannerApplication.limits(plain, files, state(), "");
        assertThat(after).as("the kept line").isEqualTo(LimitFactors.parse(SLOW));
        assertThat(PlannerApplication.limitsFrom(plain, after))
                .isEqualTo("the line porelod last gave");
        assertThat(
                        PlannerApplication.limits(
                                PlannerApplication.Launch.of("--limits", "services=3.0"),
                                files,
                                state(),
                                ""))
                .as("the command line's line wins")
                .isEqualTo(LimitFactors.parse("services=3.0"));
        assertThat(
                        PlannerApplication.limits(
                                PlannerApplication.Launch.of("--mock"), files, state(), ""))
                .as("the mock mode takes none")
                .isEqualTo(LimitFactors.DEFAULT);
        try (var held = Files.list(runtime.resolve("state/porelo-planner"))) {
            assertThat(held.map(Path::getFileName).map(Path::toString))
                    .as("no file left beside the line")
                    .containsExactly("limits");
        }
    }

    @Test
    void aStateDirectoryGivenTakesThePlaceOfTheAccounts() throws IOException {
        // Harm: a planner of a test writes the line of the person's own.
        final Path given = runtime.resolve("given");
        new KeptLimits(PrivateFiles.ofSystem(), state(), given.toString()).take(SLOW);

        assertThat(given.resolve("porelo-planner/limits")).as("in the given one").exists();
        assertThat(runtime.resolve("state")).as("the account's own").doesNotExist();
    }

    @Test
    void aKeptLineThatIsNoneOrAnothersIsNotTakenAndABadOneOfPorelodKeepsTheLast()
            throws IOException {
        // Harm: a start that fails, or runs at factors nobody set, over a damaged or foreign file.
        kept().take(SLOW);
        kept().take("not a line");
        assertThat(kept().read()).as("the last good line").isEqualTo(LimitFactors.parse(SLOW));

        final Path file = runtime.resolve("state/porelo-planner/limits");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"));
        assertThat(kept().read()).as("a file others may write").isNull();
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Files.writeString(file, "x\n", UTF_8);
        assertThat(kept().read()).as("a file that holds no line").isNull();
        kept().take(SLOW);
        assertThat(kept().read()).as("mended by the next").isEqualTo(LimitFactors.parse(SLOW));
    }

    @Test
    void aSecondStartBesideARunningPlannerIsToldApartForItsOwnExitCode() throws IOException {
        // Harm: a second start that ends like any failed start, so the unit starts it again and
        // again while the first planner runs.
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
                        "RestartPreventExitStatus=64 75 78",
                        "SuccessExitStatus=143");
        assertThat(PlannerApplication.REFUSED_LINE).isEqualTo(64);
        assertThat(PlannerApplication.ALREADY_RUNS).isEqualTo(75);
        assertThat(PlannerApplication.UNSAFE_FOLDER).isEqualTo(78);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aStartRefusedForAFolderIsToldApartWithTheFoldersNameAndWithoutSpringsReport(
            final CapturedOutput output) throws IOException {
        // Harm: a planner that ends for one folder's mode, restarted again and again, and a window
        // that only says the last run failed.
        final Path state = Files.createDirectory(runtime.resolve("open"));
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThatThrownBy(
                        () ->
                                PlannerApplication.run(
                                                LimitFactors.DEFAULT,
                                                "--server.port=0",
                                                "--planner.runtime-directory=" + runtime,
                                                "--planner.log.base=" + state,
                                                "--planner.state.base=" + state)
                                        .close())
                .satisfies(
                        failed ->
                                assertThat(PlannerApplication.unsafeFolder(failed))
                                        .as("the refusal found in what Spring threw")
                                        .isNotNull()
                                        .hasMessageStartingWith(state.toString())
                                        .hasMessageEndingWith("chmod go-w " + state));
        assertThat(output.toString()).doesNotContain("Application run failed");
        assertThat(PlannerApplication.unsafeFolder(new IllegalStateException("another failure")))
                .as("any other failed start")
                .isNull();
    }

    private static ConfigurableApplicationContext start(final Path runtime) {
        return PlannerApplication.run(
                LimitFactors.DEFAULT,
                "--mock",
                "--server.port=0",
                "--planner.runtime-directory=" + runtime,
                "--planner.log.base=" + runtime);
    }
}
