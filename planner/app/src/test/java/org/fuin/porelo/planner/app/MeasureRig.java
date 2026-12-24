package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The planner's calls from MockMvc, which stands for the HTTP layer, to the stand-in adapter, over
 * the board of real size, as the production wiring makes them, in real time: the controllers, the
 * work record, the command queues and the write pace are the planner's own; the tracker, the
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
    final StandInTracker tracker;
    final Projects projects;
    final MockMvc mvc;

    /** Tells where a queued save stands, as getSave does. */
    final HeldSavesService saves;

    private final Tracking tracking;
    private final ChangesRegistry changes;
    private final WorkRecord records;

    /** What stands between the store and the stand-in, and how long the helpers take. */
    interface Tracking {

        /** The tracker the store asks, over the stand-in. */
        default IssueTracker tracker(final StandInTracker held, final RealClock clock) {
            return held;
        }

        /**
         * The store opened in place of the one over a tracker, or null for that one.
         *
         * @param held the stand-in, which holds the board
         */
        default @Nullable PlanningStore store(final StandInTracker held) {
            return null;
        }

        /** The time the token helper takes. */
        default Duration token() {
            return Duration.ofMillis(TOKEN_MILLIS);
        }

        /** The time the project's files helper takes. */
        default Duration files() {
            return Duration.ofMillis(FILES_MILLIS);
        }
    }

    /**
     * Opens the project and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     * @param factor what the stand-in's times are multiplied by
     */
    MeasureRig(final Path state, final double factor) {
        this(state, factor, factor, new Tracking() {});
    }

    /**
     * Opens the project over a tracker of its own and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     * @param factor what every time is multiplied by
     * @param held what the stand-in's own times are multiplied by: zero where the tracker before it
     *     takes them
     * @param tracking the tracker before the stand-in and the helpers' times
     */
    MeasureRig(final Path state, final double factor, final double held, final Tracking tracking) {
        this.tracking = tracking;
        clock = new RealClock(factor);
        records = tree.records(state, clock);
        tracker =
                new StandInTracker(
                        new RealClock(held), StandInBoard.WORKFLOW.states(), () -> false);
        StandInBoard.fill(tracker);
        projects =
                TestProjects.of(
                        Openers.ruled(this::open, StandInBoard::rules), records, tree.queues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        ChangesRegistry.LONGEST_WAIT,
                        projects.tracker()::held);
        saves = new HeldSavesService(projects.tracker(), changes, projects.tracker()::held);
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        final CallBudget budget = new CallBudget(LimitFactors.DEFAULT, clock::planned);
        final BoardService service =
                BoardService.of(projects.tracker(), changes, queues, Problems.ITEMS, budget);
        final var builder =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                new EditsController(service),
                                new FieldsOfManyController(projects.tracker(), changes, queues),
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
                                        projects, changes, Duration.ofHours(1), new TaskHelds()),
                                new AgentReadsController(projects.tracker()),
                                new TrackerQueryController(new BoardReads(projects.tracker())),
                                new PlanQueryController(
                                        new PlanQueries(
                                                projects::work,
                                                new TaskHelds(),
                                                QueryRecords.none())))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()));
        final jakarta.servlet.Filter log = tree.callLog(clock);
        if (log != null) {
            builder.addFilters(log);
        }
        mvc = builder.build();
        projects.put(StandInBoard.PROJECT, StandInBoard.CLONE, null);
        projects.store(StandInBoard.PROJECT).refresh();
        forget();
    }

    private PlanningStore open() {
        final PlanningStore given = tracking.store(tracker);
        if (given != null) {
            return given;
        }
        final TrackedProject project = StandInBoard.project();
        final TokenSource tokens =
                origin -> {
                    final long started = clock.nanos();
                    clock.pass(tracking.token());
                    tracker.spend("helper token", clock.nanos() - started);
                    return "github_pat_stand_in_0123456789";
                };
        return tree.store(tracking.tracker(tracker, clock), tokens, clock)
                .open(
                        StandInBoard.PROJECT,
                        project,
                        () -> {
                            final long started = clock.nanos();
                            clock.pass(tracking.files());
                            tracker.spend("helper files", clock.nanos() - started);
                            return project;
                        });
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
        tracker.take();
        tracker.takeSpent();
        tree.takeLines();
    }

    MockHttpServletResponse send(
            final String method, final String path, final List<String> ids, final String body)
            throws Exception {
        final MockHttpServletResponse answer = answered(method, path, ids, body);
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
        return tracker.takeSpent();
    }

    List<MeasureTree.Line> lines() {
        return tree.takeLines();
    }

    @Override
    public void close() {
        changes.close();
        // Closes the store, whose hold refresh would keep the board and the stand-in alive.
        projects.forgetAll();
        records.close();
    }
}
