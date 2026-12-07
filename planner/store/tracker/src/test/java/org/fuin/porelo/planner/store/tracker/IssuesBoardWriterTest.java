package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.junit.jupiter.api.Test;

class IssuesBoardWriterTest {

    private static final String TOKEN = "tracker_token_writer_test_0123456789";

    private static final String API = "https://github.com";

    private static final String BOARD = "https://github.com/orgs/example-org/projects/7";

    private static final String OWN = "example-project";

    private static final String LIB = "example-lib";

    private static final Revision SHOWN = new Revision("shown");

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Analysis", "Backlog", "Finished", "Rejected"),
                    List.of(
                            new Workflow.Phase(
                                    "All",
                                    List.of(
                                            "Idea",
                                            "Analysis",
                                            "Backlog",
                                            "Finished",
                                            "Rejected"))),
                    List.of("Finished", "Rejected"));

    private static final ProjectConfig CONFIG = config();

    private final FakeIssues fake = new FakeIssues();

    private final Touched touched = new Touched();

    private final IssuesBoardWriter writer = over(fake);

    IssuesBoardWriterTest() {
        final FakeIssues.BoardBuilder board = fake.board(BOARD);
        board.field(
                FieldNames.STATUS,
                BoardField.Kind.SELECT,
                WORKFLOW.states().toArray(String[]::new));
        board.field(FieldNames.WORKER, BoardField.Kind.SELECT, "Agent", "Manual");
        board.field(
                FieldNames.SIZE, BoardField.Kind.SELECT, IssueMapping.SIZES.toArray(String[]::new));
        board.field(FieldNames.PRIORITY, BoardField.Kind.SELECT, "Urgent", "High", "Medium", "Low");
        for (final String number :
                List.of(
                        FieldNames.RANK,
                        FieldNames.ESTIMATE,
                        FieldNames.MINUTES,
                        FieldNames.VM_MINUTES,
                        FieldNames.TOKENS,
                        FieldNames.STAGES)) {
            board.field(number, BoardField.Kind.NUMBER);
        }
    }

    private static ProjectConfig config() {
        final Map<String, String> fieldIds = new LinkedHashMap<>();
        for (final String field : FieldNames.ALL.keySet()) {
            fieldIds.put(field, field);
        }
        final Map<String, Map<String, String>> optionIds = new LinkedHashMap<>();
        optionIds.put(FieldNames.STATUS, same(WORKFLOW.states()));
        optionIds.put(FieldNames.WORKER, same(List.of("Agent", "Manual")));
        optionIds.put(FieldNames.SIZE, same(IssueMapping.SIZES));
        optionIds.put(FieldNames.PRIORITY, same(List.of("Urgent", "High", "Medium", "Low")));
        return new ProjectConfig(
                URI.create("https://github.com"),
                new ProjectRef("example-org", 7),
                "c0ffee0",
                WORKFLOW,
                new Work(Map.of(), List.of()),
                ProjectRepository.named(List.of(OWN, LIB)),
                fieldIds,
                optionIds,
                BOARD);
    }

    private static Map<String, String> same(final List<String> names) {
        final Map<String, String> map = new LinkedHashMap<>();
        names.forEach(name -> map.put(name, name));
        return map;
    }

    private static String scope(final String repository) {
        return "https://github.com/example-org/" + repository;
    }

    /** An issue on the board in a state, its Status set. */
    private String issue(final String repository, final int number, final String status) {
        return fake.board(BOARD)
                .issue(scope(repository) + "#" + number)
                .title("Issue " + number)
                .body("What must be true.")
                .field(FieldNames.STATUS, status)
                .reference();
    }

    /** A story on the board in the own repository. */
    private String story(final int number) {
        return fake.board(BOARD)
                .issue(scope(OWN) + "#" + number)
                .title("Story " + number)
                .body("A story.")
                .type(IssueMapping.STORY_TYPE)
                .field(FieldNames.PRIORITY, "High")
                .reference();
    }

    /** The board's id of an issue the fake holds. */
    private static String id(final TrackerIssue issue) {
        final String scope = issue.scope();
        return scope.substring(scope.lastIndexOf('/') + 1) + "#" + issue.number();
    }

    private String id(final String reference) {
        return id(fake.current(reference));
    }

    /** An item as the issues reader keeps it: its item id and issue id are its reference. */
    private static ItemView view(final TrackerIssue issue) {
        // As the issues reader keeps an item: the board's fields and the issue's own Priority
        // alone, a number in its board form.
        final Map<String, String> fields = new LinkedHashMap<>();
        issue.fields()
                .forEach(
                        (name, value) -> {
                            if (!FieldNames.TITLE.equals(name)
                                    && (CONFIG.fieldIds().containsKey(name)
                                            || FieldNames.PRIORITY.equals(name))) {
                                fields.put(name, asRead(value));
                            }
                        });
        final String scope = issue.scope();
        return new ItemView(
                issue.reference(),
                issue.reference(),
                scope.substring(scope.lastIndexOf('/') + 1),
                Math.toIntExact(java.util.Objects.requireNonNull(issue.number())),
                issue.title(),
                issue.body(),
                "open".equals(issue.state()),
                "open".equals(issue.state())
                        ? null
                        : "not planned".equals(issue.state()) ? "not_planned" : "completed",
                fields,
                issue.labels(),
                issue.parent(),
                issue.children(),
                issue.blockedBy(),
                URI.create(issue.url()),
                Instant.EPOCH,
                false,
                List.of(),
                0,
                issue.type(),
                null,
                issue.children().size(),
                issue.blockedBy().size(),
                false,
                0,
                0);
    }

    /** A value as the board's read gives it: a whole number without a fraction. */
    private static String asRead(final String value) {
        try {
            final double number = Double.parseDouble(value.strip());
            return number == Math.rint(number) ? Long.toString((long) number) : value;
        } catch (final NumberFormatException text) {
            return value;
        }
    }

    /** The board as the store holds it, read from the fake's issues now. */
    private Snapshot snapshot(final String... references) {
        return snapshot(List.of(), references);
    }

    private Snapshot snapshot(final List<Snapshot.Unlisted> unlisted, final String... references) {
        final Map<String, ItemView> items = new LinkedHashMap<>();
        final Map<String, String> idOf = new LinkedHashMap<>();
        for (final String reference : references) {
            final TrackerIssue issue = fake.current(reference);
            items.put(id(issue), view(issue));
            idOf.put(reference, id(issue));
        }
        final List<Story> stories = new ArrayList<>();
        final List<Issue> issues = new ArrayList<>();
        items.forEach(
                (id, item) -> {
                    if (IssueMapping.isStory(item)) {
                        stories.add(
                                new Story(
                                        id,
                                        item.title(),
                                        "Idea",
                                        "High",
                                        null,
                                        item.subIssueIds().stream()
                                                .filter(idOf::containsKey)
                                                .map(idOf::get)
                                                .toList(),
                                        "",
                                        item.link()));
                    } else {
                        issues.add(
                                new Issue(
                                        id,
                                        item.repository(),
                                        item.title(),
                                        item.fields()
                                                .getOrDefault(
                                                        FieldNames.STATUS,
                                                        WORKFLOW.states().get(0)),
                                        null,
                                        item.blockedByIds().stream()
                                                .filter(idOf::containsKey)
                                                .map(idOf::get)
                                                .toList(),
                                        item.parentIssueId() == null
                                                ? null
                                                : idOf.get(item.parentIssueId()),
                                        item.link(),
                                        item.body()));
                    }
                });
        final List<org.fuin.porelo.planner.store.UnlistedIssue> offered = new ArrayList<>();
        for (final Snapshot.Unlisted each : unlisted) {
            offered.add(
                    new org.fuin.porelo.planner.store.UnlistedIssue(
                            each.repository() + "#" + each.number(),
                            each.repository(),
                            each.title(),
                            org.fuin.porelo.planner.store.UnlistedIssue.Kind.ISSUE,
                            URI.create("https://github.com/example-org/" + each.repository()),
                            null,
                            null));
        }
        return new Snapshot(
                new Board(
                        SHOWN,
                        WORKFLOW,
                        stories,
                        issues,
                        new Work(Map.of(), List.of()),
                        CONFIG.repositories(),
                        List.of(),
                        null,
                        offered),
                items,
                CONFIG,
                Map.of(),
                List.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                unlisted);
    }

    private static Writes moves(final Map<String, String> issues) {
        return new Writes(issues, Map.of());
    }

    @Test
    void aStatusMoveIsOneBoardWriteKeepAfterTheItemWasRead() {
        // Harm: a Status sent in an Edit is refused by the tracker, which sets a board's field
        // only through a board write, so no move would ever stand.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final String read = fake.current(one).version();

        writer.save(held, SHOWN, moves(Map.of(id(one), "Backlog")));

        assertThat(fake.current(one).fields().get(FieldNames.STATUS))
                .as("the move stands on the tracker")
                .isEqualTo("Backlog");
        assertThat(fake.log().stream().map(FakeIssues.Call::fn).toList())
                .as("the item's board values and the item read, then one board write; no edit")
                .containsExactly(
                        FakeIssues.Fn.BOARD_ISSUES, FakeIssues.Fn.ISSUE, FakeIssues.Fn.BOARD_WRITE);
        assertThat(fake.log().stream().filter(c -> c.fn() == FakeIssues.Fn.ISSUE).count())
                .as("the item is read once before the write")
                .isEqualTo(1);
        assertThat(fake.current(one).version())
                .as("the write was made, so the version moved on from the one read")
                .isNotEqualTo(read);
        assertThat(fake.tokens()).as("the token is lent with every call").containsOnly(TOKEN);
    }

    @Test
    void aMoveIntoALaterClosedStateClosesAsNotPlannedInTheSameEdit() {
        // Harm: a rejected issue would count as done, or stand open under a closed Status.
        final String one = issue(OWN, 1, "Backlog");

        writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Rejected")));

        final TrackerIssue now = fake.current(one);
        assertThat(now.state()).as("closed as not planned").isEqualTo("not planned");
        assertThat(now.fields().get(FieldNames.STATUS)).as("Status").isEqualTo("Rejected");
        assertThat(fake.log().stream().map(FakeIssues.Call::fn).toList())
                .as("the close in one edit, then the Status in one board write")
                .containsExactly(
                        FakeIssues.Fn.BOARD_ISSUES,
                        FakeIssues.Fn.ISSUE,
                        FakeIssues.Fn.EDIT,
                        FakeIssues.Fn.BOARD_WRITE);
    }

    @Test
    void aSaveReadsTheBoardValuesOfExactlyItsItemsAndNeverPagesTheBoard() {
        // Harm: a save of one item on a board of thousands reads every page of it under the save's
        // lock, and the next step of a call is judged on a read older than the call allows.
        final List<String> moved = new ArrayList<>();
        final Map<String, String> moves = new LinkedHashMap<>();
        for (int number = 1; number <= 4; number++) {
            final String each = issue(OWN, number, "Idea");
            moved.add(each);
            moves.put(id(each), "Backlog");
        }
        issue(OWN, 5, "Idea");
        final Snapshot held = snapshot(moved.toArray(String[]::new));
        // Cut at two, so a fifth issue asked would take a third read.
        fake.boardIssuesAnswered(2);

        writer.save(held, SHOWN, moves(moves));

        assertThat(fake.calls(FakeIssues.Fn.BOARD)).as("no page of the board").isZero();
        assertThat(fake.log().stream().filter(c -> c.fn() == FakeIssues.Fn.BOARD_ISSUES).count())
                .as("the four items in one read, and one more for the rest of the cut answer")
                .isEqualTo(2);
        assertThat(moved)
                .as("every move stands")
                .allSatisfy(
                        each ->
                                assertThat(fake.current(each).fields().get(FieldNames.STATUS))
                                        .isEqualTo("Backlog"));
    }

    @Test
    void aMoveOfAnItemTheTrackerNoLongerHoldsIsRefusedAndWritesNothing() {
        // Harm: an issue a person deleted is written to as if it still stood on the board.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        final IssuesBoardWriter gone = over(new Unknowing(fake));

        assertThatThrownBy(() -> gone.save(held, SHOWN, moves(Map.of(id(one), "Backlog"))))
                .as("a revision's write is refused as stale")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThatThrownBy(() -> gone.save(held, seen, moves(Map.of(id(one), "Backlog"))))
                .as("a write on the version seen is refused as changed")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    /** The fake, whose reads of board issues answer that the tracker holds none of them. */
    private static final class Unknowing implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;

        Unknowing(final FakeIssues fake) {
            this.fake = fake;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            final List<@org.jspecify.annotations.Nullable TrackerIssue> none = new ArrayList<>();
            references.forEach(each -> none.add(null));
            return none;
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            return fake.boardWrite(access, scope, changes);
        }
    }

    @Test
    void aMoveIntoTheFirstClosedStateClosesAsCompleted() {
        // Harm: a finished issue would be told as rejected.
        final String one = issue(OWN, 1, "Backlog");

        writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Finished")));

        assertThat(fake.current(one).state()).as("closed as done").isEqualTo("completed");
    }

    @Test
    void aMoveOfAnItemAPersonChangedSinceTheBoardWasReadIsRefusedAndWritesNothing() {
        // Harm: a save written over a board the person never saw loses the person's change.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final TrackerIssue before = fake.current(one);
        fake.edit(
                new ForgeAccess(API, TOKEN),
                one,
                new org.fuin.porelo.issues.api.IssueChanges(
                        "Retitled by a person",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null),
                before.version());
        final int edits = fake.calls(FakeIssues.Fn.EDIT);

        assertThatThrownBy(() -> writer.save(held, SHOWN, moves(Map.of(id(one), "Backlog"))))
                .as("refused before writing, naming the item")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("nothing written").isEqualTo(edits);
    }

    @Test
    void aMoveOfAnItemTakenOffTheBoardSinceItWasReadIsRefusedAndWritesNothing() {
        // Harm: an issue a person took off the board is closed and written to as if still on it.
        final String one =
                fake.board(BOARD)
                        .issue(scope(OWN) + "#1")
                        .title("Issue 1")
                        .body("What must be true.")
                        .reference();
        final Snapshot held = snapshot(one);
        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        fake.board(BOARD).remove(one);

        assertThatThrownBy(() -> writer.save(held, SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("a revision's write is refused as stale")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThatThrownBy(() -> writer.save(held, seen, moves(Map.of(id(one), "Rejected"))))
                .as("a write on the version seen is refused as changed")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
        assertThat(fake.current(one).state()).as("the issue stays open").isEqualTo("open");
    }

    @Test
    void aMoveOfAnItemArchivedSinceItWasReadIsRefusedAndWritesNothing() {
        // Harm: an item a person archived is closed and moved as if it were still on the board.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        fake.board(BOARD).issue(one).archived(true);

        assertThatThrownBy(() -> writer.save(held, SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("a revision's write is refused as stale")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThatThrownBy(() -> writer.save(held, seen, moves(Map.of(id(one), "Rejected"))))
                .as("a write on the version seen is refused as changed")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    /**
     * Sizes issue 1 in a save judged by a call's young read of it: the call read the issue, then
     * the change is made at the tracker, then the save writes the size. A story, issue 10, and an
     * issue of the other repository, 2, stand on the board for a change to name.
     *
     * @param change what is changed at the tracker after the call's read
     * @param own the parts the call wrote of the issue itself before the save
     * @return the issue's reference
     */
    private String sizedOnTheCallsRead(final Runnable change, final String... own) {
        final String one = issue(OWN, 1, "Idea");
        story(10);
        issue(LIB, 2, "Idea");
        final Snapshot held = snapshot(one);
        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        change.run();
        writer.setFields(
                held,
                seen,
                id(one),
                new Fields(java.util.Set.of(Fields.Field.SIZE), "M", null, null, null),
                new BoardWriter.ReadBefore(
                        held,
                        java.util.Set.of(one),
                        own.length == 0 ? Map.of() : Map.of(one, java.util.Set.of(own))));
        return one;
    }

    private void refusedOnTheCallsRead(final Runnable change) {
        final int writes = fake.writeCalls();
        assertThatThrownBy(() -> sizedOnTheCallsRead(change))
                .as("refused as changed since the call's read")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(fake.writeCalls()).as("nothing written over the change").isEqualTo(writes);
        assertThat(fake.current(scope(OWN) + "#1").fields())
                .as("no size written")
                .doesNotContainKey(FieldNames.SIZE);
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonSetTheWorkerSince() {
        // Harm: a field a person changed within the call's read is written over unseen.
        refusedOnTheCallsRead(
                () -> fake.board(BOARD).issue(scope(OWN) + "#1").field(FieldNames.WORKER, "Agent"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonAddedALabelSince() {
        // Harm: an issue a person labeled within the call's read is written on unseen.
        refusedOnTheCallsRead(() -> fake.board(BOARD).issue(scope(OWN) + "#1").labels("bug"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonHungTheIssueUnderAStorySince() {
        // Harm: an issue a person moved under a story within the call's read is written unseen.
        refusedOnTheCallsRead(
                () -> fake.board(BOARD).issue(scope(OWN) + "#1").parent(scope(OWN) + "#10"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonAddedABlockerSince() {
        // Harm: an issue a person blocked within the call's read is written on unseen.
        refusedOnTheCallsRead(
                () -> fake.board(BOARD).issue(scope(OWN) + "#1").blockedBy(scope(LIB) + "#2"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonTookTheIssueOffTheBoardSince() {
        // Harm: an issue a person took off the board is written as if still on it.
        refusedOnTheCallsRead(() -> fake.board(BOARD).remove(scope(OWN) + "#1"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonArchivedTheIssueSince() {
        // Harm: an issue a person archived is written as if still on the board.
        refusedOnTheCallsRead(() -> fake.board(BOARD).issue(scope(OWN) + "#1").archived(true));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonClosedTheIssueSince() {
        // Harm: an issue a person closed within the call's read is written on as if still open.
        refusedOnTheCallsRead(() -> fake.board(BOARD).issue(scope(OWN) + "#1").state("completed"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenAPersonChangedTheIssueTypeSince() {
        // Harm: an issue a person retyped within the call's read is written on unseen.
        refusedOnTheCallsRead(() -> fake.board(BOARD).issue(scope(OWN) + "#1").type("Bug"));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsRefusedWhenTheIssueIsNoLongerOneOfTheProject() {
        // Harm: an issue the tracker no longer holds for the project is written as if it still
        // were.
        refusedOnTheCallsRead(
                () ->
                        fake.failNext(
                                FakeIssues.Fn.ISSUE,
                                new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_ISSUE)));
    }

    @Test
    void aSaveOnTheCallsYoungReadIsWrittenWhenOnlyWhatTheCallWroteItselfDiffers() {
        // Harm: a call's own earlier writes of an issue refuse its later saves of it as changed.
        final String one =
                sizedOnTheCallsRead(
                        () ->
                                fake.board(BOARD)
                                        .issue(scope(OWN) + "#1")
                                        .title("Renamed by the call")
                                        .field(FieldNames.ESTIMATE, "90"),
                        CallReads.TITLE,
                        CallReads.FIELD + FieldNames.ESTIMATE);

        assertThat(fake.current(one).fields().get(FieldNames.SIZE))
                .as("the size written")
                .isEqualTo("M");
    }

    @Test
    void aMoveAgainstAVersionTheCallerDidNotSeeIsRefusedAsChanged() {
        // Harm: a command built on an older view of the item writes over a newer one.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final Basis stale =
                Basis.none().with(id(one), org.fuin.porelo.planner.store.Version.of("other"));

        assertThatThrownBy(() -> writer.save(held, stale, moves(Map.of(id(one), "Backlog"))))
                .as("refused as changed")
                .isInstanceOf(StoreException.Changed.class);
        assertThatThrownBy(() -> writer.save(held, Basis.none(), moves(Map.of(id(one), "Backlog"))))
                .as("a target without a version is refused")
                .isInstanceOf(StoreException.BasisIncomplete.class);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("nothing written").isZero();

        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        writer.save(held, seen, moves(Map.of(id(one), "Backlog")));
        assertThat(fake.current(one).fields().get(FieldNames.STATUS))
                .as("the version seen writes")
                .isEqualTo("Backlog");
    }

    @Test
    void aConflictBetweenTheReadAndTheEditIsARefusalBeforeWriting() {
        // Harm: a change made between the read and the write would be told as partly saved and
        // never resent, or overwritten.
        final String one = issue(OWN, 1, "Idea");
        final Snapshot held = snapshot(one);
        final Basis seen = Basis.none().with(id(one), ItemVersions.of(held.items().get(id(one))));
        fake.failNext(FakeIssues.Fn.EDIT, ForgeIssuesRefused.conflict("v-now"));

        assertThatThrownBy(() -> writer.save(held, seen, moves(Map.of(id(one), "Rejected"))))
                .as("held and resent as a refusal before writing")
                .isInstanceOf(StoreException.Changed.class)
                .satisfies(e -> assertThat(StoreException.refusedBeforeWriting(e)).isTrue());
        fake.failNext(FakeIssues.Fn.EDIT, ForgeIssuesRefused.conflict("v-now"));
        assertThatThrownBy(() -> writer.save(held, SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("a revision's write is refused as stale")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(fake.current(one).fields().get(FieldNames.STATUS))
                .as("nothing written")
                .isEqualTo("Idea");
    }

    @Test
    void aMemberTheTrackerRefusesBeforeAnythingIsWrittenIsNotSavable() {
        // Harm: a refusal that wrote nothing told as partly saved is never sent again.
        final String one = issue(OWN, 1, "Idea");
        fake.failNext(FakeIssues.Fn.EDIT, ForgeIssuesRefused.refused("state", null));

        assertThatThrownBy(
                        () -> writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("refused before writing, naming what the tracker would not hold")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("state");
    }

    @Test
    void aFailureAfterAnEarlierEditOfTheSaveIsToldAsAfterWriting() {
        // Harm: a save of which a part stands told as one that saved nothing is resent blindly.
        final String one = issue(OWN, 1, "Idea");
        final String two = issue(OWN, 2, "Idea");
        final Snapshot held = snapshot(one, two);
        final Map<String, String> both = new LinkedHashMap<>();
        both.put(id(one), "Rejected");
        both.put(id(two), "Rejected");
        // The first edit passes, the second is refused for a conflict.
        final FakeIssues counting = fake;
        final Snapshot board = held;
        final IssuesBoardWriter second = over(new ConflictOnSecondEdit(counting));

        assertThatThrownBy(() -> second.save(board, SHOWN, moves(both)))
                .as("a part stands, so the failure says so")
                .isInstanceOf(BoardWriter.AfterWriting.class)
                .satisfies(
                        e ->
                                assertThat(((BoardWriter.AfterWriting) e).failure())
                                        .isInstanceOf(ForgeIssuesRefused.class));
        assertThat(fake.current(one).state())
                .as("the first item's close stands")
                .isEqualTo("not planned");
    }

    @Test
    void aWriteWithoutAnAnswerIsLetOutAsTheTrackerToldIt() {
        // Harm: a write that may stand, told as refused before writing, is sent again blindly.
        final String one = issue(OWN, 1, "Idea");
        fake.unknownAfterWrite(FakeIssues.Fn.EDIT);

        assertThatThrownBy(
                        () -> writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("it may stand, so the store reads the board anew")
                .isInstanceOfSatisfying(
                        BoardWriter.AfterWriting.class,
                        e ->
                                assertThat(e.failure())
                                        .isInstanceOfSatisfying(
                                                ForgeIssuesRefused.class,
                                                refused ->
                                                        assertThat(refused.reason())
                                                                .isEqualTo(
                                                                        ForgeIssuesRefused.Reason
                                                                                .WRITE_OUTCOME_UNKNOWN)))
                .satisfies(e -> assertThat(StoreException.refusedBeforeWriting(e)).isFalse());
    }

    @Test
    void aRateLimitKeepsItsRetryAfter() {
        // Harm: the person is told to try again at once, or never told when.
        final String one = issue(OWN, 1, "Idea");
        fake.failNext(FakeIssues.Fn.ISSUE, ForgeIssuesRefused.rateLimited(42));

        assertThatThrownBy(
                        () -> writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Backlog"))))
                .as("the tracker's wait is kept")
                .isInstanceOfSatisfying(
                        ForgeIssuesRefused.class,
                        e -> assertThat(e.retryAfterSeconds()).isEqualTo(42));
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("nothing written").isZero();
    }

    @Test
    void aReasonIsKeptAsOneCommentAndNotPostedTwiceWhenTheSameSaveIsSentAgain() {
        // Harm: a save resent after a cut-off posts its reason twice.
        final String one = issue(OWN, 1, "Backlog");
        final Writes rejecting =
                new Writes(
                        Map.of(id(one), "Rejected"),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(id(one), new Writes.Reason("Rejected", "Not needed any more.")),
                        Map.of(),
                        Map.of());

        writer.save(snapshot(one), SHOWN, rejecting);
        writer.save(snapshot(one), SHOWN, rejecting);

        assertThat(fake.calls(FakeIssues.Fn.COMMENT)).as("one comment for the reason").isEqualTo(1);
        assertThat(fake.current(one).state()).as("closed").isEqualTo("not planned");
    }

    @Test
    void aStageIsOneCommentAndItsFiguresAreAddedOnceWhenHandedInAgain() {
        // Harm: a stage handed in twice adds its minutes twice or posts two stage comments.
        final String one = issue(OWN, 1, "Analysis");
        final StageResult result =
                new StageResult(
                        WorkRule.Result.ANALYSIS,
                        List.of(
                                new StageResult.ForIssue(
                                        "example-project#1",
                                        "Analysis",
                                        "Backlog",
                                        "- a step",
                                        "S",
                                        "small",
                                        null,
                                        List.of(),
                                        List.of())));
        final StageEntry stage =
                new StageEntry(
                        "stage-1",
                        "plan",
                        "done",
                        "agent",
                        "a-model",
                        "high",
                        4,
                        1,
                        Map.of("claude_input_tokens", 200L));

        writer.saveResult(snapshot(one), result, stage);
        final Snapshot after = snapshot(one);
        assertThat(fake.current(one).fields().get(FieldNames.MINUTES))
                .as("the minutes are added")
                .isEqualTo("4");
        writer.saveResult(
                new Snapshot(
                        new Board(
                                SHOWN,
                                WORKFLOW,
                                List.of(),
                                List.of(
                                        new Issue(
                                                "example-project#1",
                                                OWN,
                                                "Issue 1",
                                                "Analysis",
                                                null,
                                                List.of(),
                                                null,
                                                null,
                                                "")),
                                new Work(Map.of(), List.of()),
                                CONFIG.repositories()),
                        after.items(),
                        CONFIG),
                result,
                stage);

        assertThat(fake.calls(FakeIssues.Fn.COMMENT)).as("one stage comment").isEqualTo(1);
        assertThat(fake.current(one).fields().get(FieldNames.MINUTES))
                .as("the minutes are added once")
                .isEqualTo("4");
    }

    @Test
    void aStoryIssueListIsOneEditOfItsChildren() {
        // Harm: a list written in parts leaves the story half changed when a part fails.
        final String story = story(1);
        final String one = issue(OWN, 2, "Idea");
        final String two = issue(OWN, 3, "Idea");

        writer.setStoryIssues(
                snapshot(story, one, two), SHOWN, id(story), List.of(id(two), id(one)));

        assertThat(fake.current(story).children())
                .as("the story holds both, in the list's order")
                .containsExactly(two, one);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("one edit").isEqualTo(1);
    }

    @Test
    void blockersAreOneEditAndKeepABlockerOutsideTheBoard() {
        // Harm: a blocker the board does not show is dropped by a write of the whole list.
        final String outside =
                fake.repositoryIssue(scope(LIB) + "#9").title("Outside").body("").reference();
        final String one = issue(OWN, 1, "Idea");
        fake.board(BOARD).issue(one).blockedBy(outside);
        final String two = issue(OWN, 2, "Idea");

        writer.setBlockedBy(snapshot(one, two), SHOWN, id(one), List.of(id(two)));

        assertThat(fake.current(one).blockedBy())
                .as("the new blocker and the one outside the board")
                .containsExactlyInAnyOrder(two, outside);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("one edit").isEqualTo(1);
    }

    @Test
    void aTextEditKeepsTheBodyOutsideThePartsNamedInOneEdit() {
        // Harm: an edit of one part loses the rest of the person's body.
        final String one = issue(OWN, 1, "Idea");

        writer.setText(
                snapshot(one),
                SHOWN,
                id(one),
                new TextEdit(TextEdit.Kind.ISSUE, "A new title", Map.of(), java.util.Set.of()));

        assertThat(fake.current(one).title()).as("retitled").isEqualTo("A new title");
        assertThat(fake.current(one).body()).as("body kept").isEqualTo("What must be true.");
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("one edit").isEqualTo(1);
    }

    @Test
    void fieldsAreSetAndAValueHeldIsNotWrittenAgain() {
        // Harm: a field write that changes nothing still moves the item's version and refuses
        // other writers.
        final String one = issue(OWN, 1, "Idea");
        final Fields size = new Fields(java.util.Set.of(Fields.Field.SIZE), "M", null, null, null);

        assertThat(writer.setFields(snapshot(one), SHOWN, id(one), size)).as("written").isTrue();
        assertThat(writer.setFields(snapshot(one), SHOWN, id(one), size))
                .as("held already")
                .isFalse();
        assertThat(fake.current(one).fields().get(FieldNames.SIZE)).isEqualTo("M");
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE)).as("one board write").isEqualTo(1);
        assertThat(fake.calls(FakeIssues.Fn.EDIT)).as("no edit").isZero();
    }

    private static NewIssue newIssue(final String title, final String story) {
        return new NewIssue(
                OWN,
                title,
                "It works.",
                "S",
                Worker.AGENT,
                null,
                "High",
                story,
                null,
                List.of(),
                null,
                Map.of());
    }

    @Test
    void aNewIssueIsOneCreateOnTheBoardUnderItsStoryWithItsFields() {
        // Harm: an issue made off the board or without its values is lost to the planner.
        final String story = story(1);

        final String made =
                writer.createIssue(snapshot(story), SHOWN, newIssue("A new issue", id(story)));

        final TrackerIssue issue = fake.current(scope(OWN) + "#2");
        assertThat(made).as("named by repository and number").isEqualTo(OWN + "#2");
        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("one create").isEqualTo(1);
        assertThat(fake.onBoard(BOARD, issue.reference())).as("on the board").isTrue();
        assertThat(issue.parent()).as("under its story").isEqualTo(story);
        assertThat(issue.fields())
                .as("its values")
                .containsEntry(FieldNames.STATUS, "Idea")
                .containsEntry(FieldNames.SIZE, "S")
                .containsEntry(FieldNames.WORKER, "Agent")
                .containsEntry(FieldNames.PRIORITY, "High");
    }

    @Test
    void aCreateRefusedAfterTheIssueExistsIsFinishedOnItNeverMadeTwice() {
        // Harm: a second issue for one request.
        final String story = story(1);
        fake.failCreateAt("fields");

        final String made =
                writer.createIssue(snapshot(story), SHOWN, newIssue("A new issue", id(story)));

        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("one create").isEqualTo(1);
        final TrackerIssue issue = fake.current(scope(OWN) + "#2");
        assertThat(made).isEqualTo(OWN + "#2");
        assertThat(issue.fields())
                .as("its values finished by an edit")
                .containsEntry(FieldNames.STATUS, "Idea");
        assertThat(issue.parent()).as("hung under its story").isEqualTo(story);
    }

    @Test
    void anIssueAnEarlierTryLeftOffTheBoardIsTakenNotMadeAgain() {
        // Harm: a creation resent after a write without an answer makes a second issue.
        final NewIssue asked = newIssue("A new issue", null);
        // As a try cut off after the tracker made the issue and before it placed it leaves it.
        final String left =
                fake.repositoryIssue(scope(OWN) + "#1")
                        .title("A new issue")
                        .body(org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked))
                        .reference();
        final TrackerIssue earlier = fake.current(left);

        final String made =
                writer.createIssue(
                        snapshot(
                                List.of(
                                        new Snapshot.Unlisted(
                                                left, OWN, 1, earlier.title(), null))),
                        SHOWN,
                        asked);

        assertThat(made).as("the earlier issue is taken").isEqualTo(OWN + "#1");
        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("never made again").isZero();
        assertThat(fake.onBoard(BOARD, left)).as("placed on the board").isTrue();
        assertThat(fake.current(left).fields()).containsEntry(FieldNames.STATUS, "Idea");
    }

    @Test
    void anIdeaMakesItsStoryThenEachIssueUnderIt() {
        // Harm: issues of an idea hung under no story, or in another order.
        final NewIdea idea =
                new NewIdea(
                        "An idea",
                        "Users gain.",
                        "It is tested.",
                        "High",
                        List.of(newIssue("First", null), lib(newIssue("Second", null))));

        final BoardWriter.IdeaIds ids = writer.createIdea(snapshot(), SHOWN, idea);

        final TrackerIssue story = fake.current(scope(OWN) + "#1");
        assertThat(ids.story()).isEqualTo(OWN + "#1");
        assertThat(story.type()).as("a story").isEqualTo(IssueMapping.STORY_TYPE);
        assertThat(story.children())
                .as("its issues in the idea's order")
                .containsExactly(scope(OWN) + "#2", scope(LIB) + "#1");
        assertThat(ids.issues()).containsExactly(OWN + "#2", LIB + "#1");
    }

    private static NewIssue lib(final NewIssue issue) {
        return new NewIssue(
                LIB,
                issue.title(),
                issue.mustBeTrue(),
                issue.size(),
                issue.worker(),
                null,
                issue.priority(),
                null,
                null,
                List.of(),
                null,
                Map.of());
    }

    @Test
    void aStoryFromIssuesHangsThemInOneEditAndIsTakenWhenSentAgain() {
        // Harm: a request sent again makes a second story.
        final String one = issue(OWN, 1, "Idea");
        final String two = issue(OWN, 2, "Idea");
        final StoryFromIssues asked =
                new StoryFromIssues("A story", "Gain.", "Test.", "High", List.of(id(two), id(one)));

        final BoardWriter.IdeaIds ids =
                writer.createStoryFromIssues(snapshot(one, two), SHOWN, asked);
        final String made = scope(OWN) + "#3";
        assertThat(fake.current(made).children()).containsExactly(two, one);

        final BoardWriter.IdeaIds again =
                writer.createStoryFromIssues(snapshot(one, two, made), SHOWN, asked);

        assertThat(again.story()).as("the same story").isEqualTo(ids.story());
        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("made once").isEqualTo(1);
    }

    @Test
    void anUnlistedIssueIsAddedToTheBoardInOneBoardWrite() {
        // Harm: an issue offered outside the project never reaches the board, or lacks its Status.
        final String outside =
                fake.repositoryIssue(scope(OWN) + "#5").title("Outside").body("").reference();
        final Snapshot held =
                snapshot(List.of(new Snapshot.Unlisted(outside, OWN, 5, "Outside", null)));

        writer.addUnlistedIssue(held, SHOWN, OWN + "#5");

        assertThat(fake.onBoard(BOARD, outside)).as("on the board").isTrue();
        assertThat(fake.current(outside).fields())
                .containsEntry(FieldNames.STATUS, "Idea")
                .containsEntry(FieldNames.WORKER, "Manual");
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE)).as("one board write").isEqualTo(1);
    }

    @Test
    void aCommentIsPostedOnTheItemsReference() {
        // Harm: a comment lands on another issue.
        final String one = issue(OWN, 1, "Idea");

        writer.comment(snapshot(one), id(one), "A note.");

        assertThat(fake.log().getLast().target()).as("on the item").isEqualTo(one);
        assertThat(fake.calls(FakeIssues.Fn.COMMENT)).isEqualTo(1);
    }

    /** The fake, whose second edit is refused for a conflict. */
    /** The fake, whose second create is refused for its rate before it makes anything. */
    private static final class RateLimitedSecondCreate
            implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;
        private int creates;

        RateLimitedSecondCreate(final FakeIssues fake) {
            this.fake = fake;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public org.fuin.porelo.issues.api.IssuePage board(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.BoardSide which,
                final @org.jspecify.annotations.Nullable String board,
                final @org.jspecify.annotations.Nullable String cursor,
                final @org.jspecify.annotations.Nullable String since) {
            return fake.board(access, scope, which, board, cursor, since);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            return fake.boardIssues(access, scope, references);
        }

        @Override
        public TrackerIssue create(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.NewIssue issue) {
            if (++creates == 2) {
                throw ForgeIssuesRefused.rateLimited(1);
            }
            return fake.create(access, scope, issue);
        }

        @Override
        public TrackerIssue edit(
                final ForgeAccess access,
                final String reference,
                final org.fuin.porelo.issues.api.IssueChanges changes,
                final String version) {
            return fake.edit(access, reference, changes, version);
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            return fake.boardWrite(access, scope, changes);
        }
    }

    private static final class ConflictOnSecondEdit
            implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;
        private int edits;

        ConflictOnSecondEdit(final FakeIssues fake) {
            this.fake = fake;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public org.fuin.porelo.issues.api.IssuePage board(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.BoardSide which,
                final @org.jspecify.annotations.Nullable String board,
                final @org.jspecify.annotations.Nullable String cursor,
                final @org.jspecify.annotations.Nullable String since) {
            return fake.board(access, scope, which, board, cursor, since);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            return fake.boardIssues(access, scope, references);
        }

        @Override
        public TrackerIssue edit(
                final ForgeAccess access,
                final String reference,
                final org.fuin.porelo.issues.api.IssueChanges changes,
                final String version) {
            if (++edits == 2) {
                throw ForgeIssuesRefused.conflict("v-now");
            }
            return fake.edit(access, reference, changes, version);
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            return fake.boardWrite(access, scope, changes);
        }
    }

    /** The fake, whose board writes answer the outcome given and write nothing. */
    private static final class Answering implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;
        private final org.fuin.porelo.issues.api.BoardOutcome.Outcome outcome;
        private final String field;
        private int boardWrites;

        Answering(
                final FakeIssues fake,
                final org.fuin.porelo.issues.api.BoardOutcome.Outcome outcome) {
            this(fake, outcome, FieldNames.STATUS);
        }

        Answering(
                final FakeIssues fake,
                final org.fuin.porelo.issues.api.BoardOutcome.Outcome outcome,
                final String field) {
            this.fake = fake;
            this.outcome = outcome;
            this.field = field;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public org.fuin.porelo.issues.api.IssuePage board(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.BoardSide which,
                final @org.jspecify.annotations.Nullable String board,
                final @org.jspecify.annotations.Nullable String cursor,
                final @org.jspecify.annotations.Nullable String since) {
            return fake.board(access, scope, which, board, cursor, since);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            return fake.boardIssues(access, scope, references);
        }

        @Override
        public TrackerIssue edit(
                final ForgeAccess access,
                final String reference,
                final org.fuin.porelo.issues.api.IssueChanges changes,
                final String version) {
            return fake.edit(access, reference, changes, version);
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            boardWrites++;
            return changes.stream()
                    .map(
                            change ->
                                    new org.fuin.porelo.issues.api.BoardOutcome(
                                            change.reference(),
                                            outcome,
                                            outcome
                                                            == org.fuin.porelo.issues.api
                                                                    .BoardOutcome.Outcome.REFUSED
                                                    ? field
                                                    : null))
                    .toList();
        }
    }

    /**
     * The fake, whose reads of board issues answer none of those asked, as a tracker that never
     * moves the read on; it gives up after some reads, so a read that never stops fails its test.
     */
    private static final class AnsweringNone implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;
        private int reads;

        AnsweringNone(final FakeIssues fake) {
            this.fake = fake;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public org.fuin.porelo.issues.api.IssuePage board(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.BoardSide which,
                final @org.jspecify.annotations.Nullable String board,
                final @org.jspecify.annotations.Nullable String cursor,
                final @org.jspecify.annotations.Nullable String since) {
            return fake.board(access, scope, which, board, cursor, since);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            if (++reads > 20) {
                throw new IllegalStateException("the board's issues were read without end");
            }
            return List.of();
        }

        @Override
        public TrackerIssue edit(
                final ForgeAccess access,
                final String reference,
                final org.fuin.porelo.issues.api.IssueChanges changes,
                final String version) {
            return fake.edit(access, reference, changes, version);
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            return fake.boardWrite(access, scope, changes);
        }
    }

    @Test
    void aBoardIssuesAnswerOfNoneEndsTheSaveRefusedAndWritesNothing() {
        // Harm: a save holds its lock for good while the tracker answers none of the issues asked.
        final String one = issue(OWN, 1, "Idea");

        assertThatThrownBy(
                        () ->
                                over(new AnsweringNone(fake))
                                        .save(
                                                snapshot(one),
                                                SHOWN,
                                                moves(Map.of(id(one), "Rejected"))))
                .as("refused as not savable, never read without end")
                .isInstanceOf(StoreException.NotSavable.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void anUnlistedAddWhoseBoardIssuesAnswerHoldsNoneIsRefusedAndWritesNothing() {
        // Harm: an add holds the save's lock for good while the tracker answers none of the issues
        // asked.
        issue(OWN, 1, "Idea");
        final String outside =
                fake.repositoryIssue(scope(OWN) + "#5").title("Outside").body("").reference();
        final Snapshot held =
                snapshot(List.of(new Snapshot.Unlisted(outside, OWN, 5, "Outside", null)));

        assertThatThrownBy(
                        () ->
                                over(new AnsweringNone(fake))
                                        .addUnlistedIssue(held, SHOWN, OWN + "#5"))
                .as("refused as not savable, never read without end")
                .isInstanceOf(StoreException.NotSavable.class);
        assertThat(fake.writeCalls()).as("nothing written").isZero();
    }

    @Test
    void anUnlistedIssuesLinksReadRefusalIsFreeOfTheToken() {
        // Harm: the person's token, echoed in the tracker's words, shown in a refusal.
        final String outside =
                fake.repositoryIssue(scope(OWN) + "#5").title("Outside").body("").reference();
        final Snapshot held =
                snapshot(List.of(new Snapshot.Unlisted(outside, OWN, 5, "Outside", null)));
        fake.failNext(FakeIssues.Fn.ISSUE, ForgeIssuesRefused.refused("field " + TOKEN, null));

        assertThatThrownBy(() -> writer.unlistedLinks(held, OWN + "#5"))
                .as("refused, the token scrubbed from the tracker's words")
                .isInstanceOf(StoreException.NotSavable.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(TOKEN));
    }

    /** The fake, whose board writes answer done for another issue than the one sent. */
    private static final class Misnaming implements org.fuin.porelo.issues.api.IssuesReader {
        private final FakeIssues fake;

        Misnaming(final FakeIssues fake) {
            this.fake = fake;
        }

        @Override
        public TrackerIssue issue(final ForgeAccess access, final String reference) {
            return fake.issue(access, reference);
        }

        @Override
        public org.fuin.porelo.issues.api.IssuePage board(
                final ForgeAccess access,
                final String scope,
                final org.fuin.porelo.issues.api.BoardSide which,
                final @org.jspecify.annotations.Nullable String board,
                final @org.jspecify.annotations.Nullable String cursor,
                final @org.jspecify.annotations.Nullable String since) {
            return fake.board(access, scope, which, board, cursor, since);
        }

        @Override
        public List<@org.jspecify.annotations.Nullable TrackerIssue> boardIssues(
                final ForgeAccess access, final String scope, final List<String> references) {
            return fake.boardIssues(access, scope, references);
        }

        @Override
        public List<org.fuin.porelo.issues.api.BoardOutcome> boardWrite(
                final ForgeAccess access,
                final String scope,
                final List<org.fuin.porelo.issues.api.BoardChange> changes) {
            return changes.stream()
                    .map(
                            change ->
                                    new org.fuin.porelo.issues.api.BoardOutcome(
                                            change.reference() + "0",
                                            org.fuin.porelo.issues.api.BoardOutcome.Outcome.DONE,
                                            null))
                    .toList();
        }
    }

    @Test
    void anAddAnsweredDoneForAnotherIssueIsNotToldAsSaved() {
        // Harm: an add told as saved while the tracker answered for another issue.
        final String outside =
                fake.repositoryIssue(scope(OWN) + "#5").title("Outside").body("").reference();
        final Snapshot held =
                snapshot(List.of(new Snapshot.Unlisted(outside, OWN, 5, "Outside", null)));

        assertThatThrownBy(
                        () -> over(new Misnaming(fake)).addUnlistedIssue(held, SHOWN, OWN + "#5"))
                .as("not told as saved: the outcome names no issue sent")
                .isInstanceOf(BoardWriter.AfterWriting.class);
    }

    @Test
    void anIssueAnEarlierTryLeftOffTheBoardIsPlacedWithItsValuesInOneBoardWrite() {
        // Harm: every finished creation writes its values twice, as one issue's read answers no
        // board values to compare with.
        final NewIssue asked = newIssue("A new issue", null);
        final String left =
                fake.repositoryIssue(scope(OWN) + "#1")
                        .title("A new issue")
                        .body(org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked))
                        .reference();

        writer.createIssue(
                snapshot(
                        List.of(
                                new Snapshot.Unlisted(
                                        left, OWN, 1, fake.current(left).title(), null))),
                SHOWN,
                asked);

        assertThat(fake.current(left).fields())
                .as("its values stand")
                .containsEntry(FieldNames.STATUS, "Idea");
        assertThat(fake.calls(FakeIssues.Fn.BOARD_WRITE))
                .as("placed with its values in one board write")
                .isEqualTo(1);
    }

    private IssuesBoardWriter over(final org.fuin.porelo.issues.api.IssuesReader reader) {
        return new IssuesBoardWriter(
                reader,
                () -> new ForgeAccess(API, TOKEN),
                BOARD,
                touched,
                IssuesBoardWriterTest::scope);
    }

    @Test
    void aBoardWriteWithoutAnAnswerIsNotSentAgain() {
        // Harm: a Status that may stand is written twice, or told as refused before writing and
        // resent blindly.
        final String one = issue(OWN, 1, "Idea");
        final Answering unknown =
                new Answering(fake, org.fuin.porelo.issues.api.BoardOutcome.Outcome.UNKNOWN);

        assertThatThrownBy(
                        () ->
                                over(unknown)
                                        .save(
                                                snapshot(one),
                                                SHOWN,
                                                moves(Map.of(id(one), "Backlog"))))
                .as("told as a write without an answer, after writing")
                .isInstanceOfSatisfying(
                        BoardWriter.AfterWriting.class,
                        e ->
                                assertThat(e.failure())
                                        .isInstanceOfSatisfying(
                                                ForgeIssuesRefused.class,
                                                refused ->
                                                        assertThat(refused.reason())
                                                                .isEqualTo(
                                                                        ForgeIssuesRefused.Reason
                                                                                .WRITE_OUTCOME_UNKNOWN)))
                .satisfies(e -> assertThat(StoreException.refusedBeforeWriting(e)).isFalse());
        assertThat(unknown.boardWrites).as("sent once").isEqualTo(1);
    }

    @Test
    void aBoardWriteAfterAnEditOfTheSaveThatIsNotDoneIsToldAsAfterWriting() {
        // Harm: a save whose close stands is told as one that saved nothing and resent blindly.
        final String one = issue(OWN, 1, "Backlog");
        final IssuesBoardWriter refusing =
                over(new Answering(fake, org.fuin.porelo.issues.api.BoardOutcome.Outcome.REFUSED));

        assertThatThrownBy(
                        () ->
                                refusing.save(
                                        snapshot(one), SHOWN, moves(Map.of(id(one), "Rejected"))))
                .as("the close stands, so the refusal says a part was written")
                .isInstanceOfSatisfying(
                        BoardWriter.AfterWriting.class,
                        e -> assertThat(e.failure()).hasMessageContaining(FieldNames.STATUS));
        assertThat(fake.current(one).state()).as("the close stands").isEqualTo("not planned");
    }

    @Test
    void aBoardFieldTheTrackerRefusesIsNamedAndNothingWasWritten() {
        // Harm: the person is not told which value the board would not hold, or a refusal that
        // wrote nothing is told as partly saved.
        final String one = issue(OWN, 1, "Idea");

        assertThatThrownBy(
                        () ->
                                over(new Answering(
                                                fake,
                                                org.fuin.porelo.issues.api.BoardOutcome.Outcome
                                                        .REFUSED))
                                        .save(
                                                snapshot(one),
                                                SHOWN,
                                                moves(Map.of(id(one), "Backlog"))))
                .as("refused before writing, naming the field")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(FieldNames.STATUS)
                .satisfies(e -> assertThat(StoreException.refusedBeforeWriting(e)).isTrue());
    }

    @Test
    void eachIssueAWriteChangesIsNamedTouchedBeforeItIsSent() {
        // Harm: a write without an answer leaves the store on its old board, so a resent
        // creation makes a second issue and a concurrent save is overwritten.
        final String one = issue(OWN, 1, "Idea");
        fake.unknownAfterWrite(FakeIssues.Fn.BOARD_WRITE);

        assertThatThrownBy(
                        () -> writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Backlog"))))
                .as("it may stand, so the store reads the board anew")
                .isInstanceOf(BoardWriter.AfterWriting.class);
        assertThat(touched.ids().issues()).as("named before it was sent").contains(one);
        assertThat(touched.ids().numbered()).contains(OWN + "#1");
    }

    @Test
    void anIssueMadeIsNamedTouched() {
        // Harm: the store reads again without the new issue and makes it a second time.
        final String story = story(1);

        writer.createIssue(snapshot(story), SHOWN, newIssue("A new issue", id(story)));

        assertThat(touched.ids().numbered()).contains(OWN + "#2");
    }

    @Test
    void aFieldTheBoardDoesNotDefineAndANumberInAnotherFormAreNoChange() {
        // Harm: every write to the item is refused as changed by another hand, forever.
        final String one = issue(OWN, 1, "Idea");
        fake.board(BOARD).issue(one).field(FieldNames.MINUTES, "30.0");
        fake.board(BOARD).issue(one).field("Sprint", "Seven");

        writer.save(snapshot(one), SHOWN, moves(Map.of(id(one), "Backlog")));

        assertThat(fake.current(one).fields().get(FieldNames.STATUS))
                .as("the move stands")
                .isEqualTo("Backlog");
    }

    @Test
    void aStoryListWithABasisNeedsOnlyTheStoryAndTheIssuesThatJoinOrLeave() {
        // Harm: adding a second issue to a story is refused whenever the first stays.
        final String story = story(1);
        final String one = issue(OWN, 2, "Idea");
        final String two = issue(OWN, 3, "Idea");
        fake.board(BOARD).issue(one).parent(story);
        final Snapshot held = snapshot(story, one, two);
        final Basis basis =
                Basis.none()
                        .with(id(story), ItemVersions.of(held.items().get(id(story))))
                        .with(id(two), ItemVersions.of(held.items().get(id(two))));

        writer.setStoryIssues(held, basis, id(story), List.of(id(one), id(two)));

        assertThat(fake.current(story).children())
                .as("the issue that stays and the one that joins")
                .containsExactly(one, two);
    }

    @Test
    void anIssueAnEarlierTryPlacedWithoutItsParentIsTakenNotMadeAgain() {
        // Harm: a creation cut off before its parent was set makes a second issue when resent.
        final String story = story(1);
        final NewIssue asked = newIssue("A new issue", id(story));
        final String left =
                fake.board(BOARD)
                        .issue(scope(OWN) + "#2")
                        .title("A new issue")
                        .body(org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked))
                        .field(FieldNames.STATUS, "Idea")
                        .reference();

        final String made = writer.createIssue(snapshot(story, left), SHOWN, asked);

        assertThat(made).as("the earlier issue is taken").isEqualTo(OWN + "#2");
        assertThat(fake.calls(FakeIssues.Fn.CREATE)).as("never made again").isZero();
        assertThat(fake.current(left).parent()).as("hung under its story").isEqualTo(story);
    }

    @Test
    void anIdeaWhoseStoryAnEarlierTryMadeTakesItsStory() {
        // Harm: an idea resent after its first issue failed makes a second story.
        final NewIdea idea =
                new NewIdea(
                        "An idea",
                        "Users gain.",
                        "It is tested.",
                        "High",
                        List.of(newIssue("First", null)));
        assertThatThrownBy(
                        () ->
                                over(new RateLimitedSecondCreate(fake))
                                        .createIdea(snapshot(), SHOWN, idea))
                .as("the first try is cut off after its story")
                .isInstanceOf(BoardWriter.AfterWriting.class);
        final String story = scope(OWN) + "#1";
        assertThat(fake.current(story).type()).isEqualTo(IssueMapping.STORY_TYPE);

        final BoardWriter.IdeaIds ids = writer.createIdea(snapshot(story), SHOWN, idea);

        assertThat(ids.story()).as("the earlier story is taken").isEqualTo(OWN + "#1");
        assertThat(fake.current(story).children()).hasSize(1);
    }

    @Test
    void anIssueAnotherPersonOpenedOutsideTheBoardIsNeverTaken() {
        // Harm: a creation takes over another person's issue that happens to read the same.
        final NewIssue asked = newIssue("A new issue", null);
        final String theirs =
                fake.repositoryIssue(scope(OWN) + "#1")
                        .title("A new issue")
                        .body(org.fuin.porelo.planner.store.issues.NewItemTexts.issueBody(asked))
                        .author("someone-else", TrackerIssue.Standing.MEMBER)
                        .reference();

        final String made =
                writer.createIssue(
                        snapshot(
                                List.of(
                                        new Snapshot.Unlisted(
                                                theirs, OWN, 1, "A new issue", null))),
                        SHOWN,
                        asked);

        assertThat(made).as("an issue of its own").isEqualTo(OWN + "#2");
        assertThat(fake.calls(FakeIssues.Fn.CREATE)).isEqualTo(1);
    }

    @Test
    void anUnlistedIssueGoneSinceTheBoardWasReadIsNoSuchIssue() {
        // Harm: a deleted issue is told as one the tracker cannot hold.
        final Snapshot held =
                snapshot(List.of(new Snapshot.Unlisted(scope(OWN) + "#5", OWN, 5, "Gone", null)));

        assertThatThrownBy(() -> writer.addUnlistedIssue(held, SHOWN, OWN + "#5"))
                .isInstanceOf(StoreException.NoSuchIssue.class);
    }

    @Test
    void aBoardFieldRefusalIsFreeOfTheToken() {
        // Harm: the person's token shown in a refusal.
        final String one = issue(OWN, 1, "Idea");
        final Answering refused =
                new Answering(fake, org.fuin.porelo.issues.api.BoardOutcome.Outcome.REFUSED, TOKEN);

        assertThatThrownBy(
                        () ->
                                over(refused)
                                        .save(
                                                snapshot(one),
                                                SHOWN,
                                                moves(Map.of(id(one), "Backlog"))))
                .isInstanceOf(StoreException.NotSavable.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(TOKEN));
    }
}
