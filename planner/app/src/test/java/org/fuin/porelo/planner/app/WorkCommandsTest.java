package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.git.GitHttpsServer;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The work tools as the executable runs them, after its limits line. */
class WorkCommandsTest {

    private static final FileAttribute<?> OWN =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /** Guards against accepting a removed work format command or falling through to Spring. */
    @ParameterizedTest
    @ValueSource(strings = {"issues", "stories", "stage"})
    void markdownWorkCommandsAreUnknown(final String command) {
        final int code = run(List.of(command), LimitFactors.DEFAULT, Map.of());

        assertThat(WorkCommands.named(command)).as("an old script exits before Spring").isTrue();
        assertThat(code).as("an unknown command gives no answer").isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).as("no board or server output").isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the unknown command is identified")
                .contains("unknown command", command);
    }

    @Test
    void theShippedReleaseNotesLeaveTheClonesOfAServingPlannerInPlace(@TempDir final Path planner)
            throws IOException {
        // Harm: the release notes clearing the clones of a planner serving the same project.
        // Owner-only, whatever the umask, as the planner keeps its cache: a folder another account
        // may write is refused before anything in it is touched.
        final Path kept =
                Files.createDirectory(
                        Files.createDirectory(
                                        Files.createDirectory(
                                                        planner.resolve("porelo-planner"), OWN)
                                                .resolve("p"),
                                        OWN)
                                .resolve("clone"),
                        OWN);
        final Path mark = Files.writeString(kept.resolve("HEAD"), "x");
        final Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put("HOME", planner.toString());
        environment.put("XDG_CACHE_HOME", planner.toString());

        final int code =
                run(releaseNotes("https://127.0.0.1:1/o/p.git"), LimitFactors.DEFAULT, environment);

        assertThat(code).as("an unreachable central").isEqualTo(2);
        assertThat(mark).as("the planner's clone").exists();
        try (var left = Files.list(planner)) {
            assertThat(left.map(f -> f.getFileName().toString()).toList())
                    .as("the command's own folder is removed")
                    .containsExactly("porelo-planner");
        }
    }

    @Test
    void theLimitsLineBeforeTheReleaseNotesReachesPorelosLogin() throws Exception {
        // Harm: a limits line the person gave the release notes accepted and then ignored, so
        // Porelo's login and every wait of the read keep their defaults. The helper's line shows
        // the factors reached the store's opening; how the store spreads them over its waits is
        // the server's own, tested with it.
        final LimitFactors slow = LimitFactors.parse("retries=0.5,services=2.0");
        // The stand-in lies in a directory only this account may change, as Porelo's check
        // demands; a shared temporary directory is one others may write.
        final Path dir =
                Files.createTempDirectory(Path.of("target").toAbsolutePath(), "limits-", OWN);
        final Path asked = dir.resolve("asked");
        final Path porelo = dir.resolve("porelo");
        Files.writeString(porelo, "#!/bin/sh\nprintf '%s\\n' \"$@\" > '" + asked + "'\nexit 1\n");
        Files.setPosixFilePermissions(porelo, PosixFilePermissions.fromString("rwx------"));
        try (GitHttpsServer server =
                GitHttpsServer.start(
                        Files.createDirectory(dir.resolve("served")), dir, "person:secret")) {
            final Path config = dir.resolve("gitconfig");
            Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
            final Map<String, String> environment = new HashMap<>();
            environment.put("PATH", "/usr/bin:/bin");
            environment.put("HOME", dir.toString());
            environment.put("GIT_CONFIG_NOSYSTEM", "1");
            environment.put("GIT_CONFIG_GLOBAL", config.toString());
            environment.put("XDG_CACHE_HOME", dir.toString());
            environment.put("PORELO_EXECUTABLE", porelo.toString());

            final int code = run(releaseNotes(server.url("p.git")), slow, environment);

            assertThat(code).as("Porelo gives no login").isEqualTo(2);
        }
        assertThat(asked).as("Porelo was asked for the login").exists();
        assertThat(Files.readAllLines(asked))
                .as("Porelo's helper is called with the command's own factors")
                .startsWith(LimitFactors.OPTION, slow.line());
    }

    private static List<String> releaseNotes(final String repository) {
        return List.of(
                "release-notes",
                "--after",
                "2026-01-02",
                "--project",
                "p",
                "--repository",
                repository);
    }

    private int run(
            final List<String> args,
            final LimitFactors limits,
            final Map<String, String> environment) {
        return WorkCommands.run(
                args,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                limits,
                environment);
    }
}
