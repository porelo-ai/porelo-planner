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
import org.fuin.porelo.contracts.planner.SaveState;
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
            final Projects projects = TestProjects.of((name, repository, branch) -> store, records);
            try (ChangesRegistry changes =
                    new ChangesRegistry(
                            projects.tracker(),
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor())) {
                final MockMvc mvc =
                        MockMvcBuilders.standaloneSetup(
                                        new BoardController(
                                                projects.tracker(),
                                                changes,
                                                // The outbox's queues, as the planner writes a
                                                // tracked board's saves.
                                                new StoreConfiguration()
                                                        .commandQueues(projects.tracker())))
                                .setMessageConverters(AnswerMvc.converters())
                                .setControllerAdvice(new Problems(projects.tracker()))
                                .addFilters(new SaveHolds(System::nanoTime))
                                .build();
                projects.put(StandInBoard.PROJECT, StandInBoard.CLONE, null);
                final String body =
                        "{\"moves\": [{\"issue\": \""
                                + StandInBoard.free(1)
                                + "\", \"to\": \"Analyzed\"}]}";
                final String preview = answer(mvc, "/projects/alpha/moves/preview", body);
                answers.add(preview);
                final String queued =
                        answer(mvc, "/projects/alpha/moves", Previewed.moves(body, preview));
                answers.add(queued);
                // The call only queues the move, and a project closed before its worker began it
                // leaves it unsent, so the save's end is waited for.
                ended(
                        new HeldSavesService(projects.tracker(), changes, projects.tracker()::held),
                        projects,
                        queued);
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

    /** Waits until the save a call queued has failed and left the queue's worker. */
    private static void ended(
            final HeldSavesService saves, final Projects projects, final String queued)
            throws Exception {
        final String save = WritePathRig.JSON.readTree(queued).path("save").asString("");
        assertThat(save).as("the save named in %s", queued).isNotEmpty();
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!SaveState.StateWords.HELD.equals(saves.state(StandInBoard.PROJECT, save).state())
                || !projects.tracker().held(StandInBoard.PROJECT).working(save).isEmpty()) {
            assertThat(System.nanoTime() - until)
                    .as("the wait for the end of save %s, past its limit", save)
                    .isNegative();
            Thread.sleep(5);
        }
    }

    private static String answer(final MockMvc mvc, final String path, final String body)
            throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }
}
