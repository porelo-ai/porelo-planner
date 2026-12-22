package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/** A keyed save whose queue's file was put in place but not surely kept by the disk. */
class SavesUnavailableHttpTest {

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1", "A story", "Backlog", "High", null, List.of(), "",
                                    null)),
                    List.of());

    @TempDir Path directory;

    /** Hands one group to the queue for each call, as every save of the planner does. */
    @Controller
    @ResponseBody
    private static final class Saving {
        private final CommandQueueOf queue;

        private Saving(final CommandQueueOf queue) {
            this.queue = queue;
        }

        @PostMapping("/projects/{project}/states")
        String save(@PathVariable("project") final String project) {
            final String group = UUID.randomUUID().toString();
            queue.of()
                    .submit(
                            new CommandGroup(
                                    group,
                                    List.of(
                                            new Command.Write(
                                                    group + "/0",
                                                    "ST1",
                                                    new Writes(Map.of(), Map.of("ST1", "Finished")),
                                                    Basis.of(BOARD),
                                                    Recheck.none()))));
            return "{}";
        }
    }

    /** The queue the saves go through. */
    private interface CommandQueueOf {
        CallerQueue of();
    }

    @Test
    void aSaveThatMayStandIsToldSoAndItsKeyWritesItNoSecondTime() throws Exception {
        // Harm: a save the queue's file holds is told as unsaved, so its caller sends it again and
        // it is written twice.
        final AtomicInteger writes = new AtomicInteger();
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return BOARD;
                    }

                    @Override
                    public Board refresh() {
                        return BOARD;
                    }

                    @Override
                    public Written writeAlone(final Command command) {
                        writes.incrementAndGet();
                        return new Written.Done(null, null);
                    }
                };
        final AtomicBoolean unsynced = new AtomicBoolean();
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "alpha",
                        "porelo-store",
                        "main",
                        new DurableFile(
                                PrivateFiles.ofSystem(),
                                (written, target) ->
                                        Files.move(
                                                written,
                                                target,
                                                StandardCopyOption.ATOMIC_MOVE,
                                                StandardCopyOption.REPLACE_EXISTING),
                                dir -> {
                                    if (unsynced.getAndSet(false)) {
                                        throw new IOException("the disk did not answer");
                                    }
                                }));
        outbox.open(ids -> BOARD);
        final CommandRunner runner = new CommandRunner(outbox, store);
        final KeptKeys keys = KeptKeys.inMemory("alpha", Clock.systemUTC());
        final HeldSaves held = new OutboxHeldSaves(outbox, runner, keys);
        final CallerQueue queue = new CallerQueue("alpha", runner);
        final MockMvc mvc =
                MockMvcBuilders.standaloneSetup(new Saving(() -> queue))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(
                                new Problems(
                                        TestProjects.of((project, repository, branch) -> store)
                                                .tracker()))
                        .addFilters(new KeyedSaves(project -> held, Duration.ofSeconds(20)))
                        .build();

        unsynced.set(true);
        final MockHttpServletResponse first = sent(mvc);
        final MockHttpServletResponse again = sent(mvc);

        assertThat(first.getStatus()).isEqualTo(503);
        assertThat(first.getContentAsString())
                .contains("urn:porelo-planner:SavesUnavailable", "\"nothingSaved\":false");
        assertThat(again.getContentAsString())
                .as("the repeat is answered, not made")
                .isEqualTo(first.getContentAsString());
        assertThat(outbox.pending()).as("one save waits").hasSize(1);
        runner.resume(outbox.waiting());
        sent(mvc);
        assertThat(writes).as("written once").hasValue(1);
        assertThat(outbox.pending()).isEmpty();
        outbox.close();
    }

    private static MockHttpServletResponse sent(final MockMvc mvc) throws Exception {
        return mvc.perform(
                        post("/projects/alpha/states")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"requestKey\": \"a-key\"}"))
                .andReturn()
                .getResponse();
    }
}
