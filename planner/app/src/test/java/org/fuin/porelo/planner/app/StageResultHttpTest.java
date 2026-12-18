package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class StageResultHttpTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String READINESS = "Backlog check";

    private MockMvc mvc;

    private ChangesRegistry changes;

    private Store store;

    private Projects projects;

    private final org.fuin.porelo.planner.core.porelo.FakeTaskResults porelo =
            new org.fuin.porelo.planner.core.porelo.FakeTaskResults();

    private org.fuin.porelo.planner.core.ResultTaking taking;

    private WorkService service;

    /** What each hand-in found the offer's status to be when it was taken. */
    private final List<String> statusAtHandIn = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void serveARealRunOverAFakeStore() {
        store = new Store();
        serve();
    }

    private void serve() {
        projects = new Projects((p, r, b) -> store);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service = new WorkService(projects, changes);
        taking =
                new org.fuin.porelo.planner.core.ResultTaking(
                        porelo, PlanRequests::resultFromBytes, service::takeStageResult);
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                RunOperations.over(projects, changes),
                                new EditsController(
                                        BoardService.of(
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)),
                                new FieldsOfManyController(projects, changes))
                        .setControllerAdvice(new Problems(projects))
                        .build();
    }

    @AfterEach
    void closeTheFollower() {
        changes.close();
    }

    @Test
    void aHandedInResultIsSavedOnceAndAnsweredWithTheIssueInItsDoneState() throws Exception {
        // Prevents an issue counted analyzed whose store holds no plan, and a result saved twice
        // when the window hands it in again.
        final String offer = started();

        final JsonNode saved = call("/tasks/analyze/result", handIn(offer, "M"), 200);
        final JsonNode again = call("/tasks/analyze/result", handIn(offer, "XL"), 200);

        assertThat(saved.path("outcome").asString()).as("the outcome").isEqualTo("SAVED");
        assertThat(saved.at("/issues/0/state").asString())
                .as("the issue in the rule's done state")
                .isEqualTo("Analyzed");
        assertThat(saved.path("revision").asString())
                .as("the board's revision after the save")
                .isEqualTo(store.board().revision().value());
        assertThat(again).as("the replay answers the same").isEqualTo(saved);
        assertThat(store.results).as("one save").hasSize(1);
        assertThat(store.results.getFirst().issues().getFirst().size())
                .as("the first hand-in's size")
                .isEqualTo("M");
    }

    @Test
    void aMalformedResultIsRefusedNamingItsFieldsAndSavesNothing() throws Exception {
        // Prevents a result the store cannot hold being saved, or a refusal the window cannot read.
        final String offer = started();
        final ObjectNode body = (ObjectNode) JSON.readTree(handIn(offer, "XXL"));
        ((ObjectNode) body.at("/result/issues/0")).put("extra", "x");

        final JsonNode refused = call("/tasks/analyze/result", body.toString(), 422);

        assertThat(refused.path("type").asString())
                .as("the refusal")
                .isEqualTo("urn:porelo-planner:ResultRefused");
        final List<String> faults = new ArrayList<>();
        refused.at("/parameters/faults").forEach(f -> faults.add(f.asString()));
        assertThat(faults)
                .as("each fault names its field")
                .anySatisfy(
                        f -> assertThat(f).as("the size's fault").startsWith("issues[0].size: "))
                .anySatisfy(f -> assertThat(f).as("the member's fault").startsWith("issues[0]: "));
        assertThat(store.results).as("nothing is saved").isEmpty();
        assertThat(call("/tasks/analyze/result", handIn(offer, "M"), 422).at("/parameters/faults"))
                .as("the replay answers the same refusal")
                .isEqualTo(refused.at("/parameters/faults"));
    }

    // Harm: a ready that is no boolean read as an answer, or refused with its fault said twice.
    @Test
    void aReadyThatIsNoBooleanIsRefusedOnceAndAReadinessMemberOutsideACheckIsNamed()
            throws Exception {
        final String offer = started();
        final ObjectNode body = (ObjectNode) JSON.readTree(handIn(offer, "M"));
        ((ObjectNode) body.at("/result/issues/0")).put("ready", "yes");

        final JsonNode refused = call("/tasks/analyze/result", body.toString(), 422);

        final List<String> faults = new ArrayList<>();
        refused.at("/parameters/faults").forEach(f -> faults.add(f.asString()));
        assertThat(faults)
                .as("the ready fault once, and the member named outside a readiness check")
                .contains(
                        "issues[0].ready: It must be true or false.",
                        "issues[0]: Only a readiness check names ready, lacks and why.")
                .filteredOn(f -> f.startsWith("issues[0].ready"))
                .hasSize(1);
        assertThat(store.results).as("nothing is saved").isEmpty();
    }

    // Harm: a readiness check's result over HTTP moving every issue to the backlog, or losing why
    // the one not ready went back.
    @Test
    void aReadinessResultMovesTheReadyIssueAndReturnsTheOtherWithItsReason() throws Exception {
        readinessStore();
        final String offer = started(READINESS, "check");

        final JsonNode saved = call("/tasks/check/result", readinessHandIn(offer, "false"), 200);

        assertThat(saved.path("outcome").asString()).as("the outcome").isEqualTo("SAVED");
        assertThat(store.results)
                .as("one save of both verdicts")
                .singleElement()
                .satisfies(
                        result ->
                                assertThat(result.verdicts())
                                        .containsExactly(
                                                new StageResult.Verdict(
                                                        "AA1", READINESS, "Backlog", null),
                                                new StageResult.Verdict(
                                                        "AA2",
                                                        READINESS,
                                                        "Estimated",
                                                        "Not ready: it lacks a plan. No plan"
                                                                + " section.")));
        assertThat(List.of(store.state("AA1"), store.state("AA2")))
                .as("the ready one in the backlog, the other back")
                .containsExactly("Backlog", "Estimated");
    }

    // Harm: a ready that is no boolean on a readiness check read as an answer, or its fault said
    // twice, once by the reader and once by the check.
    @Test
    void aReadyThatIsNoBooleanOnAReadinessCheckIsRefusedWithOneFault() throws Exception {
        readinessStore();
        final String offer = started(READINESS, "check");

        final JsonNode refused = call("/tasks/check/result", readinessHandIn(offer, "\"no\""), 422);

        final List<String> faults = new ArrayList<>();
        refused.at("/parameters/faults").forEach(f -> faults.add(f.asString()));
        assertThat(faults)
                .as("the ready fault, once")
                .contains("issues[1].ready: It must be true or false.")
                .filteredOn(f -> f.startsWith("issues[1].ready"))
                .hasSize(1);
        assertThat(store.results).as("nothing is saved").isEmpty();
        assertThat(List.of(store.state("AA1"), store.state("AA2")))
                .as("both stay at the check")
                .containsExactly(READINESS, READINESS);
    }

    private void readinessStore() {
        changes.close();
        store = Store.readiness();
        serve();
    }

    // Prevents a malformed envelope from being recorded as the offer's outcome, so the window's
    // proper hand-in afterwards would be refused for good.
    // Harm: a stage's end taken before its result, so the run goes on with no outcome and the
    // issues never move; or a failed task's result never read.
    @Test
    void aTaskEndingDoneOrFailedHasItsResultTakenBeforeItsEndIsTold() throws Exception {
        for (final var end :
                List.of(
                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                        org.fuin.porelo.planner.core.TaskRecord.End.FAILED)) {
            statusAtHandIn.clear();
            store = new Store();
            serve();
            final String offer = started("In analysis", "box");
            porelo.script()
                    .then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

            follow(offer, end).changed("project");

            awaitStatus(offer, "ENDED");
            assertThat(statusAtHandIn)
                    .as("%s: the result was taken while the offer still worked", end)
                    .containsExactly("STARTED");
            assertThat(projects.work("project").snapshot().results().get(offer))
                    .as("%s: the outcome is kept", end)
                    .isNotNull();
        }
    }

    // Harm: the result is handed in under the container's name, which no offer is bound to, so a
    // stage whose task runs in a container named otherwise never has its outcome taken.
    @Test
    void aResultIsAskedForByTheContainerAndTakenForTheTaskBoundUnderItsOwnName() throws Exception {
        final String offer = ordered("In analysis");
        call(
                "/tasks/authored/events",
                startedEvent(offer).replace("\"box\"", "\"porelo-ordered_authored\""),
                200);
        porelo.script().then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

        follower(
                        offer,
                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                        new java.util.concurrent.atomic.AtomicInteger(),
                        "porelo-ordered_authored",
                        "authored")
                .changed("project");

        awaitStatus(offer, "ENDED");
        assertThat(porelo.script().calls())
                .as("Porelo is asked for the container's result")
                .containsExactly(java.util.List.of("project", "porelo-ordered_authored"));
        assertThat(projects.work("project").snapshot().results().get(offer))
                .as("the outcome is kept for the offer, bound to the task's own name")
                .isNotNull();
    }

    // Harm: a record whose task identity is gone has its result asked of Porelo on every pass and
    // refused, a retry loop with no end.
    @Test
    void aRecordWithNoNameIsNeitherAskedForItsResultNorRetried() throws Exception {
        final String offer = ordered("In analysis");
        call(
                "/tasks/authored/events",
                startedEvent(offer).replace("\"box\"", "\"porelo-ordered_authored\""),
                200);
        final TaskFollower follower =
                follower(
                        offer,
                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                        new java.util.concurrent.atomic.AtomicInteger(),
                        "porelo-ordered_authored",
                        "");

        follower.changed("project");
        follower.changed("project");
        Thread.sleep(1000);
        follower.close();

        assertThat(porelo.script().calls())
                .as("Porelo is not asked for the result of a task with no name")
                .isEmpty();
        assertThat(status(offer)).as("the offer waits as it was").isEqualTo("STARTED");
    }

    // Harm: a result Porelo did not answer taken as missing, or the end told without it, so a
    // result that is there is lost.
    @Test
    void anUnansweredResultIsAskedAgainAfterTheWaitAndTheEndIsNotTakenMeanwhile() throws Exception {
        final String offer = started("In analysis", "box");
        final var records = new java.util.concurrent.atomic.AtomicInteger();
        final TaskFollower follower =
                follower(offer, org.fuin.porelo.planner.core.TaskRecord.End.DONE, records);
        porelo.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskResults.Result.NoAnswer(),
                        new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

        follower.changed("project");

        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (porelo.script().calls().isEmpty() && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        Thread.sleep(500);
        assertThat(porelo.script().calls()).as("asked once so far").hasSize(1);
        assertThat(status(offer)).as("the end is not told yet").isEqualTo("STARTED");
        assertThat(projects.work("project").snapshot().results().get(offer))
                .as("no outcome is kept for an unanswered result")
                .isNull();

        awaitStatus(offer, "ENDED");
        follower.close();
        assertThat(porelo.script().calls()).as("asked again once").hasSize(2);
        assertThat(projects.work("project").snapshot().results().get(offer))
                .as("the outcome is kept")
                .isNotNull();
    }

    // Harm: a result Porelo holds is lost when a save of its story is in flight, since the refusal
    // of that moment is taken as the offer's outcome and the end goes on without it.
    @Test
    void aResultMetWhileASaveOfItsStoryIsInFlightIsAskedAgainNotTaken() throws Exception {
        final String offer = ordered("In analysis");
        store.moveHeld = new CountDownLatch(1);
        store.moveRelease = new CountDownLatch(1);
        final CompletableFuture<JsonNode> event =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return call("/tasks/analyze/events", startedEvent(offer), 200);
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            assertThat(store.moveHeld.await(10, TimeUnit.SECONDS))
                    .as("the run's save reached the store")
                    .isTrue();
            porelo.script()
                    .then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

            final var outcome = taking.take("project", "analyze", "analyze", offer, false);

            assertThat(outcome)
                    .as("the save in flight is no outcome: the result is asked again")
                    .isEqualTo(org.fuin.porelo.planner.core.ResultTaking.Outcome.AGAIN);
        } finally {
            store.moveRelease.countDown();
        }
        event.get(10, TimeUnit.SECONDS);
        assertThat(projects.work("project").snapshot().results().get(offer))
                .as("nothing was taken as the offer's outcome")
                .isNull();
    }

    // Harm: a client's report of the end of a stage task goes round the wait for its result, so the
    // end is recorded as a task that handed no result.
    @Test
    void aReportedEndOfATaskWhoseResultIsStillToBeTakenIsRefused() throws Exception {
        final String offer = started();

        call(
                "/tasks/analyze/events",
                "{\"offer\":\""
                        + offer
                        + "\",\"event\":\"ENDED\",\"container\":\"box\",\"machine\":\"workstation\","
                        + "\"ended\":{\"at\":\"2026-01-01T00:00:00Z\",\"finished\":true,\"why\":\"\","
                        + "\"answer\":\"Done\",\"unpushed\":0}}",
                409);

        assertThat(status(offer)).as("the offer still works").isEqualTo("STARTED");
    }

    // Harm: the endpoint a task handed its result to answers, so a result goes round Porelo.
    @Test
    void theEndpointATaskHandedItsResultToIsGone() throws Exception {
        final String offer = started();

        final var response =
                mvc.perform(
                                post("/projects/project/tasks/analyze/result")
                                        .contentType("application/json")
                                        .content(handIn(offer, "M")))
                        .andReturn()
                        .getResponse();

        assertThat(response.getStatus()).as("no such endpoint").isEqualTo(404);
    }

    // Harm: a result an agent handed in before its task was stopped is lost, since the stop was
    // taken before Porelo was asked for it.
    @Test
    void aStoppedOrRemovedTaskHasItsResultAskedForAndTakenBeforeItsStopIsTold() throws Exception {
        for (final var end :
                List.of(
                        org.fuin.porelo.planner.core.TaskRecord.End.STOPPED,
                        org.fuin.porelo.planner.core.TaskRecord.End.REMOVED)) {
            statusAtHandIn.clear();
            store = new Store();
            serve();
            final String offer = started("In analysis", "box");
            porelo.script()
                    .then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

            final int before = porelo.script().calls().size();
            follow(offer, end).changed("project");

            awaitStatus(offer, "STOPPED");
            assertThat(porelo.script().calls().subList(before, porelo.script().calls().size()))
                    .as("%s: Porelo is asked for the container's result", end)
                    .containsExactly(List.of("project", "box"));
            assertThat(statusAtHandIn)
                    .as("%s: the result was taken while the offer still worked", end)
                    .containsExactly("STARTED");
            assertThat(projects.work("project").snapshot().results().get(offer))
                    .as("%s: the outcome is kept", end)
                    .isNotNull();
        }
    }

    // Harm: a stopped task Porelo never answers for is asked for ever, so its stage never ends.
    @Test
    void aStoppedTaskWhosResultPoreloNeverAnswersIsAskedABoundedNumberOfTimesThenMissing()
            throws Exception {
        final String offer = started("In analysis", "box");
        final TaskFollower follower =
                follower(
                        offer,
                        org.fuin.porelo.planner.core.TaskRecord.End.STOPPED,
                        new java.util.concurrent.atomic.AtomicInteger(),
                        "box",
                        "box",
                        java.time.Duration.ofMillis(5));

        follower.changed("project");

        awaitStatus(offer, "STOPPED");
        follower.close();
        assertThat(porelo.script().calls())
                .as("asked the bounded number of times and once more to give up")
                .hasSize(TaskFollower.MOST_NO_ANSWERS + 1);
        assertThat(projects.work("project").snapshot().results().get(offer).reason())
                .as("the result is missing, saying Porelo gave no answer")
                .isEqualTo(org.fuin.porelo.planner.core.ResultTaking.NO_ANSWER);
    }

    // Harm: a result asked for on every pass, so the person's confirmation is overwritten, or
    // Porelo is asked for ever.
    @Test
    void aResultIsTakenOncePerOfferAlsoAcrossASecondPass() throws Exception {
        final String offer = started("In analysis", "box");
        final TaskFollower follower =
                follower(
                        offer,
                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                        new java.util.concurrent.atomic.AtomicInteger());
        porelo.script().then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());

        follower.changed("project");
        awaitStatus(offer, "ENDED");
        follower.changed("project");
        follower.changed("project");
        Thread.sleep(1000);
        follower.close();

        assertThat(porelo.script().calls()).as("Porelo was asked once").hasSize(1);
        assertThat(statusAtHandIn).as("one hand-in").hasSize(1);
    }

    private TaskFollower follow(
            final String offer, final org.fuin.porelo.planner.core.TaskRecord.End end) {
        return follower(offer, end, new java.util.concurrent.atomic.AtomicInteger());
    }

    private TaskFollower follower(
            final String offer,
            final org.fuin.porelo.planner.core.TaskRecord.End end,
            final java.util.concurrent.atomic.AtomicInteger looks) {
        return follower(offer, end, looks, "box", "box");
    }

    private TaskFollower follower(
            final String offer,
            final org.fuin.porelo.planner.core.TaskRecord.End end,
            final java.util.concurrent.atomic.AtomicInteger looks,
            final String container,
            final String name) {
        return follower(offer, end, looks, container, name, null);
    }

    private TaskFollower follower(
            final String offer,
            final org.fuin.porelo.planner.core.TaskRecord.End end,
            final java.util.concurrent.atomic.AtomicInteger looks,
            final String container,
            final String name,
            final java.time.@org.jspecify.annotations.Nullable Duration retry) {
        final java.time.Instant began = java.time.Instant.parse("2026-11-10T08:00:00Z");
        final var record =
                new org.fuin.porelo.planner.core.TaskRecord(
                                container,
                                name,
                                "project",
                                null,
                                List.of(),
                                began,
                                began.plusSeconds(60),
                                end,
                                List.of(),
                                offer)
                        .withClosing(
                                new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                        new org.fuin.porelo.planner.core.work.Ended(
                                                began.plusSeconds(60).toString(),
                                                end
                                                        == org.fuin.porelo.planner.core.TaskRecord
                                                                .End.DONE,
                                                "",
                                                "Done",
                                                0),
                                        List.of()));
        final var look =
                new org.fuin.porelo.planner.app.porelo.PoreloTaskLook(
                        (project, since) -> {
                            looks.incrementAndGet();
                            return List.of(record);
                        });
        final var taking =
                new org.fuin.porelo.planner.core.ResultTaking(
                        porelo,
                        PlanRequests::resultFromBytes,
                        (project, task, key, handIn) -> {
                            statusAtHandIn.add(status(key));
                            return service.takeStageResult(project, task, key, handIn);
                        });
        return retry == null
                ? new TaskFollower(projects, service, look, taking)
                : new TaskFollower(projects, service, look, taking, retry);
    }

    private String status(final String offer) {
        for (final var run : projects.work("project").snapshot().runs().values()) {
            for (final var each : run.offers()) {
                if (each.id().equals(offer)) {
                    return each.status();
                }
            }
        }
        return "none";
    }

    private void awaitStatus(final String offer, final String wanted) throws Exception {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!wanted.equals(status(offer)) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(status(offer)).as("the offer's status").isEqualTo(wanted);
    }

    private String started() throws Exception {
        return started("In analysis", "analyze");
    }

    private String started(final String to, final String task) throws Exception {
        final String offer = ordered(to);
        call("/tasks/" + task + "/events", startedEvent(offer), 200);
        return offer;
    }

    /** Orders ST1's work to the state given and answers its first task's offer. */
    private String ordered(final String to) throws Exception {
        final JsonNode order =
                call(
                        "/stories/ST1/work",
                        "{\"project\":\"project\",\"story\":\"ST1\",\"to\":\""
                                + to
                                + "\","
                                + "\"mode\":\"AGENT\",\"seen\":"
                                + Seens.of(store.board())
                                + ",\"readingRounds\":1}",
                        200);
        return order.at("/tasks/0/offer").asString();
    }

    private static String startedEvent(final String offer) {
        return "{\"offer\":\""
                + offer
                + "\",\"event\":\"STARTED\",\"container\":\"box\",\"machine\":\"workstation\"}";
    }

    private static String readinessHandIn(final String offer, final String secondReady) {
        return "{\"offer\":\""
                + offer
                + "\",\"result\":{\"format\":\"porelo-stage-result-1\",\"kind\":\"READINESS\","
                + "\"issues\":[{\"id\":\"AA1\",\"ready\":true},{\"id\":\"AA2\",\"ready\":"
                + secondReady
                + ",\"lacks\":[\"PLAN\"],\"why\":\"No plan section.\"}]}}";
    }

    /** An analysis of AA1 with the plan given, already escaped for JSON. */
    private static String planHandIn(final String offer, final String plan) {
        return "{\"offer\":\""
                + offer
                + "\",\"result\":{\"format\":\"porelo-stage-result-1\",\"kind\":\"ANALYSIS\","
                + "\"issues\":[{\"id\":\"AA1\",\"plan\":\""
                + plan
                + "\",\"size\":\"M\",\"sizeWhy\":\"One module.\","
                + "\"toBeChecked\":[\"The bound.\"]}]}}";
    }

    @Test
    void aResultAddingADatedLineIsAMissingResultWithItsWordAndNothingIsSaved() throws Exception {
        // Harm: a stage's plan writes history into the board.
        store.text("**What must be true.** It works.\n\n## Plan\n\nMeasured on 2026-11-26.\n");
        final String offer = started();

        final JsonNode taken =
                call(
                        "/tasks/analyze/result",
                        planHandIn(offer, "Measured on 2026-11-26.\\nChecked on November 27."),
                        200);

        assertThat(taken.path("outcome").asString()).as("a missing result").isEqualTo("MISSING");
        assertThat(store.results).as("nothing is saved").isEmpty();
    }

    @Test
    void aResultKeepingADatedLineTheIssueHeldAlreadyIsSaved() throws Exception {
        // Harm: an old dated line blocks a result that only repeats it.
        store.text("**What must be true.** It works.\n\n## Plan\n\nMeasured on 2026-11-26.\n");
        final String offer = started();

        final JsonNode taken =
                call(
                        "/tasks/analyze/result",
                        planHandIn(offer, "Measured on 2026-11-26.\\nChange it."),
                        200);

        assertThat(taken.path("outcome").asString()).as("saved").isEqualTo("SAVED");
        assertThat(store.results).as("one saved result").hasSize(1);
    }

    @Test
    void aResultNamingWhoAskedIsAMissingResultSinceNobodyConfirmsIt() throws Exception {
        // Harm: a stage writes who asked into the board without a person seeing the warning.
        final String offer = started();

        final JsonNode taken =
                call(
                        "/tasks/analyze/result",
                        planHandIn(offer, "Built at the request of a reviewer."),
                        200);

        assertThat(taken.path("outcome").asString()).as("a missing result").isEqualTo("MISSING");
        assertThat(store.results).as("nothing is saved unconfirmed").isEmpty();
    }

    @Test
    void aTextEditOfAnIssueWhoseResultIsBeingSavedIsRefusedAndSavedOnceTheResultLanded()
            throws Exception {
        // Harm: a text edit written while a stage result of its issue is at the store, so the
        // result stands under a text it was never judged against, or one overwrites the other.
        final String offer = started();
        store.held = new CountDownLatch(1);
        store.release = new CountDownLatch(1);
        final CompletableFuture<JsonNode> result =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return call("/tasks/analyze/result", handIn(offer, "M"), 200);
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            assertThat(store.held.await(10, TimeUnit.SECONDS))
                    .as("the result's save reached the store")
                    .isTrue();

            final JsonNode refused = edit(409);

            assertThat(refused.path("type").asString())
                    .as("the edit refused as the work's")
                    .endsWith(":WorkRunning");
            assertThat(refused.at("/parameters/story").asString())
                    .as("the story named")
                    .isEqualTo("ST1");
            assertThat(store.texts).as("no text written").isEmpty();
        } finally {
            store.release.countDown();
        }
        assertThat(result.get(10, TimeUnit.SECONDS).path("outcome").asString())
                .as("the result saved")
                .isEqualTo("SAVED");

        edit(200);

        assertThat(store.texts).as("the edit saved once the result landed").hasSize(1);
    }

    @Test
    void aFieldEditOfAnIssueWhoseResultIsBeingSavedIsRefusedAndSavedOnceTheResultLanded()
            throws Exception {
        // Harm: a field edit overwrites a stage result's fields while its save is in flight.
        final String offer = started();
        store.held = new CountDownLatch(1);
        store.release = new CountDownLatch(1);
        final CompletableFuture<JsonNode> result =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return call("/tasks/analyze/result", handIn(offer, "M"), 200);
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            assertThat(store.held.await(10, TimeUnit.SECONDS))
                    .as("the result's save reached the store")
                    .isTrue();

            final JsonNode refused = editFields(409);

            assertThat(refused.path("type").asString())
                    .as("the edit refused as the work's")
                    .isEqualTo("urn:porelo-planner:WorkRunning");
            assertThat(refused.at("/parameters/story").asString())
                    .as("the story named")
                    .isEqualTo("ST1");
            assertThat(store.fields).as("no fields written").isEmpty();
        } finally {
            store.release.countDown();
        }
        assertThat(result.get(10, TimeUnit.SECONDS).path("outcome").asString())
                .as("the result saved")
                .isEqualTo("SAVED");

        editFields(200);

        assertThat(store.fields).as("the edit saved once the result landed").hasSize(1);
    }

    @Test
    void aFieldEditOfManyOfAnIssueWhoseResultIsBeingSavedIsRefusedAndSavedOnceTheResultLanded()
            throws Exception {
        // Harm: a field edit of many overwrites a stage result's fields while its save is in
        // flight, or is overwritten by it.
        refusedWhileTheResultIsSaved(
                () -> fieldsOfMany("{\"issues\":[{\"issue\":\"AA1\",\"size\":\"S\"}]}", 409),
                () -> fieldsOfMany("{\"issues\":[{\"issue\":\"AA1\",\"size\":\"S\"}]}", 200),
                () -> store.fields.size());
    }

    @Test
    void anIssuePriorityOfManyRaisingItsStoryIsRefusedWhileTheResultIsSavedAndSavedAfter()
            throws Exception {
        // Harm: a story raised by an issue of the batch written beside a stage result's save of
        // that issue.
        final String body = "{\"issues\":[{\"issue\":\"AA1\",\"priority\":\"Highest\"}]}";
        refusedWhileTheResultIsSaved(
                () -> fieldsOfMany(body, 409),
                () -> fieldsOfMany(body, 200),
                () -> store.fields.size() + store.priorities.size());
    }

    @Test
    void aStoryPriorityOfManyOverAnIssueWhoseResultIsBeingSavedIsRefusedAndSavedAfter()
            throws Exception {
        // Harm: a story's priority in a batch written beside a stage result's save of one of its
        // issues, which a run's save matches through its issues alone.
        final String body = "{\"stories\":[{\"story\":\"ST1\",\"priority\":\"Highest\"}]}";
        refusedWhileTheResultIsSaved(
                () -> fieldsOfMany(body, 409),
                () -> fieldsOfMany(body, 200),
                () -> store.priorities.size());
    }

    @Test
    void aStoryPriorityOverAnIssueWhoseResultIsBeingSavedIsRefusedAndSavedOnceTheResultLanded()
            throws Exception {
        // Harm: a story's priority written beside a stage result's save of one of its issues.
        refusedWhileTheResultIsSaved(
                () -> priority(409), () -> priority(200), () -> store.priorities.size());
    }

    @Test
    void aFieldEditOfManyAndAPriorityBesideAStartedTaskWithNoSaveInFlightAreSaved()
            throws Exception {
        // Harm: a field edit of many or a priority refused for as long as a task works on the
        // issue, which the contract allows.
        started();

        fieldsOfMany(
                "{\"issues\":[{\"issue\":\"AA1\",\"size\":\"S\"}],"
                        + "\"stories\":[{\"story\":\"ST1\",\"priority\":\"Highest\"}]}",
                200);
        priority(200);

        assertThat(store.fields).as("the size saved").hasSize(1);
        assertThat(store.priorities).as("both priorities saved").hasSize(2);
    }

    @Test
    void aFreeIssueJoiningAStoryWhoseRunSavesIsRefusedAndSavedOnceTheSaveLanded() throws Exception {
        // Harm: an issue taken into a story while the story's run writes it, so the run's save
        // and the new membership overwrite each other; only the story joined names the run.
        storyBesideFreeAndSubIssues();
        final String body = "{\"issues\":[{\"issue\":\"FF1\",\"story\":\"ST1\"}]}";

        refusedWhileTheRunSaves(
                () -> fieldsOfMany(body, 409),
                () -> fieldsOfMany(body, 200),
                () -> store.memberships.size());
    }

    @Test
    void aFieldEditOfManyOfAnIssueOfAStoryWhoseRunSavesIsRefusedAndSavedOnceTheSaveLanded()
            throws Exception {
        // Harm: a field edit of an issue no save names written while its story's run writes the
        // story, whose raised priority or membership the edit may write; only the story holding
        // the issue names the run.
        storyBesideFreeAndSubIssues();
        final String body = "{\"issues\":[{\"issue\":\"AA2\",\"size\":\"S\"}]}";

        refusedWhileTheRunSaves(
                () -> fieldsOfMany(body, 409),
                () -> fieldsOfMany(body, 200),
                () -> store.fields.size());
    }

    @Test
    void aPriorityOfASubIssueOfAStoryWhoseRunSavesIsRefusedAndSavedOnceTheSaveLanded()
            throws Exception {
        // Harm: a sub-issue's priority, which raises the story that holds its parent, written
        // while that story's run writes it; only the story holding the parent names the run.
        storyBesideFreeAndSubIssues();
        final String body = "{\"issues\":[{\"issue\":\"AA2.1\",\"priority\":\"Highest\"}]}";

        refusedWhileTheRunSaves(
                () -> fieldsOfMany(body, 409),
                () -> fieldsOfMany(body, 200),
                () -> store.fields.size() + store.priorities.size());
    }

    /**
     * Gives ST1 a second issue AA2 that its analysis does not take, a sub-issue AA2.1 of it that
     * ST1 does not name, and an issue FF1 in no story.
     */
    private void storyBesideFreeAndSubIssues() {
        store.add("AA2", "Analyzed", null);
        store.add("AA2.1", "Analyzed", "AA2");
        store.add("FF1", "Backlog", null);
        store.setStoryIssues(store.board().revision(), "ST1", List.of("AA1", "AA2"));
        store.memberships.clear();
    }

    /**
     * Orders ST1's analysis, holds the run's save of its task's start at the store, sends the call
     * that must be refused as the work's and writes nothing, lets the save land and sends the call
     * that then saves.
     */
    private void refusedWhileTheRunSaves(
            final Call refusedCall,
            final Call savedCall,
            final java.util.function.IntSupplier writes)
            throws Exception {
        final String offer = ordered("In analysis");
        store.moveHeld = new CountDownLatch(1);
        store.moveRelease = new CountDownLatch(1);
        final CompletableFuture<JsonNode> event =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return call("/tasks/analyze/events", startedEvent(offer), 200);
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            assertThat(store.moveHeld.await(10, TimeUnit.SECONDS))
                    .as("the run's save reached the store")
                    .isTrue();

            final JsonNode refused = refusedCall.call();

            assertThat(refused.path("type").asString())
                    .as("the call refused as the work's")
                    .isEqualTo("urn:porelo-planner:WorkRunning");
            assertThat(refused.at("/parameters/story").asString())
                    .as("the story named")
                    .isEqualTo("ST1");
            assertThat(writes.getAsInt()).as("nothing written").isZero();
        } finally {
            store.moveRelease.countDown();
        }
        event.get(10, TimeUnit.SECONDS);

        savedCall.call();

        assertThat(writes.getAsInt()).as("the call saved once the save landed").isPositive();
    }

    /** A call to the planner that answers its body. */
    @FunctionalInterface
    private interface Call {
        JsonNode call() throws Exception;
    }

    /**
     * Holds a stage result of AA1 at the store, sends the call that must be refused as the work's
     * and writes nothing, lets the result land and sends the call that then saves.
     */
    private void refusedWhileTheResultIsSaved(
            final Call refusedCall,
            final Call savedCall,
            final java.util.function.IntSupplier writes)
            throws Exception {
        final String offer = started();
        store.held = new CountDownLatch(1);
        store.release = new CountDownLatch(1);
        final CompletableFuture<JsonNode> result =
                CompletableFuture.supplyAsync(
                        () -> {
                            try {
                                return call("/tasks/analyze/result", handIn(offer, "M"), 200);
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
        try {
            assertThat(store.held.await(10, TimeUnit.SECONDS))
                    .as("the result's save reached the store")
                    .isTrue();

            final JsonNode refused = refusedCall.call();

            assertThat(refused.path("type").asString())
                    .as("the call refused as the work's")
                    .isEqualTo("urn:porelo-planner:WorkRunning");
            assertThat(refused.at("/parameters/story").asString())
                    .as("the story named")
                    .isEqualTo("ST1");
            assertThat(refused.at("/parameters/tasks").isArray()).as("its tasks named").isTrue();
            assertThat(writes.getAsInt()).as("nothing written").isZero();
        } finally {
            store.release.countDown();
        }
        assertThat(result.get(10, TimeUnit.SECONDS).path("outcome").asString())
                .as("the result saved")
                .isEqualTo("SAVED");

        savedCall.call();

        assertThat(writes.getAsInt()).as("the call saved once the result landed").isPositive();
    }

    /** Sends a field edit of many items with the body given. */
    private JsonNode fieldsOfMany(final String body, final int status) throws Exception {
        final var response =
                mvc.perform(
                                put("/projects/project/fields")
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to the field edit of many: %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /** Raises ST1's priority to Highest against the board as it stands now. */
    private JsonNode priority(final int status) throws Exception {
        final String body = "{\"priority\":\"Highest\",\"seen\":" + Seens.of(store.board()) + "}";
        final var response =
                mvc.perform(
                                put("/projects/project/stories/ST1/priority")
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to the priority: %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    @Test
    void aTextEditBesideAStartedTaskWithNoSaveInFlightIsSaved() throws Exception {
        // Harm: a text edit refused for as long as a task works on its issue, which the contract
        // allows.
        started();

        edit(200);

        assertThat(store.texts).as("the edit saved").hasSize(1);
    }

    /** Sends a size edit of AA1 against the board as it stands now. */
    private JsonNode editFields(final int status) throws Exception {
        final String body = "{\"size\":\"S\",\"seen\":" + Seens.of(store.board()) + "}";
        final var response =
                mvc.perform(
                                put("/projects/project/issues/AA1/fields")
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to the field edit: %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /** Sends a title edit of AA1 against the board as it stands now. */
    private JsonNode edit(final int status) throws Exception {
        final String body = "{\"title\":\"Edited\",\"seen\":" + Seens.of(store.board()) + "}";
        final var response =
                mvc.perform(
                                put("/projects/project/issues/AA1/text")
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to the edit: %s", response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    private static String handIn(final String offer, final String size) {
        return "{\"offer\":\""
                + offer
                + "\",\"result\":{\"format\":\"porelo-stage-result-1\",\"kind\":\"ANALYSIS\","
                + "\"issues\":[{\"id\":\"AA1\",\"plan\":\"Read it.\\nChange it.\",\"size\":\""
                + size
                + "\",\"sizeWhy\":\"One module.\",\"toBeChecked\":[\"The bound.\"]}]}}";
    }

    /** Hands a task's result to the planner as Porelo would at its end and answers the outcome. */
    private JsonNode taken(final String path, final String body, final int status)
            throws Exception {
        final JsonNode in = JSON.readTree(body);
        final String offer = in.path("offer").asString();
        final String task = path.split("/")[2];
        if (in.has("result")) {
            porelo.script()
                    .then(
                            new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Handed(
                                    JSON.writeValueAsBytes(in.get("result"))));
        } else {
            porelo.script()
                    .then(new org.fuin.porelo.planner.core.porelo.TaskResults.Result.Missing());
        }
        assertThat(taking.take("project", task, task, offer, false))
                .as("the offer has its outcome")
                .isEqualTo(org.fuin.porelo.planner.core.ResultTaking.Outcome.TAKEN);
        final var kept = projects.work("project").snapshot().results().get(offer);
        assertThat(kept).as("the outcome is recorded").isNotNull();
        final ObjectNode answer = JSON.createObjectNode();
        if (kept.status().equals("REFUSED")) {
            answer.put("type", "urn:porelo-planner:ResultRefused");
            answer.put("title", "ResultRefused");
            final var faults = answer.putObject("parameters").putArray("faults");
            kept.faults().forEach(faults::add);
            assertThat(status).as("a refused result").isEqualTo(422);
            return answer;
        }
        assertThat(status).as("a taken result").isEqualTo(200);
        answer.put("outcome", kept.status());
        answer.put("revision", store.board().revision().value());
        final var issues = answer.putArray("issues");
        for (final String id : kept.issues()) {
            issues.addObject()
                    .put("id", id)
                    .put("state", store.board().issue(id).orElseThrow().state());
        }
        return answer;
    }

    private JsonNode call(final String path, final String body, final int status) throws Exception {
        if (path.endsWith("/result")) {
            return taken(path, body, status);
        }
        final var response =
                mvc.perform(
                                post("/projects/project" + path)
                                        .contentType("application/json")
                                        .content(body))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus())
                .as("the response to %s: %s", path, response.getContentAsString())
                .isEqualTo(status);
        return JSON.readTree(response.getContentAsString());
    }

    /**
     * A store with one stage, an analysis or a readiness check, whose saved results can be seen.
     */
    private static final class Store implements PlanningStore {
        /** Every issue's text, as the board holds it. */
        private String text = "**What must be true.** It works.";

        private Board current;
        private final Map<String, String> states = new java.util.LinkedHashMap<>();
        private final List<StageResult> results = new ArrayList<>();
        private final List<TextEdit> texts = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<Fields> fields = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<Map<String, String>> priorities =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<List<String>> memberships =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        private final Map<String, String> parents = new java.util.LinkedHashMap<>();
        private int saves;

        /** Counted down once a save of moves reaches the store; null to save at once. */
        private volatile @org.jspecify.annotations.Nullable CountDownLatch moveHeld;

        /** Awaited by a save of moves once it reached the store; null to save at once. */
        private volatile @org.jspecify.annotations.Nullable CountDownLatch moveRelease;

        /** Counted down once a result's save reaches the store; null to save at once. */
        private volatile @org.jspecify.annotations.Nullable CountDownLatch held;

        /** Awaited by a result's save once it reached the store; null to save at once. */
        private volatile @org.jspecify.annotations.Nullable CountDownLatch release;

        /** One issue AA1 in Backlog and an analysis from it. */
        Store() {
            this(
                    "In analysis",
                    new WorkRule(
                            List.of("Backlog"),
                            "Analyzed",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Analyze {story}: {issues}; {tasks}",
                            Map.of("codex", "model"),
                            Map.of(),
                            WorkRule.Result.ANALYSIS,
                            Roles.forRule(null, WorkRule.Result.ANALYSIS)),
                    List.of("Backlog", "In analysis", "Analyzed", "Finished"),
                    "Backlog",
                    List.of("AA1"));
        }

        Store(
                final String working,
                final WorkRule rule,
                final List<String> workflow,
                final String from,
                final List<String> ids) {
            ids.forEach(id -> states.put(id, from));
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(workflow, List.of(), List.of("Finished"))
                                    .marked(List.of(working), null),
                            List.of(new Story("ST1", "Story", from, "High", null, ids, "", null)),
                            issues(),
                            new Work(Map.of(working, rule), List.of()),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        /** Two issues AA1 and AA2 in Estimated and a readiness check to Backlog. */
        static Store readiness() {
            return new Store(
                    READINESS,
                    new WorkRule(
                            List.of("Estimated"),
                            "Backlog",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Check {story}: {issues}; {tasks}",
                            Map.of("codex", "model"),
                            Map.of(),
                            WorkRule.Result.READINESS,
                            Roles.forRule(null, WorkRule.Result.READINESS)),
                    List.of("Estimated", READINESS, "Backlog", "Finished"),
                    "Estimated",
                    List.of("AA1", "AA2"));
        }

        /** Gives every issue the text, as a board read after it was written shows it. */
        private void text(final String held) {
            text = held;
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            current.stories(),
                            issues(),
                            current.work(),
                            current.repositories());
        }

        private List<Issue> issues() {
            return states.entrySet().stream()
                    .map(
                            entry ->
                                    new Issue(
                                            entry.getKey(),
                                            "alpha",
                                            "Issue",
                                            entry.getValue(),
                                            null,
                                            List.of(),
                                            parents.get(entry.getKey()),
                                            null,
                                            text,
                                            Worker.AGENT,
                                            Risk.ORDINARY))
                    .toList();
        }

        private void moved(final Map<String, String> to) {
            saves++;
            states.putAll(to);
            current =
                    new Board(
                            new Revision("r" + (saves + 1)),
                            current.workflow(),
                            current.stories(),
                            issues(),
                            current.work(),
                            current.repositories());
        }

        String state(final String id) {
            return states.get(id);
        }

        /** Adds an issue in the state given, under the parent given or none, in no story. */
        private void add(
                final String id,
                final String state,
                final @org.jspecify.annotations.Nullable String parent) {
            states.put(id, state);
            if (parent != null) {
                parents.put(id, parent);
            }
            moved(Map.of());
        }

        @Override
        public Board board() {
            return current;
        }

        @Override
        public Board refresh() {
            return current;
        }

        @Override
        public Board save(final Revision revision, final Writes writes) {
            final CountDownLatch reached = moveHeld;
            final CountDownLatch go = moveRelease;
            if (reached != null && go != null && !writes.issues().isEmpty()) {
                reached.countDown();
                try {
                    if (!go.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The test never let the save go.");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            if (!writes.priorities().isEmpty()) {
                priorities.add(writes.priorities());
            }
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            writes.issues().forEach((id, state) -> to.put(id, state));
            moved(to);
            return current;
        }

        @Override
        public Board saveResult(final StageResult result) {
            final CountDownLatch reached = held;
            final CountDownLatch go = release;
            if (reached != null && go != null) {
                reached.countDown();
                try {
                    if (!go.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The test never let the save go.");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            results.add(result);
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            result.issues().forEach(issue -> to.put(issue.id(), issue.to()));
            result.verdicts().forEach(verdict -> to.put(verdict.id(), verdict.to()));
            moved(to);
            return current;
        }

        @Override
        public Board setFields(final Revision revision, final String id, final Fields edit) {
            fields.add(edit);
            moved(Map.of());
            return current;
        }

        @Override
        public Board setStoryIssues(
                final Revision revision, final String story, final List<String> issues) {
            memberships.add(List.copyOf(issues));
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            current.stories().stream()
                                    .map(
                                            s ->
                                                    s.id().equals(story)
                                                            ? new Story(
                                                                    s.id(),
                                                                    s.title(),
                                                                    s.state(),
                                                                    s.priority(),
                                                                    s.size(),
                                                                    issues,
                                                                    s.description(),
                                                                    s.link())
                                                            : s)
                                    .toList(),
                            current.issues(),
                            current.work(),
                            current.repositories());
            moved(Map.of());
            return current;
        }

        @Override
        public Board setText(final Revision revision, final String id, final TextEdit edit) {
            texts.add(edit);
            moved(Map.of());
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
