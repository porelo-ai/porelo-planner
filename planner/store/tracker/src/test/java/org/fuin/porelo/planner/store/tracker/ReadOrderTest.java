package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The board shows each answer of the tracker as it comes, in the order the reads and saves began:
 * an answer of a read begun before a newer one never lays an older form of an item back, and the
 * planner lays nothing of its own saves over what the tracker's cache answers after them.
 */
class ReadOrderTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerStore store = (TrackerStore) boards.store();

    private static Command.Write move(final String id, final String state, final Basis basis) {
        return new Command.Write(
                "move-" + id + "-" + state,
                id,
                new Writes(Map.of(id, state), Map.of(), Map.of(), Map.of()),
                basis,
                Recheck.none());
    }

    private GroupWritten save(final Command command) {
        final List<Command> all = List.of(command);
        return store.write(store.judgment(new CommandGroup("group", all)), all);
    }

    private static Issue issue(final Board board) {
        return board.issue(TrackerBoards.ISSUE_ID).orElseThrow();
    }

    /** The issue as the tracker holds it now, which no later change touches. */
    private MemoryTracker.Entry now() {
        return boards.memory.copyOf(boards.issue);
    }

    @Test
    void aLookThatStillShowsTheIssueAsBeforeASaveIsShownAsTheTrackerAnswersIt() {
        // Harm: the planner keeps its own save over what the tracker's cache answers, so the board
        // shows a state the tracker does not hold, and a person's move back to the state the save
        // replaced stays hidden until the issue changes again.
        store.board();
        final MemoryTracker.Entry before = now();
        // Another change first, so the look begins past the board's token before the save.
        boards.memory.asPerson(boards.story, entry -> entry.title = "Renamed at the tracker");
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        // The look answers the issue as it stood before the save, changed after the board's token.
        before.changedAt = now().changedAt - 1;
        boards.memory.lagNextRead(before, View.ChangedSince.class);

        final Board looked = store.poll();

        assertThat(looked.story(TrackerBoards.STORY_ID).orElseThrow().title())
                .as("the story the look answered")
                .isEqualTo("Renamed at the tracker");
        assertThat(issue(looked).state()).as("the state the look answered").isEqualTo("Idea");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Idea");
        assertThat(store.laidOverWhole()).as("items the planner lays over answers").isZero();
    }

    @Test
    void aWholeReadThatStillShowsTheIssueAsBeforeASaveIsShownAsTheTrackerAnswersIt() {
        // Harm: the planner keeps its own save over the tracker's whole answer begun after it, so
        // the board shows a state the tracker does not hold.
        store.board();
        final MemoryTracker.Entry before = now();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.lagNextRead(before, View.Reload.class);

        final Board reloaded = store.refresh();

        assertThat(issue(reloaded).state())
                .as("the state the whole read answered")
                .isEqualTo("Idea");
        assertThat(store.laidOverWhole()).as("items the planner lays over answers").isZero();
    }

    @Test
    void aReadByIdThatStillShowsTheIssueAsBeforeASaveIsShownAsTheTrackerAnswersIt() {
        // Harm: the planner keeps its own save over what a read by id begun after it answers, so
        // the board shows a state the tracker does not hold; or the store keeps an item laid past
        // the whole read that follows, an overlay of its own over the tracker's answer.
        store.board();
        final MemoryTracker.Entry before = now();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.lagNextRead(before, View.Issues.class);

        final Board read = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(read).state()).as("the state the read by id answered").isEqualTo("Idea");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Idea");

        final Board reloaded = store.refresh();

        assertThat(issue(reloaded).state())
                .as("the state the whole read after it answered")
                .isEqualTo("Backlog");
        assertThat(store.laidOverWhole()).as("items the planner lays over answers").isZero();
    }

    @Test
    void aReadBegunBeforeASaveNeverLaysItsAnswerOverTheSave() {
        // Harm: a read that asked the tracker before the person's save ends after it, and the board
        // takes the issue back to the state before the save.
        store.board();
        final MemoryTracker.Entry before = now();
        final GroupWritten[] during = new GroupWritten[1];
        boards.beforeIssuesRead.set(
                () -> {
                    during[0] = save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
                    // The read, begun before the save, is answered as the issue stood then.
                    boards.memory.lagNextRead(before, View.Issues.class);
                });

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(during[0]).as("the save during the read").isNotNull();
        assertThat(issue(during[0].board()).state()).as("the state saved").isEqualTo("Backlog");
        assertThat(issue(refreshed).state()).as("the state answered").isEqualTo("Backlog");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Backlog");
    }

    @Test
    void anOlderReadEndingAfterANewerOneLeavesTheNewerOne() {
        // Harm: two reads of one item end in the other order, and the older answer replaces the
        // newer one.
        store.board();
        final MemoryTracker.Entry before = now();
        boards.beforeIssuesRead.set(
                () -> {
                    boards.memory.asPerson(boards.issue, entry -> entry.column = "Backlog");
                    store.refreshItem(TrackerBoards.ISSUE_ID);
                    // The first read, begun before, is answered as it stood then.
                    boards.memory.lagNextRead(before, View.Issues.class);
                });

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state answered").isEqualTo("Backlog");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Backlog");
    }

    @Test
    void aReadByIdOfAChangeThePlannerHasNotSeenIsLaid() {
        // Harm: another writer's change after a save is kept out, and the board hides it.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).title()).as("the title").isEqualTo("Renamed at the tracker");
        assertThat(issue(refreshed).state()).as("the state").isEqualTo("Backlog");
    }

    @Test
    void aPersonsRevertToAnEarlierStateIsLaid() {
        // Harm: a person moves an issue back at the tracker, and the board keeps the planner's
        // move because the state read was one it held before.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.asPerson(boards.issue, entry -> entry.column = "Idea");

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state the person set").isEqualTo("Idea");
    }

    @Test
    void aPersonsFieldRevertAtTheSameTimeIsLaidByTheNextRead() {
        // Harm: a person sets a board field back, which leaves the issue's time as it was, and the
        // board keeps the planner's move.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        boards.memory.asPersonKeepingTime(boards.issue, entry -> entry.column = "Idea");

        assertThat(issue(store.refreshItem(TrackerBoards.ISSUE_ID)).state())
                .as("the state after a read by id")
                .isEqualTo("Idea");
        assertThat(issue(store.refresh()).state())
                .as("the state after a whole read")
                .isEqualTo("Idea");
    }

    @Test
    void aRevertByTwoSavesIsLaidByAReadBegunAfterIt() {
        // Harm: the planner's own move back is hidden behind its first move.
        store.board();
        save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none()));
        save(move(TrackerBoards.ISSUE_ID, "Idea", Basis.none()));

        final Board refreshed = store.refreshItem(TrackerBoards.ISSUE_ID);

        assertThat(issue(refreshed).state()).as("the state moved back").isEqualTo("Idea");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Idea");
    }

    @Test
    void aWriteAfterALookSentWithTheVersionTheLookLaidIsTaken() {
        // Harm: a look lays another writer's change on the board, but a save's expectations keep
        // the issue as read before, so a write sent with the version the board shows is refused.
        store.board();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");

        final Board looked = store.poll();

        assertThat(issue(looked).title())
                .as("the title after the look")
                .isEqualTo("Renamed at the tracker");
        assertThat(
                        save(move(
                                        TrackerBoards.ISSUE_ID,
                                        "Backlog",
                                        Basis.none()
                                                .with(
                                                        TrackerBoards.ISSUE_ID,
                                                        issue(looked).version())))
                                .commands())
                .as("a write sent with the version the look laid")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aWriteAfterAWholeReadBegunBeforeASaveIsSentWithTheVersionTheBoardShows() {
        // Harm: a whole read begun before a save hands its older issue to a save's expectations
        // while the board shows the save, so the next write sent with the version shown is refused
        // as changed.
        store.board();
        final GroupWritten[] during = new GroupWritten[1];
        boards.afterWholeRead.set(
                () -> during[0] = save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none())));

        final Board reloaded = store.refresh();

        assertThat(during[0]).as("the save during the whole read").isNotNull();
        assertThat(issue(reloaded).state())
                .as("the state after the whole read")
                .isEqualTo("Backlog");
        assertThat(
                        save(move(
                                        TrackerBoards.ISSUE_ID,
                                        "Finished",
                                        Basis.none()
                                                .with(
                                                        TrackerBoards.ISSUE_ID,
                                                        issue(reloaded).version())))
                                .commands())
                .as("a write sent with the version the board shows")
                .singleElement()
                .isInstanceOf(CommandWritten.Done.class);
    }

    /** Moves the issue from its first state on and answers the board the step answered. */
    private Board firstStep() {
        return Objects.requireNonNull(
                save(move(TrackerBoards.ISSUE_ID, "Backlog", Basis.none())).board());
    }

    /** Moves the issue on, judged on the issue as a board shows it. */
    private CommandWritten nextStep(final Board judged) {
        return save(move(
                        TrackerBoards.ISSUE_ID,
                        "Finished",
                        Basis.none().with(TrackerBoards.ISSUE_ID, issue(judged).version())))
                .commands()
                .getFirst();
    }

    @Test
    void aStepAfterALookThatStillShowsTheIssueAsBeforeTheStepBeforeItIsWritten() {
        // Harm: a look the tracker answers late takes the board back behind a move's first step,
        // so its second step is refused as changed by someone else, though nobody changed it, and
        // the issue is left half way.
        store.board();
        final MemoryTracker.Entry before = now();
        boards.memory.asPerson(boards.story, entry -> entry.title = "Renamed at the tracker");
        final Board stepped = firstStep();
        before.changedAt = now().changedAt;
        boards.memory.lagNextRead(before, View.ChangedSince.class);
        assertThat(issue(store.poll()).state())
                .as("the state the look answered between the steps")
                .isEqualTo("Idea");

        CommandWritten second = nextStep(stepped);
        if (second instanceof CommandWritten.Conflict) {
            // A step refused as changed is judged once more, on the board as it stands.
            second = nextStep(store.board());
        }

        assertThat(second)
                .as("the second step, judged on the version the first one answered")
                .isInstanceOf(CommandWritten.Done.class);
        assertThat(now().column).as("the state at the tracker").isEqualTo("Finished");
        assertThat(issue(store.board()).state()).as("the state held").isEqualTo("Finished");
    }

    @Test
    void aStepAfterAPersonTookTheStepBeforeItBackIsRefused() {
        // Harm: the planner takes a person's move back for a late answer of the tracker, which
        // shows the same version, and writes its next step over that move.
        store.board();
        final Board stepped = firstStep();
        boards.memory.asPerson(boards.issue, entry -> entry.column = "Idea");
        assertThat(issue(store.poll()).state()).as("the state looked at").isEqualTo("Idea");

        assertThat(nextStep(stepped))
                .as("the step judged on the version before the person's move")
                .isInstanceOf(CommandWritten.Conflict.class);
        assertThat(now().column).as("the state the person set").isEqualTo("Idea");
    }

    @Test
    void aStepAfterAPersonEditedTheIssueIsRefusedUnsentAndTheEditIsShown() {
        // Harm: a write judged on the version of the planner's own earlier step is sent though the
        // board shows a person's edit made since, or the board hides that edit behind the step.
        store.board();
        final Board stepped = firstStep();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        store.poll();
        boards.counting.reset();

        assertThat(nextStep(stepped))
                .as("the step judged on the version before the person's edit")
                .isInstanceOf(CommandWritten.Conflict.class);
        assertThat(boards.counting.executes()).as("what was sent").isEmpty();
        assertThat(now().column).as("the state at the tracker").isEqualTo("Backlog");
        assertThat(issue(store.board()).title())
                .as("the title on the board")
                .isEqualTo("Renamed at the tracker");
    }

    /** The issue's node id on a board read, as the read order keys what it laid. */
    private static String nodeId(final Snapshot board) {
        return Objects.requireNonNull(board.items().get(TrackerBoards.ISSUE_ID)).issueId();
    }

    /** Whether a board holds an item of the issue with the node id given. */
    private static boolean holds(final Snapshot board, final String nodeId) {
        return board.raw().values().stream()
                .anyMatch(
                        item -> {
                            final BoardModel.BoardIssue its = item.issue();
                            return its != null && nodeId.equals(its.id());
                        });
    }

    @Test
    void anItemFoundGoneStaysGoneWhenAnOlderWholeAnswerThatStillShowsItEndsAfter() {
        // Harm: an issue taken off the board comes back from a whole answer that asked the tracker
        // before it was found gone, and the person or the plan works on an issue the project no
        // longer holds.
        final TrackerBoardReader reader = boards.reader();
        final ProjectConfig config = TrackerBoards.config();
        final Snapshot held = reader.read(config);
        final String gone = nodeId(held);
        final MemoryTracker.Entry onBoard = now();
        final ReadOrder order = new ReadOrder();
        final long wholeBegan = order.begin();
        boards.memory.asPerson(boards.issue, entry -> entry.onBoard = false);
        // A read by id, or a save's answer, begun after the whole read finds the issue gone.
        final long goneBegan = order.begin();
        final Snapshot laid =
                order.lay(
                        held,
                        new Reread(config, Map.of(), Set.of(gone), Map.of(), Map.of()),
                        goneBegan,
                        reader::apply);
        assertThat(holds(laid, gone)).as("the issue after the read found it gone").isFalse();
        // The whole answer, begun before, ends now and still shows the issue on the board.
        boards.memory.lagNextRead(onBoard, View.WholeBoard.class);
        final Snapshot whole = reader.read(config);
        assertThat(holds(whole, gone)).as("the issue in the older whole answer").isTrue();

        assertThat(order.takesWhole(wholeBegan)).as("the whole answer taken").isTrue();
        final Reread over = order.over(whole, wholeBegan);

        assertThat(over).as("what is laid over the whole answer").isNotNull();
        assertThat(holds(reader.apply(whole, Objects.requireNonNull(over)), gone))
                .as("the issue on the board held")
                .isFalse();
    }

    @Test
    void anOlderAnswerNeverPutsAParentBackAsItWasBeforeANewerOneToldIt() {
        // Harm: a story removed from the project is told archived again by an answer that asked
        // before, and an issue the planner must hold can be moved.
        final TrackerBoardReader reader = boards.reader();
        final ProjectConfig config = TrackerBoards.config();
        parentArchived(true);
        final Snapshot archived = reader.read(config);
        parentArchived(false);
        final Snapshot removed = reader.read(config);
        final Reread tellsArchived = Objects.requireNonNull(told(reader, config, removed, true));
        final Reread tellsRemoved = Objects.requireNonNull(told(reader, config, archived, false));

        final ReadOrder order = new ReadOrder();
        final long whole = order.begin();
        final long older = order.begin();
        final long newer = order.begin();
        final Snapshot now = order.lay(archived, tellsRemoved, newer, reader::apply);
        assertThat(parentWarning(now)).as("after the newer").isEqualTo("ParentOutsideProject");

        assertThat(parentWarning(order.lay(now, tellsArchived, older, reader::apply)))
                .as("after the older answer")
                .isEqualTo("ParentOutsideProject");
        final Reread over = order.over(archived, whole);
        assertThat(over).as("what is laid over a whole answer begun before").isNotNull();
        assertThat(parentWarning(reader.apply(archived, Objects.requireNonNull(over))))
                .as("over the older whole answer")
                .isEqualTo("ParentOutsideProject");
    }

    @Test
    void whatABoardHeldKnewOfAParentNeverReplacesWhatANewerReadTold() {
        // Harm: a save's answer, which tells nothing of the parent, puts back what the board held
        // as it began, and an issue the planner must hold can be moved.
        final TrackerBoardReader reader = boards.reader();
        final ProjectConfig config = TrackerBoards.config();
        parentArchived(true);
        final Snapshot archived = reader.read(config);
        final Reread answer =
                reader.answered(
                        archived,
                        List.copyOf(
                                boards.memory
                                        .read(new View.Issues(List.of(boards.issue), Set.of()))
                                        .issues()
                                        .values()));
        final Reread tellsRemoved = Objects.requireNonNull(told(reader, config, archived, false));

        final ReadOrder order = new ReadOrder();
        final long read = order.begin();
        final long save = order.begin();
        final Snapshot now = order.lay(archived, tellsRemoved, read, reader::apply);

        assertThat(parentWarning(order.lay(now, answer, save, reader::apply)))
                .as("after the save's answer")
                .isEqualTo("ParentOutsideProject");
    }

    /** Takes the story off the board, archived there or removed. */
    private void parentArchived(final boolean archived) {
        TrackerBoards.archive(boards.memory, boards.story);
        boards.memory.asPerson(boards.story, entry -> entry.archived = archived);
    }

    /** What a read of what lies off the board tells while the story is archived or removed. */
    private @org.jspecify.annotations.Nullable Reread told(
            final TrackerBoardReader reader,
            final ProjectConfig config,
            final Snapshot held,
            final boolean archived) {
        parentArchived(archived);
        return reader.fetchWaits(config, held);
    }

    private static String parentWarning(final Snapshot board) {
        return issue(board.board()).warnings().getFirst().kind();
    }

    @Test
    void anOlderWholeAnswerEndingAfterANewerOneIsNotTaken() {
        // Harm: two whole answers end in the other order, and the older one replaces the newer
        // board, laying back every item as it stood before the newer answer began.
        final ReadOrder order = new ReadOrder();
        final long older = order.begin();
        final long newer = order.begin();

        assertThat(order.takesWhole(newer)).as("the newer answer, ending first").isTrue();
        assertThat(order.takesWhole(older)).as("the older answer, ending after it").isFalse();
        assertThat(order.takesWhole(newer)).as("the newer answer, still the newest").isTrue();
    }

    @Test
    void aWholeAnswerThatShowsEachItemAsLaidIsTakenAsItCame() {
        // Harm: a whole answer that differs in nothing from what was laid is laid on again, so
        // every whole read after a read by id maps the board a second time for nothing.
        final TrackerBoardReader reader = boards.reader();
        final ProjectConfig config = TrackerBoards.config();
        final Snapshot held = reader.read(config);
        final ReadOrder order = new ReadOrder();
        final long wholeBegan = order.begin();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        final long readBegan = order.begin();
        final Snapshot laid =
                order.lay(
                        held,
                        reader.fetch(
                                config,
                                held,
                                new Touched.Ids(Set.of(nodeId(held)), Set.of(), Set.of(), Set.of()),
                                Map.of()),
                        readBegan,
                        reader::apply);
        assertThat(order.size()).as("items laid by the read by id").isPositive();

        assertThat(order.takesWhole(wholeBegan)).as("the whole answer taken").isTrue();
        assertThat(order.over(laid, wholeBegan))
                .as("what is laid over a whole answer that shows each item as laid")
                .isNull();
    }

    @Test
    void aRoundOfAWholeReadThatFallsBackToAWholeReadIsTakenOverAWholeAnswerBegunBefore() {
        // Harm: a reader that reads by id through a whole read answers a round of the whole read's
        // fold, but the fold counts the first list's begin as its own, so a whole answer begun
        // between the two keeps the board and the round's newer answer is thrown away.
        final TrackerBoardReader tracker = boards.reader();
        final AtomicReference<@Nullable Runnable> afterRead = new AtomicReference<>();
        // Reads by id through a whole read, as a reader without reads by id does.
        final BoardReader wholeOnly =
                new BoardReader() {
                    @Override
                    public Snapshot read(final ProjectConfig config) {
                        final Snapshot read = tracker.read(config);
                        final Runnable hook = afterRead.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                        return read;
                    }

                    @Override
                    public Snapshot apply(final Snapshot newest, final Reread delta) {
                        return tracker.apply(newest, delta);
                    }
                };
        final TrackerStore wholeStore =
                new TrackerStore(
                        TrackerBoards.config(),
                        TrackerBoards::config,
                        TrackerStore.Parts.reading(
                                wholeOnly, states -> states.isEmpty() ? null : states.get(0)),
                        origin -> "invented-token-0123456789",
                        Duration.ofSeconds(2));
        wholeStore.board();
        afterRead.set(
                () -> {
                    // Begun after the whole read and held before it ends; the whole read reads it
                    // again in a round, which comes back as a whole read too.
                    boards.memory.asPerson(boards.issue, entry -> entry.title = "Read by id");
                    wholeStore.refreshItem(TrackerBoards.ISSUE_ID);
                    boards.memory.asPerson(
                            boards.issue, entry -> entry.title = "Read in the round");
                });

        final Board reloaded = wholeStore.refresh();

        assertThat(issue(reloaded).title())
                .as("the title the round answered")
                .isEqualTo("Read in the round");
        assertThat(issue(wholeStore.board()).title())
                .as("the title held")
                .isEqualTo("Read in the round");
    }
}
