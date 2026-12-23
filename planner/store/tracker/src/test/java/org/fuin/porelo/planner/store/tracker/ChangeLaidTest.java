package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A change laid onto the board held gives the board, views, items and revision a whole mapping of
 * the same items gives: the changes laid on alone, and those that fall back to the whole mapping.
 */
class ChangeLaidTest {

    private static final BoardModel.PageInfo LAST = new BoardModel.PageInfo(false, null);

    private static final BoardModel.PageInfo MORE = new BoardModel.PageInfo(true, "next");

    private static final BoardModel.IssueRefs NONE = new BoardModel.IssueRefs(List.of(), LAST, 0);

    private static final String REPOSITORY = "example-org/example-project";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                            URI.create("https://github.com"),
                            "example-org",
                            "c0ffee0",
                            WORKFLOW,
                            ProjectRepository.named(List.of("example-project", "example-lib")),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private static final Map<String, String> FIELD_NAMES =
            Map.of(
                    "F_status", FieldNames.STATUS,
                    "F_rank", FieldNames.RANK,
                    "F_worker", FieldNames.WORKER,
                    "F_risk", FieldNames.RISK);

    /** A story stands in the first state any of its issues stands in. */
    private static final StoryStates STATES = states -> states.isEmpty() ? null : states.getFirst();

    private static final Instant WHEN = Instant.parse("2026-11-20T10:00:00Z");

    private static final String BLOCKER = "X_9";

    /** The blocker off the board an issue waits on, open. */
    private static final Map<String, Waited> OPEN_WAIT =
            Map.of(
                    BLOCKER,
                    new Waited(
                            "example-org/other",
                            9,
                            URI.create("https://github.com/example-org/other/issues/9"),
                            false));

    /** The story holding the parent and the waiting issue. */
    private static final int STORY = 0;

    /** An issue whose sub-issues run past the one page read of them. */
    private static final int PARENT = 1;

    /** The sub-issue on the parent's page. */
    private static final int SUB_ON_PAGE = 2;

    /** Sub-issues past the parent's page, linked to it by their own parent link alone. */
    private static final int SUB_PAST_PAGE = 3;

    private static final int SUB_PAST_PAGE_TOO = 4;

    /** An issue of the story waiting on a blocker off the board. */
    private static final int WAITING = 5;

    /** A second story with one issue. */
    private static final int OTHER_STORY = 6;

    private static final int OTHER_ISSUE = 7;

    private static String node(final int index) {
        return "I_" + index;
    }

    private static BoardModel.IssueRef ref(final int index) {
        return new BoardModel.IssueRef(
                node(index),
                index + 1L,
                index + 1,
                REPOSITORY,
                URI.create("https://github.com/" + REPOSITORY + "/issues/" + (index + 1)));
    }

    private static BoardModel.IssueRefs refs(final List<Integer> indexes) {
        return new BoardModel.IssueRefs(
                indexes.stream().map(ChangeLaidTest::ref).toList(), LAST, indexes.size());
    }

