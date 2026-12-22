package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * The project of a {@link MeasureRig}, with nothing taking time, behind the calls many callers make
 * beside each other: the saves with their callers' keys, the saves' states and a task's work, which
 * a measurement leaves out.
 */
final class ManySavesRig implements AutoCloseable {

    private final MeasureRig rig;
    private final ChangesRegistry changes;
    private final MockMvc mvc;

    final StandInTracker tracker;
    final Projects projects;

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     */
    ManySavesRig(final Path state) {
        rig = new MeasureRig(state, 0);
        tracker = rig.tracker;
        projects = rig.projects;
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects.tracker()::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, System::nanoTime);
        final BoardService service =
                BoardService.of(projects.tracker(), changes, queues, Problems.ITEMS, budget);
        final KeyedSaves keys = new KeyedSaves(projects.tracker()::opened, Duration.ofMinutes(2));
        final SaveHolds holds = new SaveHolds(System::nanoTime);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                RunOperations.over(
                                        projects, changes, queues, RunStops.unavailable()),
                                new EditsController(service),
                                new BoardChangeController(
                                        new BoardChangeService(
                                                projects.tracker(),
                                                changes,
                                                service,
                                                Problems.ITEMS,
                                                budget)),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held),
                                new EventsController(
                                        projects, changes, Duration.ofHours(1), new TaskHelds()))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(holds, keys)
                        .build();
    }

    /** Sends a call of the window and answers whatever it is answered, a refusal too. */
    MockHttpServletResponse answered(
            final String method, final String path, final List<String> ids, final String body)
            throws Exception {
        return mvc.perform(
                        MockMvcRequestBuilders.request(
                                        HttpMethod.valueOf(method),
                                        "/projects/" + StandInBoard.PROJECT + path,
                                        ids.toArray())
                                .contentType(MediaType.APPLICATION_JSON)
                                .requestAttr(Caller.ATTRIBUTE, Caller.WINDOW)
                                .content(body))
                .andReturn()
                .getResponse();
    }

    /** Sends a call of the window and fails when it is refused. */
    MockHttpServletResponse send(
            final String method, final String path, final List<String> ids, final String body)
            throws Exception {
        final MockHttpServletResponse answer = answered(method, path, ids, body);
        if (answer.getStatus() / 100 != 2) {
            throw new AssertionError(
                    method
                            + " "
                            + path
                            + " "
                            + ids
                            + " answered "
                            + answer.getStatus()
                            + ": "
                            + answer.getContentAsString());
        }
        return answer;
    }

    /** The versions of the items named, as a window that saw them sends them. */
    String seen(final List<String> ids) {
        return rig.seen(ids);
    }

    /** Takes the result a task handed back, as the planner does at the task's end. */
    void takeResult(final String task, final String offer, final byte[] bytes) {
        new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        RunStops.unavailable())
                .takeStageResult(
                        StandInBoard.PROJECT, task, offer, AgentTexts.resultFromBytes(bytes));
    }

    @Override
    public void close() {
        tracker.gate(null);
        changes.close();
        rig.close();
    }
}
