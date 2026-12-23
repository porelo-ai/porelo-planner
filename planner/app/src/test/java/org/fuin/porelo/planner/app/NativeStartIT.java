package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.contracts.daemon.taskcontrol.Operation;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The native executable, started and called as the window will; run by {@code -Pnative verify}. */
class NativeStartIT {

    private static final Duration START = Duration.ofSeconds(10);

    /**
     * How long a stop may take: well within the user unit's {@code TimeoutStopSec=90}, so systemd
     * never kills a planner before it deleted its sockets.
     */
    private static final Duration STOP = Duration.ofSeconds(5);

    /** The fixture's story as a path segment, its {@code #} escaped. */
    private static final String STORY = FixtureProject.STORY.replace("#", "%23");

    /** The fixture's issue as a path segment, its {@code #} escaped. */
    private static final String ISSUE = FixtureProject.ISSUE.replace("#", "%23");

    private static final Duration END = Duration.ofSeconds(10);

    @Test
    void theNativeExecutableListensOnItsSocketsAndLetsNoUnsignedTaskIn() throws Exception {
        // An executable that builds but does not start - missing metadata, a wrong CPU target -
        // ships broken; one that lets an unsigned call through the tasks' socket hands every
        // program of the account the person's rights; one that ignores being stopped outlives the
        // window that started it.
        final String first = startCallAndStop(true);
        final String second = startCallAndStop(false);
        assertThat(second)
                .as("the run of a second start; one made at build time would be the same")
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
        try (FixtureProject project = FixtureProject.serve(dir);
                ProjectsStandIn projects =
                        ProjectsStandIn.serve(runtime, "alpha", project.source())) {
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
                assertThat(planned(address, "alpha")).as("the project given" + log).isTrue();
                assertThat(call(address, "GET", "/projects/alpha/workflow", null))
                        .as("the workflow" + log)
                        .startsWith("200 ")
                        .contains("\"kind\":\"WORKING\"", "\"kind\":\"CLOSED\"");
                assertThat(call(address, "GET", "/projects/alpha/work/rules", null))
                        .as("the work rules" + log)
                        .startsWith("200 ")
                        .contains("\"per\":\"repository\"", "\"faults\":[]");
                assertThat(call(address, "GET", "/projects/alpha/stories", null))
                        .as("the stories" + log)
                        .startsWith("200 ")
                        .contains("\"id\":\"" + FixtureProject.STORY + "\"", "\"closedAt\":null");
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
                                """);
                ProjectsStandIn projects =
                        ProjectsStandIn.serve(runtime, "alpha", project.source())) {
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
                assertThat(planned(address, "alpha"))
                        .as("the project planned; the planner wrote:%n" + Files.readString(output))
                        .isTrue();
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
        try (FixtureProject project = FixtureProject.serve(dir);
                ProjectsStandIn projects =
                        ProjectsStandIn.serve(runtime, "alpha", project.source())) {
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
                assertThat(planned(address, "alpha")).as("the test's own planning store").isTrue();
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
                final String moved =
                        call(
                                address,
                                "POST",
                                "/projects/alpha/moves",
                                Previewed.moves(batch, preview.substring(4)));
                assertThat(moved)
                        .as("preparing work uses the real move contract: queued at once")
                        .startsWith("202 ");
                final String save = json.readTree(moved.substring(4)).path("save").asString();
                String state = "";
                for (int tries = 0; tries < 100 && !"SAVED".equals(state); tries++) {
                    final String read = call(address, "GET", "/projects/alpha/saves/" + save, null);
                    assertThat(read).as("the queued save's state").startsWith("200 ");
                    state = json.readTree(read.substring(4)).path("state").asString();
                    if (!"SAVED".equals(state)) {
                        Thread.sleep(100);
                    }
                }
                assertThat(state)
                        .as("the queued move is written before work is prepared")
                        .isEqualTo("SAVED");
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
                assertThat(call(address, "GET", "/projects", null))
                        .as("the mock's three projects" + log)
                        .startsWith("200 ")
                        .contains("\"state\":\"open\"")
                        .contains("\"state\":\"elsewhere\"")
                        .contains("\"state\":\"unknown\"");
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

    /**
     * The image's calls to porelod, its peer check and its watch, over the HTTP library's stand-in.
     */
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
                HttpStandIn porelod = HttpStandIn.at(runtime.resolve("porelo/porelod.sock"))) {
            ProjectsStandIn.on(porelod, "alpha", project.source());
            porelod.on(
                    org.fuin.porelo.contracts.daemon.machine.Operation.LIMITS,
                    (asked, answering) ->
                            answering.document(
                                    ScriptedPorelo.whole(
                                            org.fuin.porelo.contracts.daemon.machine.Operation
                                                    .LIMITS,
                                            Map.of("line", line))));
            porelod.on(
                    Operation.WATCH,
                    (asked, answering) -> {
                        final Map<String, Object> none =
                                ScriptedPorelo.whole(Operation.WATCH, Map.of());
                        answering.more(none);
                        try {
                            if (!end.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "end was not counted down within 30 s");
                            }
                        } catch (final InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                        }
                        answering.last(none);
                    });
            porelod.on(
                    org.fuin.porelo.contracts.daemon.taskhistory.Operation.RECORDS,
                    (asked, answering) -> {
                        read.countDown();
                        answering.document(Map.of("records", List.of()));
                    });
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
                assertThat(planned(address, "alpha"))
                        .as("the project Porelo lists is planned")
                        .isTrue();
                assertThat(
                                call(
                                        address,
                                        "POST",
                                        "/projects/alpha/query/plans",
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

    @Test
    void theNativeExecutableSendsASpanAMeasureAndALineOfOneTrace(@TempDir final Path dir)
            throws Exception {
        // Harm: an exporter the image lacks metadata for sends nothing, and only an operator who
        // looks for a trace finds out.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-telemetry", ".log");
        try (CollectorStandIn collector = CollectorStandIn.serve();
                FixtureProject project = FixtureProject.serve(dir)) {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            builder.environment().clear();
            builder.environment().putAll(project.environment());
            builder.environment().put("XDG_RUNTIME_DIR", runtime.toString());
            builder.environment().put(TelemetrySwitch.ENDPOINT, collector.address().toString());
            final Process planner = builder.start();
            try {
                final RuntimeDirectories.Address address = addressWithin(runtime, planner, output);
                assertThat(call(address, "GET", "/health", null)).startsWith("200 ");
            } finally {
                // Its stop sends what is left.
                stop(planner);
            }
            final String wrote = Files.readString(output);
            assertThat(collector.spans("GET /health"))
                    .as("the span; it wrote:%n%s", wrote)
                    .hasSize(1);
            final var trace = collector.spans("GET /health").getFirst().getTraceId();
            assertThat(collector.lines())
                    .as("the call's line in that trace")
                    .anySatisfy(
                            line -> {
                                assertThat(line.getBody().getStringValue())
                                        .startsWith("Call {} {}");
                                assertThat(line.getTraceId()).isEqualTo(trace);
                            });
            assertThat(collector.measures())
                    .as("the call's duration, whose example names that trace")
                    .anySatisfy(
                            measure -> {
                                assertThat(measure.getName()).isEqualTo(TelemetryMeasures.CALL);
                                assertThat(measure.getUnit()).isEqualTo("s");
                                assertThat(measure.getHistogram().getDataPointsList())
                                        .flatExtracting(point -> point.getExemplarsList())
                                        .anySatisfy(
                                                example ->
                                                        assertThat(example.getTraceId())
                                                                .isEqualTo(trace));
                            });
        } finally {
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

    @Test
    void theNativeExecutableWaitsOnSocketsWithPollersThatNeverPark(@TempDir final Path dir)
            throws Exception {
        // Harm: a virtual thread reading porelod's stream of projects or tasks, or the start of a
        // task, never wakes, and the planner shows none of them until it is started anew. That
        // happens only where the JDK's pollers are virtual threads, under one MasterPoller.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-pollers", ".log");
        try (FixtureProject project = FixtureProject.serve(dir);
                ProjectsStandIn projects =
                        ProjectsStandIn.serve(runtime, "alpha", project.source())) {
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
                assertThat(planned(address, "alpha"))
                        .as("the project planned; the planner wrote:%n%s", Files.readString(output))
                        .isTrue();
                // The followed list waits for its next reply, which starts the pollers.
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                List<String> threads = threads(planner);
                while (!threads.contains("Read-Poller")
                        && !threads.contains("MasterPoller")
                        && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                    threads = threads(planner);
                }
                assertThat(threads)
                        .as("the planner's threads while it follows porelod's projects")
                        .contains("Read-Poller")
                        .doesNotContain("MasterPoller");
            } finally {
                stop(planner);
            }
        } finally {
            Files.deleteIfExists(output);
            RuntimeDirectories.delete(runtime);
        }
    }

    /** The names the kernel holds of a process's threads; one ended meanwhile is left out. */
    private static List<String> threads(final Process process) throws Exception {
        final List<String> names = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> tasks =
                Files.newDirectoryStream(Path.of("/proc", Long.toString(process.pid()), "task"))) {
            for (final Path task : tasks) {
                try {
                    names.add(Files.readString(task.resolve("comm")).strip());
                } catch (final java.io.IOException ended) {
                    // The thread ended between the listing and the read.
                }
            }
        }
        return names;
    }

    /** The image binds both the complete baseline and a sparse change through Spring MVC. */
    @Test
    void theNativeExecutableStreamsAChangeMadeElsewhere(@TempDir final Path dir) throws Exception {
        // Harm: the image can bind a filled Board but cannot send a sparse delta through MVC.
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-events", ".log");
        try (FixtureProject project = FixtureProject.serve(dir);
                ProjectsStandIn projects =
                        ProjectsStandIn.serve(runtime, "alpha", project.source())) {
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
                assertThat(planned(address, "alpha")).as("the project given" + log).isTrue();
                final HttpResponse<java.util.stream.Stream<String>> stream =
                        PersonCalls.stream(address, "/projects/alpha/events");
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
                // The refresh's own look confirms the board anew, which the patch carries when its
                // time moved.
                if (members.remove("confirmedAt")) {
                    assertThat(second.path("confirmedAt").asString())
                            .as("the refresh's confirmation")
                            .isNotEqualTo(first.path("confirmedAt").asString());
                }
                assertThat(members)
                        .as("only the changed story beside the patch envelope")
                        .containsExactlyInAnyOrder(
                                "frame",
                                "after",
                                "before",
                                "revision",
                                "stories",
                                "removedStories",
                                "noStory",
                                "removedIssues");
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

    /** Waits until GET /projects lists the project as open, which the planner makes by itself. */
    private static boolean planned(final RuntimeDirectories.Address address, final String name)
            throws Exception {
        final long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            final String answer = call(address, "GET", "/projects", null);
            if (answer.startsWith("200 ")
                    && answer.contains("\"name\":\"" + name + "\"")
                    && answer.contains("\"state\":\"open\"")) {
                return true;
            }
            Thread.sleep(250);
        }
        return false;
    }

    /** The status and body of the person's call. */
    private static String call(
            final RuntimeDirectories.Address address,
            final String method,
            final String path,
            final @Nullable String body)
            throws Exception {
        final HttpResponse<String> answer =
                PersonCalls.call(address, method, path, "application/json", body).send();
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
    @CsvSource({"stories, false", "stories, true", "check-commits, false", "check-commits, true"})
    void theNativeExecutableRejectsARemovedCommandBeforeStartingTheServer(
            final String command, final boolean withLimits, @TempDir final Path dir)
            throws Exception {
        // Harm: an old script starts a native server and hangs instead of receiving exit 2.
        final List<String> args =
                withLimits ? List.of("--limits", "services=2.0", command) : List.of(command);
        final CommandAnswer expected = command(dir, "jvm", args, Map.of());
        assertThat(expected.code()).as("the removed command exits before Spring").isEqualTo(2);
        assertThat(expected.out()).as("no command or server output").isEmpty();
        assertThat(expected.err())
                .as("the removed command is named in the refusal")
                .contains(command, "unknown command");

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

    /** Starts the planner, calls it over both sockets, stops it; returns its run in hex. */
    private static String startCallAndStop(final boolean callTheTasksSocket) throws Exception {
        final Path executable = Path.of(System.getProperty("planner.executable", "missing"));
        assertThat(executable).as("the native executable the build wrote").isExecutable();
        final Path runtime = RuntimeDirectories.create();
        final Path output = Files.createTempFile("porelo-planner-start", ".log");
        try {
            final ProcessBuilder builder =
                    new ProcessBuilder(executable.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(output.toFile());
            // The test's sockets, log and work record, never the person's.
            builder.environment().putAll(RuntimeDirectories.environment(runtime));
            final Process planner = builder.start();
            final RuntimeDirectories.Address address;
            final byte[] run;
            try {
                address = addressWithin(runtime, planner, output);
                // An executable without its build resource fails to start or names another build.
                final HttpResponse<String> health =
                        PersonCalls.call(address, "GET", "/health", null, null).send();
                assertThat(health.statusCode() + " " + health.body())
                        .as(
                                "the person's health answer; the planner wrote:%n%s",
                                Files.readString(output))
                        .startsWith("200 " + expectedHealth());
                run = new PlannerClient(address.tasks(), Duration.ofSeconds(5)).run();
                if (callTheTasksSocket) {
                    assertThat(Sockets.call(address.tasks(), "GET", "/health", null, null).status())
                            .as("an unsigned call over the tasks' socket")
                            .isEqualTo(401);
                }
            } finally {
                stop(planner);
            }
            assertThat(address.planner())
                    .as("the person's socket after the planner stopped")
                    .doesNotExist();
            assertThat(address.tasks())
                    .as("the tasks' socket after the planner stopped")
                    .doesNotExist();
            return java.util.HexFormat.of().formatHex(run);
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

    /** The planner's sockets once it listens, or a failure saying why there are none. */
    private static RuntimeDirectories.Address addressWithin(
            final Path runtime, final Process planner, final Path output) throws Exception {
        final Path file = runtime.resolve(SocketFolder.DIRECTORY).resolve(SocketFolder.TASKS);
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
                                ? "no sockets within " + START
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
                + ",\"poreloAnswers\":false,\"log\":\"";
    }
}
