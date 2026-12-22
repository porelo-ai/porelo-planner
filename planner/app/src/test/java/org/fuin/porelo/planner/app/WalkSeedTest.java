package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.store.git.GitHttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * The operator walk's seeding script {@code tool/walk-seed.sh}, run into a folder of its own and
 * read back by the planner's own code: each seeded project is served over HTTPS, its items
 * directory placed as the planner keeps it, and the planner must answer one story of three issues
 * whose work the rules give to the stub agent.
 */
@EnabledOnOs(OS.LINUX)
class WalkSeedTest {

    /** The planner's own folders: the planner refuses any below a folder a group can write. */
    @TempDir Path temp;

    private static final Path SCRIPT = Path.of("../../tool/walk-seed.sh").toAbsolutePath();

    private static final List<String> NAMES = List.of("walk-shared", "walk-host", "walk-local");

    private static final java.nio.file.attribute.FileAttribute<?> OWN =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));

    /** What a run of the script said and how it ended. */
    private record Ran(int code, String output) {}

    /** Runs the script with a clean environment; never inherits the machine's Git or display. */
    private static Ran seed(final Path home, final String... arguments) throws Exception {
        return seedWith(home, "", arguments);
    }

    /** Runs the script with the folders of {@code before} ahead of the system's on its PATH. */
    private static Ran seedWith(final Path home, final String before, final String... arguments)
            throws Exception {
        final List<String> line = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        line.addAll(List.of(arguments));
        final ProcessBuilder builder = new ProcessBuilder(line).redirectErrorStream(true);
        final Map<String, String> environment = builder.environment();
        environment.clear();
        environment.put("PATH", before + "/usr/bin:/bin");
        environment.put("HOME", home.toString());
        environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
        environment.put("GIT_CONFIG_NOSYSTEM", "1");
        final Process process = builder.start();
        final String output =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Ran(process.waitFor(), output);
    }

    private static void git(final Path where, final String... arguments) throws Exception {
        final List<String> line = new ArrayList<>(List.of("git"));
        line.addAll(List.of(arguments));
        final ProcessBuilder builder =
                new ProcessBuilder(line).directory(where.toFile()).redirectErrorStream(true);
        // Nothing of the machine's Git configuration, display or agents reaches it.
        builder.environment().keySet().retainAll(List.of("PATH", "HOME"));
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        final Process process = builder.start();
        final String out =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException("git " + String.join(" ", arguments) + ": " + out);
        }
    }

    /** A folder only this account can write, below the build's target folder. */
    private static Path folder() throws IOException {
        return Files.createTempDirectory(
                        Files.createDirectories(Path.of("target").toAbsolutePath()), "walk-seed-")
                .toAbsolutePath();
    }

    @Test
    void theThreeSeededProjectsReadAsOneStoryOfThreeIssuesGivenToTheStubAgent() throws Exception {
        // Harm: a walk starts on a project the planner refuses, or whose work no agent can take.
        final Path out = folder();
        final Path target = out.resolve("seed");
        final Ran ran = seed(out, target.toString());
        assertThat(ran.code()).as("the seed's exit code; it said %s", ran.output()).isZero();

        final Path served = Files.createDirectories(temp.resolve("served"));
        final Path data = Files.createDirectory(temp.resolve("data"), OWN);
        final Path itemsBase =
                Files.createDirectory(
                        Files.createDirectory(data.resolve("porelo-planner"), OWN).resolve("items"),
                        OWN);
        for (final String name : NAMES) {
            git(
                    temp,
                    "clone",
                    "--quiet",
                    "--bare",
                    target.resolve(name).toString(),
                    served.resolve(name + ".git").toString());
            final Path items = Files.createDirectory(itemsBase.resolve(name), OWN);
            try (var listed = Files.list(target.resolve("items").resolve(name))) {
                for (final Path file : listed.toList()) {
                    Files.copy(file, items.resolve(file.getFileName()));
                }
            }
        }
        try (GitHttpsServer server = GitHttpsServer.start(served, temp, null)) {
            final Path config = temp.resolve("gitconfig");
            Files.writeString(config, "[http]\n\tsslCAInfo = " + server.ca() + "\n");
            final Map<String, String> environment = new HashMap<>();
            environment.put("PATH", "/usr/bin:/bin");
            environment.put("HOME", Files.createDirectory(temp.resolve("home"), OWN).toString());
            environment.put("GIT_CONFIG_NOSYSTEM", "1");
            environment.put("GIT_CONFIG_GLOBAL", config.toString());
            environment.put(
                    "XDG_CACHE_HOME", Files.createDirectories(temp.resolve("cache")).toString());
            environment.put("XDG_DATA_HOME", data.toString());
            environment.put(
                    "XDG_STATE_HOME", Files.createDirectory(temp.resolve("state"), OWN).toString());
            final Projects projects =
                    TestProjects.fromGit(StoreConfiguration.gitProjects(environment));
            final ChangesRegistry changes =
                    new ChangesRegistry(
                            projects.tracker(),
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor());
            final MockMvc mvc =
                    MockMvcBuilders.standaloneSetup(
                                    new BoardController(projects.tracker(), changes),
                                    RunOperations.over(projects, changes))
                            .setMessageConverters(AnswerMvc.converters())
                            .setControllerAdvice(new Problems(projects.tracker()))
                            .build();
            for (final String name : NAMES) {
                GivenInTests.give(
                        projects, name, "{\"repository\": \"" + server.url(name + ".git") + "\"}");
                mvc.perform(get("/projects/" + name + "/workflow"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.tracker.kind").value("local"))
                        .andExpect(jsonPath("$.faults.length()").value(0));
                mvc.perform(get("/projects/" + name + "/work/rules"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.faults.length()").value(0))
                        .andExpect(jsonPath("$.rules.length()").value(3))
                        .andExpect(jsonPath("$.rules[0].state").value("Implementing"))
                        .andExpect(jsonPath("$.rules[0].from", contains("Backlog")))
                        .andExpect(jsonPath("$.rules[0].then").value("Reading"))
                        .andExpect(jsonPath("$.rules[0].blocked").doesNotExist())
                        .andExpect(jsonPath("$.rules[0].modes", contains("UNATTENDED", "AGENT")))
                        .andExpect(
                                jsonPath("$.rules[0].order").value("stub sleeps 300\nstub pushes"))
                        .andExpect(jsonPath("$.rules[1].state").value("Reading"))
                        .andExpect(
                                jsonPath(
                                        "$.rules[1].from",
                                        contains("Implementing", "Reworking", "Review")))
                        .andExpect(jsonPath("$.rules[1].then").doesNotExist())
                        .andExpect(jsonPath("$.rules[1].blocked").value("Reworking"))
                        .andExpect(jsonPath("$.rules[1].modes", contains("UNATTENDED")))
                        .andExpect(jsonPath("$.rules[1].order").value("stub sleeps 300"))
                        .andExpect(jsonPath("$.rules[2].state").value("Reworking"))
                        .andExpect(jsonPath("$.rules[2].from", contains("Reading")))
                        .andExpect(jsonPath("$.rules[2].then").value("Reading"))
                        .andExpect(jsonPath("$.rules[2].blocked").doesNotExist())
                        .andExpect(jsonPath("$.rules[2].modes", contains("UNATTENDED", "AGENT")))
                        .andExpect(
                                jsonPath("$.rules[2].order").value("stub sleeps 300\nstub pushes"))
                        .andExpect(jsonPath("$.rules[0].models.stub").value("stub-large"))
                        .andExpect(jsonPath("$.rules[1].models.stub").value("stub-large"))
                        .andExpect(jsonPath("$.rules[2].models.stub").value("stub-large"));
                // The role is no part of the API's view of a rule, so it is read from the file the
                // planner reads.
                assertThat(
                                Files.readAllLines(target.resolve(name).resolve("stories/work.yml"))
                                        .stream()
                                        .map(String::strip)
                                        .filter(line -> line.startsWith("role: "))
                                        .toList())
                        .as(
                                "the roles of the build, its reading and its rework, in the file's order")
                        .containsExactly("role: author", "role: reader", "role: author");
                final String story = name + "#1";
                mvc.perform(get("/projects/" + name + "/stories"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.stories.length()").value(1))
                        .andExpect(jsonPath("$.stories[0].id").value(story))
                        .andExpect(jsonPath("$.stories[0].issues.length()").value(3))
                        .andExpect(jsonPath("$.stories[0].issues[0].id").value(name + "#2"))
                        .andExpect(jsonPath("$.stories[0].issues[1].id").value(name + "#3"))
                        .andExpect(jsonPath("$.stories[0].issues[2].id").value(name + "#4"))
                        .andExpect(jsonPath("$.stories[0].issues[0].state").value("Backlog"))
                        .andExpect(jsonPath("$.stories[0].issues[1].state").value("Backlog"))
                        .andExpect(jsonPath("$.stories[0].issues[2].state").value("Backlog"));
                final String proposal =
                        mvc.perform(
                                        post("/projects/{p}/stories/{s}/proposal", name, story)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"to\":\"Implementing\"}"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.manual.length()").value(0))
                                .andExpect(jsonPath("$.held.length()").value(0))
                                .andExpect(jsonPath("$.repositories.length()").value(1))
                                .andExpect(jsonPath("$.repositories[0].repository").value(name))
                                .andExpect(jsonPath("$.repositories[0].issues.length()").value(3))
                                .andExpect(
                                        jsonPath("$.repositories[0].main.brief")
                                                .value("stub sleeps 300\nstub pushes"))
                                .andExpect(jsonPath("$.repositories[0].main.agent").value("stub"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString();
                assertThat(proposal)
                        .as("the three issues are named by the one task the stub takes")
                        .contains(name + "#2", name + "#3", name + "#4");
            }
        }
    }

    @Test
    void everySeededProjectFileNamesTheSecurityClassAndTheImagePoreloRequires() throws Exception {
        // Harm: the walk's project file lacks what Porelo's project file takes (checked by the walk
        // itself, where
        // Porelo reads it; here only the text is).
        final Path out = folder();
        final Path target = out.resolve("seed");
        assertThat(seed(out, target.toString()).code()).as("the seed").isZero();

        for (final String name : NAMES) {
            assertThat(Files.readString(target.resolve(name).resolve("project.yml")))
                    .as("%s's project file names a guarded class and a base image", name)
                    .contains("\n    security_class: \"guarded\"\n")
                    .contains("\nimage:\n    from: \"ubuntu:24.04\"\n");
        }
    }

    @Test
    void aSecondSeedIntoTheSameFolderIsRefusedAndChangesNothing() throws Exception {
        // Harm: a walk's projects, edited by the person since, are written over by a second seed.
        final Path dir = folder();
        final Path target = dir.resolve("seed");
        assertThat(seed(dir, target.toString(), "walk-host").code()).as("the first seed").isZero();
        final Path marker = target.resolve("walk-host").resolve("marker.txt");
        Files.writeString(marker, "echo marker\n");

        final Ran again = seed(dir, target.toString(), "walk-host", "walk-local");

        assertThat(again.code()).as("a seed over an existing project is refused").isNotZero();
        assertThat(again.output()).as("it says why").contains("walk-host").contains("exists");
        assertThat(marker).as("the existing project is untouched").hasContent("echo marker\n");
        assertThat(target.resolve("walk-local"))
                .as("no other project is made by a refused call")
                .doesNotExist();
    }

    @Test
    void aProjectNameOutsideTheThreeIsRefusedWithoutMakingAnything() throws Exception {
        // Harm: a mistyped name makes a project the walk never uses, or a path outside the target.
        final Path dir = folder();
        final Path target = dir.resolve("seed");

        final Ran ran = seed(dir, target.toString(), "walk-host", "../outside");

        assertThat(ran.code()).as("refused").isNotZero();
        assertThat(ran.output()).as("it names the name").contains("../outside");
        assertThat(target.resolve("walk-host")).as("nothing is made").doesNotExist();
        assertThat(dir.resolve("outside")).doesNotExist();
    }

    @Test
    void oneArgumentHoldingTwoNamesIsRefusedWithoutMakingAnything() throws Exception {
        // Harm: a quoted pair of names makes a project whose name holds a space.
        final Path dir = folder();
        final Path target = dir.resolve("seed");

        final Ran ran = seed(dir, target.toString(), "walk-host walk-local");

        assertThat(ran.code()).as("refused").isNotZero();
        assertThat(target.resolve("walk-host walk-local")).as("nothing is made").doesNotExist();
        assertThat(target.resolve("walk-host")).doesNotExist();
    }

    @Test
    void aNameGivenTwiceIsRefusedBeforeTheFirstProjectIsMade() throws Exception {
        // Harm: the second seed of one name fails late, after the first project was made.
        final Path dir = folder();
        final Path target = dir.resolve("seed");

        final Ran ran = seed(dir, target.toString(), "walk-host", "walk-host");

        assertThat(ran.code()).as("refused").isNotZero();
        assertThat(ran.output()).as("it says which name").contains("walk-host").contains("twice");
        assertThat(target.resolve("walk-host")).as("nothing is made").doesNotExist();
    }

    @Test
    void anItemsFolderThatIsALinkIsRefusedAndNothingIsWrittenThroughIt() throws Exception {
        // Harm: the items are written outside the target folder, through a link.
        final Path dir = folder();
        final Path target = Files.createDirectory(dir.resolve("seed"));
        final Path elsewhere = Files.createDirectory(dir.resolve("elsewhere"));
        Files.createSymbolicLink(target.resolve("items"), elsewhere);

        final Ran ran = seed(dir, target.toString(), "walk-host");

        assertThat(ran.code()).as("refused").isNotZero();
        assertThat(ran.output()).as("it names the link").contains("items");
        try (var listed = Files.list(elsewhere)) {
            assertThat(listed.toList()).as("nothing reached the link's end").isEmpty();
        }
        assertThat(target.resolve("walk-host")).as("no project is made").doesNotExist();
    }

    @Test
    void aSeedThatFailsInTheMiddleLeavesNoHalfProjectAndSaysSo() throws Exception {
        // Harm: a half project stays, so the next seed refuses it and the person must clear it
        // unaware.
        final Path dir = folder();
        final Path target = dir.resolve("seed");
        final Path fake = Files.createDirectory(dir.resolve("fake"));
        final Path git = Files.writeString(fake.resolve("git"), "#!/bin/sh\nexit 1\n");
        Files.setPosixFilePermissions(git, PosixFilePermissions.fromString("rwx------"));

        final Ran ran = seedWith(dir, fake + ":", target.toString(), "walk-host");

        assertThat(ran.code()).as("a failed seed ends non-zero").isNotZero();
        assertThat(ran.output()).as("it says what it removed").contains("removed");
        try (var listed = Files.list(target)) {
            assertThat(listed.map(path -> path.getFileName().toString()).toList())
                    .as("no project and no folder of its making is left")
                    .doesNotContain("walk-host")
                    .noneMatch(name -> name.startsWith(".walk-seed"));
        }
        assertThat(seed(dir, target.toString(), "walk-host").code())
                .as("the seed can be run again")
                .isZero();
    }
}
