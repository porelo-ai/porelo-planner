package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.git.ServedRepositories;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.fuin.porelo.wire.varlink.VarlinkServer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The native executable, started and called as the window will; run by {@code -Pnative verify}. */
class NativeStartIT {

    private static final Duration START = Duration.ofSeconds(10);

    /**
     * How long a stop may take: well within the user unit's {@code TimeoutStopSec=30}, so systemd
     * never kills a planner before it deleted its address file.
     */
    private static final Duration STOP = Duration.ofSeconds(5);

    /** The fixture's story as a path segment, its {@code #} escaped. */
    private static final String STORY = FixtureProject.STORY.replace("#", "%23");

    /** The fixture's issue as a path segment, its {@code #} escaped. */
    private static final String ISSUE = FixtureProject.ISSUE.replace("#", "%23");

    private static final Duration END = Duration.ofSeconds(10);

    @Test
    void theNativeExecutableIsFoundThroughItsAddressFileAndLetsInOnlyItsToken() throws Exception {
        // An executable that builds but does not start - missing metadata, a wrong CPU target -
        // ships broken; one without the token check lets every account on this computer in; one
        // that ignores being stopped outlives the window that started it.
        final String first = startCallAndStop(true);
        final String second = startCallAndStop(false);
        assertThat(second)
                .as("the token of a second start; one made at build time would be the same")
                .isNotEqualTo(first);
    }

