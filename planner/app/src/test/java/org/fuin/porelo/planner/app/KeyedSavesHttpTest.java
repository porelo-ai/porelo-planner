package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** A save its caller gave a key, over the outbox and the keys on disk. */
class KeyedSavesHttpTest {

    private static final String FORGE = "https://github.com";

    private static final Workflow WORKFLOW =
            new Workflow(List.of("Idea", "Ready", "Finished"), List.of(), List.of("Finished"));

    private static final String KEY = "3f2b8c1e-9a4d-4e6f-b1c2-7d8e9f0a1b2c";

    @TempDir Path state;

    private final StandInTracker tracker =
            new StandInTracker(new VirtualClock(), WORKFLOW.states(), () -> false);

    private MockMvc mvc;

    private ChangesRegistry changes;

    private Projects projects;

    private WorkRecord records;

    @BeforeEach
    void serve() {
        for (final String repository : List.of("porelo-store", "porelo-other")) {
            tracker.labelsBut(repository, 0);
        }
        open();
    }

    /** Opens the project over the files on disk, as a planner that starts does. */
    private void open() {
        final TrackedProject project =
                new TrackedProject(
                        URI.create(FORGE),
                        "example-org",
                        "adapter",
                        ProjectRepository.named(List.of("porelo-store", "porelo-other")),
                        WORKFLOW,
                        "c0ffee0",
                        states -> null,
                        "github",
                        FORGE + "/orgs/example-org/projects/7");
        final TokenHold tokens =
                StoreConfiguration.tokenHold(
                        origin -> "github_pat_http_test_0123456789",
                        Duration.ofSeconds(30),
                        System::nanoTime);
        records = new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime);
        projects =
                TestProjects.of(
                        (name, repository, branch) ->
                                StoreConfiguration.adapters(
                                                tokens,
                                                adapter -> (access, board) -> tracker,
                                                Duration.ofSeconds(5))
                                        .open(name, project, () -> project),
                        records,
                        new RunnerQueues());
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        final CommandQueues queues = new StoreConfiguration().commandQueues(projects.tracker());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes, queues),
                                new EditsController(
                                        BoardService.of(
                                                projects.tracker(),
                                                changes,
                                                queues,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)),
                                new HeldSavesController(
                                        projects.tracker(), changes, projects.tracker()::held))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .addFilters(
                                new KeyedSaves(projects.tracker()::opened, Duration.ofSeconds(20)))
                        .build();
        GivenInTests.give(
                projects, "alpha", "{\"repository\": \"git@example.org:a/porelo-store.git\"}");
    }

    /** Stops the planner and starts it anew over the same files. */
    private void restart() {
        changes.close();
        // Its worker ends first, as at the planner's stop, so it writes no file after the close.
        projects.forgetAll();
        records.close();
        open();
    }

    @AfterEach
    void close() {
        changes.close();
        // Its worker ends first, as at the planner's stop, so it writes no file after the close.
        projects.forgetAll();
        records.close();
    }

    private MockHttpServletResponse create(
            final String key, final String title, final String caller) {
        return sent(
                "/projects/alpha/issues",
                "{\"requestKey\": \""
                        + key
                        + "\", \"repository\": \"porelo-other\", \"title\": \""
                        + title
                        + "\", \"mustBeTrue\": \"It holds.\", \"seen\": {}}",
                caller);
    }

    private MockHttpServletResponse sent(
            final String path, final String body, final String caller) {
        try {
            return mvc.perform(
                            post(URI.create(path))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .requestAttr(
                                            Caller.ATTRIBUTE,
                                            caller.isEmpty() ? Caller.WINDOW : new Caller(caller))
                                    .content(body))
                    .andReturn()
                    .getResponse();
        } catch (final Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    private MockHttpServletResponse state(final String save) throws Exception {
        return mvc.perform(get("/projects/alpha/saves/" + save)).andReturn().getResponse();
    }

    /** The writes of a kind the tracker was asked for since the last time asked. */
    private long asked(final String kind) {
        return tracker.take().stream()
                .filter(StandInTracker.Request::write)
                .flatMap(request -> request.batches().stream())
                .flatMap(List::stream)
                .filter(command -> command.startsWith(kind + " "))
                .count();
    }

    @Test
    void aCreateSentTwiceWithOneKeyMakesOneIssueAlsoAfterARestart() throws Exception {
        // Harm: a caller whose answer was lost sends its save again and the issue stands twice.
        final MockHttpServletResponse first = create(KEY, "An idea", "");
        assertThat(first.getStatus()).as("the first call").isEqualTo(201);

        final MockHttpServletResponse again = create(KEY, "An idea", "");
        restart();
        final MockHttpServletResponse later = create(KEY, "An idea", "");

        for (final MockHttpServletResponse repeat : List.of(again, later)) {
            assertThat(repeat.getStatus()).as("the repeat's status").isEqualTo(201);
            assertThat(repeat.getContentAsString())
                    .as("the first call's answer")
                    .isEqualTo(first.getContentAsString());
            assertThat(repeat.getContentType()).isEqualTo(first.getContentType());
        }
        assertThat(asked("CreateIssue")).as("the issues made").isEqualTo(1);
    }

    @Test
    void theFirstKeyedCallOfAProjectNotOpenedYetIsTaken() {
        // Harm: a caller told that a project keeps no keys, which the next call then finds it does.
        projects.opensUnknown("git@example.org:a/porelo-store.git", "main");

        assertThat(
                        sent(
                                        "/projects/beta/issues",
                                        "{\"requestKey\": \"first\", \"repository\": \"porelo-other\","
                                                + " \"title\": \"First\", \"mustBeTrue\": \"It"
                                                + " holds.\", \"seen\": {}}",
                                        "")
                                .getStatus())
                .isEqualTo(201);
    }

    @Test
    void aKeyWithOtherContentOrFromAnotherCallerIsRefusedAndWritesNothing() throws Exception {
        // Harm: a caller takes another save's answer for its own, so its save is lost unseen.
        create(KEY, "An idea", "task:alpha:one");
        asked("CreateIssue");

        final MockHttpServletResponse other = create(KEY, "Another idea", "task:alpha:one");
        final MockHttpServletResponse stranger = create(KEY, "An idea", "task:alpha:two");

        for (final MockHttpServletResponse refused : List.of(other, stranger)) {
            assertThat(refused.getStatus()).isEqualTo(409);
            assertThat(refused.getContentAsString())
                    .contains("\"type\":\"urn:porelo-planner:RequestKeyReused\"", KEY);
        }
        assertThat(asked("CreateIssue")).as("the issues made").isZero();
        assertThat(create("another-key", "An idea", "task:alpha:one").getStatus())
                .as("the same content under a key of its own")
                .isEqualTo(201);
        assertThat(asked("CreateIssue")).as("the issues made").isEqualTo(1);
    }

    @Test
    void aCommentSentTwiceWithOneKeyIsWrittenOnce() throws Exception {
        // Harm: a comment stands twice, since no version of its issue tells the second one.
        create(KEY, "An idea", "");
        final String path = "/projects/alpha/issues/porelo-other%231/comments";
        final String body = "{\"requestKey\": \"a-comment\", \"text\": \"Seen.\"}";

        assertThat(sent(path, body, "").getStatus()).as("the first call").isEqualTo(204);
        assertThat(sent(path, body, "").getStatus()).as("the repeat").isEqualTo(204);

        assertThat(asked("AddComment")).as("the comments written").isEqualTo(1);
    }

    @Test
    void aRepeatWhileTheFirstCallRunsWaitsForItsAnswer() throws Exception {
        // Harm: an impatient caller's second call runs beside the first and both write.
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        tracker.gate(
                request -> {
                    if (request.write()) {
                        reached.countDown();
                        try {
                            release.await(20, TimeUnit.SECONDS);
                        } catch (final InterruptedException stopped) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
        final CompletableFuture<MockHttpServletResponse> first =
                CompletableFuture.supplyAsync(() -> create(KEY, "An idea", ""));
        assertThat(reached.await(10, TimeUnit.SECONDS))
                .as("the first call at the tracker")
                .isTrue();

        final CompletableFuture<MockHttpServletResponse> repeat =
                CompletableFuture.supplyAsync(() -> create(KEY, "An idea", ""));
        assertThat(state(KEY).getContentAsString()).contains("\"state\":\"SAVING\"");
        assertThat(repeat.isDone()).as("the repeat answered before the first").isFalse();
        release.countDown();

        final String answer = first.get(20, TimeUnit.SECONDS).getContentAsString();
        assertThat(repeat.get(20, TimeUnit.SECONDS).getContentAsString()).isEqualTo(answer);
        assertThat(asked("CreateIssue")).as("the issues made").isEqualTo(1);
    }

    @Test
    void aSavesStateIsReadByItsKeyAndAKeyNeverTakenIsTold() throws Exception {
        // Harm: a caller without an answer cannot tell a save that stands from one never sent, and
        // sends it twice or gives it up.
        create(KEY, "An idea", "");

        final MockHttpServletResponse known = state(KEY);
        assertThat(known.getStatus()).isEqualTo(200);
        assertThat(known.getContentAsString())
                .contains("\"state\":\"SAVED\"")
                .as("no item without an id")
                .doesNotContain("\"\"");

        final MockHttpServletResponse never = state("never-sent");
        assertThat(never.getStatus()).isEqualTo(404);
        assertThat(never.getContentAsString()).contains("urn:porelo-planner:NeverTaken");
    }

    @Test
    void aKeyWhoseSaveWasLetGoIsNotToldAsSaved() throws Exception {
        // Harm: a save the person dropped is told as saved, and nobody writes it any more.
        final KeptKeys keys = projects.tracker().held("alpha").keys();
        final KeptKeys.Call call = ((KeptKeys.Taken.Free) keys.take("dropped", "", "p")).call();
        call.hands("a0000000-0000-4000-8000-000000000001");
        call.wrote();
        call.ends(202, "application/json", "{}", group -> false);

        final MockHttpServletResponse dropped = state("dropped");

        assertThat(dropped.getStatus()).as(dropped.getContentAsString()).isEqualTo(410);
        assertThat(dropped.getContentAsString()).contains("urn:porelo-planner:NoLongerKept");
    }

    @Test
    void aKeyWhosePlannerStoppedBeforeItSentAnythingIsToldAsNeverTaken() throws Exception {
        // Harm: a save nothing was sent of is told as saved, and is lost.
        projects.tracker().held("alpha").keys().take("stopped", "", "p");
        restart();

        final MockHttpServletResponse never = state("stopped");

        assertThat(never.getStatus()).as(never.getContentAsString()).isEqualTo(404);
        assertThat(never.getContentAsString()).contains("urn:porelo-planner:NeverTaken");
    }

    @Test
    void aKeyWhosePlannerStoppedBetweenTwoStagesIsNotToldAsSaved() throws Exception {
        // Harm: a move that stands in a stage is told as moved to its last state.
        final KeptKeys keys = projects.tracker().held("alpha").keys();
        final KeptKeys.Call call = ((KeptKeys.Taken.Free) keys.take("staged", "", "p")).call();
        final String stage = "a0000000-0000-4000-8000-000000000002";
        call.answerTells();
        call.hands(stage);
        projects.tracker().held("alpha").wroteOnCall(stage, "r1", List.of("porelo-other#1"), null);
        restart();

        final MockHttpServletResponse stopped = state("staged");

        assertThat(stopped.getContentAsString()).contains("urn:porelo-planner:SaveNotTold");
    }

    @Test
    void aKeyOnAPathSpelledOtherwiseIsRefusedAndNeverDropped() throws Exception {
        // Harm: the call is served with its key dropped, and the repeat writes the save again.
        for (final String path :
                List.of("/projects/alpha/issues;a=b", "/projects/alpha/%69ssues")) {
            final MockHttpServletResponse refused =
                    sent(
                            path,
                            "{\"requestKey\": \"a-key\", \"repository\": \"porelo-other\","
                                    + " \"title\": \"An idea\", \"mustBeTrue\": \"It"
                                    + " holds.\", \"seen\": {}}",
                            "");

            assertThat(refused.getStatus()).as(path).isEqualTo(400);
        }
        assertThat(asked("CreateIssue")).as("the issues made").isZero();
    }

    @Test
    void aMoveOfSeveralIssuesSentTwiceMovesNoneTwiceAndTellsTheRefusedOneAgain() throws Exception {
        // Harm: a batch partly refused is sent again after a lost answer, and the issues that moved
        // are moved over whatever a person did to them since.
        for (int i = 1; i <= 3; i++) {
            create("issue-" + i, "Idea " + i, "");
        }
        tracker.take();
        final String body =
                "{\"requestKey\": \"a-batch\", \"moves\": ["
                        + "{\"issue\": \"porelo-other#1\", \"to\": \"Ready\"},"
                        + "{\"issue\": \"porelo-other#2\", \"to\": \"Ready\"},"
                        + "{\"issue\": \"porelo-other#3\", \"to\": \"Ready\"},"
                        + "{\"issue\": \"porelo-other#99\", \"to\": \"Ready\"}]}";

        final MockHttpServletResponse first = sent("/projects/alpha/states", body, "");
        assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(202);
        assertThat(first.getContentAsString()).contains("QUEUED", "REFUSED");
        SaveEnds.ended(mvc, "alpha", "a-batch");
        final long writes = tracker.take().stream().filter(StandInTracker.Request::write).count();

        final MockHttpServletResponse again = sent("/projects/alpha/states", body, "");

        assertThat(writes).as("the first call's writes").isPositive();
        assertThat(again.getStatus()).isEqualTo(202);
        assertThat(again.getContentAsString()).isEqualTo(first.getContentAsString());
        assertThat(tracker.take())
                .as("the writes of the repeat")
                .noneMatch(StandInTracker.Request::write);
    }

    @Test
    void aRefusalThatWroteNothingFreesTheKey() throws Exception {
        // Harm: a call refused for a passing cause is refused under its key for ever.
        final String wrong =
                "{\"requestKey\": \""
                        + KEY
                        + "\", \"repository\": \"porelo-none\", \"title\": \"An idea\","
                        + " \"mustBeTrue\": \"It holds.\", \"seen\": {}}";
        assertThat(sent("/projects/alpha/issues", wrong, "").getStatus())
                .as("a repository the project does not have")
                .isBetween(400, 499);

        assertThat(create(KEY, "An idea", "").getStatus()).as("the key used now").isEqualTo(201);
    }

    @Test
    void aSaveTheDiskRefusedIsToldUnsavedAndItsKeyWritesItOnceLater() throws Exception {
        // Harm: a save that never reached the disk is taken for one that may stand and is given
        // up, or the same key writes it twice.
        create("first", "First idea", "");
        asked("CreateIssue");
        final Path outbox;
        try (var files = Files.walk(state)) {
            outbox =
                    files.filter(each -> each.endsWith(CommandOutbox.FILE))
                            .findFirst()
                            .orElseThrow();
        }
        final var own = Files.getPosixFilePermissions(outbox);
        Files.setPosixFilePermissions(
                outbox, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"));

        final MockHttpServletResponse refused = create(KEY, "An idea", "");

        assertThat(refused.getStatus()).isEqualTo(503);
        assertThat(refused.getContentAsString())
                .contains(
                        "urn:porelo-planner:SavesUnavailable",
                        "\"project\":\"alpha\"",
                        "\"nothingSaved\":true");
        assertThat(state(KEY).getContentAsString())
                .as("the key is free")
                .contains("urn:porelo-planner:NeverTaken");
        Files.setPosixFilePermissions(outbox, own);
        assertThat(create(KEY, "An idea", "").getStatus()).as("sent again").isEqualTo(201);
        assertThat(create(KEY, "An idea", "").getStatus()).as("and again").isEqualTo(201);
        assertThat(asked("CreateIssue")).as("the issues made").isEqualTo(1);
    }

    @Test
    void aKeyWhoseFileIsTornKeepsTheProjectShut() throws Exception {
        // Harm: a key that cannot be read passes for free, and its save is written again.
        create(KEY, "An idea", "");
        changes.close();
        // Its worker ends first, as at the planner's stop, so it writes no file after the close.
        projects.forgetAll();
        records.close();
        try (var files = Files.walk(state)) {
            for (final Path file :
                    files.filter(each -> each.getFileName().toString().startsWith("key-"))
                            .toList()) {
                Files.writeString(file, "{");
            }
        }
        asked("CreateIssue");

        assertThatThrownBy(this::open)
                .as("the project opened over a torn key")
                .isInstanceOf(org.fuin.porelo.planner.core.WorkRefusal.class)
                .hasMessageContaining("keys cannot be read");
        assertThat(asked("CreateIssue")).as("the issues made").isZero();
    }
}
