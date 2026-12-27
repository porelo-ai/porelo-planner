package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Warning;
import org.junit.jupiter.api.Test;

/**
 * The reader through the issues interface asks from the token of the board it is given and reads
 * the whole board in one read.
 */
class TrackerBoardReaderTest {

    private final TrackerBoards boards = new TrackerBoards();

    private final TrackerBoardReader reader = boards.reader();

    private final ProjectConfig config = TrackerBoards.config();

    private static String title(final Snapshot board) {
        return board.board().issue(TrackerBoards.ISSUE_ID).map(Issue::title).orElseThrow();
    }

    @Test
    void aColdStartReadsTheWholeBoardOnceAndTheSchemaFromTheCacheItFilled() {
        // Harm: a start on an adapter that holds no cache reads the whole board twice, the first
        // answer thrown away, minutes on a large project.
        final CountingTracker adapter = new CountingTracker(new ColdCache(boards.memory));
        final TrackerBoardReader started =
                new TrackerBoardReader(
                        new FilledCache(adapter),
                        TrackerBoards.BOARD,
                        states -> states.isEmpty() ? null : states.get(0));

        final Snapshot read = started.read(config);

        assertThat(read.board().issue(TrackerBoards.ISSUE_ID))
                .as("the issue on the board read")
                .isPresent();
        assertThat(adapter.reads(View.WholeBoard.class))
                .as("whole reads at a cold start")
                .hasSize(1);
        assertThat(adapter.reads(View.BoardSchema.class))
                .as("schema reads at a cold start, from the cache the whole read filled")
                .hasSize(1);
    }

    @Test
    void aLookAsksFromTheTokenOfTheBoardItIsGivenNotFromALaterReadTheStoreNeverHeld() {
        // Harm: a whole read whose board the store never held moves the token on, so the next
        // poll asks from a token whose changes the board held never got, and it stays stale.
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        reader.read(config);
        boards.counting.reset();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board the look answered").isNotNull();
        assertThat(title(looked))
                .as("the change on the board looked at")
                .isEqualTo("Renamed at the tracker");
        assertThat(boards.counting.reads(View.ChangedSince.class))
                .as("the look asks from the token of the board given")
                .singleElement()
                .extracting(since -> since.since().value())
                .isEqualTo(held.tokens().board());
    }

    @Test
    void aLookWhoseBoardTheStoreNeverHeldIsAnsweredAgainAtTheNextLook() {
        // Harm: a look's answer the store never held moves the token anyway, and the change it
        // named is never told again.
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        reader.probe().look(held);

        final Snapshot again = reader.probe().look(held);

        assertThat(again).as("the board the second look answered").isNotNull();
        assertThat(title(again))
                .as("the change the unheld look named, told again")
                .isEqualTo("Renamed at the tracker");
    }

    @Test
    void aQuietLookAnswersTheBoardGivenWithOneRead() {
        // Harm: a quiet poll reads more than the one question, or replaces the board held though
        // nothing changed.
        final Snapshot held = reader.read(config);
        boards.counting.reset();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board after a quiet look").isSameAs(held);
        assertThat(boards.counting.reads())
                .as("the reads of a quiet look")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
    }

    @Test
    void aWholeLookAnsweredToANewReaderUsesTheTrackersSchema() {
        // Harm: a new reader types a whole look's number fields as text and leaves the project
        // out of planning.
        boards.memory.fields(
                List.of(
                        new org.fuin.porelo.issues.api.model.Field(
                                new org.fuin.porelo.issues.api.model.FieldName("Rank"),
                                org.fuin.porelo.issues.api.model.Field.Kind.NUMBER,
                                List.of())));
        final Snapshot held = reader.read(config);
        final TrackerBoardReader started = boards.reader();
        boards.memory.asPerson(boards.issue, entry -> entry.title = "First change");
        boards.memory.forgetChangesBefore();

        final Snapshot looked = started.probe().look(held);

        assertThat(looked).as("the board the whole answer gave").isNotNull();
        assertThat(looked.board().faults())
                .as("the faults of the board the whole look gave, as of the read with the schema")
                .containsExactlyInAnyOrderElementsOf(held.board().faults());
    }

