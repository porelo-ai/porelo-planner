package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.junit.jupiter.api.Test;

/** The rules see the board as one read of the tracker shows the items it read. */
class ReadDependenciesTest {

    private final BatchesRig rig = new BatchesRig();

    private static Issue held(final IssueRef ref, final String state) {
        return new Issue(
                ref.value(), "memory", ref.value(), state, null, List.of(), null, null, "Text");
    }

    private static Board board(final List<Story> stories, final Issue... issues) {
        return new Board(
                new Revision("r"),
                BatchesRig.WORKFLOW,
                stories,
                List.of(issues),
                ProjectRepository.named(List.of("memory")));
    }

    private Dependencies read(final Board held, final Seen seen, final IssueRef... refs) {
        final IssueSet answer =
                rig.tracker.read(
                        new View.Issues(
                                List.of(refs),
                                Set.of(Related.BLOCKERS, Related.CHILDREN, Related.PARENT)));
        return new ReadDependencies(
                held, answer, seen, BatchesRig.WORKFLOW, states -> null, MemoryTracker.PRIORITIES);
    }

    /** A story stands in Doing once any of its issues does, else in the first state. */
    private static final org.fuin.porelo.planner.store.issues.StoryStates DOING_WINS =
            states -> states.contains("Doing") ? "Doing" : "Backlog";

