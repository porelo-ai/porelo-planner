package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The reader through the issues interface asks from the token of the board it is given, reads the
 * whole picture in one read, and writes a picture with no token and no versions.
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
    void aLookAnsweredWholeAfterAStartFromTheCopyTypesTheFieldsAsTheTrackersSchemaDoes() {
        // Harm: a planner started from its copy, whose first look the tracker answers whole,
        // types every field without options as text, so the project's number fields are named
        // of the wrong kind and the project is left out of planning.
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
    void theBoardsPictureCarriesTheTokenAndTheVersionsOfItsBoard() {
        // Harm: a picture without the adapter's token makes every start read the whole tracker,
        // and one without the tracker's versions shows versions every save is refused by.
        final Snapshot held = reader.read(config);

        final BoardCopy picture = reader.toCopy(held, ChangeCursor.NONE, List.of());

        assertThat(picture).as("the picture").isNotNull();
        assertThat(picture.boardToken())
                .as("the token in the picture")
                .isNotNull()
                .isEqualTo(held.tokens().board());
        assertThat(picture.items())
                .as("the items of the picture")
                .isNotEmpty()
                .extracting(TrackedItem::version)
                .containsExactlyElementsOf(
                        held.raw().values().stream().map(BoardModel.ProjectItem::version).toList())
                .doesNotContainNull();
    }

    @Test
    void aPictureWrittenWithAFieldOfTheWrongKindShowsNoKindFaultAfterAStartAndALookOfChanges() {
        // Harm: a copy written while a field was judged of the wrong kind leaves the project out
        // of planning after every start, since a look of changes keeps the copy's faults.
        boards.memory.fields(List.of(rank(org.fuin.porelo.issues.api.model.Field.Kind.TEXT)));
        final Snapshot wrong = reader.read(config);
        assertThat(wrong.board().faults())
                .as("the fault the read with the field as text gives")
                .contains("The project's field Rank is not of the kind used");
        final BoardCopy picture = reader.toCopy(wrong, ChangeCursor.NONE, List.of());
        boards.memory.fields(List.of(rank(org.fuin.porelo.issues.api.model.Field.Kind.NUMBER)));
        final TrackerBoardReader started = boards.reader();

        final Snapshot shown = started.fromCopy(picture, config);
        boards.memory.asPerson(boards.issue, entry -> entry.title = "Changed after the start");
        final Snapshot looked = started.probe().look(shown);

        assertThat(shown.board().faults())
                .as("the faults the start from the copy shows")
                .doesNotContain("The project's field Rank is not of the kind used");
        assertThat(title(looked))
                .as("the change the look laid")
                .isEqualTo("Changed after the start");
        assertThat(looked.board().faults())
                .as("the faults after the look of changes")
                .doesNotContain("The project's field Rank is not of the kind used");
    }

    private static org.fuin.porelo.issues.api.model.Field rank(
            final org.fuin.porelo.issues.api.model.Field.Kind kind) {
        return new org.fuin.porelo.issues.api.model.Field(
                new org.fuin.porelo.issues.api.model.FieldName("Rank"), kind, List.of());
    }

    @Test
    void aPictureShowsItsItemsWithItsTokenToAskFrom() {
        // Harm: a start asks the whole board, which the adapter answers by reading the whole
        // tracker again, rather than what changed since the board shown.
        final BoardCopy picture = reader.toCopy(reader.read(config), ChangeCursor.NONE, List.of());

        final Snapshot shown = boards.reader().fromCopy(picture, config);

        assertThat(shown).as("the board the picture shows").isNotNull();
        assertThat(title(shown)).as("the issue shown").isEqualTo("The issue");
        assertThat(shown.tokens().board())
                .as("the token after a start")
                .isEqualTo(picture.boardToken());
        assertThat(versions(shown))
                .as("the versions shown after a start")
                .isEqualTo(versions(reader.read(config)));
    }

    @Test
    void aPictureWithoutATokenShowsItsItemsWithoutTheTrackersVersions() {
        // Harm: versions nothing can tell changed since are handed to the store, which then
        // judges a save by them.
        final Snapshot held = reader.read(config).withTokens(Snapshot.Tokens.NONE);
        final BoardCopy tokenless =
                BoardCopyMapping.toCopy(
                        held, ChangeCursor.NONE, List.of(), Map.of(), Instant.EPOCH);

        final Snapshot shown = boards.reader().fromCopy(tokenless, config);

        assertThat(shown).as("the board a picture without a token shows").isNotNull();
        assertThat(shown.raw().values())
                .as("the items shown")
                .isNotEmpty()
                .extracting(BoardModel.ProjectItem::version)
                .containsOnlyNulls();
    }

    @Test
    void aPictureWithItsTokenButWithoutVersionsShowsNoTokenToAskFrom() {
        // Harm: after an upgrade every save of an item unchanged since is refused as changed, since
        // the picture an older build wrote shows versions the tracker never gave.
        final BoardCopy picture = reader.toCopy(reader.read(config), ChangeCursor.NONE, List.of());
        final BoardCopy older =
                new BoardCopy(
                        picture.project(),
                        picture.shape(),
                        picture.repositories(),
                        picture.takenAt(),
                        picture.board(),
                        picture.items().stream().map(TrackerBoardReaderTest::unversioned).toList(),
                        picture.cursor(),
                        picture.held(),
                        picture.waits(),
                        picture.unlisted(),
                        picture.boardToken(),
                        picture.lists());

        final Snapshot shown = boards.reader().fromCopy(older, config);

        assertThat(shown).as("the board the older picture shows").isNotNull();
        assertThat(shown.tokens().board()).as("the token to ask from").isNull();
        assertThat(shown.raw().values())
                .extracting(BoardModel.ProjectItem::version)
                .containsOnlyNulls();
    }

    /** The item as a build before the versions were kept wrote it. */
    private static TrackedItem unversioned(final TrackedItem item) {
        return new TrackedItem(
                item.id(),
                item.archived(),
                item.issue(),
                item.values(),
                item.updatedAt(),
                item.partial(),
                item.valueCount(),
                null);
    }

    /** The tracker's version of each item a board holds, by the item's id. */
    private static Map<String, @Nullable String> versions(final Snapshot board) {
        final Map<String, @Nullable String> versions = new java.util.LinkedHashMap<>();
        board.raw().forEach((id, item) -> versions.put(id, item.version()));
        return versions;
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
    void anIssueOffTheBoardOfTheProjectsOwnerIsSeenByThePlannersId() {
        // Harm: an issue held off the board named by the tracker's reference, owner and all, so a
        // user of the issues seen takes that reference for the planner's id of an issue.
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
        reader.takeIn(java.util.Map.of());
        final String id =
                "example-project#" + done.value().substring(done.value().lastIndexOf('#') + 1);

        final Seen seen = reader.seen(held);

        assertThat(seen.find(id)).as("the issue off the board, by the planner's id").isNotNull();
        assertThat(seen.idOf(done)).as("the id its reference answers").isEqualTo(id);
        assertThat(seen.ids()).as("the ids seen").doesNotContain(done.value());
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
                issue.number(),
                issue.url(),
                scope,
                issue.version(),
                issue.updated(),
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
}
