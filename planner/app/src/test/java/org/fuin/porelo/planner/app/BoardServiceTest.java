package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The edits by hand as use cases, over a fake store and without HTTP. */
class BoardServiceTest {

    /** ST1 holds AB1 and AB2, ST2 holds AB3; AB2 waits on AB3. */
    private Board current =
            new Board(
                    new Revision("r1"),
                    new Workflow(
                            List.of("Idea", "Ready", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1",
                                    "One",
                                    "Idea",
                                    "High",
                                    null,
                                    List.of("AB1", "AB2"),
                                    "",
                                    null),
                            new Story(
                                    "ST2", "Two", "Idea", "High", null, List.of("AB3"), "", null)),
                    List.of(
                            issue("AB1", List.of()),
                            issue("AB2", List.of("AB3")),
                            issue("AB3", List.of()),
                            issue("AB4", List.of())),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("porelo-store")));

    private final List<String> written = new ArrayList<>();

    private final CountDownLatch polls = new CountDownLatch(1);

    private ChangesRegistry changes;

    private BoardService edits;

    private static Issue issue(final String id, final List<String> blockedBy) {
        return new Issue(
                id, "porelo-store", "Issue " + id, "Idea", null, blockedBy, null, null, "");
    }

    @BeforeEach
    void serve() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public Board setFields(
                            final Revision revision, final String issue, final Fields fields) {
                        written.add("fields " + issue);
                        return moved();
                    }

                    @Override
                    public Board setStoryIssues(
                            final Revision revision,
                            final String story,
                            final List<String> issues) {
                        written.add("issues " + story + " " + issues);
                        return moved();
                    }

                    @Override
                    public Board setBlockedBy(
                            final Revision revision,
                            final String issue,
                            final List<String> blockedBy) {
                        written.add("blockers " + issue + " " + blockedBy);
                        return moved();
                    }

                    @Override
                    public Board setText(
                            final Revision revision, final String id, final TextEdit edit) {
                        if (edit.written().containsValue("## Plan")) {
                            throw new TextEdit.Refused(id, "A part holds a heading.");
                        }
                        written.add("text " + id + " " + edit.title());
                        return moved();
                    }

                    @Override
                    public Board save(
                            final Revision revision,
                            final org.fuin.porelo.planner.store.Writes writes) {
                        written.add("save " + writes.targets());
                        return moved();
                    }

                    @Override
                    public org.fuin.porelo.planner.store.NewIssue.Added createIssue(
                            final Revision revision,
                            final org.fuin.porelo.planner.store.NewIssue issue) {
                        written.add("issue " + issue.title());
                        return new org.fuin.porelo.planner.store.NewIssue.Added("AB5", moved());
                    }

                    @Override
                    public void comment(final String issue, final String text) {
                        written.add("comment " + issue);
                    }

                    @Override
                    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
                        written.add("idea " + idea.title());
                        // As a store answers after a create: the board holds the story and issue.
                        moved();
                        current =
                                new Board(
                                        current.revision(),
                                        current.workflow(),
                                        java.util.stream.Stream.concat(
                                                        current.stories().stream(),
                                                        java.util.stream.Stream.of(
                                                                new Story(
                                                                        "ST3",
                                                                        idea.title(),
                                                                        "Idea",
                                                                        "High",
                                                                        null,
                                                                        List.of("AB5"),
                                                                        "",
                                                                        null)))
                                                .toList(),
                                        java.util.stream.Stream.concat(
                                                        current.issues().stream(),
                                                        java.util.stream.Stream.of(
                                                                BoardServiceTest.issue(
                                                                        "AB5", List.of())))
                                                .toList(),
                                        current.repositories());
                        return new NewIdea.Added("ST3", List.of("AB5"), current);
                    }
                };
        // The carried work rules, whose code reading reads in Reading.
        final Projects projects =
                TestProjects.of(
                        Openers.ruled(() -> store, () -> WorkReader.read(FileRules.CARRIED)));
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        // The polls wait behind a held task, so only the edit itself can tell the windows.
        final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        if (!polls.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "polls was not counted down within 30 s");
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects.tracker(), Duration.ofHours(1), scheduler);
        edits =
                BoardService.of(
                        projects.tracker(),
                        changes,
                        CommandQueues.DIRECT,
                        Problems.ITEMS,
                        CallBudget.DEFAULT);
    }

    @AfterEach
    void close() {
        polls.countDown();
        changes.close();
    }

    /** The versions of every item as the board holds them now. */
    private Basis seen() {
        return Basis.of(current);
    }

    /** Versions of every item that the board's items no longer stand at. */
    private Basis stale() {
        final Map<String, Version> old = new java.util.HashMap<>();
        seen().items().keySet().forEach(id -> old.put(id, Version.of("seen before", id)));
        return new Basis(old);
    }

    private Board moved() {
        current =
                new Board(
                        new Revision("r2"),
                        current.workflow(),
                        current.stories(),
                        current.issues(),
                        current.repositories());
        return current;
    }

    @Test
    void everyEditOfAnItemThatChangedSinceItWasSeenWritesNothing() {
        // Harm: an edit planned on an old board would undo what someone saved since.
        for (final Runnable edit :
                List.<Runnable>of(
                        () -> edits.setFields("alpha", "AB1", stale(), size()),
                        () -> edits.setStoryIssues("alpha", "ST1", stale(), List.of("AB1")),
                        () -> edits.setBlockedBy("alpha", "AB1", stale(), List.of("AB4")),
                        () ->
                                edits.setText(
                                        "alpha",
                                        "AB1",
                                        stale(),
                                        title(TextEdit.Kind.ISSUE),
                                        false))) {
            assertThat(catchThrowable(edit::run))
                    .as("an edit against versions the items no longer stand at")
                    .isInstanceOf(StoreException.Changed.class);
        }
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void anIssueOfAnotherStoryMovesIntoTheStoryInOneWrite() {
        // An issue filed under the wrong story moves with one write, never two a failure splits.
        edits.setStoryIssues("alpha", "ST1", seen(), List.of("AB1", "AB3"));
        assertThat(written)
                .as("one write of the story's list")
                .containsExactly("issues ST1 [AB1, AB3]");
    }

    @Test
    void aCircleOfBlockersIsRefusedAndWritesNothing() {
        // A circle leaves every issue in it waiting forever.
        final Moves.Refused refused =
                (Moves.Refused)
                        catchThrowable(
                                () -> edits.setBlockedBy("alpha", "AB3", seen(), List.of("AB2")));
        assertThat(refused.name()).as("the refusal").isEqualTo(Edits.REFUSED);
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void anUnknownIdIsRefusedAsNotFoundOrUnseenAndWritesNothing() {
        // An edit of an item nobody can see would write to whatever the store finds by that id; one
        // the edit changes is a target no version was seen of, another one the board lacks.
        for (final Runnable edit :
                List.<Runnable>of(
                        () -> edits.setFields("alpha", "AB9", seen(), size()),
                        () -> edits.setStoryIssues("alpha", "ST9", seen(), List.of()),
                        () -> edits.setStoryIssues("alpha", "ST1", seen(), List.of("AB9")),
                        () -> edits.setBlockedBy("alpha", "AB1", seen(), List.of("AB9")),
                        () -> edits.comment("alpha", "AB9", "A note."))) {
            final Throwable refused = catchThrowable(edit::run);
            if (refused instanceof StoreException.BasisIncomplete unseen) {
                assertThat(unseen.missing()).as("the unknown target").containsAnyOf("AB9", "ST9");
            } else {
                assertThat(((Moves.Refused) refused).name())
                        .as("an unknown item")
                        .isIn("NoSuchIssue", "NoSuchStory");
            }
        }
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void anEditIsWrittenOnceAnsweredWithTheNewRevisionAndToldToEveryWindow() throws Exception {
        // An edit the windows are not told of leaves every other window showing the old board.
        final Changes.Subscription window = changes.subscribe("alpha");

        assertThat(edits.setBlockedBy("alpha", "AB1", seen(), List.of("AB4")).revision())
                .as("the revision after the save")
                .isEqualTo("r2");

        assertThat(written).as("the one write").containsExactly("blockers AB1 [AB4]");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aListOrBlockersTheItemHoldsWritesNothingAndAnswersTheRevision() {
        // A save of nothing would still announce a change nobody made.
        assertThat(edits.setStoryIssues("alpha", "ST1", seen(), List.of("AB1", "AB2")).revision())
                .as("the list ST1 holds")
                .isEqualTo("r1");
        assertThat(edits.setBlockedBy("alpha", "AB2", seen(), List.of("AB3")).revision())
                .as("the blockers AB2 has")
                .isEqualTo("r1");
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aStoryAndACommentReachTheStore() {
        // A use case that checked and then wrote nothing would answer a story or a note never kept.
        assertThat(
                        edits.createStory("alpha", seen(), idea(), List.of(), false, Caller.WINDOW)
                                .story())
                .as("the story's id")
                .isEqualTo("ST3");
        edits.comment("alpha", "AB1", "A note.");
        assertThat(written).as("the writes").containsExactly("idea A story", "comment AB1");
    }

    @Test
    void aStoryMadeAnswersTheVersionsOfItAndItsIssueAndAWriteOnThemIsAccepted() {
        // Harm: the caller's next write on a story it just made is refused as missing a version.
        final BoardService.Added added =
                edits.createStory("alpha", seen(), idea(), List.of(), false, Caller.WINDOW);

        assertThat(added.versions())
                .as("the versions answered for the next write")
                .containsKeys("ST3", "AB5");
        final Map<String, Version> next = new java.util.HashMap<>();
        added.versions().forEach((id, version) -> next.put(id, new Version(version)));
        edits.setFields("alpha", "AB5", new Basis(next), size());
        assertThat(written)
                .as("the writes on the made items, judged on the versions answered")
                .containsExactly("idea A story", "fields AB5");
    }

    @Test
    void aMalformedIdeaIsRefusedAndWritesNothing() {
        // A story made from a malformed idea would hold what the idea format refuses.
        assertThat(
                        catchThrowable(
                                () ->
                                        edits.createStory(
                                                "alpha",
                                                seen(),
                                                new NewIdeas.Idea(null, List.of()),
                                                List.of(),
                                                false,
                                                Caller.WINDOW)))
                .as("an idea with no story and no issue")
                .isInstanceOf(WorkRefusal.class);
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aTextIsWrittenOnceWithItsTitleWithoutSpacesAndToldToEveryWindow() throws Exception {
        // A text the windows are not told of leaves every other window showing the old one; a
        // title written with its spaces shows on the tracker as one nobody wrote.
        final Changes.Subscription window = changes.subscribe("alpha");

        assertThat(
                        edits.setText(
                                        "alpha",
                                        "ST1",
                                        seen(),
                                        new TextEdit(
                                                TextEdit.Kind.STORY,
                                                " One more ",
                                                Map.of(),
                                                Set.of()),
                                        false)
                                .revision())
                .as("the revision after the save")
                .isEqualTo("r2");

        assertThat(written).as("the one write").containsExactly("text ST1 One more");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aTextTheStoreRefusesIsAnEditNotAllowedNamingTheItem() {
        // A refusal of the text answered as a server fault gives the person nothing to repair.
        final Moves.Refused refused =
                (Moves.Refused)
                        catchThrowable(
                                () ->
                                        edits.setText(
                                                "alpha",
                                                "AB1",
                                                seen(),
                                                new TextEdit(
                                                        TextEdit.Kind.ISSUE,
                                                        null,
                                                        Map.of(TextEdit.Part.PLAN, "## Plan"),
                                                        Set.of()),
                                                false));
        assertThat(refused.name()).as("the refusal").isEqualTo(Edits.REFUSED);
        assertThat(refused.parameters()).as("the item named").containsEntry("item", "AB1");
        assertThat(written).as("nothing written").isEmpty();
    }

    private static TextEdit title(final TextEdit.Kind kind) {
        return new TextEdit(kind, "A title", Map.of(), Set.of());
    }

    private static Fields size() {
        return new Fields(Set.of(Fields.Field.SIZE), "M", null, null, null);
    }

    private static NewIdeas.Idea idea() {
        return new NewIdeas.Idea(
                new NewIdeas.Story("A story", "A gain.", "A test.", "High"),
                List.of(
                        new NewIdeas.Issue(
                                "porelo-store", "An issue", "It works.", null, "Agent")));
    }

    @Test
    void aPriorityIsWrittenOnceAndToldToEveryWindow() throws Exception {
        // A priority the windows are not told of leaves every other window showing the old order.
        final Changes.Subscription window = changes.subscribe("alpha");

        assertThat(
                        edits.setPriority(
                                        "alpha",
                                        "ST1",
                                        new TrackerRequests.PriorityRequest("Low", seen()))
                                .revision())
                .as("the revision after the save")
                .isEqualTo("r2");

        assertThat(written).as("the one write").containsExactly("save [ST1]");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aWorkerIsWrittenOnceAndToldToEveryWindow() throws Exception {
        final Changes.Subscription window = changes.subscribe("alpha");

        assertThat(
                        edits.setWorker(
                                        "alpha",
                                        "AB1",
                                        new TrackerRequests.WorkerRequest(
                                                org.fuin.porelo.planner.store.Worker.MANUAL,
                                                seen()))
                                .revision())
                .as("the revision after the save")
                .isEqualTo("r2");

        assertThat(written).as("the one write").containsExactly("save [AB1]");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aPriorityOrAWorkerOfAnItemThatChangedSinceItWasSeenWritesNothing() {
        // Harm: a write planned on an old board would undo what someone saved since.
        for (final Runnable write :
                List.<Runnable>of(
                        () ->
                                edits.setPriority(
                                        "alpha",
                                        "ST1",
                                        new TrackerRequests.PriorityRequest("Low", stale())),
                        () ->
                                edits.setWorker(
                                        "alpha",
                                        "AB1",
                                        new TrackerRequests.WorkerRequest(
                                                org.fuin.porelo.planner.store.Worker.MANUAL,
                                                stale())))) {
            assertThat(catchThrowable(write::run))
                    .as("a write against versions the item no longer stands at")
                    .isInstanceOf(StoreException.Changed.class);
        }
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aMoveIsWrittenOnceAndToldToEveryWindow() throws Exception {
        final Changes.Subscription window = changes.subscribe("alpha");

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Ready", null)),
                        Caller.WINDOW);

        assertThat(saved.items())
                .as("the move's outcome")
                .singleElement()
                .satisfies(result -> assertThat(result.refusal()).isNull());
        assertThat(written).as("the one write").containsExactly("save [AB4]");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    @Test
    void aMoveTheRulesRefuseIsAnsweredAsTheCallAloneWouldAndWritesNothing() {
        // A move to a state the workflow does not know is refused for its item, not for the batch.
        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Nowhere", null)),
                        Caller.WINDOW);

        assertThat(saved.items())
                .singleElement()
                .satisfies(
                        result ->
                                assertThat(result.refusal())
                                        .as("the item's problem")
                                        .isNotNull()
                                        .satisfies(
                                                problem ->
                                                        assertThat(problem.status())
                                                                .isEqualTo(422)));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aBatchOfMovesWithNeitherADigestNorAConfirmWritesNothing() {
        // Harm: a batch saved without the preview the person saw could stop a run unasked.
        assertThat(
                        catchThrowable(
                                () ->
                                        edits.saveMoves(
                                                "alpha",
                                                List.of(new Moves.Move(false, "AB4", "Finished")),
                                                seen(),
                                                null,
                                                false)))
                .as("the refusal")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("MoveNotAllowed");
                            assertThat(refusal.parameters())
                                    .as("its parameters, as the window reads them")
                                    .containsEntry("item", "")
                                    .containsEntry("from", "")
                                    .containsEntry("to", "")
                                    .containsEntry("reason", "The body names no preview's digest.");
                            assertThat(Refusal.work(refusal).status().value())
                                    .as("its status")
                                    .isEqualTo(422);
                        });
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aNewIssueIsWrittenOnceAndToldToEveryWindow() throws Exception {
        final Changes.Subscription window = changes.subscribe("alpha");

        final BoardService.AddedIssue added =
                edits.createIssue(
                        "alpha",
                        new TrackerRequests.IssueRequest(
                                "porelo-store",
                                "A new one",
                                "It is there.",
                                null,
                                null,
                                seen(),
                                null,
                                null,
                                null,
                                null,
                                false,
                                List.of()),
                        Caller.WINDOW);

        assertThat(added.id()).as("the new issue").isEqualTo("AB5");
        assertThat(written).as("the one write").containsExactly("issue A new one");
        assertThat(window.next(Duration.ofSeconds(2)).map(board -> board.revision().value()))
                .as("the window is told the saved board")
                .contains("r2");
    }

    private static final Caller TASK = new Caller("task:alpha:coord");

    @Test
    void aTasksMoveIntoAClosedStateIsPersonOnlyWhileTheBatchsOtherMoveIsSaved() {
        // Harm: a task could finish or reject an issue, which is the person's to decide, or one
        // such move would stop the task's other, allowed moves.
        inReading();

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB1", "Finished", null),
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Ready", null),
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB2", "Ready", null, List.of("Finished"))),
                        TASK);

        assertThat(saved.items()).as("every move, in the order sent").hasSize(3);
        assertThat(saved.items().get(0).id()).isEqualTo("AB1");
        assertThat(saved.items().get(0).state())
                .isEqualTo(org.fuin.porelo.contracts.planner.MoveQueued.StateWords.REFUSED);
        assertThat(saved.items().get(0).refusal())
                .satisfies(
                        problem -> {
                            assertThat(problem.title()).isEqualTo("PersonOnly");
                            assertThat(problem.status()).isEqualTo(403);
                            assertThat(problem.parameters().item()).isEqualTo("AB1");
                            assertThat(problem.parameters().to()).isEqualTo("Finished");
                        });
        assertThat(saved.items().get(1).id()).isEqualTo("AB4");
        assertThat(saved.items().get(1).refusal()).as("the allowed move").isNull();
        assertThat(saved.items().get(2).id()).isEqualTo("AB2");
        assertThat(saved.items().get(2).refusal().title())
                .as("a move through a closed state")
                .isEqualTo("PersonOnly");
        assertThat(written).as("only the allowed move written").containsExactly("save [AB4]");
    }

    /** The board with AB1 standing in the code reading, Reading, between Ready and Review. */
    private void inReading() {
        current =
                new Board(
                        current.revision(),
                        new Workflow(
                                List.of("Idea", "Ready", "Reading", "Review", "Finished"),
                                List.of(),
                                List.of("Finished")),
                        current.stories(),
                        current.issues().stream()
                                .map(
                                        issue ->
                                                issue.id().equals("AB1")
                                                        ? new Issue(
                                                                "AB1",
                                                                "porelo-store",
                                                                "Issue AB1",
                                                                "Reading",
                                                                null,
                                                                List.of(),
                                                                null,
                                                                null,
                                                                "")
                                                        : issue)
                                .toList(),
                        current.repositories());
    }

    @Test
    void aTasksMoveOutOfTheCodeReadingIsPersonOnlyWhileTheBatchsOtherMoveIsSaved() {
        // Harm: an agent moves its own work past the code reading, so unread code reaches review,
        // or that one refused move stops the task's other, allowed moves.
        inReading();

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB1", "Review", null),
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Ready", null)),
                        TASK);

        assertThat(saved.items().get(0).refusal())
                .as("the move out of the reading")
                .satisfies(
                        problem -> {
                            assertThat(problem.title()).isEqualTo("PersonOnly");
                            assertThat(problem.status()).isEqualTo(403);
                            assertThat(problem.parameters().item()).isEqualTo("AB1");
                            assertThat(problem.parameters().to()).isEqualTo("Review");
                        });
        assertThat(saved.items().get(1).refusal()).as("the allowed move").isNull();
        assertThat(written).as("only the allowed move written").containsExactly("save [AB4]");
        assertThat(current.issue("AB1").orElseThrow().state())
                .as("the board unchanged for it")
                .isEqualTo("Reading");

        final org.fuin.porelo.contracts.planner.MovesQueued through =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB1", "Ready", null, List.of("Review"))),
                        TASK);
        assertThat(through.items().getFirst().refusal().title())
                .as("a move that passes a later state")
                .isEqualTo("PersonOnly");

        final org.fuin.porelo.contracts.planner.MovesQueued window =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB1", "Review", null)),
                        Caller.WINDOW);
        assertThat(window.items().getFirst().refusal()).as("the window's move").isNull();
    }

    @Test
    void aTasksStoryMoveThatCarriesAnIssueOutOfTheCodeReadingIsPersonOnly() {
        // Harm: an agent moves the story instead of its issue, so unread code reaches review.
        inReading();
        withReviewBox();

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "ST1", "Review", null)),
                        TASK);

        assertThat(written).as("nothing written").isEmpty();
        assertThat(saved.items().getFirst().refusal())
                .as("the story's move")
                .satisfies(problem -> assertThat(problem.title()).isEqualTo("PersonOnly"));
    }

    @Test
    void aTasksMoveThroughTheCodeReadingToALaterStateIsPersonOnly() {
        // Harm: an agent names the reading as a state passed, so its code is never read.
        inReading();

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Review", null, List.of("Reading"))),
                        TASK);

        assertThat(written).as("nothing written").isEmpty();
        assertThat(saved.items().getFirst().refusal())
                .as("the move through the reading")
                .satisfies(problem -> assertThat(problem.title()).isEqualTo("PersonOnly"));
    }

    @Test
    void aTasksMoveStraightBehindTheCodeReadingIsPersonOnly() {
        // Harm: an agent leaves the reading out, so its code reaches review unread.
        inReading();

        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB4", "Review", null)),
                        TASK);

        assertThat(written).as("nothing written").isEmpty();
        assertThat(saved.items().getFirst().refusal())
                .as("the move past the reading")
                .satisfies(problem -> assertThat(problem.title()).isEqualTo("PersonOnly"));
    }

    /** The board in reading, whose state Review takes a story dropped on its box. */
    private void withReviewBox() {
        final Workflow was = current.workflow();
        current =
                new Board(
                        current.revision(),
                        new Workflow(
                                was.states(),
                                was.phases(),
                                was.closed(),
                                List.of(),
                                Map.of("Review", "To review")),
                        current.stories(),
                        current.issues(),
                        current.repositories());
    }

    @Test
    void aTasksBatchOfClosingMovesAloneWritesNothing() {
        // Harm: a batch with nothing left to save must still answer each move, never fail whole.
        final org.fuin.porelo.contracts.planner.MovesQueued saved =
                edits.moveIssues(
                        "alpha",
                        List.of(
                                new org.fuin.porelo.planner.core.MoveIssues.Ask(
                                        "AB1", "Finished", null)),
                        TASK);

        assertThat(saved.save()).as("nothing queued").isNull();
        assertThat(saved.items())
                .singleElement()
                .satisfies(result -> assertThat(result.refusal().title()).isEqualTo("PersonOnly"));
        assertThat(written).as("nothing written").isEmpty();
    }

    @Test
    void aTasksNewIssueInAClosedStateIsPersonOnlyAndNothingIsWritten() {
        // Harm: a task could file an issue as already finished, which only the person decides.
        assertThat(
                        catchThrowable(
                                () ->
                                        edits.createIssue(
                                                "alpha",
                                                new TrackerRequests.IssueRequest(
                                                        "porelo-store",
                                                        "A new one",
                                                        "It is there.",
                                                        null,
                                                        null,
                                                        seen(),
                                                        null,
                                                        null,
                                                        null,
                                                        "Finished",
                                                        false,
                                                        List.of()),
                                                TASK)))
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("PersonOnly");
                            assertThat(refusal.status().value()).isEqualTo(403);
                            assertThat(refusal.parameters())
                                    .containsEntry("item", "")
                                    .containsEntry("to", "Finished");
                        });
        assertThat(written).as("nothing written").isEmpty();
    }
}
