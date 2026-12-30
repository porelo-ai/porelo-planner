package org.fuin.porelo.planner.app;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tracker's side put together by itself, over a project kept in a local directory, and each of
 * its operations called once over HTTP. It runs in the class loader of {@link TrackerAloneTest},
 * which refuses the planner's classes, and names none itself.
 */
final class TrackerAlone {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String ALPHA = "/projects/alpha";

    private final Map<String, String> answers = new LinkedHashMap<>();

    /** Each controller by itself, so one that cannot be loaded hides no other. */
    private final List<MockMvc> served = new ArrayList<>();

    private final AtomicBoolean fails = new AtomicBoolean();

    private final PlanningStore store;

    /** Whether the queue's worker is still on a save. */
    private Predicate<String> worked = save -> false;

    private TrackerAlone(final PlanningStore store) {
        this.store = store;
    }

    /**
     * Calls every operation.
     *
     * @param temp an empty folder
     * @return by operation, or by part that could not be put together, why it does not work; empty
     *     for one that does
     */
    static Map<String, String> drive(final Path temp) throws Exception {
        final Path data =
                Files.createDirectory(
                        temp.resolve("data"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwxr-xr-x")));
        final Map<String, String> environment =
                Map.of(
                        "HOME",
                        temp.toString(),
                        "XDG_DATA_HOME",
                        data.toString(),
                        "XDG_STATE_HOME",
                        temp.resolve("state").toString());
        final ItemsDirectories directories =
                new ItemsDirectories(PrivateFiles.ofSystem(), environment);
        final TrackedProject project =
                new TrackedProject(
                        null,
                        "",
                        "local",
                        ProjectRepository.named(List.of("engine")),
                        new Workflow(
                                        List.of("Backlog", "Building", "Review", "Finished"),
                                        List.of(),
                                        List.of("Finished"),
                                        List.of("Building", "Review"))
                                .marked(List.of("Building"), "Review"),
                        "files",
                        states -> states.isEmpty() ? "Backlog" : states.getFirst());
        final PlanningStore local =
                new LocalDirectoryStores(
                                PrivateFiles.ofSystem(),
                                environment,
                                Clock.systemUTC(),
                                directories)
                        .open("alpha", project, () -> project);
        final TrackerAlone alone = new TrackerAlone(local);
        final TrackerProjects projects =
                new TrackerProjects(
                        (name, repository, branch) ->
                                new TrackerProjects.Opened(queued(alone.failing(offering(local)))),
                        new ProjectFiles(
                                environment,
                                false,
                                PrivateFiles.ofSystem(),
                                Duration.ofSeconds(5),
                                ""),
                        new RunnerQueues(),
                        TrackerTells.aside());
        projects.put("alpha", "git@example.org:a/engine.git", null);
        final ChangesRegistry changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        try {
            alone.worked = save -> projects.held("alpha").working(save).isPresent();
            final CommandQueues queues =
                    (name, at) -> new CallerQueue(name, projects.queue(name, at));
            final Callable<BoardService> edits =
                    () ->
                            BoardService.of(
                                    projects, changes, queues, Problems.ITEMS, CallBudget.DEFAULT);
            alone.serve(projects, () -> new BoardController(projects, changes, queues));
            alone.serve(projects, () -> new EditsController(edits.call()));
            alone.serve(projects, () -> new BoardChangeController(projects, changes, edits.call()));
            alone.serve(projects, () -> new FieldsOfManyController(projects, changes));
            alone.serve(projects, () -> new HeldSavesController(projects, changes, projects::held));
            alone.serve(projects, () -> new TrackerController(projects, directories));
            alone.serve(projects, () -> new TrackerQueryController(new BoardReads(projects)));
            alone.serve(projects, () -> new AgentReadsController(projects));
            alone.serve(
                    projects,
                    () ->
                            new AttachmentsController(
                                    new AttachmentsService(projects, edits.call()),
                                    TransferFolder.open(
                                            Files.createDirectory(
                                                    temp.resolve("sockets"),
                                                    PosixFilePermissions.asFileAttribute(
                                                            PosixFilePermissions.fromString(
                                                                    "rwx------"))),
                                            PrivateFiles.ofSystem())));
            alone.calls();
        } finally {
            changes.close();
            projects.stopping();
            projects.close();
        }
        return alone.answers;
    }

    /** The store as the queue writes it, whose next write fails while that is asked for. */
    private PlanningStore failing(final PlanningStore local) {
        final InvocationHandler through =
                (proxy, method, args) -> {
                    if (method.getName().equals("write") && fails.getAndSet(false)) {
                        throw new StoreException.Unreadable("engine", "the write fails here");
                    }
                    return through(local, method, args);
                };
        return made(PlanningStore.class, through);
    }

    /** The store with what a local directory does not offer, so those operations are driven too. */
    private static PlanningStore offering(final PlanningStore local) {
        return made(
                PlanningStore.class,
                (proxy, method, args) ->
                        switch (method.getName()) {
                            case "comment" -> null;
                            // Written by this store, so that its own call for a comment is taken.
                            case "write", "writeAlone" ->
                                    InvocationHandler.invokeDefault(proxy, method, args);
                            case "addsUnlistedIssues" -> true;
                            case "addUnlistedIssue", "refreshItem" -> local.board();
                            case "finishedStories" -> List.of();
                            default -> through(local, method, args);
                        });
    }

    /** The store told as one whose saves go through an outbox, while its project opens. */
    private static PlanningStore queued(final PlanningStore store) {
        final AtomicBoolean opens = new AtomicBoolean(true);
        return made(
                PlanningStore.class,
                (proxy, method, args) ->
                        method.getName().equals("tracker") && opens.getAndSet(false)
                                ? Tracker.adapter("github", "GitHub")
                                : through(store, method, args));
    }

    private static Object through(final Object to, final Method method, final Object[] args)
            throws Throwable {
        try {
            return method.invoke(to, args);
        } catch (final InvocationTargetException failed) {
            throw failed.getCause();
        }
    }

    /** Puts each stand-in into this package, whose own types its methods name. */
    interface Here {}

    private static <T> T made(final Class<T> type, final InvocationHandler handler) {
        return type.cast(
                Proxy.newProxyInstance(
                        TrackerAlone.class.getClassLoader(),
                        new Class<?>[] {type, Here.class},
                        handler));
    }

    /** What a part that is asked nothing answers: an empty one of the kind it is asked for. */
    private static Object nothing(final Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == Object.class) {
            return "";
        }
        return type.isInterface()
                ? made(type, (proxy, method, args) -> nothing(method.getReturnType()))
                : null;
    }

    private void serve(final BoardProjects projects, final Callable<Object> controller) {
        try {
            served.add(
                    MockMvcBuilders.standaloneSetup(controller.call())
                            .setMessageConverters(AnswerMvc.converters())
                            .setControllerAdvice(new Problems(projects))
                            .build());
        } catch (final Exception | LinkageError failed) {
            final String part = why(failed);
            answers.merge("a controller", part, (one, other) -> one + "; " + other);
        }
    }

    /** One operation, with the status it answers when it works. */
    private JsonNode call(
            final String operation,
            final int expected,
            final String method,
            final String path,
            final String body) {
        JsonNode answer = JSON.createObjectNode();
        String why = "no controller serves it";
        for (final MockMvc mvc : served) {
            try {
                final var sent =
                        request(
                                HttpMethod.valueOf(method),
                                URI.create(ALPHA + path.replace("#", "%23")));
                sent.requestAttr(
                        AttachedFile.ATTRIBUTE, new AttachedFile(Path.of("a.png"), "image/png"));
                if (!body.isEmpty()) {
                    sent.contentType(MediaType.APPLICATION_JSON).content(body);
                }
                final var ended = mvc.perform(sent).andReturn();
                if (ended.getHandler() == null) {
                    continue;
                }
                final var response = ended.getResponse();
                final String text = response.getContentAsString();
                why =
                        response.getStatus() == expected
                                ? ""
                                : "answered " + response.getStatus() + ": " + text;
                if (!text.isEmpty()) {
                    answer = JSON.readTree(text);
                }
            } catch (final Exception | LinkageError failed) {
                why = why(failed);
            }
            break;
        }
        answers.merge(operation, why, (one, other) -> one.isEmpty() ? other : one);
        return answer;
    }

    private static String why(final Throwable failed) {
        Throwable last = failed;
        while (last.getCause() != null) {
            last = last.getCause();
        }
        return last.toString();
    }

    private void calls() throws Exception {
        final String first = created("The first");
        final String second = created("The second");
        final JsonNode story =
                call(
                        "createStory",
                        201,
                        "POST",
                        "/stories",
                        "{\"idea\": {\"story\": {\"title\": \"A story\", \"gain\": \"Data kept\","
                                + " \"test\": \"Read it\", \"priority\": \"High\"}, \"issues\":"
                                + " [{\"repository\": \"engine\", \"title\": \"A part\","
                                + " \"mustBeTrue\": \"It holds.\", \"worker\": \"Agent\"}]},"
                                + " \"seen\": {}}");
        final String id =
                store.board().stories().isEmpty()
                        ? story.path("story").asString("ST1")
                        : store.board().stories().getFirst().id();

        call("getWorkflow", 200, "GET", "/workflow", "");
        call("listStories", 200, "GET", "/stories", "");
        call("listFinishedStories", 200, "GET", "/stories/finished?after=2026-01-01", "");
        call("getStory", 200, "GET", "/stories/" + id, "");
        call("listStoryIssues", 200, "GET", "/stories/" + id + "/issues", "");
        call("listIssues", 200, "GET", "/issues?story=none", "");
        call("getIssue", 200, "GET", "/issues/" + first, "");
        call("getIssueParts", 200, "GET", "/issues/" + first + "/parts", "");
        call("getOutline", 200, "GET", "/outline", "");
        call("listBreaches", 200, "GET", "/breaches", "");
        call("searchItems", 200, "GET", "/search?words=first", "");
        call("queryTracker", 200, "POST", "/query", "{\"text\": \"SELECT id FROM issues\"}");
        call("refreshProject", 200, "POST", "/refresh", "");
        call("refreshItem", 200, "POST", "/items/" + first + "/refresh", "");

        call(
                "setStoryIssues",
                200,
                "PUT",
                "/stories/" + id + "/issues",
                "{\"issues\": " + issues(id, first, second) + ", " + seen(id, first, second) + "}");
        call(
                "setStoryText",
                200,
                "PUT",
                "/stories/" + id + "/text",
                "{\"title\": \"Another story\", " + seen(id) + "}");
        call(
                "setPriority",
                200,
                "PUT",
                "/stories/" + id + "/priority",
                "{\"priority\": \"Highest\", " + seen(id) + "}");
        call(
                "setIssueText",
                200,
                "PUT",
                "/issues/" + first + "/text",
                "{\"title\": \"Another first\", " + seen(first) + "}");
        call(
                "setIssueFields",
                200,
                "PUT",
                "/issues/" + first + "/fields",
                "{\"size\": \"M\", " + seen(first) + "}");
        call(
                "setWorker",
                200,
                "PUT",
                "/issues/" + first + "/worker",
                "{\"worker\": \"MANUAL\", " + seen(first) + "}");
        call(
                "setBlockedBy",
                200,
                "PUT",
                "/issues/" + second + "/blockedBy",
                "{\"blockedBy\": [\"" + first + "\"], " + seen(second) + "}");
        call(
                "setFieldsOfMany",
                200,
                "PUT",
                "/fields",
                "{\"issues\": [{\"issue\": \"" + first + "\", \"size\": \"S\"}]}");
        call(
                "applyBoardChange",
                200,
                "POST",
                "/changes",
                "{\"updates\": [{\"issue\": \"" + first + "\", \"title\": \"A third name\"}]}");
        call("comment", 204, "POST", "/issues/" + first + "/comments", "{\"text\": \"A word.\"}");
        // No issue stands outside the project, so the tracker answers that this one is not offered.
        call(
                "addUnlistedIssue",
                404,
                "POST",
                "/items",
                "{\"issue\": \"" + first + "\", " + seen(first) + "}");

        // A local directory takes no files, so each is answered as not offered.
        final String files = "/items/" + first + "/attachments";
        final String version = "version=" + "0".repeat(64);
        call("attachFile", 501, "POST", files + "?name=a.png&" + version, "");
        call("fetchAttachment", 501, "GET", files + "/a", "");
        call("removeAttachment", 501, "DELETE", files + "/a?" + version, "");

        moves(first);
        corrections(first);
        saves(second);
        call(
                "setItemsDirectory",
                200,
                "PUT",
                "/tracker/items",
                "{\"directory\": null, \"seen\": {}}");
    }

    private String created(final String title) {
        final JsonNode made =
                call(
                        "createIssue",
                        201,
                        "POST",
                        "/issues",
                        "{\"repository\": \"engine\", \"title\": \""
                                + title
                                + "\", \"mustBeTrue\": \"It holds.\", \"seen\": {}}");
        return made.path("issue").asString(made.path("id").asString("EN1"));
    }

    private void moves(final String issue) throws Exception {
        final String move = "\"moves\": [{\"issue\": \"" + issue + "\", \"to\": \"Building\"}]";
        final JsonNode preview =
                call("previewMoves", 200, "POST", "/moves/preview", "{" + move + "}");
        final JsonNode queued =
                call(
                        "saveMoves",
                        202,
                        "POST",
                        "/moves",
                        "{"
                                + move
                                + ", \"digest\": \""
                                + preview.path("digest").asString("")
                                + "\", "
                                + seen(issue)
                                + "}");
        ended(queued);
        final JsonNode moved =
                call(
                        "moveIssues",
                        202,
                        "POST",
                        "/states",
                        "{\"moves\": [{\"issue\": \"" + issue + "\", \"to\": \"Review\"}]}");
        ended(moved);
    }

    /**
     * No warning stands on the issue, so the tracker answers that the correction is not offered.
     */
    private void corrections(final String issue) {
        final String asked =
                "\"issue\": \"" + issue + "\", \"warning\": \"NoPriority\", \"choice\": \"High\"";
        final JsonNode preview =
                call("previewCorrection", 422, "POST", "/corrections/preview", "{" + asked + "}");
        call(
                "saveCorrection",
                422,
                "POST",
                "/corrections",
                "{"
                        + asked
                        + ", \"digest\": \""
                        + preview.path("digest").asString("0".repeat(64))
                        + "\", "
                        + seen(issue)
                        + "}");
    }

    /** Two saves the store fails are held: one is sent again, one dropped. */
    private void saves(final String issue) throws Exception {
        final String first = held(issue);
        call("listHeldSaves", 200, "GET", "/saves", "");
        call("resendSave", 200, "POST", "/saves/" + first + "/resend", "");
        final String second = held(issue);
        call("dropSave", 204, "DELETE", "/saves/" + second, "");
    }

    private String held(final String issue) throws Exception {
        final String now = store.board().issue(issue).orElseThrow().state();
        final String to = now.equals("Backlog") ? "Building" : "Backlog";
        fails.set(true);
        final JsonNode queued =
                call(
                        "moveIssues",
                        202,
                        "POST",
                        "/states",
                        "{\"moves\": [{\"issue\": \"" + issue + "\", \"to\": \"" + to + "\"}]}");
        ended(queued);
        final String save = queued.path("save").asString("none");
        // Told as held just before the worker lets go of it: until then a resend or a drop is
        // refused.
        final long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (worked.test(save) && System.nanoTime() - until < 0) {
            Thread.sleep(10);
        }
        if (worked.test(save)) {
            answers.put("getSave", "the worker is still on the held save " + save);
        }
        return save;
    }

    /** Asks for a save's state until it ended. */
    private void ended(final JsonNode queued) throws Exception {
        final long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        String state;
        do {
            state =
                    call(
                                    "getSave",
                                    200,
                                    "GET",
                                    "/saves/" + queued.path("save").asString("none"),
                                    "")
                            .path("state")
                            .asString("none");
            if (state.equals("SAVED") || state.equals("HELD") || state.equals("none")) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() - until < 0);
        answers.put("getSave", "the save stays " + state);
    }

    private String issues(final String story, final String... more) {
        final List<String> ids =
                new ArrayList<>(
                        store.board().story(story).map(each -> each.issues()).orElse(List.of()));
        ids.addAll(List.of(more));
        return JSON.writeValueAsString(ids);
    }

    private String seen(final String... ids) {
        final Map<String, Object> versions = new LinkedHashMap<>();
        final var board = store.board();
        for (final String id : ids) {
            board.issue(id).ifPresent(issue -> versions.put(id, issue.version().value()));
            board.story(id).ifPresent(story -> versions.put(id, story.version().value()));
        }
        return "\"seen\": " + JSON.writeValueAsString(versions);
    }
}
