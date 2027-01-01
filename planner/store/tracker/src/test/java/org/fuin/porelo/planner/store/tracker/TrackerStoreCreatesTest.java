package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/**
 * What the tracker store holds right after it made a story or an issue, when the tracker's answer
 * to the batch leaves the made issue out, shows it not yet on the project, or names nothing made:
 * the batch contract allows each, and tells the caller to read the issue by name.
 */
class TrackerStoreCreatesTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    /** The tracker's reference of the next issue made: the seeded story and issue are 1 and 2. */
    private static final IssueRef NEXT = new IssueRef("example-project#3");

    /** The planner's id of that issue. */
    private static final String NEXT_ID = "example-project#3";

    private GroupWritten save(final Command... commands) {
        final List<Command> all = List.of(commands);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    private static Command.CreateIdea idea(final String id) {
        return new Command.CreateIdea(
                id,
                new NewIdea(
                        "An idea",
                        "A gain",
                        "A test",
                        "High",
                        List.of(
                                new NewIssue(
                                        "example-project", "First", "One.", "S", Worker.AGENT))),
                Basis.none(),
                Recheck.none());
    }

    private static Command.CreateIssue issueUnderStory(final String id) {
        return issueUnderStory(id, "Make it");
    }

    private static Command.CreateIssue issueUnderStory(final String id, final String title) {
        return new Command.CreateIssue(
                id,
                new NewIssue(
                        "example-project",
                        title,
                        "It works.",
                        "M",
                        Worker.AGENT,
                        null,
                        "High",
                        TrackerBoards.STORY_ID,
                        "Backlog",
                        List.of(),
                        30),
                Basis.none(),
                Recheck.none());
    }

    private static CommandOutcome.Created made(final GroupWritten written) {
        final CommandWritten only = written.commands().getFirst();
        assertThat(only).as("what became of the create").isInstanceOf(CommandWritten.Done.class);
        final CommandOutcome.Created created = ((CommandWritten.Done) only).created();
        assertThat(created).as("what the create made").isNotNull();
        return created;
    }

    private static Command.Write move(final String id, final String state, final Basis seen) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                seen,
                Recheck.none());
    }

    @Test
    void anIdeaWithoutIssuesMakesItsStoryAloneInTheFirstState() {
        // Harm: a story whose issues its analysis finds is refused by the tracker's save, or
        // stands where no analysis takes it.
        store.board();
        final Command.CreateIdea alone =
                new Command.CreateIdea(
                        "alone",
                        new NewIdea("An idea", "A gain", "A test", "High", List.of()),
                        Basis.none(),
                        Recheck.none());

        final CommandOutcome.Created created = made(save(alone));

        assertThat(created.issues()).as("no issue made").isEmpty();
        final Board board = store.refresh();
        final Story story = board.story(created.item()).orElseThrow();
        assertThat(story.issues()).as("the story alone").isEmpty();
        assertThat(story.issuesWhole()).as("known to have none").isTrue();
        assertThat(story.state())
                .as("the first state")
                .isEqualTo(board.workflow().states().getFirst());
    }

    @Test
    void anIdeaWhoseIssuesTheAnswerLeftOutIsOnTheBoardWithItsVersions() {
        // Harm: a story made answers 404 at once, and a write on it right after is refused as
        // missing its version, since the store laid only what the tracker's answer carried.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);

        final GroupWritten written = save(idea("idea"));

        final CommandOutcome.Created created = made(written);
        assertThat(created.item()).as("the story named as the planner names it").isEqualTo(NEXT_ID);
        assertThat(created.issues())
                .as("the issue named as the planner names it")
                .containsExactly("example-project#4");
        final Board board = written.board();
        assertThat(board).as("the board answered").isNotNull();
        assertThat(board.story(NEXT_ID).map(Story::issues))
                .as("the story on the board answered, with its issue")
                .contains(List.of("example-project#4"));
        assertThat(board.issue("example-project#4")).as("the issue on it").isPresent();
        final Set<String> made = Set.of(NEXT_ID, "example-project#4");
        assertThatCode(() -> Basis.of(board).unchanged(store.board(), made))
                .as("the made items judged on the versions the board answered")
                .doesNotThrowAnyException();
        assertThat(store.refreshItem(NEXT_ID).story(NEXT_ID))
                .as("the story read again by its id")
                .isPresent();
        final GroupWritten after =
                save(
                        move(
                                "example-project#4",
                                "Backlog",
                                new Basis(
                                        Map.of(
                                                "example-project#4",
                                                board.issue("example-project#4")
                                                        .orElseThrow()
                                                        .version()))));
        assertThat(after.commands())
                .as("a move of the new issue on the versions answered")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aLookDroppedForANewerSaveLeavesTheIssuesAWriteIsJudgedOnAsTheBoardShowsThem() {
        // Harm: a write sent with the versions the board shows is refused as changed before
        // anything is sent, since a look the store dropped for a save's newer board still laid
        // its issues where the write takes its expectations from.
        final IssueRef other = boards.memory.seed("Other", "Backlog");
        final String otherId = "example-project#" + other.value().replaceAll(".*#", "");
        store.board();
        boards.memory.asPerson(boards.issue, issue -> issue.title = "A title a person gave");
        boards.afterLook.set(() -> save(move(otherId, "Finished", Basis.of(store.board()))));
        store.poll();
        final Basis seen = Basis.of(store.board());

        final GroupWritten moved = save(move(TrackerBoards.ISSUE_ID, "Finished", seen));

        assertThat(moved.commands())
                .as("a move on the versions the board shows")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(boards.memory.copyOf(boards.issue).title)
                .as("the person's title, which the move does not write")
                .isEqualTo("A title a person gave");
    }

    /** Makes an issue whose read gives it off the project, laid with what its save wrote. */
    private void madeFilledIn() {
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.memory.looksLeaveOutMade(true);
        save(issueUnderStory("new"));
    }

    /** Whether a save is refused as changed, at the tracker or before it. */
    private boolean refused(final java.util.function.Supplier<GroupWritten> write) {
        try {
            return write.get().commands().stream()
                    .anyMatch(CommandWritten.Conflict.class::isInstance);
        } catch (final org.fuin.porelo.planner.store.StoreException.Changed changed) {
            return true;
        }
    }

    @Test
    void aMoveOfAFilledInIssueWhoseColumnAPersonChangedIsRefused() {
        // Harm: the planner's move writes over a person's move made on the tracker between the
        // save that made the issue and the next read that carries its column.
        madeFilledIn();
        final Basis seen = Basis.of(store.board());
        boards.memory.offProject(NEXT, false);
        boards.memory.asPerson(NEXT, issue -> issue.column = "Idea");

        assertThat(refused(() -> save(move(NEXT_ID, "Finished", seen))))
                .as("the move over the person's")
                .isTrue();
        assertThat(boards.memory.copyOf(NEXT).column).as("the person's column").isEqualTo("Idea");
    }

    @Test
    void aMoveOfAFilledInIssueTheTrackerStillGivesOffTheProjectIsRefused() {
        // Harm: a column is written unguarded, since no read could tell what stands there.
        madeFilledIn();

        assertThat(refused(() -> save(move(NEXT_ID, "Finished", Basis.of(store.board())))))
                .as("the move on a version that holds no column")
                .isTrue();
    }

    @Test
    void aFieldOfAFilledInIssueAPersonChangedIsNeverWrittenOver() {
        // Harm: the planner's priority writes over a person's made on the tracker meanwhile.
        madeFilledIn();
        final Basis seen = Basis.of(store.board());
        final org.fuin.porelo.issues.api.model.FieldName priority =
                new org.fuin.porelo.issues.api.model.FieldName("Priority");
        boards.memory.offProject(NEXT, false);
        boards.memory.asPerson(
                NEXT,
                issue ->
                        issue.fields.put(
                                priority,
                                new org.fuin.porelo.issues.api.model.FieldValue.Option("Low")));

        assertThat(
                        refused(
                                () ->
                                        save(
                                                new Command.SetFields(
                                                        "priority",
                                                        NEXT_ID,
                                                        new org.fuin.porelo.planner.store.Fields(
                                                                Set.of(
                                                                        org.fuin.porelo.planner
                                                                                .store.Fields.Field
                                                                                .PRIORITY),
                                                                null,
                                                                null,
                                                                "Medium",
                                                                null),
                                                        seen,
                                                        Recheck.none()))))
                .as("the priority over the person's")
                .isTrue();
        assertThat(boards.memory.copyOf(NEXT).fields.get(priority))
                .as("the person's priority")
                .isEqualTo(new org.fuin.porelo.issues.api.model.FieldValue.Option("Low"));
    }

    @Test
    void aFilledInIssueReadAgainIsWrittenThenGuardedWhole() {
        // Harm: a move on the version the board showed is refused though nobody touched the
        // issue; or, once read again, a later person's change is still left unguarded.
        madeFilledIn();
        boards.memory.offProject(NEXT, false);

        final GroupWritten moved = save(move(NEXT_ID, "Finished", Basis.of(store.board())));

        assertThat(moved.commands())
                .as("the move on the version the board showed")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        final Basis seen = Basis.of(store.board());
        boards.memory.asPerson(NEXT, issue -> issue.column = "Idea");
        assertThat(refused(() -> save(move(NEXT_ID, "Backlog", seen))))
                .as("a move over a person's after the issue was read again")
                .isTrue();
    }

    @Test
    void aLimitMetByTheReadOfAFilledInIssueHoldsItsSaveInsteadOfTellingItUnknown() {
        // Harm: a save of which nothing was sent is told as one that may stand, and is looked up
        // for minutes instead of sent once the wait passed.
        madeFilledIn();
        boards.memory.offProject(NEXT, false);
        final Basis seen = Basis.of(store.board());
        boards.memory.failNextRead(
                new org.fuin.porelo.issues.api.Failure.RateLimited(
                        java.time.Duration.ofSeconds(30), "Too many."));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> save(move(NEXT_ID, "Finished", seen)))
                .isInstanceOfSatisfying(
                        org.fuin.porelo.planner.store.StoreException.RateLimited.class,
                        limited ->
                                assertThat(limited.retryAfter())
                                        .as("the time left")
                                        .isEqualTo(java.time.Duration.ofSeconds(30)));
    }

    @Test
    void twoMadeIssuesOneFilledInAreMovedInOneSave() {
        // Harm: the read of one issue filled in drops or misjudges the other in the same save.
        madeFilledIn();
        boards.memory.answerCreated(MemoryTracker.Created.AS_THEY_STAND);
        final String other = made(save(issueUnderStory("other", "Make the other"))).item();
        boards.memory.offProject(NEXT, false);
        final Basis seen = Basis.of(store.board());
        assertThat(store.board().issue(other)).as("the other issue on the board").isPresent();

        final GroupWritten moved =
                save(move(NEXT_ID, "Finished", seen), move(other, "Finished", seen));

        assertThat(moved.commands())
                .as("both moves")
                .hasSize(2)
                .allMatch(CommandWritten.Done.class::isInstance);
        assertThat(boards.memory.copyOf(new IssueRef(other)).column)
                .as("the other issue's column")
                .isEqualTo("Finished");
    }

    @Test
    void aStoryMadeWhoseReadLacksItsProjectValuesTakesAWriteRightAfterTheSave() {
        // Harm: a story the planner made refuses the next change of its issue list as changed,
        // though nobody touched it, since the board shows it on the project with the state the
        // save wrote under a version the tracker took while its project held none of it.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.memory.looksLeaveOutMade(true);
        save(idea("idea"));

        final GroupWritten hung =
                save(
                        new Command.SetStoryIssues(
                                "hang",
                                NEXT_ID,
                                List.of("example-project#4", TrackerBoards.ISSUE_ID),
                                Basis.of(store.board()),
                                Recheck.none()));

        assertThat(hung.commands())
                .as("the issue hung into the story made")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aStoryMadeWhoseReadLacksItsProjectValuesStillRefusesAWriteAfterAnotherChange() {
        // Harm: a write over a sub-issue someone else hung into the story meanwhile is taken,
        // since the parts the save filled in are left unguarded and so is all else.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.memory.looksLeaveOutMade(true);
        save(idea("idea"));
        final Basis seen = Basis.of(store.board());
        boards.memory.asPerson(
                NEXT, story -> story.children.add(new IssueRef("example-project#2")));

        final GroupWritten hung =
                save(
                        new Command.SetStoryIssues(
                                "hang",
                                NEXT_ID,
                                List.of("example-project#4", TrackerBoards.ISSUE_ID),
                                seen,
                                Recheck.none()));

        assertThat(hung.commands())
                .as("the write over the other change")
                .singleElement()
                .isInstanceOf(CommandWritten.Conflict.class);
    }

    @Test
    void anIssueHungIntoAStoryMadeFromAnIdeaIsWrittenRightAfterTheSaveThatMadeIt() {
        // Harm: a story the planner made refuses a change of its issue list sent right after the
        // save, though nobody touched it, since the board holds it as the save's answer gave it
        // right after its create, before its issues were hung under it: a version a write is
        // never judged on.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.ANSWERED_AS_MADE);
        boards.memory.looksLeaveOutMade(true);
        save(idea("idea"));

        final GroupWritten hung =
                save(
                        new Command.SetStoryIssues(
                                "hang",
                                NEXT_ID,
                                List.of("example-project#4", TrackerBoards.ISSUE_ID),
                                Basis.of(store.board()),
                                Recheck.none()));

        assertThat(hung.commands())
                .as("the issue hung into the story made")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(store.board().story(NEXT_ID).map(Story::issues))
                .as("the story's issues after it")
                .contains(List.of("example-project#4", TrackerBoards.ISSUE_ID));
    }

    @Test
    void anIssueHungIntoAStoryMadeFromIssuesIsWrittenRightAfterTheSaveThatMadeIt() {
        // Harm: as above, for a story made over issues that stand.
        boards.memory.seed("Alone", "Idea");
        final String aloneId = "example-project#3";
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.ANSWERED_AS_MADE);
        boards.memory.looksLeaveOutMade(true);
        save(
                new Command.CreateStory(
                        "story",
                        new StoryFromIssues(
                                "A story", "A gain", "A test", "High", List.of(aloneId)),
                        Basis.of(store.board()),
                        Recheck.none()));

        final GroupWritten hung =
                save(
                        new Command.SetStoryIssues(
                                "hang",
                                "example-project#4",
                                List.of(aloneId, TrackerBoards.ISSUE_ID),
                                Basis.of(store.board()),
                                Recheck.none()));

        assertThat(hung.commands())
                .as("the issue hung into the story made")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aStoryTakingAnIssueFromTheStoryTheSaveBeforeTookOneFromIsWritten() {
        // Harm: the save before changed the old story's children, which the tracker answers as an
        // issue the batch changed; were the old story not laid from that answer, held at its old
        // version it would make the next save that takes one of its issues fail as changed.
        final IssueRef second = boards.memory.seed("The second issue", "Idea");
        boards.memory.asPerson(
                boards.story,
                entry -> entry.children = new java.util.ArrayList<>(List.of(boards.issue, second)));
        boards.memory.asPerson(second, entry -> entry.parent = boards.story);
        store.board();
        final GroupWritten first =
                save(
                        new Command.CreateStory(
                                "first",
                                new StoryFromIssues(
                                        "A first story",
                                        "A gain",
                                        "A test",
                                        "High",
                                        List.of(TrackerBoards.ISSUE_ID)),
                                Basis.of(store.board()),
                                Recheck.none()));
        assertThat(made(first).issues())
                .as("the first story names the issue it took")
                .containsExactly(TrackerBoards.ISSUE_ID);

        final GroupWritten next =
                save(
                        new Command.CreateStory(
                                "second",
                                new StoryFromIssues(
                                        "A second story",
                                        "A gain",
                                        "A test",
                                        "High",
                                        List.of("example-project#3")),
                                Basis.of(store.board()),
                                Recheck.none()));

        assertThat(next.commands())
                .as("the second story, taking an issue of the same story")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aStoryTakingAnIssueFromAStoryAPersonChangedNamesThatStory() {
        // Harm: the refusal names the repository the story is made in, which the window answers
        // as gone, so nobody sees which story changed.
        store.board();
        final IssueRef other = boards.memory.seed("A person's issue", "Idea");
        boards.memory.asPerson(
                boards.story,
                entry -> entry.children = new java.util.ArrayList<>(List.of(boards.issue, other)));

        final GroupWritten refused =
                save(
                        new Command.CreateStory(
                                "story",
                                new StoryFromIssues(
                                        "A story",
                                        "A gain",
                                        "A test",
                                        "High",
                                        List.of(TrackerBoards.ISSUE_ID)),
                                Basis.of(store.board()),
                                Recheck.none()));

        assertThat(refused.commands())
                .as("the refusal, naming the story a person changed")
                .singleElement()
                .isInstanceOfSatisfying(
                        CommandWritten.Conflict.class,
                        conflict ->
                                assertThat(conflict.items())
                                        .containsExactly(TrackerBoards.STORY_ID));
    }

    @Test
    void anIssueAnsweredNotOnTheProjectAlthoughPlacedIsOnTheBoardInTheStateItWasSavedIn() {
        // Harm: a made issue vanishes from the items, or shows without a state, because the
        // tracker's project had not caught up when it answered.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);

        final GroupWritten written = save(issueUnderStory("new"));

        assertThat(made(written).item()).as("the issue made").isEqualTo(NEXT_ID);
        for (final Board board : List.of(written.board(), store.board())) {
            final Issue issue = board.issue(NEXT_ID).orElseThrow();
            assertThat(issue.state()).as("the state the save wrote").isEqualTo("Backlog");
            assertThat(issue.priority()).as("the priority the save wrote").isEqualTo("High");
            assertThat(board.story(TrackerBoards.STORY_ID).map(Story::issues))
                    .as("under its story")
                    .hasValueSatisfying(issues -> assertThat(issues).contains(NEXT_ID));
        }
    }

    @Test
    void aCreateWhoseReadByNameFailsStandsDoneAndTheNextPollReadsIt() {
        // Harm: a create the tracker stored is answered as failed, so the caller makes it twice;
        // or the made issue is never read until a whole read.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        boards.memory.unreadable(NEXT);

        final GroupWritten written = save(issueUnderStory("new"));

        assertThat(written.commands())
                .as("the create, which stands at the tracker")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(made(written).item())
                .as("the item named as the board names it, though it could not be read")
                .isEqualTo(NEXT_ID);
        assertThat(store.board().faults())
                .as("the board names the made issue unread")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .startsWith(TrackerStore.UNREAD_SAVED)
                                        .contains(NEXT.value()));
        boards.memory.readable(NEXT);

        final Board polled = store.poll();

        assertThat(polled.issue(NEXT_ID)).as("the made issue after the poll").isPresent();
        assertThat(polled.faults())
                .as("faults after the poll")
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void anIssueTheSaveCouldNotLayIsFoundByTheNextPollThoughNoLookNamesIt() {
        // Harm: a made issue the save's answer and its read by name did not give never reaches
        // the board, since the tracker's change log counts the planner's own write as told and
        // every poll answers the board unchanged.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        boards.memory.looksLeaveOutMade(true);
        boards.executeAnswered.set(
                results -> {
                    boards.memory.failNextRead(new Failure.Unreachable("Not now."));
                    return results;
                });

        final GroupWritten written = save(issueUnderStory("new"));
        final Board polled = store.poll();

        assertThat(written.board().issue(NEXT_ID)).as("on the board the save answered").isEmpty();
        assertThat(polled.issue(NEXT_ID)).as("the made issue after the next poll").isPresent();
        assertThat(polled.story(TrackerBoards.STORY_ID).map(Story::issues))
                .as("under its story")
                .hasValueSatisfying(issues -> assertThat(issues).contains(NEXT_ID));
    }

    @Test
    void anUnreadIssueAPollReadsOffTheProjectStaysNamedUntilAReadShowsItOnTheProject() {
        // Harm: a poll's read that shows the made issue not yet on the project forgets it as
        // unread, no look ever names it, and it never reaches the board.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        boards.memory.looksLeaveOutMade(true);
        boards.executeAnswered.set(
                results -> {
                    boards.memory.failNextRead(new Failure.Unreachable("Not now."));
                    return results;
                });
        save(issueUnderStory("new"));
        boards.memory.offProject(NEXT, true);

        final Board offProject = store.poll();

        assertThat(offProject.issue(NEXT_ID)).as("while the project lags").isEmpty();
        assertThat(offProject.faults())
                .as("the made issue still named unread")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .startsWith(TrackerStore.UNREAD_SAVED)
                                        .contains(NEXT.value()));
        boards.memory.offProject(NEXT, false);

        final Board onProject = store.poll();

        assertThat(onProject.issue(NEXT_ID)).as("once a read shows it on the project").isPresent();
        assertThat(onProject.faults())
                .as("faults once it is laid")
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void anIssueAnsweredOnTheProjectWithoutItsValuesIsLaidWithTheValuesItWasSavedWith() {
        // Harm: a made issue the project holds before its values shows without a state or a
        // priority until the next whole read.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.ON_PROJECT_WITHOUT_FIELDS);

        final GroupWritten written = save(issueUnderStory("new"));

        for (final Board board : List.of(written.board(), store.board())) {
            final Issue issue = board.issue(NEXT_ID).orElseThrow();
            assertThat(issue.state()).as("the state the save wrote").isEqualTo("Backlog");
            assertThat(issue.priority()).as("the priority the save wrote").isEqualTo("High");
        }
    }

    @Test
    void aReadByNameOlderThanTheAnswerNeverReplacesIt() {
        // Harm: a read by name from a replica that lags lays an older form of the made issue over
        // the answer the save itself got.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        final MemoryTracker.Entry older = new MemoryTracker.Entry(NEXT, 3, "An older title");
        boards.executeAnswered.set(
                results -> {
                    boards.memory.lagNextRead(older, View.Issues.class);
                    return results;
                });

        final GroupWritten written = save(issueUnderStory("new"));

        assertThat(written.board().issue(NEXT_ID).map(Issue::title))
                .as("the made issue as the answer gave it")
                .contains("Make it");
    }

    @Test
    void anIssueMadeWhileAWholeReadIsUnderWayStaysOnTheBoardWhenTheReadLands() {
        // Harm: a whole read that listed the board before the create takes the new issue off
        // the board again.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        final GroupWritten[] during = new GroupWritten[1];
        boards.afterWholeRead.set(() -> during[0] = save(issueUnderStory("new")));

        final Board reloaded = store.refresh();

        assertThat(during[0]).as("the create during the read").isNotNull();
        for (final Board board : List.of(reloaded, store.board())) {
            assertThat(board.issue(NEXT_ID)).as("the made issue on the board").isPresent();
        }
    }

    @Test
    void anUnreadMadeIssueStaysNamedOverAWholeReadBegunBeforeAndAnotherSave() {
        // Harm: a whole read begun before a save's read failed, or a second save, forgets the
        // made issue as unread, so no poll reads it and it stays off the board.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        boards.memory.unreadable(NEXT);
        final GroupWritten[] during = new GroupWritten[1];
        boards.afterWholeRead.set(() -> during[0] = save(issueUnderStory("first")));

        store.refresh();
        // Under no story: one under the same story is refused as changed, since the story's
        // children at the tracker hold the unread issue the board does not show yet.
        final GroupWritten second =
                save(
                        new Command.CreateIssue(
                                "second",
                                new NewIssue("example-project", "Other", "Two.", "S", Worker.AGENT),
                                Basis.none(),
                                Recheck.none()));

        assertThat(during[0]).as("the first create, during the whole read").isNotNull();
        assertThat(made(second).item()).as("the second issue made").isEqualTo("example-project#4");
        assertThat(store.board().faults())
                .as("the first issue still named unread")
                .anySatisfy(fault -> assertThat(fault).contains(NEXT.value()));
        boards.memory.readable(NEXT);

        final Board polled = store.poll();

        assertThat(polled.issue(NEXT_ID)).as("the first issue after the poll").isPresent();
        assertThat(polled.issue("example-project#4")).as("the second issue").isPresent();
        assertThat(polled.faults())
                .as("faults after the poll")
                .noneMatch(fault -> fault.startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void anIssueThatStaysUnreadableByNameNeverFailsEveryPoll() {
        // Harm: one made issue the tracker cannot read by name refuses every poll, so the board
        // is never confirmed again.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.LEFT_OUT);
        boards.memory.unreadable(NEXT);
        save(issueUnderStory("new"));
        final List<Object> polls = new ArrayList<>();

        for (int i = 0; i < TrackerStore.UNREAD_TRIES + 2; i++) {
            try {
                polls.add(store.poll());
            } catch (final RuntimeException refused) {
                polls.add(refused);
            }
        }

        assertThat(polls.subList(0, TrackerStore.UNREAD_TRIES - 1))
                .as("polls while the read by name is tried again")
                .allSatisfy(poll -> assertThat(poll).isInstanceOf(RuntimeException.class));
        assertThat(polls.subList(TrackerStore.UNREAD_TRIES - 1, polls.size()))
                .as("polls after the tries")
                .allSatisfy(
                        poll ->
                                assertThat(((Board) poll).faults())
                                        .anyMatch(
                                                fault ->
                                                        fault.startsWith(TrackerStore.UNREAD_SAVED)
                                                                && (fault.contains(NEXT_ID)
                                                                        || fault.contains(
                                                                                NEXT.value()))));
    }

    @Test
    void anIssueMadeWithTheCreatedMapEmptyIsFoundUnderItsStory() {
        // Harm: a create that stood is answered with nothing made, the window's call fails with
        // an internal error and the person makes the issue twice.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.UNNAMED);

        final GroupWritten written = save(issueUnderStory("new"));

        assertThat(made(written).item()).as("the issue found under its story").isEqualTo(NEXT_ID);
        assertThat(written.board().issue(NEXT_ID)).as("on the board answered").isPresent();
    }

    @Test
    void aStoryMadeWithTheCreatedMapEmptyIsFoundOverItsIssues() {
        // Harm: a story made over issues that stand is answered with nothing made, so the call
        // fails and the person makes it again.
        final IssueRef other = boards.memory.seed("Alone", "Idea");
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.UNNAMED);
        final String otherId = "example-project#3";
        final Command.CreateStory create =
                new Command.CreateStory(
                        "story",
                        new StoryFromIssues(
                                "A story", "A gain", "A test", "High", List.of(otherId)),
                        new Basis(
                                Map.of(
                                        otherId,
                                        store.board().issue(otherId).orElseThrow().version())),
                        Recheck.none());

        final GroupWritten written = save(create);

        assertThat(other.value()).as("the issue seeded").endsWith("#3");
        assertThat(made(written).item())
                .as("the story found over its issue")
                .isEqualTo("example-project#4");
        assertThat(written.board().story("example-project#4").map(Story::issues))
                .as("on the board answered, with its issue")
                .contains(List.of(otherId));
    }

    @Test
    void aStoryAnEarlierTryMadeIsNamedWhenTheRetryTakesIt() {
        // Harm: the retry after a create that stopped part way takes the story the earlier try
        // made and stands, yet names nothing, so the call fails and the person makes it again.
        final IssueRef alone = boards.memory.seed("Alone", "Idea");
        final String aloneId = "example-project#3";
        final StoryFromIssues from =
                new StoryFromIssues("A story", "A gain", "A test", "High", List.of(aloneId));
        final IssueRef earlier = boards.memory.seed("A story", "Idea");
        boards.memory.asPerson(
                earlier,
                entry -> {
                    entry.type = org.fuin.porelo.planner.store.issues.IssueMapping.STORY_TYPE;
                    entry.body = "The earlier try's story.\n" + from.marker() + "\n";
                });
        store.board();

        final GroupWritten written =
                save(
                        new Command.CreateStory(
                                "story",
                                from,
                                new Basis(
                                        Map.of(
                                                aloneId,
                                                store.board()
                                                        .issue(aloneId)
                                                        .orElseThrow()
                                                        .version(),
                                                "example-project#4",
                                                store.board()
                                                        .story("example-project#4")
                                                        .orElseThrow()
                                                        .version())),
                                Recheck.none()));

        assertThat(alone.value()).as("the issue seeded").endsWith("#3");
        assertThat(made(written).item())
                .as("the story the earlier try made")
                .isEqualTo("example-project#4");
        assertThat(boards.memory.refs()).as("no story made again").hasSize(4);
    }

    private static Command.CreateIssue alike(final String id) {
        return new Command.CreateIssue(
                id,
                new NewIssue("example-project", "Make it", "It works.", "S", Worker.AGENT),
                Basis.none(),
                Recheck.none());
    }

    @Test
    void aSecondIssueAlikeIsMadeWhereTheTrackerAnswersTheFirstOnesPriorityAsText() {
        // Harm: the finished issue passes for what a broken try left, so the second create writes
        // on it and is refused as changed, or stands without making anything.
        store.board();
        final String first = made(save(alike("first"))).item();
        boards.memory.asPerson(
                NEXT,
                entry ->
                        entry.fields.put(
                                PRIORITY,
                                new org.fuin.porelo.issues.api.model.FieldValue.Text("Medium")));
        store.refreshItem(NEXT_ID);

        final String second = made(save(alike("second"))).item();

        assertThat(second).as("the second issue made").isNotEqualTo(first);
        assertThat(boards.memory.refs()).as("both beside the seeded two").hasSize(4);
    }

    private static final java.time.Instant BEGAN = java.time.Instant.parse("2026-01-02T03:04:05Z");

    /** The create a person sent whose answer was lost, sent again by the planner. */
    private static Command.CreateIssue again(final String id) {
        final Command.CreateIssue first = alike(id);
        return new Command.CreateIssue(
                id, first.issue(), first.basis(), first.recheck(), BEGAN.minusSeconds(210));
    }

    /** An issue with the title and text of the create, made at the time given. */
    private IssueRef twin(final java.time.Instant made, final String column) {
        boards.memory.dated(() -> made);
        final IssueRef ref = boards.memory.seed("Make it", column);
        boards.memory.asPerson(
                ref,
                entry ->
                        entry.body =
                                org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(
                                        alike("twin").issue()));
        return ref;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void fiveCreatesAlikeFiveOlderIssuesEachMakeTheirOwnAndMoveNone(final boolean resent) {
        // Harm: a create takes a person's older issue of the same words, sets its state back and
        // is answered as failed, so nothing new stands and five issues lost their state.
        final List<IssueRef> older = new java.util.ArrayList<>();
        for (int at = 0; at < 5; at++) {
            older.add(twin(BEGAN.minusSeconds(86_400), "Backlog"));
            final int number = at;
            boards.memory.asPerson(
                    older.get(at),
                    entry -> entry.title = number == 0 ? "Make it" : "Make it " + number);
        }
        store.board();
        for (int at = 0; at < 5; at++) {
            final String title = at == 0 ? "Make it" : "Make it " + at;
            final NewIssue asked =
                    new NewIssue("example-project", title, "It works.", "S", Worker.AGENT);
            final GroupWritten written =
                    save(
                            new Command.CreateIssue(
                                    "new" + at,
                                    asked,
                                    Basis.none(),
                                    Recheck.none(),
                                    resent ? BEGAN.minusSeconds(210) : null));

            assertThat(made(written).item())
                    .as("the new issue's own id")
                    .isEqualTo("example-project#" + (8 + at));
        }
        assertThat(older)
                .as("the older issues' states")
                .allSatisfy(
                        ref -> {
                            assertThat(boards.memory.copyOf(ref).column).isEqualTo("Backlog");
                            assertThat(boards.memory.copyOf(ref).fields).isEmpty();
                        });
        assertThat(boards.memory.refs()).as("five more issues").hasSize(12);
    }

    @Test
    void anIssueAPersonMovedOnIsCompletedAndNamedAndKeepsWhatThePersonSet() {
        // Harm: the resend sets a person's state and priority back, makes a second issue, or is
        // answered as failed though the issue stands.
        final IssueRef left = twin(BEGAN.plusSeconds(1), "Finished");
        final org.fuin.porelo.issues.api.model.FieldValue low =
                new org.fuin.porelo.issues.api.model.FieldValue.Option("Low");
        boards.memory.asPerson(left, entry -> entry.fields.put(PRIORITY, low));
        store.board();

        final GroupWritten written = save(again("new"));

        assertThat(made(written).item()).as("the issue taken").isEqualTo(NEXT_ID);
        final MemoryTracker.Entry now = boards.memory.copyOf(left);
        assertThat(now.column).as("the person's state").isEqualTo("Finished");
        assertThat(now.fields.get(PRIORITY)).as("the person's priority").isEqualTo(low);
        assertThat(now.fields)
                .as("the rank the earlier try left out")
                .containsKey(new org.fuin.porelo.issues.api.model.FieldName("Rank"));
        assertThat(boards.memory.refs()).as("no issue made again").hasSize(3);
    }

    @Test
    void anIssueAnEarlierTryMadeWholeIsNamedAndNotMadeAgain() {
        // Harm: the resend of a create that stands whole makes a second issue.
        boards.memory.dated(() -> BEGAN.plusSeconds(1));
        store.board();
        final String first = made(save(alike("first"))).item();

        final GroupWritten written = save(again("first"));

        assertThat(made(written).item()).as("the issue that stands").isEqualTo(first);
        assertThat(boards.memory.refs()).hasSize(3);
    }

    @Test
    void anIssueAnEarlierTryMadeThatAPersonClosedIsNamedAndNotMadeAgain() {
        // Harm: a person rejects the issue a lost call made, and the resend makes it anew.
        final IssueRef left = twin(BEGAN.plusSeconds(1), "Rejected");
        boards.memory.asPerson(
                left,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.NOT_PLANNED;
                });
        store.board();

        final GroupWritten written = save(again("new"));

        assertThat(made(written).item()).isEqualTo(NEXT_ID);
        assertThat(boards.memory.copyOf(left).fields).as("nothing written on it").isEmpty();
        assertThat(boards.memory.refs()).hasSize(3);
    }

    @Test
    void aFirstTryBesideAnUnfinishedOlderTwinMakesItsOwn() {
        // Harm: an unfinished issue of a person's passes for an earlier try's, and is written on.
        final IssueRef older = twin(BEGAN.minusSeconds(86_400), "Idea");
        store.board();

        final GroupWritten written = save(alike("new"));

        assertThat(made(written).item()).isEqualTo("example-project#4");
        assertThat(boards.memory.copyOf(older).fields).as("the older twin untouched").isEmpty();
    }

    @Test
    void aFilledInIssueWhosePriorityComesBackAsTextStillTakesAWrite() {
        // Harm: a move right after the create is refused as changed though nobody changed it.
        madeFilledIn();
        final Basis seen = Basis.of(store.board());
        boards.memory.offProject(NEXT, false);
        boards.memory.asPersonKeepingTime(
                NEXT,
                entry ->
                        entry.fields.put(
                                PRIORITY,
                                new org.fuin.porelo.issues.api.model.FieldValue.Text(
                                        FieldValues.words(entry.fields.get(PRIORITY)))));

        assertThat(refused(() -> save(move(NEXT_ID, "Finished", seen))))
                .as("the move refused")
                .isFalse();
    }

    @Test
    void anIdeaMadeWithTheCreatedMapEmptyStandsDoneWithNothingNamed() {
        // Harm: a create that stood throws in the store, so the save is told as failed and made
        // again; nothing on the board tells an idea's story from another, so it stays unnamed.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.UNNAMED);

        final GroupWritten written = save(idea("idea"));

        assertThat(written.commands())
                .as("the create, which stands")
                .singleElement()
                .isInstanceOfSatisfying(
                        CommandWritten.Done.class,
                        done -> assertThat(done.created()).as("nothing named").isNull());
        assertThat(new LinkedHashSet<>(boards.memory.refs())).as("made once").hasSize(4);
    }

    /** The issue the idea makes under its story. */
    private static final String PART_ID = "example-project#4";

    private static final IssueRef PART = new IssueRef("example-project#4");

    private static final org.fuin.porelo.issues.api.model.FieldName PRIORITY =
            new org.fuin.porelo.issues.api.model.FieldName("Priority");

    /** Makes a story with one issue from an idea and answers the versions the save answered. */
    private Basis ideaMade(final MemoryTracker.Created how) {
        store.board();
        boards.memory.answerCreated(how);
        return Basis.of(java.util.Objects.requireNonNull(save(idea("idea")).board()));
    }

    /** Lets the tracker's reads give the made story and issue whole. */
    private void trackerCaughtUp() {
        for (final IssueRef made : List.of(NEXT, PART)) {
            boards.memory.offProject(made, false);
            boards.memory.linksShown(made);
        }
    }

    /** The priorities of the made story and its issue, as one save of many fields writes them. */
    private GroupWritten prioritiesSet(final Basis seen, final String priority) {
        return save(
                new Command.SetFields(
                        "issue-" + priority,
                        PART_ID,
                        new org.fuin.porelo.planner.store.Fields(
                                Set.of(org.fuin.porelo.planner.store.Fields.Field.PRIORITY),
                                null,
                                null,
                                priority,
                                null),
                        seen,
                        Recheck.none()),
                new Command.Write(
                        "story-" + priority,
                        NEXT_ID,
                        new Writes(Map.of(), Map.of(), Map.of(), Map.of(NEXT_ID, priority)),
                        seen,
                        Recheck.none()));
    }

    /**
     * The answer of a batch whose story's Status, its last command, the tracker refused, with its
     * issues as the tracker holds them without it.
     */
    private org.fuin.porelo.issues.api.command.BatchResult statusRefused(
            final org.fuin.porelo.issues.api.command.BatchResult result) {
        final var written = (org.fuin.porelo.issues.api.command.BatchResult.Written) result;
        final List<org.fuin.porelo.issues.api.command.CommandResult> commands =
                new ArrayList<>(written.commands());
        final var last = commands.removeLast();
        assertThat(last.command().value()).as("the last command").contains("/status");
        commands.add(
                new org.fuin.porelo.issues.api.command.CommandResult.Failed(
                        last.command(),
                        new org.fuin.porelo.issues.api.Failure.Invalid(null, "Not taken.")));
        return new org.fuin.porelo.issues.api.command.BatchResult.Written(
                written.batch(),
                commands,
                written.created(),
                written.comments(),
                written.issues().stream()
                        .map(
                                each ->
                                        boards.memory
                                                .read(
                                                        new org.fuin.porelo.issues.api.view.View
                                                                .Issues(each.ref()))
                                                .issue(each.ref())
                                                .orElseThrow())
                        .toList());
    }

    private void assertSaved(final Basis seen) {
        assertThatCode(() -> seen.unchanged(store.board(), Set.of(NEXT_ID, PART_ID)))
                .as("the versions the create answered, judged on the board held")
                .doesNotThrowAnyException();
        assertThat(prioritiesSet(seen, "Low").commands())
                .as("the priorities set with the versions the create answered")
                .hasSize(2)
                .allMatch(CommandWritten.Done.class::isInstance);
        assertThat(boards.memory.copyOf(NEXT).fields.get(PRIORITY))
                .as("the story's priority at the tracker")
                .isEqualTo(new org.fuin.porelo.issues.api.model.FieldValue.Option("Low"));
    }

    private void assertRefused(final Basis seen, final String changed) {
        assertThatThrownBy(() -> seen.unchanged(store.board(), Set.of(changed)))
                .as("the versions the create answered, judged on the board held")
                .isInstanceOf(org.fuin.porelo.planner.store.StoreException.Changed.class);
        assertThat(refused(() -> prioritiesSet(seen, "Low")))
                .as("the priorities over a person's change")
                .isTrue();
    }

    @Test
    void theVersionsACreateAnsweredStandAfterAWholeReadBringsItsProjectValues() {
        // Harm: the next change of a story just made from an idea is refused as changed and held,
        // though nobody touched it, since a whole read gave it the tracker's complete version.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.refresh();

        assertSaved(seen);
    }

    @Test
    void theVersionsACreateAnsweredStandAfterALookBringsItsProjectValues() {
        // Harm: as above, with the change check's look between the create and the write.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.poll();

        assertSaved(seen);
    }

    @Test
    void theVersionsACreateAnsweredStandForAStoryTheProjectHoldsInNoColumn() {
        // Harm: a story made from an idea whose Status the tracker refused stands in no column, and
        // every change of its priority is refused as changed, though its read lacks nothing.
        boards.executeAnswered.set(
                results -> {
                    boards.memory.asPersonKeepingTime(NEXT, story -> story.column = null);
                    return results.stream().map(this::statusRefused).toList();
                });

        final Basis seen = ideaMade(MemoryTracker.Created.AS_THEY_STAND);
        assertThat(boards.memory.copyOf(NEXT).column).as("the story's Status").isNull();

        assertSaved(seen);
    }

    @Test
    void theVersionsACreateAnsweredStandAfterAReadBringsTheLastOfItsFields() {
        // Harm: the tracker shows a new issue's fields one after the other, and one read between
        // them leaves the create's versions refused once the last field shows.
        final List<org.fuin.porelo.issues.api.model.FieldValue> set = new ArrayList<>();
        boards.executeAnswered.set(
                results -> {
                    boards.memory.asPersonKeepingTime(
                            PART,
                            issue ->
                                    set.add(
                                            java.util.Objects.requireNonNull(
                                                    issue.fields.remove(PRIORITY))));
                    return results;
                });
        final Basis seen = ideaMade(MemoryTracker.Created.AS_THEY_STAND);
        assertThat(store.board().issue(PART_ID).map(Issue::priority))
                .as("the priority the save wrote, on the board")
                .contains("High");
        boards.memory.asPerson(PART, issue -> issue.fields.put(PRIORITY, set.getFirst()));
        store.refresh();

        assertSaved(seen);
    }

    @Test
    void theVersionsACreateAnsweredStandAfterAReadBringsItsLinks() {
        // Harm: the story's version moves once the tracker shows the issues the create hung under
        // it, so the next change of it is refused as changed though nobody touched it.
        final Basis seen = ideaMade(MemoryTracker.Created.WITHOUT_LINKS);
        trackerCaughtUp();
        store.refresh();

        assertSaved(seen);
    }

    @Test
    void aStoryMadeWhoseReadLacksItsIssuesShowsThemAndTakesAnotherRightAfter() {
        // Harm: a story just made shows none of its issues, and an issue hung into it at once is
        // refused as changed, since its version was read before the tracker showed its issues.
        final Basis seen = ideaMade(MemoryTracker.Created.WITHOUT_LINKS);
        assertThat(store.board().story(NEXT_ID).map(Story::issues))
                .as("the story's issues on the board")
                .contains(List.of(PART_ID));
        trackerCaughtUp();

        final GroupWritten hung =
                save(
                        new Command.SetStoryIssues(
                                "hang",
                                NEXT_ID,
                                List.of(PART_ID, TrackerBoards.ISSUE_ID),
                                new Basis(
                                        Map.of(
                                                NEXT_ID,
                                                java.util.Objects.requireNonNull(seen.of(NEXT_ID)),
                                                TrackerBoards.ISSUE_ID,
                                                java.util.Objects.requireNonNull(
                                                        seen.of(TrackerBoards.ISSUE_ID)))),
                                Recheck.none()));

        assertThat(hung.commands())
                .as("the issue hung into the story made")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(boards.memory.copyOf(NEXT).children)
                .as("the story's issues at the tracker")
                .containsExactly(PART, boards.issue);
    }

    @Test
    void aStoryAPersonChangedWhileItsProjectValuesLaggedRefusesTheVersionsTheCreateAnswered() {
        // Harm: the planner writes on a story whose new title the person it acts for never saw.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.memory.asPerson(NEXT, story -> story.title = "A title a person gave");
        trackerCaughtUp();
        store.refresh();

        assertRefused(seen, NEXT_ID);
    }

    @Test
    void aStoryAPersonHungAnIssueIntoWhileItsLinksLaggedRefusesTheVersionsTheCreateAnswered() {
        // Harm: an issue a person hung into the new story passes for the links the create wrote.
        final Basis seen = ideaMade(MemoryTracker.Created.WITHOUT_LINKS);
        boards.memory.asPerson(NEXT, story -> story.children.add(boards.issue));
        trackerCaughtUp();
        store.refresh();

        assertRefused(seen, NEXT_ID);
    }

    @Test
    void anIssueAPersonMovedWhileItsProjectValuesLaggedRefusesTheVersionsTheCreateAnswered() {
        // Harm: a state a person set on a new issue passes for the one the create wrote.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.memory.asPerson(PART, issue -> issue.column = "Finished");
        trackerCaughtUp();
        store.refresh();

        assertRefused(seen, PART_ID);
    }

    @Test
    void aChangeNoReadBroughtYetIsStillRefusedOnceTheCreatesVersionsStand() {
        // Harm: a person's priority set after the read is written over, since the version the
        // create answered still stands for the issue.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.refresh();
        final var theirs = new org.fuin.porelo.issues.api.model.FieldValue.Option("Medium");
        boards.memory.asPerson(PART, issue -> issue.fields.put(PRIORITY, theirs));

        assertThat(refused(() -> prioritiesSet(seen, "Low"))).as("the write over it").isTrue();

        assertThat(boards.memory.copyOf(PART).fields.get(PRIORITY))
                .as("the person's priority")
                .isEqualTo(theirs);
    }

    @Test
    void theVersionsOfTheSecondSaveStandWhenALateReadShowsTheItemsAsTheCreateLeftThem() {
        // Harm: the third change in a row is refused, since a read that lags the second one shows
        // the items at a version the second save was not told to have begun from.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.refresh();
        final List<MemoryTracker.Entry> before =
                List.of(boards.memory.copyOf(NEXT), boards.memory.copyOf(PART));
        final Basis second =
                Basis.of(java.util.Objects.requireNonNull(prioritiesSet(seen, "Low").board()));
        boards.memory.lagNextRead(before, View.Reload.class);
        store.refresh();
        assertThat(store.board().issue(PART_ID).map(Issue::priority))
                .as("the priority on the board after the late read")
                .contains("High");

        assertThat(prioritiesSet(second, "Medium").commands())
                .as("the priorities set with the versions the second save answered")
                .hasSize(2)
                .allMatch(CommandWritten.Done.class::isInstance);
    }

    /** The issue list of the made story with one more, on the versions seen. */
    private GroupWritten hungIntoTheStoryMade(final Basis seen) {
        return save(
                new Command.SetStoryIssues(
                        "hang",
                        NEXT_ID,
                        List.of(PART_ID, TrackerBoards.ISSUE_ID),
                        seen,
                        Recheck.none()));
    }

    private static String shownVersion(final Board board) {
        return board.story(NEXT_ID).orElseThrow().version().value();
    }

    private String trackersVersion() {
        return TrackerBoardReader.shown(
                java.util.Objects.requireNonNull(
                                boards.memory
                                        .read(new View.Issues(List.of(NEXT), Set.of()))
                                        .issues()
                                        .get(NEXT))
                        .version());
    }

    @Test
    void anIssueAPersonHungInRightAfterTheConfirmingReadIsNotWrittenOver() {
        // Harm: the story's list, filled in by the create, is left unguarded once it was read, so
        // an issue a person hangs in between that read and the write is thrown out again.
        final IssueRef theirs = boards.memory.seed("Theirs", "Idea");
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.WITHOUT_LINKS);
        final Basis seen = Basis.of(java.util.Objects.requireNonNull(save(idea("idea")).board()));
        final IssueRef story = new IssueRef("example-project#4");
        final IssueRef part = new IssueRef("example-project#5");
        boards.memory.linksShown(story);
        boards.memory.linksShown(part);
        boards.beforeExecute.set(
                () -> boards.memory.asPerson(story, entry -> entry.children.add(theirs)));

        assertThat(
                        refused(
                                () ->
                                        save(
                                                new Command.SetStoryIssues(
                                                        "hang",
                                                        "example-project#4",
                                                        List.of(
                                                                "example-project#5",
                                                                TrackerBoards.ISSUE_ID),
                                                        seen,
                                                        Recheck.none()))))
                .as("the list written over the person's")
                .isTrue();
        assertThat(boards.memory.copyOf(story).children)
                .as("the story's issues at the tracker")
                .containsExactly(part, theirs);
    }

    @Test
    void anIssueAPersonTookOutRightAfterTheConfirmingReadIsNotHungInAgain() {
        // Harm: as above for an issue a person takes out of the new story.
        final Basis seen = ideaMade(MemoryTracker.Created.WITHOUT_LINKS);
        trackerCaughtUp();
        boards.beforeExecute.set(
                () -> {
                    boards.memory.asPerson(NEXT, story -> story.children.clear());
                    boards.memory.asPerson(PART, issue -> issue.parent = null);
                });

        assertThat(refused(() -> hungIntoTheStoryMade(seen)))
                .as("the list written over the person's")
                .isTrue();
        assertThat(boards.memory.copyOf(NEXT).children).as("the story's issues").isEmpty();
    }

    @Test
    void anIssueAPersonMovedToAnotherStoryRightAfterTheConfirmingReadStaysThere() {
        // Harm: the parent the create gave an issue, filled in, is left unguarded once it was
        // read, so the issue is taken out of the story a person hung it into meanwhile.
        final Basis seen = ideaMade(MemoryTracker.Created.WITHOUT_LINKS);
        trackerCaughtUp();
        boards.beforeExecute.set(() -> boards.memory.asPerson(PART, issue -> issue.parent = null));

        assertThat(
                        refused(
                                () ->
                                        save(
                                                new Command.SetStoryIssues(
                                                        "take",
                                                        TrackerBoards.STORY_ID,
                                                        List.of(TrackerBoards.ISSUE_ID, PART_ID),
                                                        seen,
                                                        Recheck.none()))))
                .as("the issue taken from where the person left it")
                .isTrue();
        assertThat(boards.memory.copyOf(PART).parent).as("its story at the tracker").isNull();
    }

    @Test
    void aMadeIssueAPersonArchivedMeanwhileIsNotWritten() {
        // Harm: an issue a person archived right after it was made is read as the create left it,
        // and a write lands on it that nobody sees on the board.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        boards.memory.asPerson(PART, issue -> issue.archived = true);

        assertThat(refused(() -> save(move(PART_ID, "Finished", seen))))
                .as("the move of the archived issue")
                .isTrue();
        assertThat(boards.memory.copyOf(PART).column).as("its column").isEqualTo("Idea");
    }

    @Test
    void aPersonsChangeUndoneAgainIsShownAtTheTrackersOwnVersion() {
        // Harm: a story changed and changed back comes up again at the version its create
        // answered, which the board had left, and the planner keeps the made story for ever.
        final Basis seen = ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.refresh();
        final String title = boards.memory.copyOf(NEXT).title;
        boards.memory.asPerson(NEXT, story -> story.title = "A title a person gave");
        store.poll();
        boards.memory.asPerson(NEXT, story -> story.title = title);
        final Board undone = store.poll();

        assertThat(shownVersion(undone)).as("the version shown").isEqualTo(trackersVersion());
        assertThatThrownBy(() -> seen.unchanged(undone, Set.of(NEXT_ID)))
                .as("the versions from before the person's change")
                .isInstanceOf(org.fuin.porelo.planner.store.StoreException.Changed.class);
    }

    @Test
    void aMadeStoryAWholeReadLackedComesBackAtTheTrackersOwnVersion() {
        // Harm: a made story a person closed and took off the project is kept for ever, and comes
        // back at the version its create answered.
        ideaMade(MemoryTracker.Created.NOT_ON_PROJECT);
        trackerCaughtUp();
        store.refresh();
        final MemoryTracker.Entry was = boards.memory.copyOf(NEXT);
        boards.memory.asPerson(
                NEXT,
                story -> {
                    story.open = false;
                    story.onBoard = false;
                });
        assertThat(store.refresh().story(NEXT_ID)).as("the story while it is gone").isEmpty();
        boards.memory.asPerson(
                NEXT,
                story -> {
                    story.open = true;
                    story.onBoard = true;
                    story.column = was.column;
                });

        assertThat(shownVersion(store.refresh()))
                .as("the version shown")
                .isEqualTo(trackersVersion());
    }

    @Test
    void aLookDroppedForANewerSaveLeavesAMadeStoryAtTheVersionTheBoardShows() {
        // Harm: a look the store dropped takes a made story's version with it, so the board shows
        // one no write is judged on and every write of the story is refused.
        final IssueRef other = boards.memory.seed("Other", "Backlog");
        final String otherId = "example-project#3";
        final IssueRef story = new IssueRef("example-project#4");
        final String storyId = "example-project#4";
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        save(idea("idea"));
        boards.memory.offProject(story, false);
        boards.memory.offProject(new IssueRef("example-project#5"), false);
        store.refresh();
        assertThat(other.value()).as("the other issue").endsWith("#3");
        boards.memory.asPerson(story, entry -> entry.title = "A title a person gave");
        boards.afterLook.set(() -> save(move(otherId, "Finished", Basis.of(store.board()))));
        store.poll();
        final Basis seen = Basis.of(store.board());

        final GroupWritten written =
                save(
                        new Command.Write(
                                "story",
                                storyId,
                                new Writes(Map.of(), Map.of(), Map.of(), Map.of(storyId, "Low")),
                                seen,
                                Recheck.none()));

        assertThat(written.commands())
                .as("the priority on the versions the board shows")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(boards.memory.copyOf(story).title)
                .as("the person's title")
                .isEqualTo("A title a person gave");
    }

    @Test
    void aMadeStoryWhoseAnswerCouldNotBeLaidIsReadAtTheTrackersOwnVersion() {
        // Harm: a create whose answer could not be laid leaves the made story kept at a
        // version no window was ever given, and the board read next shows it.
        store.board();
        boards.memory.answerCreated(MemoryTracker.Created.NOT_ON_PROJECT);
        boards.executeAnswered.set(
                results -> {
                    boards.memory.failNextRead(new Failure.CredentialRefused("github"));
                    assertThatThrownBy(() -> store.refresh())
                            .as("the read that makes the store forget its board")
                            .isInstanceOf(
                                    org.fuin.porelo.planner.store.StoreException.NoForgeAccess
                                            .class);
                    return results;
                });

        final GroupWritten written = save(idea("idea"));

        assertThat(written.board()).as("the board with no answer laid on it").isNull();
        assertThat(written.commands())
                .as("the create, which stands whatever became of the board")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
        trackerCaughtUp();

        assertThat(shownVersion(store.board()))
                .as("the version shown")
                .isEqualTo(trackersVersion());
    }
}
