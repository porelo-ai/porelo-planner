package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.junit.jupiter.api.Test;

/** A story's own Status at the tracker follows its issues, in the save that changes them. */
class StoryStatusTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static Command.Write move(final String id, final String state, final Basis seen) {
        return new Command.Write(
                "move-" + id,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                seen,
                Recheck.none());
    }

    private static Command.SetStoryIssues issues(
            final String story, final List<String> issues, final Basis seen) {
        return new Command.SetStoryIssues("issues", story, issues, seen, Recheck.none());
    }

    private GroupWritten save(final Command... commands) {
        final List<Command> all = List.of(commands);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    private GroupWritten move(final String state) {
        return save(move(TrackerBoards.ISSUE_ID, state, Basis.none()));
    }

    private static String idOf(final IssueRef ref) {
        return "example-project#" + ref.value().substring(ref.value().lastIndexOf('#') + 1);
    }

    private org.fuin.porelo.issues.api.model.Issue at(final IssueRef ref) {
        return boards.memory.read(new View.Issues(ref)).issue(ref).orElseThrow();
    }

    private String state(final String story) {
        return store.board().story(story).map(Story::state).orElseThrow();
    }

    private Basis seen() {
        return Basis.of(store.board());
    }

    private static void stands(final GroupWritten written) {
        assertThat(written.commands())
                .as("what became of the save")
                .allSatisfy(each -> assertThat(each).isInstanceOf(CommandWritten.Done.class));
    }

    @Test
    void aMoveOfAnIssueWritesItsStorysStatusInTheSameCall() {
        // Harm: the story stands on GitHub in the state it had before its issues were worked.
        store.board();
        boards.counting.reset();

        final GroupWritten written = move("Finished");

        stands(written);
        assertThat(at(boards.story).column()).as("the story at the tracker").isEqualTo("Finished");
        assertThat(written.storyLeft()).as("told as not written").isFalse();
        assertThat(boards.counting.executes()).as("calls of the save").hasSize(1);
        assertThat(boards.counting.reads()).as("reads of the save").isEmpty();
    }

    @Test
    void aStoryThatStandsInItsStateAlreadyIsNotWritten() {
        // Harm: every save of an issue costs a change of its story that changes nothing.
        store.board();
        boards.counting.reset();

        move("Backlog");

        assertThat(boards.counting.executes().getFirst().getFirst().commands())
                .as("what is sent for the story")
                .noneMatch(each -> each instanceof MoveTo to && to.issue().equals(boards.story));
    }

    @Test
    void aClosedStoryAndOneOffTheBoardAreLeft() {
        // Harm: a save of an issue lays a finished story back on the board, or moves it.
        for (final boolean closed : List.of(true, false)) {
            final TrackerBoards own = new TrackerBoards();
            own.memory.asPerson(
                    own.story,
                    entry -> {
                        entry.open = !closed;
                        entry.onBoard = closed;
                        entry.column = closed ? entry.column : null;
                    });
            final TrackerStore opened = (TrackerStore) own.store();
            opened.board();
            final List<Command> all =
                    List.of(move(TrackerBoards.ISSUE_ID, "Finished", Basis.none()));

            opened.write(opened.judgment(new CommandGroup("group", all)), all);

            assertThat(own.memory.read(new View.Issues(own.story)).issue(own.story).orElseThrow())
                    .as("the story, closed " + closed)
                    .satisfies(
                            story ->
                                    assertThat(story.column())
                                            .as("its Status")
                                            .isEqualTo(closed ? "Backlog" : null));
        }
    }

    @Test
    void aStorysFirstIssueWritesItsStatusSoTakingTheIssueAwayKeepsIt() {
        // Harm: the story falls back to a state it left long ago once its last issue is gone.
        final IssueRef story = boards.memory.seed("A story without issues", "Backlog");
        boards.memory.asPerson(story, entry -> entry.type = IssueMapping.STORY_TYPE);
        final IssueRef free = boards.memory.seed("An issue of no story", "Idea");
        store.board();

        stands(save(issues(idOf(story), List.of(idOf(free)), seen())));
        assertThat(state(idOf(story))).as("the state its first issue gives").isEqualTo("Idea");
        assertThat(at(story).column()).as("its Status with the issue").isEqualTo("Idea");

        stands(save(issues(idOf(story), List.of(), seen())));
        assertThat(state(idOf(story))).as("the state once the issue is gone").isEqualTo("Idea");
    }

    @Test
    void aStorysFirstNewIssueWritesItsStatus() {
        // Harm: the story a new issue opens stands on GitHub as it did before.
        final IssueRef story = boards.memory.seed("A story without issues", "Backlog");
        boards.memory.asPerson(story, entry -> entry.type = IssueMapping.STORY_TYPE);
        store.board();

        final GroupWritten written =
                save(
                        new Command.CreateIssue(
                                "new",
                                new NewIssue(
                                        "example-project",
                                        "A new thing",
                                        "It works.",
                                        "S",
                                        Worker.AGENT,
                                        null,
                                        null,
                                        idOf(story)),
                                seen(),
                                Recheck.none()));

        stands(written);
        assertThat(state(idOf(story))).as("the state on the board").isEqualTo("Idea");
        assertThat(at(story).column()).as("the Status at the tracker").isEqualTo("Idea");
    }

    @Test
    void aStoryTheTrackerRefusesLeavesTheMoveSavedAndIsWrittenByTheNext() {
        // Harm: a move the tracker holds is told as refused, or the story is never written again.
        final java.time.Instant start = java.time.Instant.parse("2026-12-01T10:00:00Z");
        boards.clock = () -> start;
        store.board();
        boards.refuses = each -> each instanceof MoveTo to && to.issue().equals(boards.story);

        final GroupWritten refused = move("Finished");

        stands(refused);
        assertThat(refused.storyLeft()).as("told as not written").isTrue();
        assertThat(at(boards.issue).column()).as("the issue").isEqualTo("Finished");
        assertThat(at(boards.story).column()).as("the story, refused").isEqualTo("Backlog");

        boards.refuses = each -> false;
        // The refusal was a limit, so the next save goes once its wait passed.
        boards.clock = () -> start.plusSeconds(120);
        final GroupWritten next = move("Rejected");

        assertThat(next.storyLeft()).as("told as not written by the next").isFalse();
        assertThat(at(boards.story).column()).as("the story after it").isEqualTo("Rejected");
    }

    @Test
    void aBatchRefusedWholeForItsStoryIsSentAgainWithoutIt() {
        // Harm: the tracker's check refuses the story's part, and the issue can never be moved.
        store.board();
        boards.executeSends.set(0);
        boards.executeAnswered.set(
                results ->
                        List.of(
                                new BatchResult.NotWritten(
                                        results.getFirst().batch(),
                                        new CommandId(
                                                "move-" + TrackerBoards.ISSUE_ID + "/status0"),
                                        new Failure.Invalid(null, "The Status is not known."))));

        final GroupWritten written = move("Finished");

        assertThat(written.commands())
                .as("the move")
                .allSatisfy(
                        each ->
                                assertThat(each)
                                        .isInstanceOfAny(
                                                CommandWritten.Done.class,
                                                CommandWritten.Unchanged.class));
        assertThat(written.storyLeft()).as("the story told as not written").isTrue();
        assertThat(boards.counting.executes().getLast().getFirst().commands())
                .as("what is sent again")
                .noneMatch(each -> each instanceof MoveTo to && to.issue().equals(boards.story));
    }

    /** Saves two moves of which the second's batch is refused for its story, its resend failing. */
    private GroupWritten resendFails(final IssueRef free, final Failure failure) {
        final Basis seen = seen();
        boards.executeSends.set(1);
        boards.executeAnswered.set(
                results -> {
                    boards.executeThrows.set(new TrackerException(failure));
                    return List.of(
                            results.getFirst(),
                            new BatchResult.NotWritten(
                                    results.getLast().batch(),
                                    new CommandId("move-" + TrackerBoards.ISSUE_ID + "/status0"),
                                    new Failure.Invalid(null, "The Status is not known.")));
                });
        return save(
                move(idOf(free), "Finished", seen), move(TrackerBoards.ISSUE_ID, "Finished", seen));
    }

    private void firstStands(final GroupWritten written, final IssueRef free) {
        assertThat(written.commands().getFirst())
                .as("the move the first call wrote")
                .isInstanceOf(CommandWritten.Done.class);
        final var shown =
                java.util.Objects.requireNonNull(written.board()).issue(idOf(free)).orElseThrow();
        assertThat(shown.state()).as("its state on the board").isEqualTo("Finished");
        assertThat(shown.version().value())
                .as("its version on the board")
                .isEqualTo(TrackerBoardReader.shown(at(free).version()));
        assertThat(at(boards.issue).column()).as("the other issue").isEqualTo("Idea");
    }

    @Test
    void aLostAnswerToTheSecondSendingLeavesWhatTheFirstWrote() {
        // Harm: a move the tracker told written is told as unknown, and its version is lost.
        final IssueRef free = boards.memory.seed("An issue of no story", "Idea");
        store.board();

        final GroupWritten written =
                resendFails(free, new Failure.Unreachable("The answer was lost."));

        firstStands(written, free);
        assertThat(written.commands().getLast())
                .as("the move sent again")
                .isInstanceOf(CommandWritten.Unknown.class);
    }

    @Test
    void aLimitOnTheSecondSendingLeavesWhatTheFirstWrote() {
        // Harm: a move the tracker told written is told as not sent, and is sent again.
        final IssueRef free = boards.memory.seed("An issue of no story", "Idea");
        store.board();

        final GroupWritten written =
                resendFails(
                        free,
                        new Failure.RateLimited(java.time.Duration.ofSeconds(60), "Too quickly."));

        firstStands(written, free);
        assertThat(written.commands().getLast())
                .as("the move not sent again")
                .isInstanceOf(CommandWritten.NotSent.class);
    }

    @Test
    void theStorysOwnWriteRefusesNoLaterSaveJudgedBeforeIt() {
        // Harm: the person moves an issue and is then told that the story was changed by another.
        final Basis before = seen();
        move("Finished");
        assertThat(store.board().story(TrackerBoards.STORY_ID).orElseThrow().version())
                .as("the story's version after the move")
                .isNotEqualTo(before.of(TrackerBoards.STORY_ID));

        assertThat(store.followed(before).of(TrackerBoards.STORY_ID))
                .as("the version a caller who saw the story before is judged on")
                .isEqualTo(seen().of(TrackerBoards.STORY_ID));
        final IssueRef free = boards.memory.seed("An issue of no story", "Idea");
        store.poll();
        stands(
                save(
                        issues(
                                TrackerBoards.STORY_ID,
                                List.of(TrackerBoards.ISSUE_ID, idOf(free)),
                                new Basis(
                                        Map.of(
                                                TrackerBoards.STORY_ID,
                                                java.util.Objects.requireNonNull(
                                                        before.of(TrackerBoards.STORY_ID)))))));
    }

    @Test
    void aStoryAnotherWriterChangedBesideItsOwnWriteIsStillRefused() {
        // Harm: a change somebody made on GitHub is written over by a save that never saw it.
        final Basis before = seen();
        boards.beforeExecute.set(
                () ->
                        boards.memory.asPerson(
                                boards.story, entry -> entry.title = "Renamed by another"));
        move("Finished");

        assertThat(at(boards.story).title()).as("the other's change").startsWith("Renamed");
        assertThat(store.followed(before).of(TrackerBoards.STORY_ID))
                .as("the version the caller is judged on")
                .isEqualTo(before.of(TrackerBoards.STORY_ID));
        assertThat(save(issues(TrackerBoards.STORY_ID, List.of(), before)).commands())
                .as("the save judged on the version before")
                .noneMatch(CommandWritten.Done.class::isInstance);
    }
}
