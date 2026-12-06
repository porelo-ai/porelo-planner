package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.tracker.BoardWriter;
import org.fuin.porelo.planner.store.tracker.ForgeAccessRefusals;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.ProjectRef;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Guards that a held token leaves no trace: no log line, no answer, no file of the planner's. */
class HeldTokenTracesTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final URI GITHUB = URI.create("https://github.com");

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    GITHUB,
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    ProjectRepository.named(List.of("porelo-store")),
                    Map.of(),
                    Map.of(),
                    "PVT_7");

    @TempDir Path directory;

    @Test
    void aMoveThatFailsWithItsTokenInTheFailureLeavesNoTraceOfIt() throws Exception {
        // Harm: the person's token in the log, the window's answer or the outbox on disk.
        final List<String> carried = new ArrayList<>();
        final TokenHold tokens = new TokenHold(origin -> TOKEN, Duration.ofSeconds(30));
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(config -> snapshot(), states -> null)
                                .refusals(new ForgeAccessRefusals(GITHUB))
                                .writer(
                                        new BoardWriter() {
                                            @Override
                                            public void save(
                                                    final Snapshot current,
                                                    final org.fuin.porelo.planner.store.Basis basis,
                                                    final Writes writes) {
                                                final String token = tokens.token(GITHUB);
                                                carried.add(token);
                                                throw new IllegalStateException("echo " + token);
                                            }
                                        }),
                        tokens,
                        Duration.ofMinutes(1));
        final Logger root = (Logger) LoggerFactory.getLogger("org.fuin.porelo");
        final Level before = root.getLevel();
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        root.setLevel(Level.TRACE);
        root.addAppender(lines);
        final List<String> answers = new ArrayList<>();
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Projects projects = new Projects((project, repository, branch) -> store, records);
            try (ChangesRegistry changes =
                    new ChangesRegistry(
                            projects,
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor())) {
                final MockMvc mvc =
                        MockMvcBuilders.standaloneSetup(new BoardController(projects, changes))
                                .setControllerAdvice(new Problems(projects))
                                .addFilters(new SaveHolds(System::nanoTime))
                                .build();
                mvc.perform(
                                put("/projects/alpha")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"repository\":"
                                                        + " \"git@example.org:a/porelo-store.git\"}"))
                        .andExpect(status().isNoContent());
                final String body =
                        "{\"moves\": [{\"issue\": \"porelo-store#1\", \"to\": \"Backlog\"}]}";
                final String preview = answer(mvc, "/projects/alpha/moves/preview", body);
                answers.add(preview);
                answers.add(answer(mvc, "/projects/alpha/moves", Previewed.moves(body, preview)));
            }
            projects.forgetAll();
        } finally {
            root.detachAppender(lines);
            root.setLevel(before);
        }
        assertThat(carried).as("the save carried the held token").contains(TOKEN);
        assertThat(answers).as("answers").noneMatch(answer -> answer.contains(TOKEN));
        assertThat(lines.list).as("lines were captured").isNotEmpty();
        assertThat(lines.list)
                .as("log lines")
                .noneMatch(line -> line.getFormattedMessage().contains(TOKEN))
                .noneMatch(
                        line ->
                                line.getThrowableProxy() != null
                                        && ThrowableProxyUtil.asString(line.getThrowableProxy())
                                                .contains(TOKEN));
        int files = 0;
        try (Stream<Path> kept = Files.walk(directory)) {
            for (final Path file : kept.filter(Files::isRegularFile).toList()) {
                files++;
                assertThat(
                                new String(
                                        Files.readAllBytes(file),
                                        java.nio.charset.StandardCharsets.ISO_8859_1))
                        .as("%s", file.getFileName())
                        .doesNotContain(TOKEN);
            }
        }
        assertThat(files).as("the planner's files were there to read").isPositive();
    }

    private static String answer(final MockMvc mvc, final String path, final String body)
            throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    private static Snapshot snapshot() {
        return new Snapshot(
                new Board(
                        new Revision("r1"),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        "porelo-store#1",
                                        "porelo-store",
                                        "One",
                                        "Idea",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "# One")),
                        new Work(Map.of(), List.of()),
                        ProjectRepository.named(List.of("porelo-store"))),
                Map.of(),
                CONFIG);
    }
}
