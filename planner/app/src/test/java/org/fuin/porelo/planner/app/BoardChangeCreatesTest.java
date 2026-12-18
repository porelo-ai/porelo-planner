package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The saves a board change makes its new issues with. */
class BoardChangeCreatesTest {

    @TempDir Path state;

    private WritePathRig rig;

    @BeforeEach
    void open() {
        rig = new WritePathRig(state);
    }

    @AfterEach
    void close() throws Exception {
        rig.close();
    }

    private int lastBefore;

    private static ObjectNode create(final ObjectNode body, final String key) {
        final ObjectNode made = body.withArray("creates").addObject();
        made.put("key", key).put("repository", "example-app").put("title", "Made " + key);
        made.putObject("parts").put("whatMustBeTrue", "It works.");
        return made;
    }

    private JsonNode applied(final ObjectNode body) throws Exception {
        return rig.call("POST", "/changes", List.of(), body.toString()).path("results");
    }

    private static void is(final JsonNode result, final String outcome) {
        assertThat(result.path("outcome").asString()).as(result.toString()).isEqualTo(outcome);
    }

    private StandInTracker.Held made(final JsonNode result) {
        return rig.tracker.held(result.path("item").asString());
    }

    @Test
    void aNewIssueIsMadeWithAllItsPartsAndNothingOfItIsWrittenLater() throws Exception {
        // Harm: a call that ends between two saves leaves an issue without its plan, and the same
        // call again makes a second one, since the first has another text.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        final ObjectNode made = create(body, "one").put("size", "S").put("worker", "MANUAL");
        ((ObjectNode) made.path("parts"))
                .put("covers", "All of it.")
                .put("plan", "1. Build it.")
                .put("acceptance", "- It is seen.");
        final JsonNode[] results = new JsonNode[1];

        final WritePathRig.Counts counts = rig.measure(() -> results[0] = applied(body));

        is(results[0].get(0), "SAVED");
        assertThat(counts.saves()).as("one save").isEqualTo(1);
        assertThat(counts.writes())
                .as("one call of execute, no later write")
                .containsEntry("execute", 1);
        assertThat(made(results[0].get(0)).body())
                .as("the body made")
                .contains("All of it.", "It works.", "1. Build it.", "- It is seen.");
    }

    @Test
    void anIssueWithAPartItsBodyCannotHoldIsNotMade() throws Exception {
        // Harm: an issue refused for its plan stands without it, and is made again when it is
        // sent again.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        ((ObjectNode) create(body, "one").path("parts")).put("plan", "## Acceptance\n\nNo.");
        final JsonNode[] results = new JsonNode[1];

        final WritePathRig.Counts counts = rig.measure(() -> results[0] = applied(body));

        is(results[0].get(0), "REFUSED");
        assertThat(results[0].get(0).toString()).as("the part is named").contains("Plan");
        assertThat(counts.writes()).as("nothing made").isEmpty();
    }

    @Test
    void theBlockersOfAllCreatesAreOneSaveAndStand() throws Exception {
        // Harm: an issue started although what blocks it is not done, its blocker lost.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "first");
        create(body, "second").withArray("blockedBy").add("first");
        create(body, "third").withArray("blockedBy").add("first").add("second");
        final JsonNode[] results = new JsonNode[1];

        final WritePathRig.Counts counts = rig.measure(() -> results[0] = applied(body));

        results[0].forEach(result -> is(result, "SAVED"));
        assertThat(counts.saves()).as("three creates and their blockers").isEqualTo(4);
        assertThat(made(results[0].get(1)).blockers())
                .as("the second's blockers")
                .containsExactly(made(results[0].get(0)).id());
        assertThat(made(results[0].get(2)).blockers())
                .as("the third's blockers")
                .containsExactly(made(results[0].get(0)).id(), made(results[0].get(1)).id());
        assertThat(results[0].get(2).path("version").asString())
                .as("the version answered is the one with its blockers")
                .isEqualTo(
                        rig.board()
                                .issue(results[0].get(2).path("item").asString())
                                .orElseThrow()
                                .version()
                                .value());
    }

    /** Runs once at that read of the kind given after the creates of the number given. */
    private void atTheBlockers(
            final int made,
            final java.util.function.Predicate<StandInTracker.Request> kind,
            final int read,
            final Runnable then) {
        final AtomicInteger creates = new AtomicInteger();
        final AtomicInteger reads = new AtomicInteger();
        rig.tracker.gate(
                request -> {
                    if (request.creates()) {
                        creates.addAndGet(request.count("CreateIssue"));
                    } else if (creates.get() == made
                            && kind.test(request)
                            && reads.incrementAndGet() == read) {
                        then.run();
                    }
                });
    }