    /** One item as the tracker gives it; every part a case changes is given. */
    private record Item(
            int index,
            boolean story,
            @Nullable Integer parent,
            BoardModel.IssueRefs subIssues,
            BoardModel.IssueRefs blockedBy,
            String state,
            Instant stateSet,
            int rank,
            String worker,
            String risk,
            boolean archived,
            @Nullable String version) {

        static Item story(final int index, final int rank, final List<Integer> issues) {
            return new Item(
                    index, true, null, refs(issues), NONE, "", WHEN, rank, "", "", false, null);
        }

        static Item issue(final int index, final int parent, final int rank) {
            return new Item(
                    index, false, parent, NONE, NONE, "Idea", WHEN, rank, "Agent", "small", false,
                    null);
        }

        Item subIssues(final BoardModel.IssueRefs given) {
            return new Item(
                    index, story, parent, given, blockedBy, state, stateSet, rank, worker, risk,
                    archived, version);
        }

        Item blockedBy(final BoardModel.IssueRefs given) {
            return new Item(
                    index, story, parent, subIssues, given, state, stateSet, rank, worker, risk,
                    archived, version);
        }

        Item state(final String given, final Instant set) {
            return new Item(
                    index, story, parent, subIssues, blockedBy, given, set, rank, worker, risk,
                    archived, version);
        }

        Item rank(final int given) {
            return new Item(
                    index, story, parent, subIssues, blockedBy, state, stateSet, given, worker,
                    risk, archived, version);
        }

        Item worked(final String givenWorker, final String givenRisk) {
            return new Item(
                    index,
                    story,
                    parent,
                    subIssues,
                    blockedBy,
                    state,
                    stateSet,
                    rank,
                    givenWorker,
                    givenRisk,
                    archived,
                    version);
        }

        Item putAway() {
            return new Item(
                    index, story, parent, subIssues, blockedBy, state, stateSet, rank, worker, risk,
                    true, version);
        }

        Item version(final String given) {
            return new Item(
                    index, story, parent, subIssues, blockedBy, state, stateSet, rank, worker, risk,
                    archived, given);
        }

        BoardModel.ProjectItem read() {
            final BoardModel.BoardIssue issue =
                    new BoardModel.BoardIssue(
                            node(index),
                            index + 1L,
                            index + 1,
                            (story ? "Story " : "Issue ") + index,
                            "",
                            "open",
                            null,
                            WHEN,
                            REPOSITORY,
                            URI.create(
                                    "https://github.com/" + REPOSITORY + "/issues/" + (index + 1)),
                            List.of(),
                            parent == null ? null : node(parent),
                            subIssues,
                            blockedBy,
                            LAST,
                            story ? "Story" : null,
                            null,
                            List.of(),
                            0,
                            List.of(),
                            null,
                            "none");
            final List<BoardModel.ItemValue> values = new ArrayList<>();
            if (!state.isEmpty()) {
                values.add(
                        new BoardModel.ItemValue(
                                "F_status", "O_" + state, state, null, null, stateSet));
            }
            values.add(new BoardModel.ItemValue("F_rank", null, null, null, (double) rank, null));
            if (!worker.isEmpty()) {
                values.add(
                        new BoardModel.ItemValue(
                                "F_worker", "O_" + worker, worker, null, null, WHEN));
            }
            if (!risk.isEmpty()) {
                values.add(new BoardModel.ItemValue("F_risk", "O_" + risk, risk, null, null, WHEN));
            }
            return new BoardModel.ProjectItem(
                    "PVTI_" + index, archived, issue, values, LAST, values.size(), version);
        }
    }

    /** The board's items: two stories, a parent with sub-issues past its page, a waiting issue. */
    private static Map<Integer, Item> board() {
        final Map<Integer, Item> items = new LinkedHashMap<>();
        items.put(STORY, Item.story(STORY, 10, List.of(PARENT, WAITING)));
        items.put(
                PARENT,
                Item.issue(PARENT, STORY, 20)
                        .subIssues(new BoardModel.IssueRefs(List.of(ref(SUB_ON_PAGE)), MORE, 3)));
        items.put(SUB_ON_PAGE, Item.issue(SUB_ON_PAGE, PARENT, 30));
        items.put(SUB_PAST_PAGE, Item.issue(SUB_PAST_PAGE, PARENT, 40));
        items.put(SUB_PAST_PAGE_TOO, Item.issue(SUB_PAST_PAGE_TOO, PARENT, 50));
        items.put(
                WAITING,
                Item.issue(WAITING, STORY, 60)
                        .blockedBy(
                                new BoardModel.IssueRefs(
                                        List.of(
                                                new BoardModel.IssueRef(
                                                        BLOCKER,
                                                        99L,
                                                        9,
                                                        "example-org/other",
                                                        URI.create(
                                                                "https://github.com/example-org/other/issues/9"))),
                                        LAST,
                                        1)));
        items.put(OTHER_STORY, Item.story(OTHER_STORY, 70, List.of(OTHER_ISSUE)));
        items.put(OTHER_ISSUE, Item.issue(OTHER_ISSUE, OTHER_STORY, 80));
        return items;
    }

    private static Map<String, BoardModel.ProjectItem> read(final Map<Integer, Item> items) {
        final Map<String, BoardModel.ProjectItem> read = new LinkedHashMap<>();
        for (final Item item : items.values()) {
            final BoardModel.ProjectItem one = item.read();
            read.put(one.id(), one);
        }
        return read;
    }

    private static Snapshot whole(final Map<Integer, Item> items, final Map<String, Waited> waits) {
        return BoardMapping.mappedSnapshot(
                CONFIG, List.of(), read(items), FIELD_NAMES, Map.of(), waits, List.of(), STATES);
    }

