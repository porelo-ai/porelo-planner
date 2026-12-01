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

    private static final String READINESS = "Preparing for Backlog";

    private MockMvc mvc;

    private ChangesRegistry changes;

    private Store store;

    @BeforeEach
    void serveARealRunOverAFakeStore() {
        store = new Store();
        final Projects projects = new Projects((p, r, b) -> store);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                new EditsController(
                                        new BoardService(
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
    void aStageResultAtOneMiBIsSavedAndOneByteMoreIsRefused() throws Exception {
        // Harm: a task's stage result is refused although a forge accepts its size.
        final String offer = started();
        final String body = handIn(offer, "M");
        // A result file of 1 MiB with its envelope.
        final String bounded = body + " ".repeat(1048576 + 4096 - body.length());
        final JsonNode refused = call("/tasks/analyze/result", bounded + " ", 422);
        assertThat(refused.path("type").asString())
                .as("a size refusal")
                .isEqualTo("urn:porelo-planner:ResultRefused");
        assertThat(store.results).as("the oversized request saves nothing").isEmpty();
        assertThat(call("/tasks/analyze/result", bounded, 200).path("outcome").asString())
                .as("a result at the bound is saved")
                .isEqualTo("SAVED");
        assertThat(store.results).as("one saved result").hasSize(1);
        assertThat(store.results.getFirst().issues().getFirst().plan())
                .as("the result reaches the store unchanged")
                .isEqualTo("Read it.\nChange it.");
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
        final Projects projects = new Projects((p, r, b) -> store);
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects, changes),
                                new EditsController(
                                        new BoardService(
                                                projects,
                                                changes,
                                                CommandQueues.DIRECT,
                                                Problems.ITEMS,
                                                CallBudget.DEFAULT)),
                                new FieldsOfManyController(projects, changes))
                        .setControllerAdvice(new Problems(projects))
                        .build();
    }

    // Prevents a malformed envelope from being recorded as the offer's outcome, so the window's
    // proper hand-in afterwards would be refused for good.
    @Test
    void anEnvelopeWithNeitherBothOrAWrongResultIsRefusedAloneAndRecordsNothing() throws Exception {
        final String offer = started();
        final ObjectNode both = (ObjectNode) JSON.readTree(handIn(offer, "M"));
        both.put("missing", "no file");
        for (final String body :
                List.of(
                        "{\"offer\":\"" + offer + "\"}",
                        both.toString(),
                        "{\"offer\":\"" + offer + "\",\"result\":1}")) {
            final JsonNode refused = call("/tasks/analyze/result", body, 422);
            assertThat(refused.at("/parameters/faults"))
                    .as("one fault for the envelope %s", body)
                    .hasSize(1);
        }
        assertThat(
                        call("/tasks/analyze/result", handIn(offer, "M"), 200)
                                .path("outcome")
                                .asString())
                .as("the proper hand-in afterwards is saved")
                .isEqualTo("SAVED");
    }

    @Test
    void aBodyThatIsNoHandInAndAnUnknownOfferAreRefused() throws Exception {
        // Prevents a hand-in for work this task was never given moving an issue.
        started();

        assertThat(call("/tasks/analyze/result", "[1]", 422).path("type").asString())
                .as("a body that is no object")
                .isEqualTo("urn:porelo-planner:ResultRefused");
        assertThat(
                        call(
                                        "/tasks/analyze/result",
                                        handIn("0b1d6f0e-6c43-4e8e-9a51-6f5cbb5b3a11", "M"),
                                        404)
                                .path("type")
                                .asString())
                .as("an unknown offer")
                .isEqualTo("urn:porelo-planner:TaskNotAnswered");
        assertThat(store.results).as("nothing is saved").isEmpty();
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
    void aResultAddingADatedLineIsRefusedRecordingNothingAndAnUnchangedOneIsSaved()
            throws Exception {
        // Harm: a stage's plan writes history into the board, or an old dated line blocks it.
        store.text("**What must be true.** It works.\n\n## Plan\n\nMeasured on 2026-11-26.\n");
        final String offer = started();

        final JsonNode refused =
                call(
                        "/tasks/analyze/result",
                        planHandIn(offer, "Measured on 2026-11-26.\\nChecked on November 27."),
                        422);

        assertThat(
                        List.of(
                                refused.path("title").asString(),
                                refused.at("/parameters/item").asString(),
                                refused.at("/parameters/part").asString(),
                                refused.at("/parameters/line").asString(),
                                refused.at("/parameters/text").asString()))
                .as("the dated line named")
                .containsExactly("TextDated", "AA1", "Plan", "2", "Checked on November 27.");
        assertThat(store.results).as("nothing is saved").isEmpty();
        assertThat(
                        call(
                                        "/tasks/analyze/result",
                                        planHandIn(offer, "Measured on 2026-11-26.\\nChange it."),
                                        200)
                                .path("outcome")
                                .asString())
                .as("the refusal recorded no outcome, and an unchanged dated line is saved")
                .isEqualTo("SAVED");
        assertThat(store.results).as("one saved result").hasSize(1);
    }

    @Test
    void aHandInOnAnUnknownOfferIsRefusedAsSuchWhateverItsPlanAdds() throws Exception {
        // Harm: a task told its line is dated repairs and sends again a result for work it was
        // never given, instead of learning that the offer is unknown.
        started();

        final JsonNode refused =
                call(
                        "/tasks/analyze/result",
                        planHandIn(
                                "0b1d6f0e-6c43-4e8e-9a51-6f5cbb5b3a11", "Checked on 2026-11-27."),
                        404);

        assertThat(refused.path("title").asString())
                .as("the unknown offer refused before its texts are judged")
                .isEqualTo("TaskNotAnswered");
        assertThat(store.results).as("nothing is saved").isEmpty();
    }

    @Test
    void aResultNamingWhoAskedIsRefusedUntilConfirmedAndThenSaved() throws Exception {
        // Harm: a stage writes who asked into the board without the caller seeing the warning.
        final String offer = started();
        final String body = planHandIn(offer, "Built at the request of a reviewer.");

        final JsonNode refused = call("/tasks/analyze/result", body, 409);

        assertThat(refused.path("title").asString()).isEqualTo("TextNeedsConfirm");
        assertThat(refused.at("/parameters/warnings/0").asString())
                .as("the line named with its part")
                .isEqualTo("Plan line 1: Built at the request of a reviewer.");
        assertThat(store.results).as("nothing is saved unconfirmed").isEmpty();
        final String confirmed = body.substring(0, body.length() - 1) + ",\"confirm\":true}";
        assertThat(call("/tasks/analyze/result", confirmed, 200).path("outcome").asString())
                .as("the confirmed result saved")
                .isEqualTo("SAVED");
        assertThat(store.results).as("one saved result").hasSize(1);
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

    private JsonNode call(final String path, final String body, final int status) throws Exception {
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
                            new Workflow(workflow, List.of(), List.of("Finished")),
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