    /** The id the next issue but that many gets, read before any is made. */
    private String toBeMade(final int at) {
        return "example-app#" + (lastBefore + at);
    }

    private JsonNode fourOfThemBlockedByTheFirst() throws Exception {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "first");
        for (final String key : List.of("second", "third", "fourth")) {
            create(body, key).withArray("blockedBy").add("first");
        }
        return applied(body);
    }

    @Test
    void anIssueWhoseBlockersAPersonChangedKeepsNoOtherFromItsBlocker() throws Exception {
        // Harm: a blocker a person set is written over, an issue is made twice, or an issue is
        // answered by what became of another's blockers.
        final String other = WritePathRig.free(0);
        lastBefore =
                Integer.parseInt(
                        rig.tracker.last("example-app").id().substring("example-app#".length()));
        // After the planner read the made issues, right before the link's check reads them.
        atTheBlockers(
                4,
                StandInTracker.Request::readsIssues,
                1,
                () -> rig.tracker.held(toBeMade(3)).blockedBy(rig.tracker.held(other)));

        final JsonNode results = fourOfThemBlockedByTheFirst();

        // Each issue's blockers are a batch of their own: the one refused leaves the others
        // written, and each is answered by what became of its own.
        for (final int at : List.of(0, 1, 3)) {
            is(results.get(at), "SAVED");
        }
        is(results.get(2), "REFUSED");
        for (final int at : List.of(1, 3)) {
            assertThat(made(results.get(at)).blockers())
                    .as("the blocker of " + at)
                    .containsExactly(made(results.get(0)).id());
        }
        assertThat(made(results.get(2)).blockers())
                .as("what the person set")
                .containsExactly(other);
        assertThat(rig.tracker.last("example-app").id())
                .as("each issue made once")
                .isEqualTo(toBeMade(4));
        assertThat(rig.heldSaves()).as("the held saves").isEmpty();
    }

    void aGroupWhoseLaterLinkStandsIsSentAgainWithoutWritingItTwice() throws Exception {
        // Harm: the link that stands behind the refused one is written a second time, or its issue
        // keeps its group held as failed though it has its blocker.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "first");
        create(body, "second").withArray("blockedBy").add("first");
        create(body, "third").withArray("blockedBy").add("first");
        final AtomicInteger links = new AtomicInteger();
        rig.tracker.refuseLinks(change -> links.incrementAndGet() == 1);
        final JsonNode results = applied(body);
        final java.util.List<StandInTracker.Held> blocked =
                java.util.List.of(made(results.get(1)), made(results.get(2)));
        final StandInTracker.Held missing =
                blocked.stream()
                        .filter(held -> held.blockers().isEmpty())
                        .findFirst()
                        .orElseThrow();
        final java.util.List<String> held = rig.heldSaves();
        assertThat(held).as("the group kept").hasSize(1);
        final java.util.List<StandInTracker.Link> sent = new java.util.ArrayList<>();
        rig.tracker.refuseLinks(
                change -> {
                    sent.add(change);
                    return false;
                });

        rig.call("POST", "/saves/{id}/resend", held, "");

        assertThat(sent)
                .as("only the link that was refused")
                .containsExactly(
                        new StandInTracker.Link(missing.id(), List.of(made(results.get(0)).id())));
        blocked.forEach(
                each ->
                        assertThat(each.blockers())
                                .as("its one blocker")
                                .containsExactly(made(results.get(0)).id()));
        assertThat(rig.heldSaves()).as("nothing is held as failed").isEmpty();
    }

    void aGroupWhoseLaterLinkStandsIsWrittenInNoPartWhenSentAgainAfterARestart() throws Exception {
        // Harm: after a restart nothing tells the link that stands from a person's, so a link is
        // written unseen on an issue that moved since.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "first");
        create(body, "second").withArray("blockedBy").add("first");
        create(body, "third").withArray("blockedBy").add("first");
        final AtomicInteger links = new AtomicInteger();
        rig.tracker.refuseLinks(change -> links.incrementAndGet() == 1);
        final JsonNode results = applied(body);
        final java.util.List<StandInTracker.Held> blocked =
                java.util.List.of(made(results.get(1)), made(results.get(2)));
        final StandInTracker.Held missing =
                blocked.stream()
                        .filter(held -> held.blockers().isEmpty())
                        .findFirst()
                        .orElseThrow();
        final java.util.List<String> held = rig.heldSaves();
        assertThat(held).as("the group kept").hasSize(1);
        final java.util.List<StandInTracker.Link> sent = new java.util.ArrayList<>();
        rig.tracker.refuseLinks(
                change -> {
                    sent.add(change);
                    return false;
                });

        rig.reopen();

        final int status = rig.send("POST", "/saves/{id}/resend", held, "", null).getStatus();

        assertThat(status).as("refused as changed").isEqualTo(409);
        assertThat(sent).as("the links sent").isEmpty();
        assertThat(missing.blockers()).as("the issue without its blocker").isEmpty();
        assertThat(rig.heldSaves()).as("the group stays for the person").isEqualTo(held);
    }

    void aLinkTheTrackerRefusesIsNeverAnsweredAsSavedNorTheOtherAsRefused(final int refused)
            throws Exception {
        // Harm: an issue answered as saved stands without its blocker, or one that has it is
        // answered as refused.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "first");
        create(body, "second").withArray("blockedBy").add("first");
        create(body, "third").withArray("blockedBy").add("first");
        final AtomicInteger links = new AtomicInteger();
        rig.tracker.refuseLinks(change -> links.incrementAndGet() == refused);

        final JsonNode results = applied(body);

        is(results.get(0), "SAVED");
        for (int at = 1; at < 3; at++) {
            final boolean stands = !made(results.get(at)).blockers().isEmpty();
            is(results.get(at), stands ? "SAVED" : "REFUSED");
        }
        assertThat(made(results.get(1)).blockers().size() + made(results.get(2)).blockers().size())
                .as("the one link the tracker took")
                .isEqualTo(1);
        final int stands = made(results.get(1)).blockers().isEmpty() ? 2 : 1;
        assertThat(results.get(stands).path("version").asString())
                .as("the version of the issue that stands")
                .isEqualTo(
                        rig.board()
                                .issue(results.get(stands).path("item").asString())
                                .orElseThrow()
                                .version()
                                .value());
    }

    @Test
    void anIssueBlockedByOneAnEarlierSaveStillChangesIsSavedAfterIt() throws Exception {
        // Harm: a new issue stands without its blocker, refused as changed for the person's own
        // save queued before it.
        rig.close();
        rig = WritePathRig.sideBySide(state.resolve("beside"));
        final String blocker = WritePathRig.free(0);
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").withArray("blockedBy").add(blocker);
        final JsonNode[] results = new JsonNode[1];
        final java.util.concurrent.CompletableFuture<Void> done =
                new java.util.concurrent.CompletableFuture<>();
        rig.holdWorker();
        try {
            rig.call("POST", "/states", List.of(), WritePaths.moves(List.of(blocker)));
            final Thread call = StandingSave.started(() -> results[0] = applied(body), done);
            call.start();
            assertThat(StandingSave.seen(rig, call, done, null))
                    .as("the link waits for the blocker's save")
                    .isEqualTo(StandingSave.TURN);
        } finally {
            rig.releaseWorker();
        }
        done.get(60, java.util.concurrent.TimeUnit.SECONDS);

        is(results[0].get(0), "SAVED");
        assertThat(made(results[0].get(0)).blockers()).as("its blocker").containsExactly(blocker);
    }

    @Test
    void theNewIssuesOfAStoryRaiseItOnce() throws Exception {
        // Harm: the story is written once for each new issue, or stands below them.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").put("story", WritePathRig.story(9)).put("priority", "Highest");
        create(body, "two").put("story", WritePathRig.story(9)).put("priority", "High");
        final JsonNode[] results = new JsonNode[1];
        final AtomicInteger raises = new AtomicInteger();
        rig.tracker.gate(
                // The board's option for Highest is named Urgent.
                request ->
                        raises.addAndGet(
                                request.count("SetField example-project#9 Priority=Urgent")));

        results[0] = applied(body);

        results[0].forEach(result -> is(result, "SAVED"));
        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("Highest");
        assertThat(raises).as("the raises of the story sent").hasValue(1);
        assertThat(results[0].get(0).path("raised").toString())
                .as("the story the first issue raised")
                .contains(WritePathRig.story(9));
    }

    @Test
    void aNewIssueGitHubDidNotMakeRaisesNoStory() throws Exception {
        // Harm: a story stands above its issues for one that was never made.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").put("story", WritePathRig.story(9)).put("priority", "High");
        create(body, "two").put("story", WritePathRig.story(9)).put("priority", "Highest");
        final AtomicInteger creates = new AtomicInteger();
        rig.tracker.refuseCommands(
                command -> command.startsWith("CreateIssue ") && creates.incrementAndGet() == 2);

        final JsonNode results = applied(body);

        is(results.get(0), "SAVED");
        is(results.get(1), "REFUSED");
        assertThat(priorityOfStory()).as("raised for the one that stands").isEqualTo("High");
    }

    @Test
    void aRaiseThatFailsIsAnsweredOnTheIssueThatAskedForIt() throws Exception {
        // Harm: an issue answered as saved stands above its story with no word.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").put("story", WritePathRig.story(9)).put("priority", "High");
        create(body, "two").withArray("blockedBy").add("one");
        rig.tracker.gate(
                request -> {
                    if (raisesStory9(request)) {
                        throw new IllegalStateException("The tracker answers nothing");
                    }
                });

        final JsonNode results = applied(body);

        // The raise goes in the same write as the issue that asks for it, so neither is answered
        // as saved.
        is(results.get(0), "REFUSED");
        assertThat(results.get(0).path("raised").toString()).as("nothing raised").isEmpty();
        assertThat(results.get(1).path("outcome").asString())
                .as("the issue written with it")
                .isNotEqualTo("SAVED");
    }

    /** Whether a request is the call that raises the priority of story 9 on the board. */
    private static boolean raisesStory9(final StandInTracker.Request request) {
        return request.sends("SetField example-project#9 Priority=High");
    }

    /** Applies a body that the planner's stop cuts off at the write the gate throws at. */
    private void stoppedAt(
            final ObjectNode body,
            final java.util.function.Predicate<StandInTracker.Request> write) {
        final AtomicBoolean stopped = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.write() && (stopped.get() || write.test(request))) {
                        stopped.set(true);
                        throw new Error("the planner stops");
                    }
                });
        try {
            applied(body);
        } catch (final Throwable cut) {
            // The call has no answer.
        }
        rig.tracker.gate(null);
        assertThat(stopped).as("the stop").isTrue();
    }

    @Test
    void aStopAfterANewIssueLeavesItsStoryRaised() throws Exception {
        // Harm: the issue stands above its story, and nothing raises the story any more.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").put("story", WritePathRig.story(9)).put("priority", "High");
        create(body, "two");
        final AtomicInteger creates = new AtomicInteger();

        stoppedAt(
                body,
                request ->
                        request.creates() && creates.addAndGet(request.count("CreateIssue")) >= 2);
        rig.reopen();

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
    }

    @Test
    void aStopBetweenANewIssueAndTheRaiseOfItsStoryIsHeldForThePerson() throws Exception {
        // Harm: the story is never raised, and nobody is told.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one").put("story", WritePathRig.story(9)).put("priority", "High");

        stoppedAt(body, BoardChangeCreatesTest::raisesStory9);
        rig.reopen();

        // The link of the new issue moved the story, so the raise is not written unseen.
        assertThat(rig.heldSaves()).as("the held saves").hasSize(1);
    }

    @Test
    void aNewIssueGitHubRefusedIsNotKeptToBeMadeASecondTime() throws Exception {
        // Harm: the caller sends it again and the person sends the held save, so two issues stand.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        create(body, "one");
        rig.tracker.refuseCommands(command -> command.startsWith("CreateIssue "));

        is(applied(body).get(0), "REFUSED");

        assertThat(rig.heldSaves()).as("the held saves").isEmpty();
    }

    private String priorityOfStory() {
        rig.forget();
        return rig.board().story(WritePathRig.story(9)).orElseThrow().priority();
    }

    @Test
    void aNewStoryFromAnIssueAPersonMovedNamesThatIssueNotTheRepository() throws Exception {
        // Harm: the window shows the project's repository as gone, and the person cannot tell
        // which issue to look at again.
        final String moved = WritePathRig.free(0);
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        body.putObject("story")
                .put("title", "Tag stories")
                .put("gain", "People find them.")
                .put("test", "Tag one.")
                .put("priority", "High");
        body.putArray("existing").add(moved);
        body.set("seen", WritePathRig.JSON.readTree(rig.seen(List.of(moved))));
        rig.tracker.personEdits(moved, "parent", WritePathRig.story(8));

        final var answer = rig.send("POST", "/stories", List.of(), body.toString(), null);

        assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(409);
        final JsonNode problem = WritePathRig.JSON.readTree(answer.getContentAsString());
        assertThat(problem.path("title").asString()).isEqualTo("ItemChanged");
        final List<String> items = new java.util.ArrayList<>();
        problem.path("parameters")
                .path("items")
                .forEach(item -> items.add(item.path("id").asString()));
        assertThat(items)
                .as("the items named changed")
                .isNotEmpty()
                .allSatisfy(id -> assertThat(id).isIn(moved, WritePathRig.story(8)));
        problem.path("parameters")
                .path("items")
                .forEach(item -> assertThat(item.path("gone").asBoolean()).as("gone").isFalse());
    }
}
