package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Guards that a held token leaves no trace: no log line, no answer, no file of the planner's. */
class HeldTokenTracesTest {

    private static final String TOKEN = "invented-token-0123456789";

    @TempDir Path directory;

    @Test
    void aMoveThatFailsWithItsTokenInTheFailureLeavesNoTraceOfIt() throws Exception {
        // Harm: the person's token in the log, the window's answer or the outbox on disk.
        final List<String> carried = new ArrayList<>();
        final TokenHold tokens = new TokenHold(origin -> TOKEN, Duration.ofSeconds(30));
        final StandInTracker board =
                new StandInTracker(new RealClock(0), StandInBoard.WORKFLOW.states(), () -> false);
        StandInBoard.fill(board);
        final TrackedProject project = StandInBoard.project();
        final PlanningStore store =
                StoreConfiguration.adapters(
                                tokens,
                                adapter ->
                                        (access, ref) ->
                                                new IssueTracker() {
                                                    @Override
                                                    public <R> R read(
                                                            final View<R> view,
                                                            final Progress progress) {
                                                        return board.read(view, progress);
                                                    }

                                                    @Override
                                                    public List<BatchResult> execute(
                                                            final List<Batch> batches,
                                                            final Duration within) {
                                                        carried.add(access.token());
                                                        throw new IllegalStateException(
                                                                "echo " + access.token());
                                                    }
                                                },
                                Duration.ofMinutes(1))
                        .open(StandInBoard.PROJECT, project, () -> project);
        final Logger root = (Logger) LoggerFactory.getLogger("org.fuin.porelo");
        final Level before = root.getLevel();
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        root.setLevel(Level.TRACE);
        root.addAppender(lines);
        final List<String> answers = new ArrayList<>();
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Projects projects = new Projects((name, repository, branch) -> store, records);
            try (ChangesRegistry changes =
                    new ChangesRegistry(
                            projects,
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor())) {
                final MockMvc mvc =
                        MockMvcBuilders.standaloneSetup(
                                        new BoardController(
                                                projects,
                                                changes,
                                                // The outbox's queues, as the planner writes a
                                                // tracked board's saves.
                                                new StoreConfiguration().commandQueues(projects)))
                                .setControllerAdvice(new Problems(projects))
                                .addFilters(new SaveHolds(System::nanoTime))
                                .build();
                projects.put(StandInBoard.PROJECT, StandInBoard.CLONE, null);
                final String body =
                        "{\"moves\": [{\"issue\": \""
                                + StandInBoard.free(1)
                                + "\", \"to\": \"Analyzed\"}]}";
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
}