    // Harm: a rule judging a circle on the blockers the window saw, not those the tracker holds
    // now, lets a link made meanwhile close one.
    @Test
    void theBoardShowsTheBlockersAndTheParentAsTheTrackerHoldsThemNow() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef story = rig.tracker.seed("Story", null);
        final Board held = board(List.of(), held(a, "Doing"), held(b, "Doing"));
        final Seen seen = rig.seen(a, b, story);
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(b));
        rig.tracker.asPerson(b, entry -> entry.parent = story);

        final Board shown = read(held, seen, a, b).board();

        assertThat(shown.issue(a.value()).orElseThrow().blockedBy())
                .as("a is blocked by b now")
                .containsExactly(b.value());
        assertThat(shown.issue(b.value()).orElseThrow().parent())
                .as("b has the story as its parent now")
                .isEqualTo(story.value());
    }

    // Harm: a blocker the board does not hold told as one of its blockers, so a rule judges a link
    // the board keeps as a wait.
    @Test
    void aBlockerOffTheBoardStaysOutOfTheBlockersAndOneOnItStays() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef out = rig.tracker.seed("Out", null);
        final Board held = board(List.of(), held(a, "Doing"), held(b, "Doing"));
        final Seen seen = rig.seen(a, b, out);
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(b));
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(out));

        final Board shown = read(held, seen, a).board();

        assertThat(shown.issue(a.value()).orElseThrow().blockedBy())
                .as("only the blocker the board holds")
                .containsExactly(b.value());
    }

    // Harm: a state judged from the board held lets a rule allow a move out of a state the item
    // left meanwhile.
    @Test
    void theBoardShowsTheStateTheTrackerHoldsNow() {
        final IssueRef moved = rig.tracker.seed("Moved", "Doing");
        final IssueRef closed = rig.tracker.seed("Closed", "Doing");
        final IssueRef rejected = rig.tracker.seed("Rejected", "Doing");
        final Board held =
                board(
                        List.of(),
                        held(moved, "Doing"),
                        held(closed, "Doing"),
                        held(rejected, "Doing"));
        final Seen seen = rig.seen(moved, closed, rejected);
        rig.tracker.asPerson(moved, entry -> entry.column = "Backlog");
        rig.tracker.asPerson(
                closed,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.COMPLETED;
                });
        rig.tracker.asPerson(
                rejected,
                entry -> {
                    entry.open = false;
                    entry.closeReason = CloseReason.NOT_PLANNED;
                });

        final Board shown = read(held, seen, moved, closed, rejected).board();

        assertThat(shown.issue(moved.value()).orElseThrow().state())
                .as("the column now")
                .isEqualTo("Backlog");
        assertThat(shown.issue(closed.value()).orElseThrow().state())
                .as("closed under an open column, the column is the truth")
                .isEqualTo("Doing");
        assertThat(shown.issue(rejected.value()).orElseThrow().state())
                .as("closed as not planned under an open column, the column too")
                .isEqualTo("Doing");
    }

    // Harm: a story shown with the issues the window saw lets a close pass over an issue added
    // meanwhile.
    @Test
    void aStoryShowsItsIssuesAsHeldNowAndKeepsThoseOnlyItsBodyNames() {
        final IssueRef story = rig.tracker.seed("Story", null);
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef y = rig.tracker.seed("Y", "Doing");
        final IssueRef also = rig.tracker.seed("Also", "Doing");
        rig.tracker.asPerson(story, entry -> entry.children.add(x));
        rig.tracker.asPerson(x, entry -> entry.parent = story);
        final Seen seen = rig.seen(story, x, y, also);
        final Story heldStory =
                new Story(
                        story.value(),
                        "Story",
                        "Doing",
                        "High",
                        null,
                        List.of(x.value(), also.value()),
                        "Text",
                        null);
        final Board held =
                board(List.of(heldStory), held(x, "Doing"), held(y, "Doing"), held(also, "Doing"));
        rig.tracker.asPerson(story, entry -> entry.children.add(y));
        rig.tracker.asPerson(y, entry -> entry.parent = story);

        final Board shown = read(held, seen, story, x, y).board();

        assertThat(shown.story(story.value()).orElseThrow().issues())
                .as("the children now, then the issue only the body names")
                .containsExactly(x.value(), y.value(), also.value());
    }

    @Test
    void aStoryWithNoIssueLeftShowsTheStateItsOwnColumnHoldsNow() {
        // Harm: a story moved on meanwhile is judged by the state it left, and moved again.
        final org.fuin.porelo.planner.store.Workflow workflow =
                new org.fuin.porelo.planner.store.Workflow(
                        List.of("Backlog", "Talking", "Doing", "Done"),
                        List.of(),
                        List.of("Done"),
                        List.of("Doing"));
        final IssueRef story = rig.tracker.seed("Story", "Talking");
        final Seen seen = rig.seen(story);
        final Board held =
                new Board(
                        new Revision("r"),
                        workflow,
                        List.of(
                                new Story(
                                        story.value(),
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of(),
                                        "Text",
                                        null)),
                        List.of(),
                        ProjectRepository.named(List.of("memory")));
        final IssueSet answer =
                rig.tracker.read(
                        new View.Issues(
                                List.of(story),
                                Set.of(Related.BLOCKERS, Related.CHILDREN, Related.PARENT)));

        final Board shown =
                new ReadDependencies(
                                held,
                                answer,
                                seen,
                                workflow,
                                states -> null,
                                MemoryTracker.PRIORITIES)
                        .board();

        assertThat(shown.story(story.value()).orElseThrow().state())
                .as("its column now")
                .isEqualTo("Talking");
    }

    @Test
    void anIssueOfAnotherRepositoryUnderAStoryIsShownUnderItsStoryWithoutAParent() {
        // Harm: an issue of another repository whose parent is the project's story is mapped
        // with that story as its parent, which the board refuses, so every save of it fails.
        final IssueRef story = rig.tracker.seed("Story", null);
        final IssueRef issue = rig.tracker.seed("Issue", "Doing");
        rig.tracker.asPerson(story, entry -> entry.children.add(issue));
        rig.tracker.asPerson(issue, entry -> entry.parent = story);
        final Seen read = rig.seen(story, issue);
        final Seen seen =
                new Seen(
                        Map.of(
                                "example-project#1", read.issue(story.value()),
                                "example-lib#1", read.issue(issue.value())));
        final Issue heldIssue =
                new Issue(
                        "example-lib#1",
                        "example-lib",
                        "Issue",
                        "Doing",
                        null,
                        List.of(),
                        null,
                        null,
                        "Text");
        final Story heldStory =
                new Story(
                        "example-project#1",
                        "Story",
                        "Doing",
                        "High",
                        null,
                        List.of("example-lib#1"),
                        "Text",
                        null);
        final Board held =
                new Board(
                        new Revision("r"),
                        BatchesRig.WORKFLOW,
                        List.of(heldStory),
                        List.of(heldIssue),
                        ProjectRepository.named(List.of("example-project", "example-lib")));

        assertThatCode(() -> read(held, seen, issue))
                .as("the read's board takes the issue")
                .doesNotThrowAnyException();
        final Issue shown = read(held, seen, issue).board().issue("example-lib#1").orElseThrow();

        assertThat(shown.parent())
                .as("the issue under a story has no issue as its parent")
                .isNull();
        assertThat(shown.state()).as("the issue's state as read now").isEqualTo("Doing");
    }

    // Harm: items the read did not reach shown changed make a rule judge on a guess.
    @Test
    void anItemNotReadStaysAsHeld() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final Issue heldB = held(b, "Doing");
        final Board held = board(List.of(), held(a, "Doing"), heldB);
        final Seen seen = rig.seen(a, b);
        rig.tracker.asPerson(b, entry -> entry.column = "Backlog");

        final Board shown = read(held, seen, a).board();

        assertThat(shown.issue(b.value()).orElseThrow()).as("b was not read").isEqualTo(heldB);
    }

    // Harm: an unlisted issue's links read from the board held, not the tracker, let a rule add
    // an issue that closes a circle made meanwhile.
    @Test
    void anUnlistedIssuesLinksComeFromTheRead() {
        final IssueRef out = rig.tracker.seed("Out", null);
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef parent = rig.tracker.seed("Parent", null);
        rig.tracker.asPerson(out, entry -> entry.blockedBy.add(b));
        rig.tracker.asPerson(out, entry -> entry.parent = parent);
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(out));
        final Board held = board(List.of(), held(a, "Doing"), held(b, "Doing"));
        final Seen seen = rig.seen(out, a, b, parent);

        final Dependencies.UnlistedLinks links = read(held, seen, out, a, b).unlisted(out.value());

        assertThat(links.parent()).as("its parent").isEqualTo(parent.value());
        assertThat(links.blockers()).as("its blockers").containsExactly(b.value());
        assertThat(links.blockersWhole()).as("read whole").isTrue();
        assertThat(links.blockedItems()).as("the item it blocks").containsExactly(a.value());
        assertThat(links.projectItems())
                .as("the items of the board")
                .containsExactlyInAnyOrder(a.value(), b.value());
    }

    // Harm: ranks that mix the items of the other kind or another priority give a new item a rank
    // that sorts wrongly.
    @Test
    void theRanksAreThoseOfTheItemsReadOfOneKindAndPriority() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef low = rig.tracker.seed("Low", "Doing");
        final IssueRef story = rig.tracker.seed("Story", null);
        final FieldName rank = new FieldName("Rank");
        final FieldName priority = new FieldName("Priority");
        rig.tracker.asPerson(
                a,
                entry -> {
                    entry.fields.put(rank, new FieldValue.Number(new BigDecimal(3)));
                    entry.fields.put(priority, new FieldValue.Option("High"));
                });
        rig.tracker.asPerson(
                b,
                entry -> {
                    entry.fields.put(rank, new FieldValue.Number(new BigDecimal(5)));
                    entry.fields.put(priority, new FieldValue.Option("High"));
                });
        rig.tracker.asPerson(
                low,
                entry -> {
                    entry.fields.put(rank, new FieldValue.Number(new BigDecimal(9)));
                    entry.fields.put(priority, new FieldValue.Option("Low"));
                });
        rig.tracker.asPerson(
                story,
                entry -> {
                    entry.type = "Story";
                    entry.fields.put(rank, new FieldValue.Number(new BigDecimal(4)));
                    entry.fields.put(priority, new FieldValue.Option("High"));
                });
        final Board held = board(List.of(), held(a, "Doing"), held(b, "Doing"), held(low, "Doing"));
        final Seen seen = rig.seen(a, b, low, story);

        final Dependencies read = read(held, seen, a, b, low, story);

        assertThat(read.ranks(false, "High"))
                .as("the high issues")
                .containsExactlyInAnyOrder(3.0, 5.0);
        assertThat(read.ranks(true, "High")).as("the high stories").containsExactly(4.0);
    }

    // Harm: a blocker closed at the tracker but standing in Doing shown as done lets a move pass
    // that the board refuses.
    @Test
    void aClosedIssueWithoutAColumnStandsInTheFirstState() {
        final IssueRef closed = rig.tracker.seed("Closed", "Doing");
        final Board held = board(List.of(), held(closed, "Doing"));
        final Seen seen = rig.seen(closed);
        rig.tracker.asPerson(
                closed,
                entry -> {
                    entry.column = null;
                    entry.open = false;
                    entry.closeReason = CloseReason.COMPLETED;
                });

        final Board shown = read(held, seen, closed).board();

        assertThat(shown.issue(closed.value()).orElseThrow().state())
                .as("no Status is the first state, whether open or closed")
                .isEqualTo("Backlog");
    }

    // Harm: a story's state judged as the window saw it lets a move pass over an issue of the
    // story that moved meanwhile.
    @Test
    void aStorysStateIsDerivedAgainFromItsIssuesAsReadNow() {
        final IssueRef story = rig.story("Story");
        final IssueRef x = rig.tracker.seed("X", "Backlog");
        final IssueRef also = rig.tracker.seed("Also", "Backlog");
        rig.tracker.asPerson(story, entry -> entry.children.add(x));
        rig.tracker.asPerson(x, entry -> entry.parent = story);
        final Seen seen = rig.seen(story, x, also);
        final Story heldStory =
                new Story(
                        story.value(),
                        "Story",
                        "Backlog",
                        "High",
                        null,
                        List.of(x.value(), also.value()),
                        "Text",
                        null);
        final Board held = board(List.of(heldStory), held(x, "Backlog"), held(also, "Backlog"));
        rig.tracker.asPerson(also, entry -> entry.column = "Doing");
        final IssueSet answer =
                rig.tracker.read(
                        new View.Issues(
                                List.of(story, x, also), Set.of(Related.CHILDREN, Related.PARENT)));

        final Board shown =
                new ReadDependencies(
                                held,
                                answer,
                                seen,
                                BatchesRig.WORKFLOW,
                                DOING_WINS,
                                MemoryTracker.PRIORITIES)
                        .board();

        assertThat(shown.story(story.value()).orElseThrow().state())
                .as("the issue only its body names moved into Doing, and the story with it")
                .isEqualTo("Doing");
    }

    // Harm: an unlisted issue checked against the read alone misses an item it blocks that the
    // read did not reach, and an item of the project the board does not place.
    @Test
    void anUnlistedIssueSeesEveryItemItBlocksAndEveryItemOfTheProject() {
        final IssueRef out = rig.tracker.seed("Out", null);
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef unplaced = rig.tracker.seed("Unplaced", "Doing");
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(out));
        final Board held = board(List.of(), held(a, "Doing"));
        final Seen seen = rig.seen(out, a, unplaced);

        final Dependencies.UnlistedLinks links = read(held, seen, out).unlisted(out.value());

        assertThat(links.blockedItems()).as("the item it blocks").containsExactly(a.value());
        assertThat(links.projectItems())
                .as("every item of the project, the unplaced one too")
                .containsExactlyInAnyOrder(a.value(), unplaced.value());
    }

    // Harm: a new item ranked only among the items a rule read sorts before items the read did
    // not reach.
    @Test
    void theRanksTakeTheItemsSeenThatTheReadDidNotReach() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final FieldName rank = new FieldName("Rank");
        rig.tracker.asPerson(
                a, entry -> entry.fields.put(rank, new FieldValue.Number(new BigDecimal(3))));
        rig.tracker.asPerson(
                b, entry -> entry.fields.put(rank, new FieldValue.Number(new BigDecimal(8))));
        final Board held = board(List.of(), held(a, "Doing"), held(b, "Doing"));
        final Seen seen = rig.seen(a, b);

        assertThat(read(held, seen, a).ranks(false, "Medium"))
                .as("the rank read and the rank seen")
                .containsExactlyInAnyOrder(3.0, 8.0);
    }
}