    /** Items read again by name, as a look or a save's answer gives them. */
    private static Reread put(final Item... items) {
        final Map<String, BoardModel.ProjectItem> put = new LinkedHashMap<>();
        final List<String> issues = new ArrayList<>();
        for (final Item item : items) {
            final BoardModel.ProjectItem one = item.read();
            put.put(one.id(), one);
            issues.add(node(item.index()));
        }
        return new Reread(CONFIG, put, Set.copyOf(issues), Map.of(), Map.of());
    }

    /** The items of the board before with those given in their places, or after them if new. */
    private static Map<Integer, Item> with(final Map<Integer, Item> before, final Item... items) {
        final Map<Integer, Item> after = new LinkedHashMap<>(before);
        for (final Item item : items) {
            after.put(item.index(), item);
        }
        return after;
    }

    /** Lays a change on alone, refusing a fall back to the whole mapping. */
    private static Snapshot laidAlone(final Snapshot base, final Reread delta) {
        final Snapshot laid = LaidItems.relaid(base, delta, STATES);
        assertThat(laid).as("the change is laid on alone").isNotNull();
        assertThat(BoardMapping.laidOn(base, delta, STATES).board())
                .as("the store lays it on alone too")
                .isEqualTo(Objects.requireNonNull(laid).board());
        return laid;
    }

    /** Lays a change on that must be mapped whole. */
    private static Snapshot laidWhole(final Snapshot base, final Reread delta) {
        assertThat(LaidItems.relaid(base, delta, STATES))
                .as("the change falls back to the whole mapping")
                .isNull();
        return BoardMapping.laidOn(base, delta, STATES);
    }

    private static void sameAsWhole(final Snapshot laid, final Snapshot expected) {
        assertThat(laid.board()).as("the board").isEqualTo(expected.board());
        assertThat(laid.board().revision())
                .as("the revision")
                .isEqualTo(expected.board().revision());
        assertThat(laid.items()).as("the views").isEqualTo(expected.items());
        assertThat(laid.raw()).as("the items").isEqualTo(expected.raw());
    }

