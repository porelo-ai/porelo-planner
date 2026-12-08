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

    private void atTheFirst(final String write, final Runnable then) {
        final AtomicBoolean once = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.kind().equals(write) && once.compareAndSet(false, true)) {
                        then.run();
                    }
                });
    }

    private String sizeOf(final String issue) {
        return rig.board().issue(issue).orElseThrow().size();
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
                "boardWrite",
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
        atTheFirst("boardWrite", () -> editedByAPerson(edited));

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
                "boardWrite",
                () -> rig.tracker.describe(rig.tracker.held(edited), "Theirs", BODY, null));

        final JsonNode results = applied(body);

        assertThat(results.get(1).toString())
                .as("the issue whose title a person changed within the read's time")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(rig.tracker.held(edited).title()).as("the person's title").isEqualTo("Theirs");
    }

    /**
     * Runs a change once, at the first read of board issues within the project's lock after the
     * call's first board write: a save's check reads its items' board values there, after the
     * call's own read of the save's items and before what it writes.
     */
    private void inTheCheckAfterTheFirstWrite(final Runnable then) {
        final AtomicBoolean wrote = new AtomicBoolean();
        final AtomicBoolean once = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.kind().equals("boardWrite")) {
                        wrote.set(true);
                    } else if (wrote.get()
                            && request.locked()
                            && request.kind().equals("boardIssues")
                            && once.compareAndSet(false, true)) {
                        then.run();
                    }
                });
    }

    private String sizeOnTheTracker(final String issue) {
        return String.valueOf(
                rig.tracker
                        .fake
                        .current(rig.tracker.held(issue).reference())
                        .fields()
                        .get(FieldNames.SIZE));
    }

    @Test
    void anIssueAPersonEditsRightAfterTheCallsYoungReadIsRefusedAsChanged() throws Exception {
        // Harm: a field a person changes within the ten seconds the call's read judges a save is
        // taken as unchanged, and the save is written on an issue the person changed unseen.
        final String edited = WritePathRig.free(1);
        final String size = sizeOnTheTracker(edited);
        inTheCheckAfterTheFirstWrite(() -> rig.tracker.personEdits(edited, "priority", ""));

        final JsonNode results = applied(sizes(WritePathRig.free(0), edited));

        saved(results.get(0));
        assertThat(results.get(1).toString())
                .as("the issue whose priority a person changed after the call's read")
                .contains("REFUSED")
                .contains("ItemChanged");
        assertThat(rig.tracker.personKept(edited, "priority", ""))
                .as("the priority the person set stands")
                .isTrue();
        assertThat(sizeOnTheTracker(edited)).as("no size written on it").isEqualTo(size);
    }

    @Test
    void aPersonsEditOfAFieldTheCallWroteItselfWithinItsYoungReadIsNotTakenForAChange()
            throws Exception {
        // Harm: a call's later step on an issue is refused for the call's own write of it.
        // The call's own parts are left out of the comparison by name, not by value: a person's
        // edit of the very field the call wrote earlier on the issue, made while the call's read is
        // young, is taken as the call's own. The later step writes no size, so the person's size
        // stands; once the read is too old the issue is read again and the edit is seen.
        final String issue = WritePathRig.free(0);
        final ObjectNode body = sizes(issue);
        ((ObjectNode) body.withArray("updates").get(0)).put("story", WritePathRig.story(9));
        inTheCheckAfterTheFirstWrite(() -> rig.tracker.personEdits(issue, "size", ""));

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(rig.issuesOf(9)).as("the story's issues on GitHub").contains(issue);
        assertThat(rig.tracker.personKept(issue, "size", ""))
                .as("the size the person set after the call's own size stands")
                .isTrue();
    }

    @Test
    void aLongCallsOwnWritesDoNotRefuseTheStoryItsIssuesJoin() throws Exception {
        // Harm: the story's write is judged on the issues as the call itself left them and refused
        // as if a person had changed them.
        final ObjectNode body = sizes(WritePathRig.free(0), WritePathRig.free(1));
        body.withArray("updates")
                .forEach(each -> ((ObjectNode) each).put("story", WritePathRig.story(9)));
        atTheFirst("boardWrite", () -> rig.clock.pass(Duration.ofSeconds(11)));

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
        atTheFirst("edit", () -> rig.clock.pass(Duration.ofSeconds(11)));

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
    void anIssueAPersonEditsAfterTheCallWroteItIsNotWrittenAgainOnceItsReadIsTooOld()
            throws Exception {
        // Harm: the story's list takes an issue a person changed long after the call's read, since
        // the call had written that issue before and took the change for its own.
        final String edited = WritePathRig.free(0);
        final ObjectNode body = sizes(edited, WritePathRig.free(1));
        body.withArray("updates")
                .forEach(each -> ((ObjectNode) each).put("story", WritePathRig.story(9)));
        final java.util.concurrent.atomic.AtomicInteger writes =
                new java.util.concurrent.atomic.AtomicInteger();
        rig.tracker.gate(
                request -> {
                    if (request.kind().equals("boardWrite") && writes.incrementAndGet() == 2) {
                        rig.clock.pass(Duration.ofSeconds(11));
                        rig.tracker.describe(rig.tracker.held(edited), "Theirs", BODY, null);
                    }
                });

        final JsonNode results = applied(body);

        assertThat(results.get(0).toString())
                .as("the issue a person edited after the call wrote its size")
                .contains("PartlySaved")
                .contains("fields")
                .contains("ItemChanged");
        saved(results.get(1));
        assertThat(rig.issuesOf(9))
                .as("the story's issues on GitHub")
                .contains(WritePathRig.free(1))
                .doesNotContain(edited);
    }

    @Test
    void anIssueEditedBeforeItsStoryIsWrittenIsLeftOutAlone() throws Exception {
        // Harm: one issue a person edits keeps the others out of the story, or joins it unseen.
        final String edited = WritePathRig.free(0);
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, edited).put("story", WritePathRig.story(9));
        update(body, WritePathRig.free(1)).put("story", WritePathRig.story(9));
        editedByAPerson(edited);

        final JsonNode results = applied(body);

        assertThat(results.get(0).toString())
                .as("the issue a person edited")
                .contains("REFUSED")
                .contains("ItemChanged");
        saved(results.get(1));
        assertThat(rig.issuesOf(9))
                .as("the story's issues on GitHub")
                .contains(WritePathRig.free(1))
                .doesNotContain(edited);
    }

    @Test
    void aRefusedIssueDoesNotRaiseItsStory() throws Exception {
        // Harm: the story is raised for an issue whose own priority was refused, and stands above
        // its issues for no reason.
        final String issue = rig.issuesOf(9).getFirst();
        rig.tracker.describe(rig.tracker.held(issue), "Issue", BODY, "XL");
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

        final WritePathRig.Counts counts =
                rig.measure(() -> applied(body).forEach(BoardChangeReadsTest::saved));

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
        assertThat(counts.saves()).as("three issues and their story").isEqualTo(4);
    }

    @Test
    void aStopAfterAnIssuesFieldsLeavesItsStoryRaised() throws Exception {
        // Harm: the issue stands above its story, and nothing raises the story any more.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, rig.issuesOf(9).getFirst()).put("priority", "High");
        update(body, rig.issuesOf(9).get(1)).withArray("blockedBy").add(WritePathRig.free(0));

        stopped(body, kind -> kind.equals("boardWrite"));
        rig.reopen();

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
    }

    @Test
    void aStopBetweenAnIssuesFieldsAndTheRaiseOfItsStoryIsResumed() throws Exception {
        // Harm: the issue stands above its story, and nothing raises the story any more.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, rig.issuesOf(9).getFirst()).put("priority", "High");
        final java.util.concurrent.atomic.AtomicInteger writes =
                new java.util.concurrent.atomic.AtomicInteger();
        stopped(body, kind -> writes.incrementAndGet() == 2);
        rig.reopen();

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("High");
        assertThat(rig.heldSaves()).as("the held saves").isEmpty();
    }

    @Test
    void aStoryRaisedTwiceInOneCallIsThenJoinedByAnotherIssue() throws Exception {
        // Harm: the second raise, or the join, is refused for the raise the call itself wrote.
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        update(body, rig.issuesOf(9).getFirst()).put("priority", "High");
        update(body, rig.issuesOf(9).get(1)).put("priority", "Highest");
        update(body, WritePathRig.free(0)).put("story", WritePathRig.story(9));

        applied(body).forEach(BoardChangeReadsTest::saved);

        assertThat(priorityOfStory()).as("the story's priority").isEqualTo("Highest");
        assertThat(rig.issuesOf(9)).as("the story's issues").contains(WritePathRig.free(0));
    }

    /** Applies a body that the planner's stop cuts off at the write named. */
    private void stopped(final ObjectNode body, final java.util.function.Predicate<String> write) {
        final AtomicBoolean stopped = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.write() && (stopped.get() || write.test(request.kind()))) {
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
                    if (request.kind().equals("boardWrite")) {
                        joined.set(true);
                    } else if (joined.get()
                            && request.kind().equals("boardIssues")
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
    void anIssueThatJoinedIsAnsweredAsSavedWhenOnlyTheRaiseOfItsStoryFails() throws Exception {
        // Harm: an issue that stands in the story is answered as refused, nothing written.
        final String raiser = WritePathRig.free(0);
        final String other = WritePathRig.free(1);
        final ObjectNode body = joins(9, raiser, other);
        ((ObjectNode) body.withArray("updates").get(0)).put("priority", "High");
        final AtomicBoolean joined = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    // The join is an edit of the story; the raise after it a board write.
                    if (request.kind().equals("edit")) {
                        joined.set(true);
                    } else if (joined.get() && request.write()) {
                        throw new IllegalStateException("The tracker answers nothing");
                    }
                });

        final JsonNode results = applied(body);

        rig.tracker.gate(null);
        rig.forget();
        assertThat(rig.issuesOf(9)).as("the story on GitHub").contains(raiser, other);
        assertThat(results.get(0).toString())
                .as("the issue that needs the raise")
                .contains("PartlySaved")
                .contains("(fields, story)");
        saved(results.get(1));
    }

    @Test
    void anIssueThatMayNotJoinDoesNotKeepAnotherFromRaisingTheStory() throws Exception {
        // Harm: the issue already in the story is answered with the joining one's refusal, and the
        // story stays below it.
        // The tracker refuses the join, an edit of the story.
        rig.tracker.gate(
                request -> {
                    if (request.kind().equals("edit")) {
                        throw org.fuin.porelo.issues.api.ForgeIssuesRefused.refused(
                                "children", null);
                    }
                });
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
        // stays below it.
        // The person's change lands within the call; the first raise is refused for it, as the
        // check
        // before that write reads the story's board values, and the next raise is judged on what
        // the
        // person set.
        atTheFirst(
                "boardWrite",
                () -> rig.tracker.withoutPriority(rig.tracker.held(WritePathRig.story(9))));
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        rig.issuesOf(9).subList(0, 2).forEach(id -> update(body, id).put("priority", "High"));

        final JsonNode results = applied(body);

        assertThat(results.get(0).toString())
                .as("the issue whose raise met the person's change")
                .contains("PartlySaved")
                .contains("ItemChanged");
        saved(results.get(1));
        assertThat(priorityOfStory())
                .as("the story raised for the issue answered as saved")
                .isEqualTo("High");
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
                    if (request.kind().equals("edit")) {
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
        atTheFirst("boardWrite", () -> rig.clock.pass(Duration.ofSeconds(11)));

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
                            return new org.fuin.porelo.planner.store.DirectQueue(store)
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
    void aReadAfterThatFailsLeavesEveryWriteAnsweredAsSaved() throws Exception {
        // Harm: issues that stand are answered as refused, so the caller sends them again.
        final AtomicBoolean written = new AtomicBoolean();
        final AtomicBoolean tried = new AtomicBoolean();
        rig.tracker.gate(
                request -> {
                    if (request.write()) {
                        written.set(true);
                    } else if (written.get() && request.kind().equals("boardIssues")) {
                        tried.set(true);
                        throw new IllegalStateException("GitHub answers nothing");
                    }
                });

        final JsonNode results = applied(sizes(WritePathRig.free(0)));

        saved(results.get(0));
        assertThat(results.get(0).has("version")).as("a version nobody read is answered").isFalse();
        assertThat(tried).as("the read after was tried").isTrue();
        rig.tracker.gate(null);
        applied(sizes(WritePathRig.free(1)));
        assertThat(sizeOf(WritePathRig.free(0)))
                .as("what the next save's read shows of the issue")
                .isEqualTo("L");
    }

    @Test
    void whatACallWroteAndNeverReadIsReadByTheNextSave() throws Exception {
        // Harm: a call that ends before its read after leaves the board without what it wrote.
        final var store = rig.projects.store(WritePathRig.PROJECT);
        final String issue = WritePathRig.free(0);
        store.together(
                reads ->
                        store.setFields(
                                org.fuin.porelo.planner.store.Basis.of(store.board()),
                                issue,
                                new org.fuin.porelo.planner.store.Fields(
                                        java.util.Set.of(
                                                org.fuin.porelo.planner.store.Fields.Field.SIZE),
                                        "L",
                                        null,
                                        null,
                                        null),
                                org.fuin.porelo.planner.store.Recheck.none()));

        applied(sizes(WritePathRig.free(1)));

        assertThat(sizeOf(issue)).as("the issue on the board").isEqualTo("L");
    }

    @Test
    void aStoryRefusedByAClosingRecordLeavesEachItemItsOwnAnswer() throws Exception {
        // Harm: the call ends in an error though issues of it stand, so the caller sends them all
        // again.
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
                "boardWrite",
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
                .as("the issue whose size stands and whose story was refused")
                .contains("PartlySaved")
                .contains("(fields)")
                .contains("WorkRecordUnavailable");
    }

    @Test
    void aStoryRefusedForALockedVaultStaysWithTheHeldSaves() throws Exception {
        // Harm: what could be sent again once the vault is open is dropped, seen by nobody.
        rig.tracker.gate(
                request -> {
                    // A story's issues are written in an edit of the story.
                    if (request.kind().equals("edit")) {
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
        rig.tracker.gate(
                request -> {
                    // Each try reads its items' board values; the call's time runs out over them.
                    if (request.kind().equals("boardIssues")) {
                        rig.clock.pass(Duration.ofSeconds(35));
                    }
                });

        final JsonNode results = applied(joins(9, issues));

        assertThat(results.get(0).toString())
                .as("the issue refused first")
                .contains("stands under Also needs");
        assertThat(results.get(4).toString())
                .as("the issue not tried within the call's time")
                .contains("CallTimeSpent");
    }

    private static void saved(final JsonNode result) {
        assertThat(result.path("outcome").asString()).as(result.toString()).isEqualTo("SAVED");
    }

    private String priorityOfStory() {
        return rig.board().story(WritePathRig.story(9)).orElseThrow().priority();
    }
}
