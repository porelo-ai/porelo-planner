package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.local.LocalDirectoryStore;
import org.fuin.porelo.planner.store.local.UnforcedDirectories;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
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

    /** The folder a local store's items lie in, or null over the stand-in tracker. */
    private final @Nullable Path items;

    /** What stands at the tracker; over a local store, the board its files began with. */
    final StandInTracker tracker;

    final Projects projects;

    /**
     * Opens the project over the stand-in tracker and reads its board.
     *
     * @param state the folder the work record and the outbox lie in
     */
    ManySavesRig(final Path state) {
        this(new MeasureRig(state, 0), null);
    }

    /**
     * Opens the same project over a local store, the same board laid down as its files.
     *
     * @param state the folder the work record and the items lie in
     */
    static ManySavesRig local(final Path state) {
        final Path items = state.resolve("items");
        return local(state, items, () -> localStore(items));
    }

    /**
     * Opens the same project over a local store whose disk and reads a test steps into.
     *
     * @param state the folder the work record and the items lie in
     * @param disk the disk
     * @param read runs before each read of the project's files
     */
    static ManySavesRig local(
            final Path state, final UnforcedDirectories disk, final Runnable read) {
        return local(state, disk, read, StandInBoard.WORKFLOW);
    }

    /** As {@link #local(Path, UnforcedDirectories, Runnable)}, the project under a workflow. */
    static ManySavesRig local(
            final Path state,
            final UnforcedDirectories disk,
            final Runnable read,
            final Workflow workflow) {
        final Path items = state.resolve("items");
        return local(state, items, () -> disk.store(items, StandInBoard.local(workflow), read));
    }

    private static ManySavesRig local(
            final Path state, final Path items, final Supplier<PlanningStore> store) {
        return over(
                state,
                items,
                held -> {
                    try {
                        Files.createDirectories(
                                items,
                                PosixFilePermissions.asFileAttribute(
                                        PosixFilePermissions.fromString("rwx------")));
                        StandInBoard.lay(held, items);
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                },
                store);
    }

    /**
     * Opens a second planner over the same local directory, with a state of its own, so the two
     * share nothing but the files and their lock.
     *
     * @param state the folder its work record lies in
     */
    ManySavesRig beside(final Path state) {
        final Path same = Objects.requireNonNull(items);
        return over(state, same, held -> {}, () -> localStore(same));
    }

    private static ManySavesRig over(
            final Path state,
            final Path items,
            final Consumer<StandInTracker> laid,
            final Supplier<PlanningStore> store) {
        return new ManySavesRig(
                new MeasureRig(
                        state,
                        0,
                        0,
                        new MeasureRig.Tracking() {
                            @Override
                            public PlanningStore store(final StandInTracker held) {
                                laid.accept(held);
                                return store.get();
                            }
                        }),
                items);
    }

    private static LocalDirectoryStore localStore(final Path items) {
        final TrackedProject project = StandInBoard.local();
        return new LocalDirectoryStore(
                items, PrivateFiles.ofSystem(), project, () -> project, Clock.systemUTC());
    }

    private ManySavesRig(final MeasureRig rig, final @Nullable Path items) {
        this.rig = rig;
        this.items = items;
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
                                        projects, changes, Duration.ofHours(1), new TaskHelds()))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(holds, keys)
                        .build();
    }

    /** Whether the project is kept in a local directory. */
    boolean isLocal() {
        return items != null;
    }

    /** The board of the local directory's files, read by a store of its own. */
    Board readAnew() {
        return localStore(Objects.requireNonNull(items)).board();
    }

    /** The names of the files in the local directory. */
    List<String> fileNames() throws IOException {
        try (Stream<Path> files = Files.list(Objects.requireNonNull(items))) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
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

    /**
     * Takes the result a task handed back, as the planner does at the task's end.
     *
     * @return whether it is taken, or asked again
     */
    ResultTaking.Taken takeResult(final String task, final String offer, final byte[] bytes) {
        return new WorkService(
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