    private static Issue issue(final Snapshot snapshot, final int index) {
        return snapshot.board().issues().stream()
                .filter(issue -> issue.title().equals("Issue " + index))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void aParentsWorkerAndRiskReachEverySubIssuePastItsPage() {
        // Harm: a sub-issue past the one page of its parent's sub-issues keeps the worker and risk
        // its parent had, so the board offers it to an agent the person took it from, or at a care
        // below its parent's, until the board is read whole again.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item parent = Objects.requireNonNull(items.get(PARENT)).worked("Manual", "harm");

        final Snapshot laid = laidAlone(base, put(parent));

        sameAsWhole(laid, whole(with(items, parent), OPEN_WAIT));
        for (final int sub : List.of(SUB_ON_PAGE, SUB_PAST_PAGE, SUB_PAST_PAGE_TOO)) {
            assertThat(issue(laid, sub).worker()).as("worker of " + sub).isEqualTo(Worker.MANUAL);
            assertThat(issue(laid, sub).risk()).as("risk of " + sub).isEqualTo(Risk.HARM);
        }
    }

    @Test
    void aWaitThatChangesIsLaidOnItsIssues() {
        // Harm: a blocker off the board that closed leaves its issue waiting on it, so the board
        // never offers the issue the closing freed.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Map<String, Waited> closed =
                Map.of(
                        BLOCKER,
                        new Waited(
                                "example-org/other",
                                9,
                                URI.create("https://github.com/example-org/other/issues/9"),
                                true));

        final Snapshot laid =
                laidAlone(base, new Reread(CONFIG, Map.of(), Set.of(), Map.of(), closed));

        sameAsWhole(laid, whole(items, closed));
        assertThat(laid.board().revision()).isNotEqualTo(base.board().revision());
    }

    @Test
    void aStoryRankedAnewMovesToItsPlace() {
        // Harm: a story ranked anew stays at its old place in the board's order, so the window
        // shows it where the person no longer put it.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item story = Objects.requireNonNull(items.get(OTHER_STORY)).rank(5);

        final Snapshot laid = laidAlone(base, put(story));

        sameAsWhole(laid, whole(with(items, story), OPEN_WAIT));
        assertThat(laid.board().stories().getFirst().title()).isEqualTo("Story " + OTHER_STORY);
    }

    @Test
    void anItemReadAgainUnchangedKeepsTheRevision() {
        // Harm: an item read again as it was gives the board a new revision, so every window is
        // told a change that shows nothing new.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);

        final Snapshot laid =
                laidAlone(base, put(Objects.requireNonNull(items.get(SUB_PAST_PAGE))));

        sameAsWhole(laid, base);
    }

    @Test
    void twoChangesLaidOnOneBoardEachGiveTheirOwnWholeMapping() {
        // Harm: a change laid on a board leaves a part of itself in what the board shares with
        // the next board laid on it, so a second change laid on the same board carries the first.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item moved =
                Objects.requireNonNull(items.get(SUB_ON_PAGE)).state("Backlog", WHEN).rank(1);
        final Item worked = Objects.requireNonNull(items.get(PARENT)).worked("Manual", "small");

        final Snapshot first = laidAlone(base, put(moved));
        final Snapshot second = laidAlone(base, put(worked));

        sameAsWhole(first, whole(with(items, moved), OPEN_WAIT));
        sameAsWhole(second, whole(with(items, worked), OPEN_WAIT));
        sameAsWhole(base, whole(items, OPEN_WAIT));
    }

    @Test
    void aStatusSetAgainGivesAnotherRevision() {
        // Harm: a Status set again at another time changes the time the window shows the issue in
        // its state since while the revision stays, so the changes stream tells no window of it.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item again =
                Objects.requireNonNull(items.get(OTHER_ISSUE))
                        .state("Idea", WHEN.plusSeconds(3600));

        final Snapshot laid = laidAlone(base, put(again));

        sameAsWhole(laid, whole(with(items, again), OPEN_WAIT));
        assertThat(issue(laid, OTHER_ISSUE).stateSince()).isEqualTo(WHEN.plusSeconds(3600));
        assertThat(laid.board().revision()).isNotEqualTo(base.board().revision());
    }

    @Test
    void aTrackersOwnVersionAloneGivesAnotherRevision() {
        // Harm: a tracker that changes an item's version while every other part stays leaves the
        // revision as it was, so the changes stream tells no window, and the window's next save
        // sends the old version and is refused as changed by someone else.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(with(items, versioned(items, "1")), OPEN_WAIT);
        final Item changed = versioned(items, "2");

        final Snapshot laid = laidAlone(base, put(changed));

        sameAsWhole(laid, whole(with(items, changed), OPEN_WAIT));
        assertThat(laid.board().revision()).isNotEqualTo(base.board().revision());
    }

    private static Item versioned(final Map<Integer, Item> items, final String version) {
        return Objects.requireNonNull(items.get(OTHER_ISSUE)).version("v" + version);
    }

    @Test
    void anItemPutOnTheBoardIsMappedWhole() {
        // Harm: an item new to the board laid on alone has no place among the items held, so it
        // is missing from the board until it is read whole again.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item added = Item.issue(8, OTHER_STORY, 90);

        final Snapshot laid = laidWhole(base, put(added));

        sameAsWhole(laid, whole(with(items, added), OPEN_WAIT));
    }

    @Test
    void anItemTakenOffTheBoardIsMappedWhole() {
        // Harm: an item taken off the board laid on alone stays on it, so the window shows an
        // issue the project no longer holds.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Reread gone =
                new Reread(CONFIG, Map.of(), Set.of(node(OTHER_ISSUE)), Map.of(), Map.of());

        final Snapshot laid = laidWhole(base, gone);

        final Map<Integer, Item> after = new LinkedHashMap<>(items);
        after.remove(OTHER_ISSUE);
        sameAsWhole(laid, whole(after, OPEN_WAIT));
    }

    @Test
    void aLinkChangedIsMappedWhole() {
        // Harm: a new blocker laid on alone leaves every other item mapped over the links before,
        // so the board misses the wait the link makes.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item blocked =
                Objects.requireNonNull(items.get(SUB_PAST_PAGE_TOO))
                        .blockedBy(refs(List.of(WAITING)));

        final Snapshot laid = laidWhole(base, put(blocked));

        sameAsWhole(laid, whole(with(items, blocked), OPEN_WAIT));
    }

    @Test
    void anItemArchivedIsMappedWhole() {
        // Harm: an archived item laid on alone stays on the board as a live one, so the window
        // offers work the person put away.
        final Map<Integer, Item> items = board();
        final Snapshot base = whole(items, OPEN_WAIT);
        final Item archived = Objects.requireNonNull(items.get(OTHER_ISSUE)).putAway();

        final Snapshot laid = laidWhole(base, put(archived));

        sameAsWhole(laid, whole(with(items, archived), OPEN_WAIT));
    }
}
