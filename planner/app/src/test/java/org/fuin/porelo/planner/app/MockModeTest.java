package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The planner started with {@code --mock}, called over HTTP as the window's tests call it. */
class MockModeTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The window's own mock board as JSON, which its planning tests assert against. */
    private static final Path WINDOW_MOCK = Path.of("../../screen/test/served/mock_board.json");

    private static Path runtime;

    private static ConfigurableApplicationContext mock;

    @BeforeAll
    static void startInMockMode() throws IOException {
        runtime = RuntimeDirectories.create();
        mock = start(runtime, "--mock");
    }

    @AfterAll
    static void stop() throws IOException {
        mock.close();
        RuntimeDirectories.delete(runtime);
    }

    @BeforeEach
    void reset() throws Exception {
        // The mock board saves moves, so each test starts from the first board as the window's do.
        assertThat(call(runtime, "POST", "/mock/reset", null).statusCode())
                .as("the reset before a test")
                .isEqualTo(204);
    }

    @Test
    void theMockModeServesTheWindowsMockBoardForAnyProjectWithoutGit() throws Exception {
        // The window's planning tests assert the mock's stories; a board that drifts from them,
        // or a project sent to Git, fails those tests or reaches the network.
        final JsonNode window = windowMock();
        // The board comes in pages, so every page up to the last is read before comparing.
        final JsonNode stories = allStories("any");
        assertThat(ids(stories.get("stories")))
                .as("the stories served, against the window's mock board in its order")
                .isNotEmpty()
                .isEqualTo(ids(window.get("stories")));
        assertThat(stories.get("revision").asString())
                .as("the mock board's fixed revision")
                .isEqualTo("mock@1");

        final JsonNode workflow = json(call(runtime, "GET", "/projects/any/workflow", null));
        assertThat(states(workflow))
                .as("the states and their kinds, against the window's mock board")
                .isNotEmpty()
                .isEqualTo(states(window));

        final JsonNode issue =
                json(call(runtime, "GET", "/projects/any/issues/B541", null)).get("issue");
        assertThat(issue.get("repository").asString())
                .as("the repository of an issue of the mock board")
                .isEqualTo("porelo");
        assertThat(issue.get("blockedBy").get(0).asString())
                .as("what an issue of the mock board waits on")
                .isEqualTo("B540");
        assertThat(issue.get("whatMustBeTrue").asString())
                .as("an issue's paragraph of what must be true")
                .isEqualTo("The work meets the story description.");
    }

    @Test
    void theMockPlanPlacesEachIssueOfItsOwnBoardOnAnAgentsLane() throws Exception {
        // Harm: the window's plan picture and MCP's fixtures meet no agent lane, sub-lane, step,
        // need or critical path, or cite issues outside the mock board.
        final JsonNode listed = json(call(runtime, "GET", "/projects/any/plans", null));
        assertThat(
                        listed.get("plans")
                                .valueStream()
                                .map(each -> each.get("id").asString())
                                .toList())
                .as("the mock lists its one plan")
                .containsExactly("mock-plan");
        final HttpResponse<String> other =
                call(runtime, "GET", "/projects/any/plans/another-plan", null);
        assertThat(other.statusCode()).as("a plan the mock does not hold").isEqualTo(404);
        assertThat(JSON.readTree(other.body()).get("title").asString())
                .as("its refusal")
                .isEqualTo("NoPlan");
        final JsonNode plan =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan?placements=true", null));
        assertThat(plan.get("name").asString())
                .as("the mock plan's name")
                .isEqualTo("The mock round");
        assertThat(plan.get("lanes").valueStream().map(l -> l.get("lane").asString()).toList())
                .as("the lanes the analysis answered")
                .contains("Core", "Frontend");
        assertThat(plan.get("agents").valueStream().map(JsonNode::asString).toList())
                .as("the agents the window's colors rest on")
                .contains("Core", "Frontend", "Sluice");
        assertThat(plan.get("done").valueStream())
                .as("done work on an agent's lane, which ended before now")
                .isNotEmpty()
                .allSatisfy(
                        done -> {
                            assertThat(done.get("lane").asString()).isIn("Matrix", "Sluice");
                            assertThat(java.time.Instant.parse(done.get("end").asString()))
                                    .isBefore(java.time.Instant.now());
                        });
        assertThat(json(call(runtime, "GET", "/projects/any/plans/mock-plan", null)).has("done"))
                .as("none without the placements")
                .isFalse();
        final List<JsonNode> placements = plan.get("placements").valueStream().toList();
        final JsonNode step =
                placements.stream().filter(p -> p.has("step")).findFirst().orElseThrow();
        assertThat(step.get("group").asString())
                .as("a sub-issue placed as a step of its issue")
                .isEqualTo("ST291:B540:B540.1");
        assertThat(step.get("parent").asString()).as("the step's issue").isEqualTo("ST291:B540");
        assertThat(placements)
                .as("an issue that waits for the step's end")
                .anySatisfy(
                        p ->
                                assertThat(p.path("needs").valueStream().map(JsonNode::asString))
                                        .contains("ST291:B540:B540.1"));
        final List<String> groups =
                placements.stream().map(p -> p.get("group").asString()).toList();
        assertThat(
                        placements.stream()
                                .flatMap(p -> p.path("needs").valueStream())
                                .map(JsonNode::asString))
                .as("every need names a group of the plan")
                .isNotEmpty()
                .allMatch(groups::contains);
        assertThat(placements).as("a placement on a sub-lane").anyMatch(p -> p.has("subLane"));
        assertThat(placements)
                .as("the critical path")
                .anyMatch(p -> p.path("critical").asBoolean(false));
        assertThat(placements)
                .as("an issue of no story, which owns its group")
                .anyMatch(p -> p.get("group").asString().equals("B900"));
        assertThat(placements)
                .as("every placement an issue of the mock board, by its own name")
                .allSatisfy(
                        p -> {
                            // A story's issue, or an issue of no story under its own name.
                            assertThat(p.get("group").asString())
                                    .matches("(ST[0-9]+:)?[A-Z]+[0-9.:A-Z]*");
                            assertThat(p.path("link").asString(""))
                                    .startsWith("https://example.org/");
                        });
    }

    @Test
    void theMockPlanPlacesIssuesOnAgentsLanesEachNamingItsRepository() throws Exception {
        // Harm: the window's plan picture is tested against groups per repository that no
        // planner answers any more.
        final JsonNode plan =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan?placements=true", null));

        assertThat(plan.path("placements").valueStream().toList())
                .as("the mock plan's placements")
                .isNotEmpty()
                .allSatisfy(
                        placement -> {
                            assertThat(placement.path("group").asString())
                                    .as(
                                            "a group of a story and an issue, or of an issue of no story")
                                    .matches(
                                            "(ST\\d+:)?[A-Z]+\\d+(\\.\\d+)?(:[A-Z]+\\d+(\\.\\d+)?)?");
                            assertThat(placement.path("repository").asString())
                                    .as("its repository")
                                    .isNotBlank();
                            assertThat(placement.path("lane").asString())
                                    .as("its lane, an agent and not the repository")
                                    .isNotEqualTo(placement.path("repository").asString());
                        });
        assertThat(
                        plan.path("placements")
                                .valueStream()
                                .map(placement -> placement.path("subLane").asString(""))
                                .toList())
                .as("some placed on a sub-agent's row")
                .anyMatch(subLane -> subLane.startsWith("sub-agent "));
    }

    @Test
    void theMockPlansReportIsEmptyAndTakesAMarkItsPlanHas() throws Exception {
        // Harm: a window tested against the mock fails at the line above the plan, or passes with
        // a mark the planner refuses.
        final String report = "/projects/any/plans/mock-plan/report";
        final JsonNode read = json(call(runtime, "GET", report, null));
        assertThat(read.path("since").asLong()).isEqualTo(1);
        assertThat(read.path("entries").isEmpty()).as("nothing happened").isTrue();
        assertThat(read.path("stories").isEmpty()).as("the plan's stories").isFalse();
        final long revision = read.path("revision").asLong();
        assertThat(
                        json(call(
                                        runtime,
                                        "PUT",
                                        report + "/read",
                                        "{\"revision\":" + revision + "}"))
                                .path("readTo")
                                .asLong())
                .isEqualTo(revision);
        assertThat(
                        call(
                                        runtime,
                                        "PUT",
                                        report + "/read",
                                        "{\"revision\":" + (revision + 1) + "}")
                                .statusCode())
                .as("a revision the plan does not have")
                .isEqualTo(400);
    }

    @Test
    void theMocksRenameAndResetAreToldToThePlansStream() throws Exception {
        // Harm: the window's Plans page in the mock mode keeps an old name, since a mock rename
        // writes no work record that would tell the stream.
        final PlanChanges changes = mock.getBean(PlanChanges.class);
        final long before = changes.number();
        final long seen =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan", null))
                        .get("revision")
                        .asLong();
        assertThat(
                        call(
                                        runtime,
                                        "PUT",
                                        "/projects/any/plans/mock-plan/name",
                                        "{\"name\":\"Told\",\"seen\":{\"revision\":" + seen + "}}")
                                .statusCode())
                .as("the rename")
                .isEqualTo(200);
        final long renamed = changes.number();
        assertThat(renamed).as("the rename told").isGreaterThan(before);
        call(runtime, "POST", "/mock/reset", null);
        assertThat(changes.number()).as("the reset told").isGreaterThan(renamed);
    }

    @Test
    void theMockTakesARenameOfItsPlanUntilItsResetAndRefusesANameOutsideItsRules()
            throws Exception {
        // Harm: the window's rename test meets no answer, or a name of one test leaks into the
        // next.
        final long seen =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan", null))
                        .get("revision")
                        .asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";

        final HttpResponse<String> renamed =
                call(
                        runtime,
                        "PUT",
                        "/projects/any/plans/mock-plan/name",
                        "{\"name\":\"Renamed\"" + at);
        assertThat(renamed.statusCode()).as("the rename").isEqualTo(200);
        assertThat(json(renamed).get("name").asString())
                .as("the name answered")
                .isEqualTo("Renamed");
        assertThat(
                        json(call(runtime, "GET", "/projects/any/plans/mock-plan", null))
                                .get("name")
                                .asString())
                .as("the name read")
                .isEqualTo("Renamed");
        assertThat(
                        call(
                                        runtime,
                                        "PUT",
                                        "/projects/any/plans/mock-plan/name",
                                        "{\"name\":\" \"" + at)
                                .statusCode())
                .as("only blanks")
                .isEqualTo(400);
        call(runtime, "POST", "/mock/reset", null);
        assertThat(
                        json(call(runtime, "GET", "/projects/any/plans/mock-plan", null))
                                .get("name")
                                .asString())
                .as("the mock's own name after a reset")
                .isEqualTo("The mock round");
    }

    @Test
    void theMockKeepsVariantsOfItsPlanUntilItsResetAndTakesOneOver() throws Exception {
        // Harm: the window's tests of the variants meet no answer, or a variant of one test leaks
        // into the next.
        final String variants = "/projects/any/plans/mock-plan/variants";
        final long seen =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan", null))
                        .get("revision")
                        .asLong();
        final String at = ",\"seen\":{\"revision\":" + seen + "}}";

        final JsonNode kept =
                json(
                        call(
                                runtime,
                                "PUT",
                                variants,
                                "{\"name\":\"Friday\",\"inputs\":{\"wip\":2}" + at));

        assertThat(
                        json(
                                call(
                                        runtime,
                                        "PUT",
                                        variants,
                                        "{\"name\":\"Friday\",\"inputs\":{\"wip\":2}" + at)))
                .as("the same inputs kept again, answered as kept first")
                .isEqualTo(kept);
        assertThat(kept.path("inputs").path("storyBounds").isObject())
                .as("an input the plan has none of stands empty, as the planner answers it")
                .isTrue();
        assertThat(kept.path("ends").valueStream().filter(end -> end.has("story")).count())
                .as("its stories' ends")
                .isEqualTo(5);
        assertThat(kept.path("ends").valueStream().filter(end -> end.has("issue")).count())
                .as("the end of its issue of no story")
                .isEqualTo(1);
        assertThat(json(call(runtime, "GET", variants, null)).path("variants"))
                .as("the variants read")
                .containsExactly(kept);
        assertThat(
                        json(call(runtime, "POST", variants + "/take", "{\"name\":\"Friday\"" + at))
                                .path("placements"))
                .as("the placements of the one taken over")
                .isNotEmpty();
        assertThat(call(runtime, "DELETE", variants + "?name=Friday", null).statusCode())
                .as("the removal")
                .isEqualTo(204);
        assertThat(call(runtime, "DELETE", variants + "?name=Friday", null).statusCode())
                .as("a second one")
                .isEqualTo(404);
        call(runtime, "PUT", variants, "{\"name\":\"Left\"" + at);
        call(runtime, "POST", "/mock/reset", null);
        assertThat(json(call(runtime, "GET", variants, null)).path("variants"))
                .as("after a reset")
                .isEmpty();
    }

    @Test
    void theMockListsFivePlansOfItsTwoOpenProjectsTimedFromTheRead() throws Exception {
        // Harm: the window's tests of the list of every plan meet no plan, one state alone, or
        // times that lie ever further in the past.
        final java.time.Instant before = java.time.Instant.now();
        final JsonNode plans = json(call(runtime, "GET", "/plans", null)).get("plans");

        assertThat(
                        plans.valueStream()
                                .map(
                                        p ->
                                                p.get("project").asString()
                                                        + " "
                                                        + p.get("state").asString())
                                .toList())
                .as("the five plans of the two open projects")
                .containsExactly(
                        "any RUNNING", "any RUNNING", "any DRAFT", "any DRAFT", "other ENDED");
        final JsonNode first = plans.get(0);
        assertThat(first.get("id").asString())
                .as("the plan getPlan answers")
                .isEqualTo("mock-plan");
        final java.time.Instant started = java.time.Instant.parse(first.get("started").asString());
        assertThat(started)
                .as("the mock round started 90 minutes before the read")
                .isBetween(
                        before.minus(java.time.Duration.ofMinutes(91)),
                        java.time.Instant.now().minus(java.time.Duration.ofMinutes(89)));
        assertThat(plans.get(2).has("started")).as("a draft has not started").isFalse();
        assertThat(java.time.Instant.parse(plans.get(2).get("made").asString()))
                .as("a draft was made before the read")
                .isBetween(started, java.time.Instant.now());
        assertThat(plans.get(3).get("checks").size()).as("a draft's open checks").isEqualTo(2);
        assertThat(plans.get(4).get("endedReason").get("code").asString())
                .as("why the ended plan ended")
                .isEqualTo("ENDED_REVIEWED");
        assertThat(plans.get(4).has("tokensUsed")).as("its tokens").isTrue();
    }

    @Test
    void theMockJudgesTheIssuesOfItsFixedBoardForADraft() throws Exception {
        // Harm: the window's tests of the picker meet no issue, or a refusal, as the mock keeps no
        // draft.
        final JsonNode answer =
                json(call(runtime, "GET", "/projects/any/plan-candidates?text=b541", null));

        assertThat(answer.path("revision").asString()).as("the fixed board").isEqualTo("mock@1");
        assertThat(answer.path("planField").asBoolean()).as("the field Plan").isTrue();
        assertThat(answer.path("candidates").valueStream().map(c -> c.path("issue").asString()))
                .as("the issue found by its number")
                .contains("B541");
        assertThat(
                        json(call(runtime, "GET", "/projects/any/plan-candidates", null))
                                .path("candidates")
                                .size())
                .as("without a text more of them")
                .isGreaterThan(answer.path("candidates").size());
    }

    @Test
    void theMockListsTwoOpenProjectsOneElsewhereAndOneUnknown() throws Exception {
        // Harm: the window's tests of the project switcher see no row to show, the same state
        // every time, or no second open project to leave unshown, and never meet the states a
        // person meets.
        final JsonNode rows = json(call(runtime, "GET", "/projects", null));

        assertThat(rows.valueStream().map(r -> r.path("state").asString()).toList())
                .as("the states of the four mock projects")
                .containsExactly("open", "open", "elsewhere", "unknown");
        assertThat(rows.get(0).path("needsYou").asInt(-1))
                .as("the first open project's count")
                .isGreaterThanOrEqualTo(0);
        assertThat(rows.get(1).path("atWork").asInt(-1))
                .as("the second open project's runs at work")
                .isGreaterThanOrEqualTo(0);
        assertThat(rows.get(2).path("host").asString()).as("the host elsewhere").isNotBlank();
        assertThat(rows.get(3).has("host")).as("no host while unknown").isFalse();
    }

    @Test
    void theMockBoardComesInSeveralPagesThatHoldEveryStoryOnce() throws Exception {
        // Harm: a mock board answered in one page never has the window's tests follow a next
        // page, and a story lost or repeated where a page ends shows them another board.
        final List<String> expected = new ArrayList<>();
        windowMock().get("stories").forEach(story -> expected.add(story.get("id").asString()));
        final int[] pages = new int[1];

        final List<String> served = new ArrayList<>();
        allStories("any", pages)
                .get("stories")
                .forEach(story -> served.add(story.get("id").asString()));

        assertThat(expected).as("the window's mock board holds stories").isNotEmpty();
        assertThat(pages[0]).as("the pages the mock board comes in").isGreaterThan(1);
        assertThat(served)
                .as("every story of the window's mock board once, in its order")
                .containsExactlyElementsOf(expected);
    }

    @Test
    void everyProjectTheWindowGivesIsKeptWithoutACount() throws Exception {
        // Harm: a person who plans in more projects than a fixed count is refused the next one.
        for (int project = 1; project <= 12; project++) {
            assertThat(
                            call(runtime, "GET", "/projects/many" + project + "/stories", null)
                                    .statusCode())
                    .as("reading project %d", project)
                    .isEqualTo(200);
        }
    }

    @Test
    void theMockListsAnIssueInNoStoryThroughTheBoardApi() throws Exception {
        // Harm: the window's tests cannot expose work omitted from every story.

        final JsonNode answer = json(call(runtime, "GET", "/projects/any/issues?story=none", null));

        assertThat(answer.path("revision").asString())
                .as("the mock board's revision")
                .isEqualTo("mock@1");
        assertThat(answer.path("issues").valueStream().map(i -> i.path("id").asString()).toList())
                .as("the mock's issue that no story names")
                .containsExactly("B900");
        assertThat(answer.at("/issues/0/worker").asString())
                .as("the same issue fields the mock serves for story issues")
                .isEqualTo("AGENT");
    }

    @Test
    void everyIssueOfTheMockBoardNamesItsWorkerAndSomeArePeoples() throws Exception {
        // A mock issue without a worker, or none a person works, leaves the window's tests of a
        // person's issue nothing to show.
        final List<String> workers = new ArrayList<>();
        allStories("any")
                .get("stories")
                .forEach(
                        story ->
                                story.get("issues")
                                        .forEach(
                                                issue ->
                                                        workers.add(
                                                                String.valueOf(
                                                                        issue.path("worker")
                                                                                .asString(null)))));
        assertThat(workers)
                .as("the workers of the mock board's issues")
                .isNotEmpty()
                .containsOnly("AGENT", "MANUAL")
                .contains("AGENT", "MANUAL");
    }

    @Test
    void theMockAnswersAWorkerChangeAsItAnswersAMove() throws Exception {
        // The window tests its handling of a save against the mock; a different answer hides it.
        final HttpResponse<String> move =
                move(
                        runtime,
                        "/projects/moved",
                        "{\"moves\": [{\"issue\": \"PJ74\", \"to\":" + " \"Estimated\"}]}");
        final HttpResponse<String> worker =
                call(
                        runtime,
                        "PUT",
                        "/projects/worked/issues/PJ74/worker",
                        "{\"worker\": \"MANUAL\", \"seen\": "
                                + seen(runtime, "/projects/worked")
                                + "}");
        assertThat(move.statusCode()).as("a move is queued: %s", move.body()).isEqualTo(202);
        assertThat(worker.statusCode())
                .as(
                        "the status of a worker change, which is written on the call: %s",
                        worker.body())
                .isEqualTo(200);
        assertThat(JSON.readTree(worker.body()).path("revision").asString())
                .as("the revision after a worker change, as after the move")
                .isEqualTo(allStories("moved").get("revision").asString());
        final JsonNode issue =
                json(call(runtime, "GET", "/projects/worked/issues/PJ74", null)).get("issue");
        assertThat(issue.get("worker").asString())
                .as("the worker read after the change")
                .isEqualTo("MANUAL");
    }

    @Test
    void theMockAnswersAPreviewFromItsBoardAndMovesNothing() throws Exception {
        // Harm: the window's tests of the warning would pass against a mock that saved on preview.
        final HttpResponse<String> preview =
                call(
                        runtime,
                        "POST",
                        "/projects/any/moves/preview",
                        "{\"moves\": [{\"issue\": \"B542\", \"to\":" + " \"Review\"}]}");
        assertThat(preview.statusCode()).as("the status: %s", preview.body()).isEqualTo(200);
        final JsonNode answer = JSON.readTree(preview.body());
        assertThat(answer.at("/issues/0/id").asString())
                .as("the issue the preview moves")
                .isEqualTo("B542");
        assertThat(answer.at("/issues/0/to").asString()).isEqualTo("Review");
        assertThat(answer.path("digest").asString()).matches("[0-9a-f]{64}");
        assertThat(revision("any")).as("the board after the preview").isEqualTo("mock@1");
    }

    @Test
    void aMoveShowsInTheNextReadAndOnTheStream() throws Exception {
        // The window's tests of a save would pass against a mock that never saved.
        final RuntimeDirectories.Address address = RuntimeDirectories.read(runtime);
        final HttpResponse<java.util.stream.Stream<String>> stream =
                PersonCalls.stream(address, "/projects/any/events");
        try (java.util.stream.Stream<String> lines = stream.body()) {
            final CompletableFuture<Boolean> told =
                    CompletableFuture.supplyAsync(
                            () -> lines.anyMatch(line -> line.equals("id:mock@2")));
            final HttpResponse<String> move =
                    move(
                            runtime,
                            "/projects/any",
                            "{\"moves\": [{\"issue\": \"B542\", \"to\":" + " \"Review\"}]}");
            assertThat(move.statusCode()).as("the status: %s", move.body()).isEqualTo(202);
            assertThat(JSON.readTree(move.body()).at("/items/0/id").asString())
                    .as("the issue the queued save moves")
                    .isEqualTo("B542");
            final JsonNode issue =
                    json(call(runtime, "GET", "/projects/any/issues/B542", null)).get("issue");
            assertThat(issue.get("state").asString())
                    .as("the moved issue in the next read")
                    .isEqualTo("Review");
            assertThat(told.get(20, TimeUnit.SECONDS))
                    .as("the new revision told on the open stream")
                    .isTrue();
        }
    }

    @Test
    void aQueuedMoveIsReadAsSavedOnceWritten() throws Exception {
        // Harm: the window and an agent are told a save the mock answered never existed, so they
        // show it as lost or move the issue again.
        final HttpResponse<String> move =
                move(
                        runtime,
                        "/projects/any",
                        "{\"moves\": [{\"issue\": \"B542\", \"to\":" + " \"Review\"}]}");
        assertThat(move.statusCode()).as("the status: %s", move.body()).isEqualTo(202);
        final String save = JSON.readTree(move.body()).path("save").asString();
        assertThat(save).as("the queued save's id").isNotEmpty();

        final long until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        HttpResponse<String> state = call(runtime, "GET", "/projects/any/saves/" + save, null);
        while (state.statusCode() == 200
                && !"SAVED".equals(JSON.readTree(state.body()).path("state").asString())
                && System.nanoTime() < until) {
            Thread.onSpinWait();
            state = call(runtime, "GET", "/projects/any/saves/" + save, null);
        }
        assertThat(state.statusCode()).as("the save's state: %s", state.body()).isEqualTo(200);
        assertThat(JSON.readTree(state.body()).path("state").asString()).isEqualTo("SAVED");
        assertThat(JSON.readTree(state.body()).path("items").toString()).isEqualTo("[\"B542\"]");
    }

    @Test
    void aMoveThatChangesNothingQueuesNoSave() throws Exception {
        // Harm: a save id the mock never keeps, which getSave answers as unknown.
        final HttpResponse<String> move =
                move(
                        runtime,
                        "/projects/any",
                        "{\"moves\": [{\"issue\": \"B542\", \"to\":"
                                + " \""
                                + json(call(runtime, "GET", "/projects/any/issues/B542", null))
                                        .path("issue")
                                        .path("state")
                                        .asString()
                                + "\"}]}");
        assertThat(move.statusCode()).as("the status: %s", move.body()).isEqualTo(202);
        assertThat(JSON.readTree(move.body()).has("save")).as("no save").isFalse();
        assertThat(JSON.readTree(move.body()).at("/items/0/state").asString())
                .isEqualTo("UNCHANGED");
    }

    @Test
    void theFixedStoryIsQueuedAndWritesWhatItsFirstRepositoryHolds() throws Exception {
        // The window's handling of a half-made save could not be tested against the mock.
        final HttpResponse<String> move =
                move(
                        runtime,
                        "/projects/any",
                        "{\"moves\": [{\"story\": \"ST292\", \"to\": \"Rejected\"}]}");
        assertThat(move.statusCode()).as("the status: %s", move.body()).isEqualTo(202);
        assertThat(allStories("any").get("revision").asString())
                .as("the revision holding what was pushed")
                .isEqualTo("mock@2");
    }

    @Test
    void aPreviewOfTheMockPlanAnswersItsStoriesItsCriticalPathAndNothingMoved() throws Exception {
        // Harm: an agent's tests of the preview get nothing from the mock, or a mock that moves.
        final JsonNode plan =
                json(call(runtime, "GET", "/projects/any/plans/mock-plan?placements=true", null));
        final JsonNode preview =
                json(
                        call(
                                runtime,
                                "POST",
                                "/projects/any/plans/mock-plan/preview?placements=true",
                                "{\"inputs\":{\"wip\":2},\"seen\":{\"revision\":"
                                        + plan.path("revision").asLong()
                                        + "}}"));

        assertThat(preview.path("revision").asLong())
                .as("the mock plan's revision")
                .isEqualTo(plan.path("revision").asLong());
        assertThat(preview.path("ends").size())
                .as("each story's ends")
                .isEqualTo(plan.path("stories").size());
        assertThat(preview.path("critical").size()).as("the critical path").isPositive();
        assertThat(preview.path("moved").size()).as("nothing moved").isZero();
        assertThat(preview.path("placements").size())
                .as("every placement")
                .isEqualTo(plan.path("placements").size());
    }

    @Test
    void aParentClosedOverItsOpenSubIssueIsRefused() throws Exception {
        // Without a sub-issue in the mock, the window could not test this refusal at all.
        final HttpResponse<String> move =
                move(
                        runtime,
                        "/projects/any",
                        "{\"moves\": [{\"issue\": \"B540\", \"to\":" + " \"Finished\"}]}");
        assertThat(JSON.readTree(move.body()).path("type").asString())
                .as("the refusal of a parent closed over its open sub-issue: %s", move.body())
                .isEqualTo("urn:porelo-planner:MoveNotAllowed");
        assertThat(
                        json(call(runtime, "GET", "/projects/any/issues/B540", null))
                                .get("issue")
                                .get("state")
                                .asString())
                .as("the parent after the refusal")
                .isEqualTo("Implementing");
    }

    @Test
    void aResetBringsBackTheFirstRevisionAndOneProjectsMoveLeavesAnother() throws Exception {
        // A test's moves seen by the next test or another project make the window's tests flaky.
        move(
                runtime,
                "/projects/moved",
                "{\"moves\": [{\"issue\": \"B542\", \"to\":" + " \"Review\"}]}");
        assertThat(revision("moved")).as("the moved project's revision").isEqualTo("mock@2");
        assertThat(revision("other")).as("the other project's revision").isEqualTo("mock@1");

        call(runtime, "POST", "/mock/reset", null);

        assertThat(revision("moved")).as("the revision after the reset").isEqualTo("mock@1");
    }

    @Test
    void theMockAnswersAQueryOverItsBoardAndDurationsHoldNoRows() throws Exception {
        // Harm: the query reaching no board in the mock mode, or the wiring of its controller, the
        // records and the access filter untested end to end.

        final HttpResponse<String> stories =
                call(
                        runtime,
                        "POST",
                        "/projects/any/query",
                        "{\"text\": \"SELECT id, state FROM stories ORDER BY id\"}");
        assertThat(stories.statusCode()).as("the status: %s", stories.body()).isEqualTo(200);
        final JsonNode answer = JSON.readTree(stories.body());
        assertThat(answer.path("view").asString()).isEqualTo("stories");
        assertThat(answer.path("rows").size()).as("the mock board's stories").isGreaterThan(0);
        assertThat(answer.path("total").asInt()).isEqualTo(answer.path("rows").size());

        final JsonNode durations =
                JSON.readTree(
                        call(
                                        runtime,
                                        "POST",
                                        "/projects/any/query/plans",
                                        "{\"text\": \"SELECT repository, size FROM durations\"}")
                                .body());
        assertThat(durations.path("rows").size()).as("no Porelo, no durations").isZero();
        assertThat(durations.path("columns").size()).isEqualTo(2);
    }

    @Test
    void theMockSavesAStorysPriorityInMemoryAsTheGitHubStoreDoes() throws Exception {
        // Harm: the mock board refusing a priority the window's tests set, or a raise that writes
        // the list and then fails on the priority, leaving a half saved board.
        final HttpResponse<String> priority =
                call(
                        runtime,
                        "PUT",
                        "/projects/any/stories/ST294/priority",
                        "{\"priority\": \"Highest\", \"seen\": "
                                + seen(runtime, "/projects/any")
                                + "}");
        assertThat(priority.statusCode())
                .as("the status of a priority change: %s", priority.body())
                .isEqualTo(200);

        final JsonNode story =
                JSON.readTree(call(runtime, "GET", "/projects/any/stories/ST294", null).body());
        assertThat(story.path("story").path("priority").asString())
                .as("the priority the board shows after the save")
                .isEqualTo("Highest");

        final HttpResponse<String> lowered =
                call(
                        runtime,
                        "PUT",
                        "/projects/any/stories/ST294/priority",
                        "{\"priority\": \"Lowest\", \"seen\": "
                                + seen(runtime, "/projects/any")
                                + "}");
        assertThat(lowered.statusCode())
                .as("a lower one is saved or refused for an open issue, never not offered")
                .isIn(200, 422);
    }

    @Test
    void theMockAnswersAnAddOfAnIssueMadeOutsideTheProjectAsNotOffered() throws Exception {
        // Harm: the mock answered the add as saved or as no longer offered, so the window's tests
        // passed an add that never happened or reloaded a board that never changes.
        final HttpResponse<String> added =
                call(
                        runtime,
                        "POST",
                        "/projects/any/items",
                        "{\"issue\": \"porelo#7\", \"seen\": "
                                + seen(runtime, "/projects/any")
                                + "}");
        assertThat(added.statusCode()).as("the status of an add: %s", added.body()).isEqualTo(501);
        assertThat(JSON.readTree(added.body()).path("type").asString())
                .as("the refusal of an add")
                .isEqualTo("urn:porelo-planner:NotOffered");
    }

    @Test
    void aReviewerAskedForIsServedWithItsPlaceUntilTheNextReset() throws Exception {
        // The window's planning tests start a reviewer from the order the planner serves; a mock
        // that serves none, another role or no place leaves that start untested, and one that
        // keeps it past a reset makes the next test start from another board.
        assertThat(call(runtime, "POST", "/mock/projects/reviewed/reviewer", null).statusCode())
                .as("a reviewer asked for")
                .isEqualTo(204);
        final JsonNode starts =
                json(call(runtime, "GET", "/projects/reviewed/stories/ST14/work", null))
                        .at("/work/starts");
        assertThat(starts.size()).as("one start waits").isEqualTo(1);
        assertThat(
                        List.of(
                                starts.at("/0/role/name").asString(),
                                starts.at("/0/role/endKind").asString(),
                                starts.at("/0/role/workspace").asString(),
                                starts.at("/0/place/gatePush/name").asString(),
                                starts.at("/0/issues/0").asString()))
                .as("a reviewer reading at the gate push the issue's work waits at")
                .containsExactly("reviewer", "GIVES_POINTS", "foreign", "mock-author", "PJ58");
        // The same run, wherever the window reads the work of the runs.
        final JsonNode story =
                json(call(runtime, "GET", "/projects/reviewed/stories/ST14/work", null))
                        .get("work");
        final JsonNode issue =
                json(call(runtime, "GET", "/projects/reviewed/issues/PJ58/work", null)).get("work");
        assertThat(issue.get("issue").asString()).as("the issue's work").isEqualTo("PJ58");
        for (final JsonNode told :
                List.of(
                        json(call(runtime, "GET", "/projects/reviewed/work", null)),
                        firstWork("reviewed"))) {
            assertThat(told.at("/stories/0/story").asString()).as("the run").isEqualTo("ST14");
            assertThat(told.at("/stories/0/work")).as("its work").isEqualTo(story);
            assertThat(told.get("issues").valueStream().toList())
                    .as("the issue's work beside it")
                    .contains(issue);
            assertThat(told.at("/installation/kind").asString())
                    .as("the mock takes plans")
                    .isEqualTo("READY");
        }

        call(runtime, "POST", "/mock/reset", null);
        assertThat(
                        json(call(runtime, "GET", "/projects/reviewed/stories/ST14/work", null))
                                .get("work")
                                .isNull())
                .as("no run after the reset")
                .isTrue();
    }

    /** The first work event of a project's stream. */
    private static JsonNode firstWork(final String project) throws Exception {
        final HttpResponse<Stream<String>> stream =
                PersonCalls.stream(
                        RuntimeDirectories.read(runtime), "/projects/" + project + "/events");
        try (Stream<String> lines = stream.body()) {
            final CompletableFuture<String> data =
                    CompletableFuture.supplyAsync(
                            () ->
                                    lines.dropWhile(line -> !line.equals("event:work"))
                                            .filter(line -> line.startsWith("data:"))
                                            .findFirst()
                                            .orElseThrow()
                                            .substring("data:".length()));
            return JSON.readTree(data.get(20, TimeUnit.SECONDS));
        }
    }

    @Test
    void aHeldSaveAskedForIsListedWithItsAnswerAndTriesUntilItIsResent() throws Exception {
        // The window's tests of a held save read it from the planner's mock; a mock that serves
        // none, or one without the forge's answer, its request id or its tries, leaves the
        // window's held-save row untested, and one kept past a resend or a reset leaks into the
        // next test.
        assertThat(call(runtime, "POST", "/mock/projects/held/held", null).statusCode())
                .as("a held save asked for")
                .isEqualTo(204);

        final JsonNode saves = heldSaves("held");
        assertThat(saves.size()).as("one line of held saves").isEqualTo(1);
        final JsonNode save = saves.path(0);
        assertThat(save.path("id").asString()).as("its id").isEqualTo(MockHeldSaves.SAVE);
        final List<String> folded = new ArrayList<>();
        save.path("saves").forEach(each -> folded.add(each.asString()));
        assertThat(folded)
                .as("two saves folded into it")
                .containsExactly(MockHeldSaves.FOLDED, MockHeldSaves.SAVE);
        assertThat(save.path("resendable").asBoolean()).as("a window's save").isTrue();
        assertThat(
                        List.of(
                                save.at("/changes/0/target").asString(),
                                save.at("/changes/0/field").asString(),
                                save.at("/changes/0/saved").asString()))
                .as("the one field it would change")
                .containsExactly(MockHeldSaves.ISSUE, "priority", MockHeldSaves.PRIORITY);
        assertThat(save.at("/answer/requestId").asString())
                .as("the forge's answer with its request id")
                .isEqualTo(MockHeldSaves.REQUEST_ID);
        final List<String> results = new ArrayList<>();
        save.path("tries").forEach(each -> results.add(each.path("result").asString()));
        assertThat(results)
                .as("three tries, of both saves")
                .containsExactly("REFUSED", "REFUSED", "HELD");

        assertThat(
                        call(
                                        runtime,
                                        "POST",
                                        "/projects/held/saves/" + MockHeldSaves.SAVE + "/resend",
                                        null)
                                .statusCode())
                .as("the save resent")
                .isEqualTo(200);
        assertThat(heldSaves("held").size()).as("none held once resent").isZero();

        call(runtime, "POST", "/mock/projects/held/held", null);
        call(runtime, "POST", "/mock/reset", null);
        assertThat(heldSaves("held").size()).as("none held after a reset").isZero();
    }

    @Test
    void aSaveRefusedForWhatItWouldWriteIsHeldButNeverOfferedToBeResent() throws Exception {
        // Sending a save the store refused for its content again can never pass: offered for a
        // resend, it keeps the person retrying a save that is refused each time.
        assertThat(
                        call(runtime, "POST", "/mock/projects/review/held?review=true", null)
                                .statusCode())
                .as("the review's saves asked for")
                .isEqualTo(204);

        final JsonNode saves = heldSaves("review");
        final java.util.Map<String, JsonNode> byId = new java.util.HashMap<>();
        saves.forEach(each -> byId.put(each.path("id").asString(), each));
        assertThat(byId.keySet())
                .as("the folded line and the review's five")
                .containsExactlyInAnyOrder(
                        MockHeldSaves.SAVE,
                        MockHeldSaves.LONG,
                        MockHeldSaves.CONTENT,
                        MockHeldSaves.BACK,
                        MockHeldSaves.LOOKED,
                        MockHeldSaves.ALIKE);
        assertThat(byId.get(MockHeldSaves.LOOKED).path("ending").asString())
                .as("a lost answer is being looked up")
                .isEqualTo("UNKNOWN");
        assertThat(byId.get(MockHeldSaves.ALIKE).path("matches").size())
                .as("both items that read like it")
                .isEqualTo(2);
        assertThat(
                        byId.get(MockHeldSaves.BACK)
                                .path("changes")
                                .get(0)
                                .path("movesBack")
                                .asBoolean())
                .as("a state the issue has passed is told as a move back")
                .isTrue();
        assertThat(byId.get(MockHeldSaves.BACK).path("changes").get(1).has("movesBack"))
                .as("and its priority is not")
                .isFalse();
        assertThat(byId.get(MockHeldSaves.LONG).path("changes").size())
                .as("the long save's eight blockers")
                .isEqualTo(8);
        assertThat(byId.get(MockHeldSaves.LONG).path("resendable").asBoolean())
                .as("a save refused as changed on the forge")
                .isTrue();
        assertThat(byId.get(MockHeldSaves.CONTENT).path("resendable").asBoolean())
                .as("a save refused for what it would write")
                .isFalse();
        assertThat(
                        call(
                                        runtime,
                                        "POST",
                                        "/projects/review/saves/"
                                                + MockHeldSaves.CONTENT
                                                + "/resend",
                                        null)
                                .statusCode())
                .as("its resend refused")
                .isEqualTo(422);
        assertThat(heldSaves("review").size()).as("all six still held").isEqualTo(6);
    }

    /** The held saves of a project, as its own read answers them. */
    private static JsonNode heldSaves(final String project) throws Exception {
        final var response = call(runtime, "GET", "/projects/" + project + "/saves", null);
        assertThat(response.statusCode()).as("the held-save read").isEqualTo(200);
        return JSON.readTree(response.body()).path("saves");
    }

    @Test
    void aMockProfileWithoutTheArgumentLeavesThePlannerReal() throws Exception {
        // Only --mock may serve the stand-in board; an environment naming a profile must not.
        final Path plain = RuntimeDirectories.create();
        try (ConfigurableApplicationContext planner =
                start(plain, "--spring.profiles.active=mock")) {
            assertThat(call(plain, "GET", "/projects/any/stories", null).statusCode())
                    .as("a project asked of a planner started with the profile alone")
                    .isEqualTo(404);
            assertThat(call(plain, "POST", "/mock/reset", null).statusCode())
                    .as("the reset of a planner started with the profile alone")
                    .isEqualTo(404);
            assertThat(call(plain, "POST", "/mock/projects/any/reviewer", null).statusCode())
                    .as("a mock reviewer asked of a planner started with the profile alone")
                    .isEqualTo(404);
        } finally {
            RuntimeDirectories.delete(plain);
        }
    }

    @Test
    void withoutTheMockModeTheResetAndTheMockReviewerAreNotFound() throws Exception {
        // A person's planner must offer nothing that throws its boards away or plants a run.
        final Path plain = RuntimeDirectories.create();
        try (ConfigurableApplicationContext planner = start(plain)) {
            final HttpResponse<String> answer = call(plain, "POST", "/mock/reset", null);
            assertThat(answer.statusCode())
                    .as("the status of a reset without the mock mode")
                    .isEqualTo(404);
            assertThat(call(plain, "POST", "/mock/projects/any/reviewer", null).statusCode())
                    .as("the status of a mock reviewer asked for without the mock mode")
                    .isEqualTo(404);
        } finally {
            RuntimeDirectories.delete(plain);
        }
    }

    @Test
    void aPlannerWithAWindowFollowingItStopsAtOnce() throws Exception {
        // A stream that holds the stop keeps the planner running after its window asked it to end.
        final Path own = RuntimeDirectories.create();
        try {
            final ConfigurableApplicationContext planner = start(own, "--mock");
            final RuntimeDirectories.Address address = RuntimeDirectories.read(own);
            final HttpResponse<java.util.stream.Stream<String>> stream =
                    PersonCalls.stream(address, "/projects/any/events");
            assertThat(stream.statusCode()).as("the stream's status").isEqualTo(200);
            final long start = System.nanoTime();
            planner.close();
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start))
                    .as("the stop with a stream open")
                    .isLessThan(java.time.Duration.ofSeconds(5));
            stream.body().close();
        } finally {
            RuntimeDirectories.delete(own);
        }
    }

    private static ConfigurableApplicationContext start(final Path runtime, final String... more) {
        final List<String> args =
                new ArrayList<>(
                        List.of(
                                "--planner.runtime-directory=" + runtime,
                                // A start without --mock keeps a log, never in the person's folder.
                                "--planner.log.base=" + runtime,
                                // Nor does it open the projects the person's own planner keeps.
                                "--planner.state.base=" + runtime.resolve("state")));
        args.addAll(List.of(more));
        return PlannerApplication.run(args.toArray(String[]::new));
    }

    private static JsonNode windowMock() throws IOException {
        return JSON.readTree(Files.readString(WINDOW_MOCK, StandardCharsets.UTF_8));
    }

    private static List<String> ids(final JsonNode stories) {
        final List<String> ids = new ArrayList<>();
        stories.forEach(
                story -> {
                    final List<String> issues = new ArrayList<>();
                    story.get("issues").forEach(issue -> issues.add(issue.get("id").asString()));
                    ids.add(
                            story.get("id").asString()
                                    + " "
                                    + story.get("state").asString()
                                    + " "
                                    + issues);
                });
        return ids;
    }

    private static List<String> states(final JsonNode workflow) {
        final List<String> states = new ArrayList<>();
        workflow.get("states")
                .forEach(
                        state ->
                                states.add(
                                        state.get("name").asString()
                                                + " "
                                                + state.get("kind").asString()));
        return states;
    }

    private static String revision(final String project) throws Exception {
        return allStories(project).get("revision").asString();
    }

    /**
     * Reads every page of a project's stories and answers them as one list beside the first page's
     * revision.
     */
    private static JsonNode allStories(final String project) throws Exception {
        return allStories(project, new int[1]);
    }

    /**
     * Reads every page as {@link #allStories(String)} does and counts the pages read into the first
     * element of the array given.
     */
    private static JsonNode allStories(final String project, final int[] pages) throws Exception {
        final JsonNode first =
                json(call(runtime, "GET", "/projects/" + project + "/stories", null));
        final ArrayNode all = JSON.createArrayNode();
        JsonNode page = first;
        while (true) {
            pages[0]++;
            all.addAll((ArrayNode) page.get("stories"));
            if (!page.hasNonNull("next")) {
                break;
            }
            page =
                    json(
                            call(
                                    runtime,
                                    "GET",
                                    "/projects/"
                                            + project
                                            + "/stories?after="
                                            + URLEncoder.encode(
                                                    page.get("next").asString(),
                                                    StandardCharsets.UTF_8),
                                    null));
        }
        final ObjectNode board = JSON.createObjectNode();
        board.put("revision", first.get("revision").asString());
        board.set("stories", all);
        return board;
    }

    private static JsonNode json(final HttpResponse<String> answer) {
        assertThat(answer.statusCode()).as("the status of %s", answer.uri()).isEqualTo(200);
        return JSON.readTree(answer.body());
    }

    /** Moves as the window does: the batch's preview first, then the save with its digest. */
    private static HttpResponse<String> move(
            final Path runtime, final String project, final String batch) throws Exception {
        final HttpResponse<String> preview =
                call(runtime, "POST", project + "/moves/preview", batch);
        return call(runtime, "POST", project + "/moves", Previewed.moves(batch, preview.body()));
    }

    /** The versions of the project's items as its board answers them, as the window keeps them. */
    private static String seen(final Path runtime, final String project) throws Exception {
        return Seens.ofAnswer(allStories(project.substring("/projects/".length())).toString());
    }

    private static HttpResponse<String> call(
            final Path runtime, final String method, final String path, final String body)
            throws Exception {
        final RuntimeDirectories.Address address = RuntimeDirectories.read(runtime);
        final PersonCalls.Call request =
                PersonCalls.call(address, method, path, "application/json", body);
        return request.send(new PlannerClient.Header("Accept", "application/json"));
    }
}
