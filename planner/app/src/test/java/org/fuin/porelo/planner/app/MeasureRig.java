package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.wire.LimitFactors;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The planner's calls from MockMvc, which stands for the HTTP layer, to the stand-in for GitHub,
 * over the board of real size, as the production wiring makes them, in real time: the controllers,
 * the work record, the command queues and the write pace are the planner's own; GitHub, the
 * project's files and the token helper take the time the stand-in gives them, times a factor.
 */
final class MeasureRig implements AutoCloseable {

    /** The token helper's time, as the write-path rig takes it. */
    static final long TOKEN_MILLIS = 400;

    /** The project's files helper's time, as the write-path rig takes it. */
    static final long FILES_MILLIS = 350;

    static final JsonMapper JSON = new JsonMapper();

    final MeasureTree tree = MeasureTree.current();
    final RealClock clock;
    final StandInGitHub github;
    final Projects projects;
    final MockMvc mvc;
    private final AtomicInteger pending = new AtomicInteger();

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     * @param factor what the stand-in's times are multiplied by
     */
    MeasureRig(final Path state, final double factor) {
        clock = new RealClock(factor);
        final WorkRecord records = tree.records(state);
        github = new StandInGitHub(clock, StandInBoard.WORKFLOW.states(), () -> false);
        StandInBoard.fill(github);
        projects = new Projects((name, repository, branch) -> open(factor), records, tree.queues());
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects);
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, System::nanoTime);
        final BoardService service =
                new BoardService(projects, changes, queues, Problems.ITEMS, budget);
        final var builder =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes, queues),
                                new EditsController(service),
                                new FieldsOfManyController(projects, changes, queues),
                                new BoardChangeController(
                                        new BoardChangeService(
                                                projects,
                                                changes,
                                                service,
                                                Problems.ITEMS,
                                                budget)),
                                new HeldSavesController(projects, changes, projects::held),
                                new EventsController(changes, Duration.ofHours(1), new TaskHelds()),
                                new AgentReadsController(projects),
                                new QueryController(projects, new TaskHelds(), QueryRecords.none()))
                        .setControllerAdvice(new Problems(projects));
        final jakarta.servlet.Filter log = tree.callLog();
        if (log != null) {
            builder.addFilters(log);
        }
        mvc = builder.build();
        projects.put(StandInBoard.PROJECT, StandInBoard.CLONE, null);
        projects.store(StandInBoard.PROJECT).refresh();
        settle();
        forget();
    }

    private org.fuin.porelo.planner.store.PlanningStore open(final double factor) {
        final TrackedProject project = StandInBoard.project();
        final TokenSource tokens =
                origin -> {
                    final long started = clock.nanos();
                    clock.pass(Duration.ofMillis(TOKEN_MILLIS));
                    github.spend("helper token", clock.nanos() - started);
                    return "github_pat_stand_in_0123456789";
                };
        return tree.store(
                        github,
                        tokens,
                        task -> {
                            pending.incrementAndGet();
                            Thread.ofVirtual()
                                    .name("measure-beside")
                                    .start(
                                            () -> {
                                                try {
                                                    task.run();
                                                } finally {
                                                    pending.decrementAndGet();
                                                }
                                            });
                        },
                        factor)
                .open(
                        StandInBoard.PROJECT,
                        project,
                        () -> {
                            final long started = clock.nanos();
                            clock.pass(Duration.ofMillis(FILES_MILLIS));
                            github.spend("helper files", clock.nanos() - started);
                            return project;
                        });
    }

    /** Waits until the looks the calls asked for have run, which no measurement counts. */
    void settle() {
        try {
            int quiet = 0;
            while (quiet < 3) {
                Thread.sleep(50);
                quiet = pending.get() == 0 ? quiet + 1 : 0;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Forgets what was summed so far, after a wait of {@code measure.paceRefill} milliseconds (none
     * by default) that lets the write pace fill its burst again, which it does in real time
     * whatever the factor, so each repeat starts with the pace the call before left it.
     */
    void forget() {
        final long refill = Long.getLong("measure.paceRefill", 0);
        if (refill > 0) {
            try {
                Thread.sleep(refill);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        github.take();
        github.takeSpent();
        tree.takeLines();
    }

    MockHttpServletResponse send(
            final String method, final String path, final List<String> ids, final String body)
            throws Exception {
        final MockHttpServletResponse answer =
                mvc.perform(
                                MockMvcRequestBuilders.request(
                                                HttpMethod.valueOf(method),
                                                "/projects/" + StandInBoard.PROJECT + path,
                                                ids.toArray())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .requestAttr(Caller.ATTRIBUTE, Caller.WINDOW)
                                        .content(body))
                        .andReturn()
                        .getResponse();
        if (answer.getStatus() / 100 != 2) {
            throw new IllegalStateException(
                    method
                            + " "
                            + path
                            + " answered "
                            + answer.getStatus()
                            + ": "
                            + answer.getContentAsString()
                                    .substring(
                                            0,
                                            Math.min(300, answer.getContentAsString().length())));
        }
        return answer;
    }

    /** The versions of the items named, as a window that saw them sends them. */
    String seen(final Collection<String> ids) {
        final ObjectNode seen = JSON.createObjectNode();
        final var all = Basis.of(projects.store(StandInBoard.PROJECT).board()).items();
        ids.forEach(id -> seen.put(id, Objects.requireNonNull(all.get(id), id).value()));
        return JSON.writeValueAsString(seen);
    }

    /**
     * What the stand-in and the helpers took since the last call, by kind: count and nanoseconds.
     */
    Map<String, long[]> spent() {
        return github.takeSpent();
    }

    List<MeasureTree.Line> lines() {
        return tree.takeLines();
    }

    @Override
    public void close() {
        settle();
    }
}
