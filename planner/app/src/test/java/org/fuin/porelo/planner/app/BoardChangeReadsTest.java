package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** What a board change sees of what a person edits on GitHub while it is written. */
class BoardChangeReadsTest {

    private static final String BODY = "**What must be true.** It works.\n";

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

    private static ObjectNode update(final ObjectNode body, final String issue) {
        return body.withArray("updates").addObject().put("issue", issue);
    }

    private static ObjectNode sizes(final String... issues) {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        for (final String issue : issues) {
            update(body, issue).put("size", "L");
        }
        return body;
    }

    private JsonNode applied(final ObjectNode body) throws Exception {
        return rig.call("POST", "/changes", List.of(), body.toString()).path("results");
    }

    /** A person sets the size of an issue on GitHub; the planner's board does not show it yet. */
    private void editedByAPerson(final String issue) {
        rig.tracker.describe(rig.tracker.held(issue), "Issue", BODY, "XL");
    }

    private void atTheFirst(
            final java.util.function.Predicate<StandInTracker.Request> write, final Runnable then) {
        final AtomicBoolean once = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (write.test(request) && once.compareAndSet(false, true)) {
                        then.run();
                    }
                });
    }

    private String sizeOf(final String issue) {
        return rig.board().issue(issue).orElseThrow().size();
    }

    @Test
    void anUpdateWithAPriorityTheTrackerLacksSavesNoneOfItsParts() throws Exception {
        // Harm: the item is answered as refused while its title is written.
        final String issue = WritePathRig.free(1);
        final String title = rig.board().issue(issue).orElseThrow().title();
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, issue).put("title", "Another").put("priority", "Lowest");

        final JsonNode results = applied(body);

        assertThat(results.toString()).as("the answer").contains("A priority on ");
        assertThat(rig.board().issue(issue).orElseThrow().title())
                .as("the title stands as it was")
                .isEqualTo(title);
    }

    @Test
    void anIssueAPersonEditedBeforeTheCallsReadIsRefusedAsChanged() throws Exception {
        // Harm: the call's one read shows the person's edit and the write goes over it.
        final String edited = WritePathRig.free(1);
        editedByAPerson(edited);

        final JsonNode results = applied(sizes(WritePathRig.free(0), edited));

        assertThat(results.get(0).path("outcome").asString())
                .as("the issue nobody edited")
                .isEqualTo("SAVED");
        assertThat(results.get(1).toString())
                .as("the issue edited since the board was read")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(sizeOf(edited)).as("what the person set stands").isEqualTo("XL");
    }

    @Test
    void anIssueBegunLongAfterTheReadIsReadAgainAndAnEditOfItIsSeen() throws Exception {
        // Harm: a long call writes over a field a person changed while the call was at its other
        // issues, however long that took.
        final String edited = WritePathRig.free(1);
        atTheFirst(
                StandInTracker.Request::writesBoard,
                () -> {
                    rig.clock.pass(Duration.ofSeconds(11));
                    editedByAPerson(edited);
                });

        final JsonNode results = applied(sizes(WritePathRig.free(0), edited));

        assertThat(results.get(0).path("outcome").asString())
                .as("the issue written first")
                .isEqualTo("SAVED");
        assertThat(results.get(1).toString())
                .as("the issue begun after the read was too old, and edited meanwhile")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(sizeOf(edited)).as("what the person set stands").isEqualTo("XL");
    }

    @Test
    void anIssueEditedSoonAfterTheReadIsJudgedByItAndTheAnswerShowsWhatStands() throws Exception {
        // Harm: the read after the call is left out, so the board shows what no longer stands, or
        // an edit a person made after the call's read is written over.
        // The next issue is begun within the call's read, which judges it against the issue as the
        // save's check reads it right before the write, so the person's edit is seen and stands.
        final String edited = WritePathRig.free(1);
        atTheFirst(StandInTracker.Request::writesBoard, () -> editedByAPerson(edited));

        final JsonNode results = applied(sizes(WritePathRig.free(0), edited));

        assertThat(results.get(1).toString())
                .as("the issue edited after the read")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(sizeOf(edited)).as("what the person set stands").isEqualTo("XL");
        saved(results.get(0));
        assertThat(results.get(0).path("version").asString())
                .as("the version answered is the one the board holds")
                .isEqualTo(rig.board().issue(WritePathRig.free(0)).orElseThrow().version().value());
    }

    @Test
    void aTextIsWrittenOnlyOnWhatStandsRightBeforeIt() throws Exception {
        // Harm: a text a person edits after the call's read is replaced, and their words are lost.
        final String edited = WritePathRig.free(1);
        final ObjectNode body = sizes(WritePathRig.free(0), edited);
        ((ObjectNode) body.withArray("updates").get(1)).put("title", "Ours");
        atTheFirst(
                StandInTracker.Request::writesBoard,
                () -> rig.tracker.describe(rig.tracker.held(edited), "Theirs", BODY, null));

        final JsonNode results = applied(body);

        assertThat(results.get(1).toString())
                .as("the issue whose title a person changed within the read's time")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(rig.tracker.held(edited).title()).as("the person's title").isEqualTo("Theirs");
    }

    private String sizeOnTheTracker(final String issue) {
        return String.valueOf(rig.tracker.held(issue).field(FieldNames.SIZE));
    }

    @Test
    void anIssueAPersonEditsWhileTheSaveIsOnItsWayIsRefusedAsChanged() throws Exception {
        // Harm: a field a person changes after the window saw the issue is taken as unchanged,
        // and the save is written on an issue the person changed unseen.
        final String edited = WritePathRig.free(1);
        final String size = sizeOnTheTracker(edited);
        atTheFirst(
                StandInTracker.Request::writesBoard,
                () -> rig.tracker.personEdits(edited, "size", WritePathRig.story(8)));

        final JsonNode results = applied(sizes(WritePathRig.free(0), edited));

        saved(results.get(0));
        assertThat(results.get(1).toString())
                .as("the issue whose size a person changed while the save was on its way")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(rig.tracker.personKept(edited, "size", WritePathRig.story(8)))
                .as("the size the person set stands")
                .isTrue();
        assertThat(sizeOnTheTracker(edited)).as("the size is the person's").isNotEqualTo(size);
    }

    @Test
    void aLongCallsOwnWritesDoNotRefuseTheStoryItsIssuesJoin() throws Exception {
        // Harm: the story's write is judged on the issues as the call itself left them and refused
        // as if a person had changed them.
        final ObjectNode body = sizes(WritePathRig.free(0), WritePathRig.free(1));
        body.withArray("updates")
                .forEach(each -> ((ObjectNode) each).put("story", WritePathRig.story(9)));
        atTheFirst(
                StandInTracker.Request::writesBoard, () -> rig.clock.pass(Duration.ofSeconds(11)));

        final WritePathRig.Counts counts =
                rig.measure(() -> applied(body).forEach(BoardChangeReadsTest::saved));

        assertThat(counts.saves()).as("two issues and their story, none tried again").isEqualTo(3);
        assertThat(rig.issuesOf(9))
                .as("the story's issues on GitHub")
                .endsWith(WritePathRig.free(0), WritePathRig.free(1));
    }

    @Test
    void aLongCallsOwnTitleDoesNotRefuseItsNextStep() throws Exception {
        // Harm: GitHub names the issue's title as a project field too, so the call's own title is
        // taken for a person's change and the steps after it are refused.
        final String issue = WritePathRig.free(0);
        final ObjectNode body = sizes(issue);
        ((ObjectNode) body.withArray("updates").get(0))
                .put("title", "Another")
                .putArray("blockedBy")
                .add(WritePathRig.free(5));
        atTheFirst(StandInTracker.Request::edits, () -> rig.clock.pass(Duration.ofSeconds(11)));

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(rig.tracker.held(issue).title()).as("the title on GitHub").isEqualTo("Another");
    }

    @Test
    void noStepOfALongCallIsRefusedForTheStepsBeforeIt() throws Exception {
        // Harm: any part the call wrote itself, left out where a step is judged on what it wrote
        // before, refuses the steps after it on a tracker slow enough.
        final ObjectNode body = sizes(WritePathRig.free(0));
        ((ObjectNode) body.withArray("updates").get(0))
                .put("title", "Another")
                .put("estimateMinutes", 90)
                .put("priority", "Highest")
                .put("worker", "MANUAL")
                .put("story", WritePathRig.story(9))
                .put("state", "Analyzed")
                .putArray("blockedBy")
                .add(WritePathRig.free(20));
        rig.tracker.gate(
                request -> {
                    if (request.write()) {
                        rig.clock.pass(Duration.ofSeconds(11));
                    }
                });

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(rig.issuesOf(9)).as("the story's issues").contains(WritePathRig.free(0));
        assertThat(rig.board().issue(WritePathRig.free(0)).orElseThrow().state())
                .as("the state")
                .isEqualTo("Analyzed");
    }

    @Test
    void anIssueEditedBeforeItsStoryIsWrittenIsLeftOutAlone() throws Exception {
        // Harm: an issue a person moved joins the story unseen, or the story's list is written
        // over what the person set.
        // The story's list is one write, so a conflict on it refuses every issue that joins it.
        final String edited = WritePathRig.free(0);
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, edited).put("story", WritePathRig.story(9));
        update(body, WritePathRig.free(1)).put("story", WritePathRig.story(9));
        rig.tracker.personEdits(edited, "parent", WritePathRig.story(8));
        final java.util.concurrent.atomic.AtomicInteger executes =
                new java.util.concurrent.atomic.AtomicInteger();
        rig.tracker.gate(
                request -> {
                    if (request.write()) {
                        executes.incrementAndGet();
                    }
                });

        final JsonNode results = applied(body);

        for (int at = 0; at < 2; at++) {
            assertThat(results.get(at).toString())
                    .as("an issue of the story's refused list")
                    .contains("REFUSED")
                    .contains("ItemChanged");
        }
        assertThat(rig.issuesOf(9))
                .as("the story's issues on GitHub")
                .doesNotContain(edited, WritePathRig.free(1));
        assertThat(rig.issuesOf(8)).as("where the person put the issue").contains(edited);
        assertThat(executes).as("the writes sent, none twice").hasValue(1);
    }

    @Test
    void aRefusedIssueDoesNotRaiseItsStory() throws Exception {
        // Harm: the story is raised for an issue whose own priority was refused, and stands above
        // its issues for no reason.
        final String issue = rig.issuesOf(9).getFirst();
        rig.tracker.personEdits(issue, "priority", WritePathRig.story(8));
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, issue).put("priority", "High");
        update(body, rig.issuesOf(9).get(1)).put("size", "L");

        final JsonNode results = applied(body);

        assertThat(results.get(0).path("outcome").asString())
                .as("the issue a person edited")
                .isEqualTo("REFUSED");
        assertThat(results.get(1).path("outcome").asString())
                .as("the other issue")
                .isEqualTo("SAVED");
        rig.forget();
        assertThat(priorityOfStory()).as("the story keeps its priority").isEqualTo("Medium");
    }

    @Test
    void theIssuesOfAStoryRaiseItInOneWrite() throws Exception {
        // Harm: each issue raises the story by a save of its own, or none raises it and it stands
        // below its open issues.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        rig.issuesOf(9).subList(0, 3).forEach(id -> update(body, id).put("priority", "High"));

        final java.util.concurrent.atomic.AtomicInteger raises =
                new java.util.concurrent.atomic.AtomicInteger();
        rig.tracker.gate(
                request ->
                        raises.addAndGet(
                                request.count(
                                        "SetField " + WritePathRig.story(9) + " Priority=High")));

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
        assertThat(raises).as("the raises of the story sent").hasValue(1);
    }

    @Test
    void aStopAfterAnIssuesFieldsLeavesItsStoryRaised() throws Exception {
        // Harm: the issue stands above its story, and nothing raises the story any more.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, rig.issuesOf(9).getFirst()).put("priority", "High");
        update(body, rig.issuesOf(9).get(1)).withArray("blockedBy").add(WritePathRig.free(0));

        stopped(body, StandInTracker.Request::writesBoard);
        rig.reopen();

        // The issue's fields and the raise go in one execute, so they stand or fall together.
        assertThat(priorityOfStory())
                .as("the story's priority, as the issue's own stands")
                .isEqualTo(
                        String.valueOf(
                                rig.tracker
                                        .held(rig.issuesOf(9).getFirst())
                                        .field(FieldNames.PRIORITY)));
    }

    /** Applies a body that the planner's stop cuts off at the write named. */
    private void stopped(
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

    private static ObjectNode joins(final int story, final String... issues) {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        for (final String issue : issues) {
            update(body, issue).put("story", WritePathRig.story(story));
        }
        return body;
    }

    @Test
    void everyIssueAnsweredAsJoinedStandsInItsStory() throws Exception {
        // Harm: an issue answered as saved is taken out of its story again by the write of the
        // next one, when the read between the two failed.
        final String held = WritePathRig.free(2);
        rig.tracker.describe(
                rig.tracker.held(WritePathRig.story(8)),
                "Story 8",
                "**What must be true.** It gains.\n\n## Also needs\n\n- " + held + "\n",
                null);
        rig.projects.store(WritePathRig.PROJECT).refresh();
        final AtomicBoolean joined = new AtomicBoolean();
        final AtomicBoolean failed = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.writesBoard()) {
                        joined.set(true);
                    } else if (joined.get()
                            && request.readsIssues()
                            && failed.compareAndSet(false, true)) {
                        throw new IllegalStateException("GitHub answers nothing");
                    }
                });

        final JsonNode results =
                applied(joins(9, WritePathRig.free(0), WritePathRig.free(1), held));

        saved(results.get(0));
        saved(results.get(1));
        assertThat(results.get(2).toString())
                .as("the issue another story's text lists")
                .contains("REFUSED")
                .contains("stands under Also needs");
        assertThat(rig.issuesOf(9))
                .as("the story's issues on GitHub")
                .contains(WritePathRig.free(0), WritePathRig.free(1))
                .doesNotContain(held);
    }

    @Test
    void aTextAndAStoryOfOneIssueAreBothWritten() throws Exception {
        // Harm: the story refuses the issue as changed by a person, when the call's own text
        // changed it.
        final ObjectNode body = joins(9, WritePathRig.free(0));
        ((ObjectNode) body.withArray("updates").get(0)).put("title", "Ours");

        final JsonNode results = applied(body);

        saved(results.get(0));
        assertThat(rig.issuesOf(9)).as("the story's issues").contains(WritePathRig.free(0));
        assertThat(rig.tracker.held(WritePathRig.free(0)).title())
                .as("the title")
                .isEqualTo("Ours");
    }

    @Test
    void anIssueThatMayNotJoinDoesNotKeepAnotherFromRaisingTheStory() throws Exception {
        // Harm: the issue already in the story is answered with the joining one's refusal, and the
        // story stays below it.
        // The tracker refuses the join, an edit of the story.
        rig.tracker.refuseCommands(
                command -> command.startsWith("SetChildren ") || command.startsWith("SetParent "));
        final ObjectNode body = joins(9, WritePathRig.free(0));
        update(body, rig.issuesOf(9).getFirst()).put("priority", "High");

        final JsonNode results = applied(body);

        rig.tracker.gate(null);
        assertThat(results.get(0).toString()).as("the joining issue").contains("REFUSED");
        saved(results.get(1));
        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
    }

    @Test
    void anIssueStillAboveItsStoryIsNotAnsweredAsSaved() throws Exception {
        // Harm: an issue is answered as saved while the story, whose priority a person took away,
        // stays below it, or the raise is written over what the person set.
        // The person's change lands at the call's write; the issue's priority and its story's
        // raise go in one batch, so the conflict on the story refuses both. The other issue's
        // raise is judged again on what the person set.
        atTheFirst(
                StandInTracker.Request::writesBoard,
                () -> rig.tracker.withoutPriority(rig.tracker.held(WritePathRig.story(9))));
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        rig.issuesOf(9).subList(0, 2).forEach(id -> update(body, id).put("priority", "High"));

        final String before = priorityOfStory();

        final JsonNode results = applied(body);

        assertThat(results.get(0).toString())
                .as("the issue whose raise met the person's change")
                .contains("REFUSED")
                .contains("ItemChanged");
        rig.forget();
        assertThat(
                        rig.board()
                                .issue(results.get(0).path("item").asString())
                                .orElseThrow()
                                .priority())
                .as("the refused issue's priority, not written without its raise")
                .isNotEqualTo("High");
        saved(results.get(1));
        assertThat(priorityOfStory())
                .as("the story raised for the issue answered as saved, on what the person set")
                .isEqualTo("High")
                .isNotEqualTo(before);
    }

    @Test
    void aStoryNotStartedWithinTheCallsTimeIsAnsweredAsCallTimeSpent() throws Exception {
        // Harm: a call goes on writing stories behind a client that gave up.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        for (int at = 0; at < 4; at++) {
            update(body, WritePathRig.free(at)).put("story", WritePathRig.story(9 + at));
        }
        rig.tracker.gate(
                request -> {
                    // A story's issues are written in an edit of the story.
                    if (request.edits()) {
                        rig.clock.pass(Duration.ofSeconds(50));
                    }
                });

        final JsonNode results = applied(body);

        saved(results.get(0));
        saved(results.get(1));
        assertThat(results.get(2).toString()).as("the third").contains("CallTimeSpent");
        assertThat(results.get(3).toString()).as("the fourth").contains("CallTimeSpent");
        assertThat(rig.issuesOf(11)).as("a story not started").doesNotContain(WritePathRig.free(2));
    }

    @Test
    void aStoryAnIssueMovedOutOfIsStillWrittenInALongCall() throws Exception {
        // Harm: the story is refused as changed by a person, when the call itself took an issue
        // out of it.
        final String moved = rig.issuesOf(8).getFirst();
        final ObjectNode body = joins(9, moved);
        update(body, WritePathRig.free(0)).put("story", WritePathRig.story(8));
        atTheFirst(
                StandInTracker.Request::writesBoard, () -> rig.clock.pass(Duration.ofSeconds(11)));

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(rig.issuesOf(8))
                .as("the story it left")
                .contains(WritePathRig.free(0))
                .doesNotContain(moved);
    }

    @Test
    void aStoryRefusedWholeStaysWithTheHeldSavesHoweverManyIssuesJoin() throws Exception {
        // Harm: what was refused is dropped unseen when two issues join, and kept when one does.
        editedByAPerson(WritePathRig.story(9));
        final int before = rig.heldSaves().size();
        applied(joins(9, WritePathRig.free(0)));
        final int one = rig.heldSaves().size() - before;
        rig.tracker.describe(rig.tracker.held(WritePathRig.story(9)), "Edited again", BODY, "XL");

        applied(joins(9, WritePathRig.free(1), WritePathRig.free(2)));

        assertThat(rig.heldSaves()).as("the groups kept").hasSize(before + 2 * one);
    }

    @Test
    void aGroupWrittenStraightToTheStoreIsNotRefusedForItsOwnWrite() {
        // Harm: a queue that writes a group part by part has its second part refused as changed.
        final var store = rig.projects.store(WritePathRig.PROJECT);
        final String story = WritePathRig.story(9);
        final var list = new java.util.ArrayList<>(rig.issuesOf(9));
        list.add(WritePathRig.free(0));

        final var outcome =
                store.together(
                        reads -> {
                            reads.read(java.util.Set.of(story, WritePathRig.free(0)));
                            final var basis = org.fuin.porelo.planner.store.Basis.of(store.board());
                            return rig.projects
                                    .queue(WritePathRig.PROJECT, store)
                                    .submitUnread(
                                            new org.fuin.porelo.planner.store.CommandGroup(
                                                    "g",
                                                    List.of(
                                                            new org.fuin.porelo.planner.store
                                                                    .Command.SetStoryIssues(
                                                                    "g/0",
                                                                    story,
                                                                    list,
                                                                    basis,
                                                                    org.fuin.porelo.planner.store
                                                                            .Recheck.none()),
                                                            new org.fuin.porelo.planner.store
                                                                    .Command.Write(
                                                                    "g/1",
                                                                    story,
                                                                    new org.fuin.porelo.planner
                                                                            .store.Writes(
                                                                            java.util.Map.of(),
                                                                            java.util.Map.of(),
                                                                            java.util.Map.of(),
                                                                            java.util.Map.of(
                                                                                    story, "High")),
                                                                    basis,
                                                                    org.fuin.porelo.planner.store
                                                                            .Recheck.none()))));
                        });

        assertThat(outcome)
                .as("the group's outcome")
                .isInstanceOf(org.fuin.porelo.planner.store.CommandOutcome.Done.class);
        store.refresh();
        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
    }

    @Test
    void anIssueJoinsItsStoryWhileTheWorkRecordCloses() throws Exception {
        // Harm: a save of the board fails for the record of the runs, so an issue's fields stand
        // and its story does not.
        final ObjectNode body = sizes(WritePathRig.free(0));
        ((ObjectNode) body.withArray("updates").get(0)).put("story", WritePathRig.story(9));
        final Thread closing =
                new Thread(
                        () -> {
                            try {
                                rig.records.forget(WritePathRig.PROJECT);
                            } catch (final RuntimeException refused) {
                                // The record refuses new saves either way.
                            }
                        });
        atTheFirst(
                StandInTracker.Request::writesBoard,
                () -> {
                    closing.start();
                    while (closing.isAlive() && closing.getState() != Thread.State.TIMED_WAITING) {
                        Thread.onSpinWait();
                    }
                });

        final JsonNode results = applied(body);
        if (!closing.join(java.time.Duration.ofSeconds(30))) {
            throw new IllegalStateException("closing did not end within 30 s");
        }

        assertThat(results.size()).as("the answers").isEqualTo(1);
        assertThat(results.get(0).toString())
                .as("the issue whose size and story were written")
                .contains("SAVED")
                .doesNotContain("PartlySaved");
        rig.projects.store(WritePathRig.PROJECT).refresh();
        assertThat(
                        rig.projects
                                .store(WritePathRig.PROJECT)
                                .board()
                                .story(WritePathRig.story(9))
                                .orElseThrow()
                                .issues())
                .as("the issues of the story joined")
                .contains(WritePathRig.free(0));
    }

    @Test
    void aStoryRefusedForALockedVaultStaysWithTheHeldSaves() throws Exception {
        // Harm: what could be sent again once the vault is open is dropped, seen by nobody.
        rig.tracker.gate(
                request -> {
                    // A story's issues are written in an edit of the story.
                    if (request.edits()) {
                        throw new org.fuin.porelo.planner.store.StoreException.VaultLocked(
                                "https://github.com");
                    }
                });
        final int before = rig.heldSaves().size();

        final JsonNode results = applied(joins(9, WritePathRig.free(0), WritePathRig.free(1)));

        assertThat(results.get(0).toString()).as("the first issue").contains("VaultLocked");
        assertThat(results.get(1).toString()).as("the second issue").contains("VaultLocked");
        assertThat(rig.heldSaves()).as("the group kept").hasSize(before + 1);
    }

    @Test
    void anIssueNotStartedIsNotTriedAgainOnceTheCallsTimeIsSpent() throws Exception {
        // Harm: a story tried again for each issue that may not join goes on behind a client that
        // gave up.
        final String[] issues = new String[5];
        final StringBuilder text = new StringBuilder("It gains.\n\n## Also needs\n\n");
        for (int at = 0; at < issues.length; at++) {
            issues[at] = WritePathRig.free(at);
            text.append("- ").append(issues[at]).append('\n');
        }
        rig.tracker.describe(
                rig.tracker.held(WritePathRig.story(8)), "Story 8", text.toString(), null);
        rig.projects.store(WritePathRig.PROJECT).refresh();
        final java.util.concurrent.atomic.AtomicInteger writes =
                new java.util.concurrent.atomic.AtomicInteger();
        rig.tracker.gate(
                request -> {
                    if (request.write()) {
                        writes.incrementAndGet();
                    }
                });

        final JsonNode results = applied(joins(9, issues));

        // Each issue is judged once, before the one write, so none is tried again.
        for (int at = 0; at < issues.length; at++) {
            assertThat(results.get(at).toString())
                    .as("issue %s, refused on its own", at)
                    .contains("stands under Also needs");
        }
        assertThat(writes).as("the writes sent for issues that may not join").hasValue(0);
    }

    private static void saved(final JsonNode result) {
        assertThat(result.path("outcome").asString()).as(result.toString()).isEqualTo("SAVED");
    }

    private String priorityOfStory() {
        return rig.board().story(WritePathRig.story(9)).orElseThrow().priority();
    }
}
