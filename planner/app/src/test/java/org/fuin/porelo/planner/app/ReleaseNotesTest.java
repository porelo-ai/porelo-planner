package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.store.FinishedStory;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** The command that prints a release's notes from the store's list of finished stories. */
class ReleaseNotesTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(final Projects.Opener opener, final String... args) {
        final List<String> line = new ArrayList<>(List.of("release-notes"));
        line.addAll(List.of(args));
        return WorkCommands.run(
                line,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                LimitFactors.DEFAULT,
                opener);
    }

    /** A store that answers only the release list, as the command reads nothing else. */
    private static PlanningStore store(
            final java.util.function.Function<LocalDate, List<FinishedStory>> list) {
        return (PlanningStore)
                java.lang.reflect.Proxy.newProxyInstance(
                        PlanningStore.class.getClassLoader(),
                        new Class<?>[] {PlanningStore.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("finishedStories")) {
                                return list.apply((LocalDate) args[0]);
                            }
                            throw new AssertionError(method.getName());
                        });
    }

    private static Projects.Opener storeAnswering(final List<FinishedStory> stories) {
        return (project, repository, branch) ->
                store(after -> after.equals(LocalDate.of(2026, 1, 2)) ? stories : List.of());
    }

    @Test
    void printsOneMarkdownLinePerStoryWithItsLink() {
        // Harm: release notes missing a story or its link, so a user cannot follow it.
        final int code =
                run(
                        storeAnswering(
                                List.of(
                                        new FinishedStory(
                                                "porelo-planner#1",
                                                "First",
                                                URI.create("https://example.org/1"),
                                                Instant.parse("2026-01-03T00:00:00Z")),
                                        new FinishedStory(
                                                "porelo-planner#2",
                                                "Second",
                                                null,
                                                Instant.parse("2026-01-04T00:00:00Z")))),
                        "--after",
                        "2026-01-02",
                        "--project",
                        "p",
                        "--repository",
                        "https://example.org/o/p.git");

        assertThat(code).as("exit code").isZero();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .as("the notes")
                .isEqualTo(
                        "- First ([porelo-planner#1](https://example.org/1))\n"
                                + "- Second (porelo-planner#2)\n");
        assertThat(err.toString(StandardCharsets.UTF_8)).as("no fault").isEmpty();
    }

    @Test
    void aStoreWithoutCloseTimesFailsNonzeroAndSaysWhy() {
        // Harm: an empty release for a store that merely cannot tell.
        final int code =
                run(
                        (project, repository, branch) ->
                                store(
                                        after -> {
                                            throw new UnsupportedOperationException(
                                                    "no close times");
                                        }),
                        "--after",
                        "2026-01-02",
                        "--project",
                        "p",
                        "--repository",
                        "https://example.org/o/p.git");

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).as("no notes").isEmpty();
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the reason")
                .contains("no close times");
    }

    @Test
    void anInvalidDayOrMissingArgumentFailsNonzero() {
        // Harm: a CI step with a typo printing empty notes and succeeding.
        assertThat(
                        run(
                                storeAnswering(List.of()),
                                "--after",
                                "2026-13-40",
                                "--project",
                                "p",
                                "--repository",
                                "https://example.org/o/p.git"))
                .as("bad day")
                .isEqualTo(2);
        assertThat(run(storeAnswering(List.of()), "--after", "2026-01-02"))
                .as("missing project")
                .isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).as("said why").contains("yyyy-mm-dd");
    }

    @Test
    void anOpenFailureFailsNonzeroAndSaysWhy() {
        // Harm: an unreachable store looking like an empty release.
        final int code =
                run(
                        (project, repository, branch) -> {
                            throw new IllegalStateException("store unreachable");
                        },
                        "--after",
                        "2026-01-02",
                        "--project",
                        "p",
                        "--repository",
                        "https://example.org/o/p.git");

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the reason")
                .contains("IllegalStateException");
    }

    @Test
    void aRepeatedOptionIsRefusedAndNamed() {
        // Harm: the second day silently winning, so a release covers another range than the first.
        final int code =
                run(
                        storeAnswering(List.of()),
                        "--after",
                        "2026-01-02",
                        "--after",
                        "2026-01-03",
                        "--project",
                        "p",
                        "--repository",
                        "https://example.org/o/p.git");

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8)).as("the option").contains("--after");
    }

    @Test
    void anUnexpectedFailureSaysItsKindAndNotItsMessage() {
        // Harm: a message quoting a secret or a repository's text reaching a CI log.
        final int code =
                run(
                        (project, repository, branch) -> {
                            throw new IllegalStateException("ghp_secret_in_message");
                        },
                        "--after",
                        "2026-01-02",
                        "--project",
                        "p",
                        "--repository",
                        "https://example.org/o/p.git");

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the kind only")
                .contains("IllegalStateException")
                .doesNotContain("ghp_secret_in_message");
    }

    @Test
    void aTitleIsPrintedAsTextNotAsMarkdown() {
        // Harm: a title that turns into a link, a tag, a heading or a nested list in the notes.
        assertThat(ReleaseNotes.escaped("1. Fix *the* [x](y) <b>#!_`\\"))
                .as("every mark is escaped")
                .isEqualTo("1\\. Fix \\*the\\* \\[x\\]\\(y\\) \\<b\\>\\#\\!\\_\\`\\\\");
        assertThat(ReleaseNotes.escaped("two\nlines")).as("one line").isEqualTo("two lines");
    }

    @Test
    void theCommandReadsInACacheOfItsOwnAndTheCacheOfThePlannerIsUntouched()
            throws java.io.IOException {
        // Harm: the command clearing the clones of a planner serving the same project.
        final java.nio.file.Path planner = java.nio.file.Files.createTempDirectory("planner-cache");
        final java.nio.file.Path kept =
                planner.resolve("porelo-planner").resolve("p").resolve("clone");
        java.nio.file.Files.createDirectories(kept);
        final java.nio.file.Path mark = java.nio.file.Files.writeString(kept.resolve("HEAD"), "x");
        final java.util.Map<String, String> environment = new java.util.HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put("HOME", planner.toString());
        environment.put("XDG_CACHE_HOME", planner.toString());
        final int code =
                ReleaseNotes.runReal(
                        List.of(
                                "--after",
                                "2026-01-02",
                                "--project",
                                "p",
                                "--repository",
                                "https://127.0.0.1:1/o/p.git"),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        environment);

        assertThat(code).as("an unreachable central").isEqualTo(2);
        assertThat(mark).as("the planner's clone").exists();
        try (var left = java.nio.file.Files.list(planner)) {
            assertThat(left.map(f -> f.getFileName().toString()).toList())
                    .as("the command's own folder is removed")
                    .containsExactly("porelo-planner");
        }
    }

    @Test
    void aSetGhTokenIsTheOnlyLoginAndPoreloIsNotAskedWhenItIsRefused() throws java.io.IOException {
        // Harm: a token the forge refuses silently replaced by another login.
        final java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("token");
        final java.nio.file.Path porelo = dir.resolve("porelo");
        java.nio.file.Files.writeString(
                porelo, "#!/bin/sh\ntouch '" + dir.resolve("asked") + "'\nexit 1\n");
        java.nio.file.Files.setPosixFilePermissions(
                porelo, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        final java.util.Map<String, String> environment = new java.util.HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put("HOME", dir.toString());
        environment.put("XDG_CACHE_HOME", dir.toString());
        environment.put("PORELO_EXECUTABLE", porelo.toString());
        environment.put("GH_TOKEN", "ghp_secret_value");
        final int code =
                ReleaseNotes.runReal(
                        List.of(
                                "--after",
                                "2026-01-02",
                                "--project",
                                "p",
                                "--repository",
                                "https://example.org/o/p.git"),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        environment);

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the refusal is said and holds no token")
                .contains("could not be read")
                .doesNotContain("ghp_secret_value");
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void anEmptyGhTokenIsRefusedAndPoreloIsNotAsked() throws java.io.IOException {
        // Harm: an empty GH_TOKEN silently replaced by Porelo's lent login.
        final java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("empty-token");
        final java.nio.file.Path porelo = dir.resolve("porelo");
        java.nio.file.Files.writeString(
                porelo, "#!/bin/sh\ntouch '" + dir.resolve("asked") + "'\nexit 1\n");
        java.nio.file.Files.setPosixFilePermissions(
                porelo, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        final java.util.Map<String, String> environment = new java.util.HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        environment.put("HOME", dir.toString());
        environment.put("XDG_CACHE_HOME", dir.toString());
        environment.put("PORELO_EXECUTABLE", porelo.toString());
        environment.put("GH_TOKEN", "");
        final int code =
                ReleaseNotes.runReal(
                        List.of(
                                "--after",
                                "2026-01-02",
                                "--project",
                                "p",
                                "--repository",
                                "https://example.org/o/p.git"),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        environment);

        assertThat(code).as("exit code").isEqualTo(2);
        assertThat(err.toString(StandardCharsets.UTF_8))
                .as("the variable is named")
                .contains("GH_TOKEN");
        assertThat(dir.resolve("asked")).as("Porelo was asked").doesNotExist();
    }

    @Test
    void theOwnCacheFolderIsRemovedEvenWithReadOnlyFilesAndFoldersInIt()
            throws java.io.IOException {
        // Harm: Git's read-only objects stopping the removal and leaving clones behind.
        final java.nio.file.Path folder = java.nio.file.Files.createTempDirectory("own-cache");
        final java.nio.file.Path objects =
                java.nio.file.Files.createDirectories(folder.resolve("a/objects"));
        final java.nio.file.Path pack =
                java.nio.file.Files.writeString(objects.resolve("pack"), "x");
        final java.nio.file.Path other = java.nio.file.Files.writeString(folder.resolve("b"), "y");
        pack.toFile().setWritable(false);
        objects.toFile().setWritable(false);
        other.toFile().setWritable(false);

        ReleaseNotes.remove(folder, new PrintStream(err, true, StandardCharsets.UTF_8));

        assertThat(folder).as("the folder").doesNotExist();
        assertThat(err.toString(StandardCharsets.UTF_8)).as("no complaint").isEmpty();
    }
}