    @Test
    void aWholeAnswerOfALookIsTheBoardWithItsTokenWithoutAWholeRead() {
        // Harm: a token the tracker could not place leads to a second, whole read of the board,
        // or the whole answer is laid without its token and every poll after it answers whole.
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "First change");
        boards.memory.forgetChangesBefore();
        boards.counting.reset();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board the whole answer gave").isNotNull();
        assertThat(title(looked)).as("the issue as answered").isEqualTo("First change");
        assertThat(boards.counting.reads())
                .as("the reads of a look answered whole")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
        assertThat(reader.probe().look(looked))
                .as("the look after it, from the whole answer's token")
                .isSameAs(looked);
    }

    @Test
    void aWholeAnswerToALookReplacesTheBoardAtOnceAndIsNeverServedToALaterReload() {
        // Harm: a whole answer kept for a later read is served long after, and a reload hides
        // what a person changed since.
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "First change");
        boards.memory.forgetChangesBefore();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board the whole answer replaced the held one with").isNotNull();
        assertThat(title(looked)).as("the issue as answered").isEqualTo("First change");
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Second change");
        assertThat(title(reader.read(config)))
                .as("the issue after a later reload")
                .isEqualTo("Second change");
    }

    @Test
    void aLookWhoseAnswerNamesAnIssueTheBoardLacksReadsItByNameInOneRead() {
        // Harm: an answer naming an issue neither held nor answered leads to a whole read, or
        // the issue is left out of its story.
        final Snapshot held = reader.read(config);
        final IssueRef part = boards.memory.seed("A closed part off the board", null);
        boards.memory.asPerson(
                part,
                entry -> {
                    entry.open = false;
                    entry.parent = boards.story;
                });
        boards.memory.asPerson(
                boards.story,
                entry -> entry.children = new ArrayList<>(List.of(boards.issue, part)));
        boards.counting.reset();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board the look answered").isNotNull();
        assertThat(boards.counting.reads())
                .as("one change question and one read by name")
                .extracting(read -> (Object) read.getClass())
                .containsExactly(View.ChangedSince.class, View.Issues.class);
    }

    @Test
    void aWholeReadTakesTheOpenIssuesOffTheBoardFromTheWholeBoardAlone() {
        // Harm: every whole read asks the lists off the board apart, a read the whole picture
        // already answers.
        boards.memory.seed("Open off the board", null);

        final Snapshot read = reader.read(config);

        assertThat(read.unlisted())
                .as("the open issues off the board")
                .extracting(Snapshot.Unlisted::title)
                .containsExactly("Open off the board");
        assertThat(boards.counting.reads(View.Unlisted.class))
                .as("reads of the lists off the board")
                .isEmpty();
    }

    @Test
    void aLookLaysAnOpenIssueOffTheBoardAsOfferedAndDropsItOnceClosed() {
        // Harm: an issue opened or closed off the board is offered as it was until a reload.
        final Snapshot held = reader.read(config);
        final IssueRef opened = boards.memory.seed("Opened off the board", null);

        final Snapshot offered = reader.probe().look(held);

        assertThat(offered).as("the board after the issue was opened").isNotNull();
        assertThat(offered.unlisted())
                .as("the issues offered after it was opened")
                .extracting(Snapshot.Unlisted::nodeId)
                .containsExactly(opened.value());
        boards.memory.asPerson(opened, entry -> entry.open = false);
        final Snapshot closed = reader.probe().look(offered);
        assertThat(closed).as("the board after the issue was closed").isNotNull();
        assertThat(closed.unlisted()).as("the issues offered after it was closed").isEmpty();
    }

    @Test
    void aRateLimitsWaitIsCountedFromTheFailureAndOnlyALaterLimitMovesItLater() {
        // Harm: the wait is counted anew whenever it is asked for, a read answered between
        // lifts it, or a shorter limit after it lets the planner ask early.
        final java.util.concurrent.atomic.AtomicReference<Instant> now =
                new java.util.concurrent.atomic.AtomicReference<>(Instant.EPOCH);
        final TrackerBoardReader timed =
                new TrackerBoardReader(
                        boards.counting,
                        TrackerBoards.BOARD,
                        states -> states.isEmpty() ? null : states.get(0),
                        now::get);
        final Snapshot held = timed.read(config);
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(90), "The rate limit is spent."));
        try {
            timed.probe().look(held);
        } catch (final RuntimeException expected) {
            // The look fails as the tracker answered.
        }
        now.set(Instant.EPOCH.plusSeconds(30));
        timed.read(config);
        boards.memory.failNextRead(
                new Failure.RateLimited(Duration.ofSeconds(10), "The rate limit is spent."));
        try {
            timed.read(config);
        } catch (final RuntimeException expected) {
            // The reload fails as the tracker answered.
        }

        assertThat(timed.probe().pace().delay(Duration.ofSeconds(30)))
                .as("the wait 30 s after the first limit")
                .isEqualTo(Duration.ofSeconds(60));
        assertThat(timed.probe().pace().hold()).as("the hold inside the wait").isNotNull();
        now.set(Instant.EPOCH.plusSeconds(90));
        assertThat(timed.probe().pace().hold()).as("the hold once the wait passed").isNull();
        assertThat(timed.probe().pace().delay(Duration.ofSeconds(30)))
                .as("the wait once it passed")
                .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void aRereadOfTheItemsASaveTouchedReadsThemByNameNeverTheWholeBoard() {
        // Harm: a reread after a save reads the whole board, minutes on a large one, for the few
        // items the save touched.
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        boards.counting.reset();

        final Snapshot reread =
                reader.reread(
                        config,
                        held,
                        new Touched.Ids(
                                Set.of(boards.issue.value()), Set.of(), Set.of(), Set.of()));

        assertThat(boards.counting.reads(View.WholeBoard.class))
                .as("whole reads for a reread")
                .isEmpty();
        assertThat(title(reread))
                .as("the item as the tracker holds it")
                .isEqualTo("Renamed at the tracker");
    }

    @Test
    void anIssueOffTheBoardOfTheProjectsOwnerIsSeenByTheIdItsTrackerGives() {
        // Harm: a blocker closed long ago is on no board, so a save that names it finds nothing.
        final IssueRef done = boards.memory.seed("Done long ago", null);
        boards.memory.asPerson(
                done,
                entry -> {
                    entry.open = false;
                    entry.closeReason = org.fuin.porelo.issues.api.model.CloseReason.COMPLETED;
                });
        boards.memory.asPerson(boards.issue, entry -> entry.blockedBy.add(done));
        final Snapshot held = reader.read(config);
        // Taken in as the store does once it holds the board the whole read gives.
        reader.takeIn();
        final Seen seen = reader.seen(held);

        assertThat(seen.find(done.value())).as("the issue off the board, by its id").isNotNull();
        assertThat(seen.idOf(done)).as("the id its reference answers").isEqualTo(done.value());
    }

    @Test
    void anIssueOfAnotherOwnerHasNoPlannersId() {
        // Harm: an issue of another owner named as if it were one of the project's repositories.
        final IssueRef done = boards.memory.seed("Elsewhere", null);
        final org.fuin.porelo.issues.api.model.Issue own =
                boards.memory.read(new View.Issues(done)).issue(done).orElseThrow();

        assertThat(TrackerBoardReader.plannerId(config, own))
                .as("an issue of the project's owner")
                .isEqualTo(
                        "example-project#"
                                + done.value().substring(done.value().lastIndexOf('#') + 1));
        assertThat(
                        TrackerBoardReader.plannerId(
                                config,
                                scoped(
                                        own,
                                        new org.fuin.porelo.issues.api.model.ScopeRef(
                                                TrackerBoards.FORGE
                                                        + "/other-org/example-project"))))
                .as("an issue of another owner")
                .isNull();
    }

    /** The issue as it would stand in another scope. */
    private static org.fuin.porelo.issues.api.model.Issue scoped(
            final org.fuin.porelo.issues.api.model.Issue issue,
            final org.fuin.porelo.issues.api.model.ScopeRef scope) {
        return new org.fuin.porelo.issues.api.model.Issue(
                issue.ref(),
                issue.sortKey(),
                issue.shortName(),
                issue.mention(),
                issue.url(),
                scope,
                issue.version(),
                issue.updated(),
                issue.created(),
                issue.author(),
                issue.title(),
                issue.body(),
                issue.type(),
                issue.open(),
                issue.closed(),
                issue.closeReason(),
                issue.assignees(),
                issue.labels(),
                issue.parent(),
                issue.children(),
                issue.blockedBy(),
                issue.onBoard(),
                issue.archived(),
                issue.column(),
                issue.movesTo(),
                issue.fields(),
                issue.fieldsSet());
    }

    /** The issue's warnings on a board. */
    private static List<Warning> warnings(final Snapshot board) {
        return board.board().issue(TrackerBoards.ISSUE_ID).orElseThrow().warnings();
    }

    private static final List<Warning> ARCHIVED =
            List.of(Warning.parentArchived(TrackerBoards.STORY_ID));

    private static final List<Warning> OUTSIDE = List.of(Warning.parentOutsideProject());

    /** Takes the story's item off the board or archives it there, the story open or closed. */
    private void parentIs(final boolean archived, final boolean open) {
        TrackerBoards.archive(boards.memory, boards.story);
        boards.memory.asPerson(
                boards.story,
                entry -> {
                    entry.archived = archived;
                    entry.open = open;
                });
    }

    @Test
    void aWholeReadTellsAnArchivedParentFromOneOutsideTheProject() {
        // Harm: an issue under an archived story is told to stand outside the project, and every
        // change of it is held, so nobody can close it.
        for (final boolean open : List.of(false, true)) {
            parentIs(true, open);
            assertThat(warnings(reader.read(config)))
                    .as("the parent archived, open: " + open)
                    .isEqualTo(ARCHIVED);
            parentIs(false, open);
            assertThat(warnings(reader.read(config)))
                    .as("the parent removed, open: " + open)
                    .isEqualTo(OUTSIDE);
        }
    }

    @Test
    void aLookThatTakesTheParentOffTheBoardTellsWhetherItIsArchived() {
        // Harm: a story archived while the planner runs holds its open issue until a reload.
        final Snapshot held = reader.read(config);
        assertThat(warnings(held)).as("the parent on the board").isEmpty();
        parentIs(true, false);

        final Snapshot archived = reader.probe().look(held);

        assertThat(archived).as("the board after the story was archived").isNotNull();
        assertThat(warnings(archived)).as("the parent archived").isEqualTo(ARCHIVED);
        boards.memory.asPerson(
                boards.story,
                entry -> {
                    entry.archived = false;
                    entry.onBoard = true;
                    entry.column = "Backlog";
                });
        final Snapshot back = reader.probe().look(archived);
        assertThat(back).as("the board after the story came back").isNotNull();
        assertThat(warnings(back)).as("the parent on the board again").isEmpty();
    }

    @Test
    void aParentOffTheBoardThatIsArchivedOrRemovedChangesItsIssueWhichStaysAsItWas() {
        // Harm: the board goes on telling the parent's old place, since only the parent changed,
        // and holds an issue that may be moved, or lets one move it must hold.
        final java.util.Map<String, java.util.function.UnaryOperator<Snapshot>> ways =
                java.util.Map.of(
                        "a look",
                        held -> java.util.Objects.requireNonNull(reader.probe().look(held)),
                        "a read of the issue by name",
                        held ->
                                reader.reread(
                                        config,
                                        held,
                                        new Touched.Ids(
                                                Set.of(boards.issue.value()),
                                                Set.of(),
                                                Set.of(),
                                                Set.of())),
                        "a read of what lies off the board",
                        held -> reader.rewait(config, held));
        ways.forEach(
                (way, read) -> {
                    for (final boolean archived : List.of(true, false)) {
                        parentIs(!archived, false);
                        final Snapshot held = reader.read(config);
                        parentIs(archived, false);

                        final Snapshot now = read.apply(held);

                        assertThat(warnings(now))
                                .as(way + ", the parent now archived: " + archived)
                                .isEqualTo(archived ? ARCHIVED : OUTSIDE);
                        assertThat(now.board().revision())
                                .as("the revision after " + way + ", now archived: " + archived)
                                .isNotEqualTo(held.board().revision())
                                .isEqualTo(reader.read(config).board().revision());
                    }
                });
    }

    @Test
    void anArchivedParentNoLongerAnsweredIsOutsideTheProjectAfterAReadOfItsIssue() {
        // Harm: a story deleted after it was archived goes on being told archived, and its issue
        // is moved though the planner no longer knows what it stands under.
        parentIs(true, false);
        final Snapshot held = reader.read(config);
        assertThat(warnings(held)).as("the parent archived").isEqualTo(ARCHIVED);
        boards.memory.asPersonRemoves(boards.story);
        boards.counting.reset();

        final Snapshot now =
                reader.reread(
                        config,
                        held,
                        new Touched.Ids(
                                Set.of(boards.issue.value()), Set.of(), Set.of(), Set.of()));

        assertThat(warnings(now)).as("the parent left out of the answer").isEqualTo(OUTSIDE);
        assertThat(boards.counting.reads()).as("the reads by name").hasSize(1);
    }

    @Test
    void anUnchangedParentOffTheBoardIsAskedForByNoLookThatDoesNotNameIt() {
        // Harm: every change of the board costs one more read for each story archived long ago.
        parentIs(true, false);
        final Snapshot held = reader.read(config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Renamed at the tracker");
        boards.counting.reset();

        final Snapshot looked = reader.probe().look(held);

        assertThat(looked).as("the board the look answered").isNotNull();
        assertThat(title(looked)).as("the change").isEqualTo("Renamed at the tracker");
        assertThat(warnings(looked)).as("the parent as it was").isEqualTo(ARCHIVED);
        assertThat(boards.counting.reads())
                .as("the reads of the look")
                .singleElement()
                .isInstanceOf(View.ChangedSince.class);
    }
}