    @Test
    void aSecondNativeStartSaysOnlyThatAPlannerRunsAndEndsWithItsOwnCode() throws Exception {
        // Harm: a person who starts the planner by hand beside the service reads a page of
        // Spring's failure and a stack trace, or a unit starts the second planner again and again.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-first", ".log");
        final Path out = Files.createTempFile("porelo-planner-second", ".out");
        final Path err = Files.createTempFile("porelo-planner-second", ".err");
        try {
            final ProcessBuilder first =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            first.environment().putAll(RuntimeDirectories.environment(runtime));
            final Process planner = first.start();
            try {
                addressWithin(runtime, planner, output);
                final ProcessBuilder again =
                        new ProcessBuilder(executable.toString())
                                .redirectOutput(out.toFile())
                                .redirectError(err.toFile());
                again.environment().putAll(RuntimeDirectories.environment(runtime));
                final Process second = again.start();
                if (!second.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                    second.destroyForcibly();
                    throw new AssertionError("the second start did not end within 60 s");
                }
                final String said = Files.readString(err);
                assertThat(second.exitValue())
                        .as("the second start's exit code; it wrote:%n%s", said)
                        .isEqualTo(PlannerApplication.ALREADY_RUNS);
                assertThat(said.lines().toList())
                        .as("what the second start wrote on its standard error")
                        .singleElement()
                        .asString()
                        .startsWith("porelo-planner: ")
                        .contains("already runs");
                assertThat(Files.readString(out).lines().toList())
                        .as("what the second start wrote on its standard output")
                        .allMatch(line -> line.startsWith("porelo-planner: limits "));
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(out);
            Files.deleteIfExists(err);
            RuntimeDirectories.delete(runtime);
        }
    }

    @Test
    void theNativeExecutableServesAProjectReadFromItsRepositoryAndItsItems(@TempDir final Path dir)
            throws Exception {
        // Reading Git, YAML, the local items and answering JSON reach code only a native run
        // shows to lack metadata; the window would get a planner that starts and answers nothing.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-reads", ".log");
        try (FixtureProject project = FixtureProject.serve(dir)) {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                final String log = "; the planner wrote:%n" + Files.readString(output);
                assertThat(call(address, "PUT", "/projects/alpha", project.source()))
                        .as("the project given" + log)
                        .startsWith("204 ");
                assertThat(call(address, "GET", "/projects/alpha/workflow", null))
                        .as("the workflow" + log)
                        .startsWith("200 ")
                        .contains(
                                "\"kind\":\"WORKING\"",
                                "\"kind\":\"CLOSED\"",
                                "\"per\":\"repository\"");
                assertThat(call(address, "GET", "/projects/alpha/stories", null))
                        .as("the stories" + log)
                        .startsWith("200 ")
                        .contains(
                                "\"id\":\"" + FixtureProject.STORY + "\"",
                                "\"closedAt\":null",
                                "\"work\":null");
                assertThat(call(address, "GET", "/projects/alpha/stories/" + STORY, null))
                        .as("one story" + log)
                        .contains("A story served to the window.");
                assertThat(
                                call(
                                        address,
                                        "GET",
                                        "/projects/alpha/stories/" + STORY + "/issues",
                                        null))
                        .as("a story's issues, the story no parent of them" + log)
                        .contains("\"id\":\"" + FixtureProject.ISSUE + "\"", "\"parent\":null");
                assertThat(call(address, "GET", "/projects/alpha/issues/" + ISSUE, null))
                        .as("one issue" + log)
                        .contains("\"whatMustBeTrue\":\"It is served.\"");
                assertThat(call(address, "GET", "/projects/alpha/issues/porelo-store%2399", null))
                        .as("an unknown issue" + log)
                        .startsWith("404 ")
                        .contains("urn:porelo-planner:NoSuchIssue");
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    @Test
    void theNativeExecutableReadsALocalProjectThroughTheCLibrary(@TempDir final Path dir)
            throws Exception {
        // The local store opens, judges, locks and reads its files through the C library's own
        // calls; one the image does not register fails only in a native run, and the window
        // would get a planner that answers no local project.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-local", ".log");
        try (FixtureProject project =
                FixtureProject.serve(
                        dir,
                        """
                        repositories:
                            engine:
                                central: "https://github.com/porelo-ai/engine"
                                issues: ["E"]
                        """)) {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                assertThat(call(address, "PUT", "/projects/alpha", project.source()))
                        .as("the project given; the planner wrote:%n" + Files.readString(output))
                        .startsWith("204 ");
                assertThat(call(address, "GET", "/projects/alpha/workflow", null))
                        .as("the local tracker; the planner wrote:%n" + Files.readString(output))
                        .startsWith("200 ")
                        .contains("\"kind\":\"local\"");
                Files.writeString(
                        project.items().resolve("engine-1.md"),
                        "```json\n{\n  \"format\": \"local-item-1\",\n  \"kind\": \"issue\",\n"
                                + "  \"title\": \"Read through the C library\",\n"
                                + "  \"repository\": \"engine\",\n  \"number\": 1,\n"
                                + "  \"parent\": null,\n  \"issues\": [],\n"
                                + "  \"blockedBy\": []\n}\n```\n");
                // A tracked project's refresh answers before its read, so the list is asked until
                // the read has landed.
                assertThat(call(address, "POST", "/projects/alpha/refresh", null))
                        .as("the refresh; the planner wrote:%n" + Files.readString(output))
                        .startsWith("200 ");
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                String listed = call(address, "GET", "/projects/alpha/issues?story=none", null);
                while (!listed.contains("engine#1") && System.nanoTime() < deadline) {
                    Thread.sleep(200);
                    listed = call(address, "GET", "/projects/alpha/issues?story=none", null);
                }
                assertThat(listed)
                        .as("the item read; the planner wrote:%n" + Files.readString(output))
                        .startsWith("200 ")
                        .contains("\"id\":\"engine#1\"", "Read through the C library");
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    @Test
    void theNativeExecutablePersistsOffersAndReportsAgainstARealStore(@TempDir final Path dir)
            throws Exception {
        // Prevents missing native JSON bindings from losing offers, task bindings or accepted ends.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-work", ".log");
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        try (FixtureProject project = FixtureProject.serve(dir)) {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                assertThat(call(address, "PUT", "/projects/alpha", project.source()))
                        .as("the test's own planning store")
                        .startsWith("204 ");
                // The idea format is a resource; an image without it cannot build the brief.
                assertThat(
                                call(
                                        address,
                                        "POST",
                                        "/projects/alpha/ideas/discussion",
                                        "{\"idea\":\"An idea\"}"))
                        .as("a discussion's brief carries the idea format from the image")
                        .startsWith("200 ")
                        .contains("\"kind\":\"discussion\"", "idea-1.json");
                final String stories = call(address, "GET", "/projects/alpha/stories", null);
                final String revision =
                        json.readTree(stories.substring(4)).path("revision").asString();
                final String batch =
                        json.writeValueAsString(
                                java.util.Map.of(
                                        "revision",
                                        revision,
                                        "moves",
                                        List.of(
                                                java.util.Map.of(
                                                        "issue",
                                                        FixtureProject.ISSUE,
                                                        "to",
                                                        "Backlog"))));
                final String preview =
                        call(address, "POST", "/projects/alpha/moves/preview", batch);
                assertThat(preview).as("the move's preview").startsWith("200 ");
                assertThat(
                                call(
                                        address,
                                        "POST",
                                        "/projects/alpha/moves",
                                        Previewed.moves(batch, preview.substring(4))))
                        .as("preparing work uses the real move contract")
                        .startsWith("200 ");
                final String prepared = call(address, "GET", "/projects/alpha/stories", null);
                final tools.jackson.databind.JsonNode seen =
                        json.readTree(Seens.ofAnswer(prepared.substring(4)));
                final String order =
                        call(
                                address,
                                "POST",
                                "/projects/alpha/stories/" + STORY + "/work",
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "project",
                                                "alpha",
                                                "story",
                                                FixtureProject.STORY,
                                                "to",
                                                "Implementing",
                                                "mode",
                                                "UNATTENDED",
                                                "seen",
                                                seen)));
                assertThat(order).as("the offer is persisted before answering").startsWith("200 ");
                final String offer =
                        json.readTree(order.substring(4)).at("/tasks/0/offer").asString();
                final String started =
                        call(
                                address,
                                "POST",
                                "/projects/alpha/tasks/build/events",
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "offer",
                                                offer,
                                                "event",
                                                "STARTED",
                                                "container",
                                                "build-box",
                                                "machine",
                                                "Build box")));
                assertThat(started)
                        .as("a native start reads the saved offer and binds it")
                        .startsWith("200 ")
                        .contains("\"atWork\":true");
                final String ended =
                        call(
                                address,
                                "POST",
                                "/projects/alpha/tasks/build/events",
                                json.writeValueAsString(
                                        java.util.Map.of(
                                                "offer",
                                                offer,
                                                "event",
                                                "ENDED",
                                                "container",
                                                "build-box",
                                                "machine",
                                                "Build box",
                                                "ended",
                                                java.util.Map.of(
                                                        "at",
                                                        "2026-01-01T00:00:00Z",
                                                        "finished",
                                                        true,
                                                        "why",
                                                        "",
                                                        "answer",
                                                        "Built",
                                                        "unpushed",
                                                        0))));
                assertThat(ended)
                        .as("an accepted native end saves and serializes its disposition")
                        .startsWith("200 ")
                        .contains("\"finished\":true", "\"tasks\":[]");
                assertThat(call(address, "GET", "/projects/alpha/stories/" + STORY + "/work", null))
                        .as("a later call reads the final record from disk")
                        .startsWith("200 ")
                        .contains("Built", "\"atWork\":false");
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    @Test
    void theNativeExecutableServesTheMockBoardWithMock() throws Exception {
        // The mock board is a resource and its records are read by reflection; a native image
        // told of neither starts and leaves the window's tests without a board.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-mock", ".log");
        try {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString(), "--mock")
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(RuntimeDirectories.system());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                final String log = "; the planner wrote:%n" + Files.readString(output);
                assertThat(
                                call(
                                        address,
                                        "PUT",
                                        "/projects/any",
                                        "{\"repository\":"
                                                + " \"https://example.org/porelo/porelo.git\"}"))
                        .as("a project given in the mock mode" + log)
                        .startsWith("204 ");
                assertThat(call(address, "GET", "/projects/any/stories", null))
                        .as("the mock board's stories" + log)
                        .startsWith("200 ")
                        .contains("\"revision\":\"mock@1\"");
                assertThat(call(address, "POST", "/mock/projects/any/reviewer", null))
                        .as("a reviewer made by the planner's flow in the image" + log)
                        .startsWith("204 ");
                assertThat(call(address, "GET", "/projects/any/stories/ST14/work", null))
                        .as("the reviewer's order served" + log)
                        .startsWith("200 ")
                        .contains("\"role\":{\"name\":\"reviewer\"", "\"ownTask\":true");
                assertThat(call(address, "POST", "/mock/reset", null))
                        .as("a reset" + log)
                        .startsWith("204 ");
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    /** The image's calls to porelod, its peer check and its watch, over the wire's own server. */
    @Test
    void theNativeExecutableReadsPorelodOverItsSocketAndSaysWhenItIsAway(@TempDir final Path dir)
            throws Exception {
        // Harm: an image without the peer's credentials or the wire's contract, whose every read of
        // Porelo fails although the JVM's works.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-porelod", ".log");
        final String line = "services=2.0,machines=1.0,polling=1.0,retries=1.0";
        Files.createDirectory(
                runtime.resolve("porelo"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch end = new java.util.concurrent.CountDownLatch(1);
        try (FixtureProject project = FixtureProject.serve(dir);
                VarlinkServer porelod =
                        new VarlinkServer(
                                runtime.resolve("porelo/porelod.sock"), TasksContract.INTERFACE)) {
            porelod.method("Limits", (parameters, replies) -> replies.last(Map.of("line", line)));
            porelod.method(
                    "Watch",
                    (parameters, replies) -> {
                        replies.more(Map.of("tasks", List.of(), "unrecognized", List.of()));
                        try {
                            end.await();
                        } catch (final InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                        }
                        replies.last(Map.of("tasks", List.of(), "unrecognized", List.of()));
                    });
            porelod.method(
                    "Records",
                    (parameters, replies) -> {
                        read.countDown();
                        replies.last(Map.of("records", List.of()));
                    });
            Thread.ofPlatform().daemon().start(porelod);
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                assertThat(health(address, "\"poreloAnswers\":true"))
                        .as(
                                "porelod's list is followed; the planner wrote:%n"
                                        + Files.readString(output))
                        .isTrue();
                assertThat(call(address, "PUT", "/projects/alpha", project.source()))
                        .startsWith("204 ");
                assertThat(
                                call(
                                        address,
                                        "POST",
                                        "/projects/alpha/query",
                                        "{\"text\": \"SELECT size FROM durations\"}"))
                        .as("a query over Porelo's records")
                        .startsWith("200 ");
                assertThat(read.getCount()).as("the records were read of porelod").isZero();
                assertThat(
                                Path.of(project.environment().get("XDG_STATE_HOME"))
                                        .resolve("porelo-planner/limits"))
                        .as("the kept line")
                        .hasContent(line);
                porelod.close();
                end.countDown();
                assertThat(health(address, "\"poreloAnswers\":false")).as("porelod away").isTrue();
            } finally {
                stop(planner);
            }
        } finally {
            end.countDown();
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    private static boolean health(final RuntimeDirectories.Address address, final String holds)
            throws Exception {
        for (int i = 0; i < 100; i++) {
            if (call(address, "GET", "/health", null).contains(holds)) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /** The image binds both the complete baseline and a sparse change through Spring MVC. */
    @Test
    void theNativeExecutableStreamsAChangeMadeElsewhere(@TempDir final Path dir) throws Exception {
        // Harm: the image can bind a filled Board but cannot send a sparse delta through MVC.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-events", ".log");
        try (FixtureProject project = FixtureProject.serve(dir)) {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                final String log = "; the planner wrote:%n" + Files.readString(output);
                assertThat(call(address, "PUT", "/projects/alpha", project.source()))
                        .as("the project given" + log)
                        .startsWith("204 ");
                final HttpResponse<java.util.stream.Stream<String>> stream =
                        Signing.stream(address, "/projects/alpha/events");
                assertThat(stream.statusCode()).as("the stream's status" + log).isEqualTo(200);
                final java.util.Iterator<String> lines = stream.body().iterator();
                final tools.jackson.databind.json.JsonMapper json =
                        tools.jackson.databind.json.JsonMapper.builder().build();
                final tools.jackson.databind.JsonNode first =
                        json.readTree(nextBoardEvent(lines, "board"));
                assertThat(first.has("noStory")).as("the complete board includes noStory").isTrue();
                project.changeElsewhere();
                assertThat(call(address, "POST", "/projects/alpha/refresh", null))
                        .as("the refresh" + log)
                        .startsWith("200 ");
                final tools.jackson.databind.JsonNode second =
                        json.readTree(nextBoardEvent(lines, "change"));
                assertThat(second.path("frame").asLong()).as("the first change frame").isEqualTo(1);
                assertThat(second.path("after").asLong()).as("the initial board's frame").isZero();
                assertThat(second.path("before").asString())
                        .as("the preceding board revision")
                        .isEqualTo(first.path("revision").asString());
                assertThat(second.path("revision").asString())
                        .as("the changed revision")
                        .isNotEqualTo(first.path("revision").asString());
                assertThat(second.path("stories").size()).as("only the changed story").isEqualTo(1);
                assertThat(second.at("/stories/0/id").asString())
                        .as("the changed story")
                        .isEqualTo(FixtureProject.STORY);
                final java.util.Set<String> members = new java.util.TreeSet<>();
                second.properties().forEach(field -> members.add(field.getKey()));
                assertThat(members)
                        .as("only the changed story and counts beside the patch envelope")
                        .containsExactlyInAnyOrder(
                                "frame",
                                "after",
                                "before",
                                "revision",
                                "stories",
                                "removedStories",
                                "noStory",
                                "removedIssues",
                                "open");
                stream.body().close();
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    /** The next board or change data, read with a bound and held to its expected event kind. */
    private static String nextBoardEvent(
            final java.util.Iterator<String> lines, final String expected) throws Exception {
        final java.util.concurrent.FutureTask<String> read =
                new java.util.concurrent.FutureTask<>(
                        () -> {
                            String event = "";
                            while (lines.hasNext()) {
                                final String line = lines.next();
                                if (line.startsWith("event:")) {
                                    event = line.substring("event:".length());
                                } else if ((event.equals("board") || event.equals("change"))
                                        && line.startsWith("data:")) {
                                    assertThat(event)
                                            .as("the next board event's kind")
                                            .isEqualTo(expected);
                                    return line.substring("data:".length());
                                }
                            }
                            throw new AssertionError("the stream ended without a board");
                        });
        Thread.ofVirtual().start(read);
        return read.get(30, TimeUnit.SECONDS);
    }

    /** The status and body of a signed call, its answer held to its proof. */
    private static String call(
            final RuntimeDirectories.Address address,
            final String method,
            final String path,
            final @Nullable String body)
            throws IOException, InterruptedException {
        final Signing.Signed request =
                Signing.sign(address, method, path, "application/json", body);
        request.builder().timeout(Duration.ofSeconds(30));
        final HttpResponse<String> answer = request.send();
        return answer.statusCode() + " " + answer.body();
    }

    @Test
    void theNativeExecutableWritesAndReadsBackEveryBoundTypeAsTheJvmDoes(@TempDir final Path dir)
            throws Exception {
        // Harm: a type the image cannot bind, such as a GitHub answer or a record of the board's
        // copy, found only when a person's planner reads or writes it.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        assertThat(executable).as("the native executable the build wrote").isExecutable();
        final java.io.ByteArrayOutputStream expected = new java.io.ByteArrayOutputStream();
        assertThat(
                        SerializationCheck.run(
                                new java.io.PrintStream(
                                        expected, true, java.nio.charset.StandardCharsets.UTF_8),
                                System.err))
                .as("the JVM's own check")
                .isZero();
        final Path out = dir.resolve("out");
        final Path err = dir.resolve("err");
        final Process process =
                new ProcessBuilder(executable.toString(), SerializationCheck.NAME)
                        .redirectOutput(out.toFile())
                        .redirectError(err.toFile())
                        .start();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("the check ends by itself").isTrue();
        assertThat(process.exitValue()).as("the image's check, %s", Files.readString(err)).isZero();
        assertThat(Files.readString(out))
                .as("each type with as many values as the JVM writes")
                .isEqualTo(expected.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource({
        "range, false, 0",
        "range, true, 1",
        "event, false, 0",
        "event, true, 1",
        "missing-event, false, 2"
    })
    void theNativeExecutableChecksCommitsAsTheJvmDoes(
            final String mode, final boolean outside, final int code, @TempDir final Path dir)
            throws Exception {
        // Harm: a native commit check passes an unsigned outside commit or cannot read an event.
        final ServedRepositories repositories = new ServedRepositories(dir);
        final String name = "Describe the work";
        repositories.repository(name, Map.of("sample", "before"));
        final String base = repositories.head(name);
        repositories.repository(name, Map.of("sample", "after"));
        final String head = repositories.head(name);
        final Path root = repositories.work(name);
        final List<String> args = new ArrayList<>(List.of("check-commits"));
        final Map<String, String> environment = new HashMap<>();
        if (mode.equals("range")) {
            args.add(base + ".." + head);
            if (outside) args.add("--outside");
        } else {
            args.add("--event");
            final Path event = dir.resolve("event.json");
            if (mode.equals("event")) {
                Files.writeString(
                        event,
                        """
                        {"pull_request": {
                          "base": {"sha": "%s"},
                          "head": {"sha": "%s", "repo": {"full_name": "example/sample"}},
                          "author_association": "%s", "user": {"login": "jane"}
                        }}
                        """
                                .formatted(base, head, outside ? "CONTRIBUTOR" : "MEMBER"));
            }
            environment.putAll(
                    Map.of(
                            "GITHUB_EVENT_PATH", event.toString(),
                            "GITHUB_EVENT_NAME", "pull_request",
                            "GITHUB_SHA", head,
                            "GITHUB_REPOSITORY", "example/sample",
                            "GITHUB_SERVER_URL", "https://github.com"));
        }
        final CommandAnswer expected = command(root, "jvm", args, environment);
        assertThat(expected.code()).as("the fixture's JVM result: %s", expected).isEqualTo(code);
        final CommandAnswer actual = command(root, "native", args, environment);

        assertThat(actual).as("the native exit code and both streams").isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theNativeExecutableRejectsARemovedCommandBeforeStartingTheServer(
            final boolean withLimits, @TempDir final Path dir) throws Exception {
        // Harm: an old script starts a native server and hangs instead of receiving exit 2.
        final List<String> args =
                withLimits ? List.of("--limits", "services=2.0", "stories") : List.of("stories");
        final CommandAnswer expected = command(dir, "jvm", args, Map.of());
        assertThat(expected.code()).as("the removed command exits before Spring").isEqualTo(2);
        assertThat(expected.out()).as("no command or server output").isEmpty();
        assertThat(expected.err())
                .as("the removed command is named in the refusal")
                .contains("stories", "unknown command");

        assertThat(command(dir, "native", args, Map.of()))
                .as("the native rejection matches the JVM")
                .isEqualTo(expected);
    }

    /** What a command answered: its exit code and its two streams. */
    private record CommandAnswer(int code, String out, String err) {}

    /** Runs the same command in each runtime with only the workflow variables the fixture gives. */
    private static CommandAnswer command(
            final Path root,
            final String runtime,
            final List<String> args,
            final Map<String, String> environment)
            throws Exception {
        final List<String> launch = new ArrayList<>();
        if (runtime.equals("native")) {
            final Path executable =
                    Path.of(System.getProperty("planner.executable", "missing")).toAbsolutePath();
            assertThat(executable).as("the native executable the build wrote").isExecutable();
            launch.add(executable.toString());
        } else {
            launch.add(ProcessHandle.current().info().command().orElseThrow());
            launch.add("-XX:-UsePerfData");
            launch.add("-cp");
            launch.add(System.getProperty("java.class.path"));
            launch.add(PlannerApplication.class.getName());
        }
        launch.addAll(args);
        final Path out = root.resolve(runtime + ".out");
        final Path err = root.resolve(runtime + ".err");
        final ProcessBuilder builder =
                new ProcessBuilder(launch)
                        .directory(root.toFile())
                        .redirectOutput(out.toFile())
                        .redirectError(err.toFile());
        builder.environment().keySet().removeIf(variable -> variable.startsWith("GITHUB_"));
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().putAll(RuntimeDirectories.environment(root));
        builder.environment().putAll(environment);
        final Process process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS))
                    .as("%s %s ends by itself", runtime, args)
                    .isTrue();
            return new CommandAnswer(
                    process.exitValue(), Files.readString(out), Files.readString(err));
        } finally {
            process.destroyForcibly();
        }
    }

    /** Starts the planner, calls it with and without its token, stops it; returns the token. */
    private static String startCallAndStop(final boolean callWithoutToken) throws Exception {
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        assertThat(executable).as("the native executable the build wrote").isExecutable();
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-start", ".log");
        try {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            // The test's address file, log and work record, never the person's.
            builder.environment().putAll(RuntimeDirectories.environment(runtime));
            final Process planner = builder.start();
            final RuntimeDirectories.Address address;
            try {
                address = addressWithin(runtime, planner, output);
                // An executable without its build resource fails to start or names another build.
                assertThat(health(address.port(), address.token()))
                        .as(
                                "the health answer with the token; the planner wrote:%n%s",
                                Files.readString(output))
                        .isEqualTo("200 " + expectedHealth());
                if (callWithoutToken) {
                    assertThat(health(address.port(), null))
                            .as("the health answer without the token")
                            .isEqualTo("401 ");
                    // A proof the image cannot answer leaves the window refusing its own planner.
                    assertThat(Signing.askProof(address.port(), address.token()))
                            .as("the native executable's proof")
                            .isEqualTo("200 proven");
                }
            } finally {
                stop(planner);
            }
            assertThat(runtime.resolve(AddressFile.DIRECTORY).resolve(AddressFile.FILE))
                    .as("the address file after the planner stopped")
                    .doesNotExist();
            return address.token();
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    private static void stop(final Process planner) throws InterruptedException {
        planner.destroy();
        final boolean stopped = planner.waitFor(STOP.toSeconds(), TimeUnit.SECONDS);
        if (!stopped) {
            planner.destroyForcibly().waitFor();
        }
        assertThat(stopped).as("the planner stopped within %s of being asked", STOP).isTrue();
    }

    /** The address the planner wrote once it listens, or a failure saying why there is none. */
    private static RuntimeDirectories.Address addressWithin(
            final Path runtime, final Process planner, final Path output) throws Exception {
        final Path file = runtime.resolve(AddressFile.DIRECTORY).resolve(AddressFile.FILE);
        final long end = System.nanoTime() + START.toNanos();
        while (System.nanoTime() < end && planner.isAlive()) {
            if (Files.exists(file)) {
                return RuntimeDirectories.read(runtime);
            }
            Thread.sleep(100);
        }
        final String wrote = Files.readString(output);
        throw new AssertionError(
                (planner.isAlive()
                                ? "no address file within " + START
                                : "the planner ended with exit code " + planner.exitValue())
                        + "; it wrote:\n"
                        + wrote);
    }

    /** The health answer of this build, from the version and commit the build computed. */
    private static String expectedHealth() {
        final String version = System.getProperty("planner.version", "missing");
        final String commit = System.getProperty("planner.commit", "");
        return "{\"status\":\"UP\",\"version\":\""
                + version
                + "\",\"commit\":"
                + (commit.isEmpty() ? "null" : "\"" + commit + "\"")
                + ",\"poreloAnswers\":false}";
    }

    /** The status and body of a health call, signed under the token when there is one. */
    private static String health(final int port, final @Nullable String token)
            throws IOException, InterruptedException {
        if (token != null) {
            final Signing.Signed signed = Signing.sign(port, token, "GET", "/health", null, null);
            signed.builder().timeout(Duration.ofSeconds(1));
            final HttpResponse<String> answer = signed.send();
            return answer.statusCode() + " " + answer.body();
        }
        final HttpResponse<String> answer =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(
                                                URI.create("http://127.0.0.1:" + port + "/health"))
                                        .timeout(Duration.ofSeconds(1))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        return answer.statusCode() + " " + answer.body();
    }
}
