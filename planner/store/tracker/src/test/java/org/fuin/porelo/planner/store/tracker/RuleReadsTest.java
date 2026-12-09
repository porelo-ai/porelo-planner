package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Recheck;
import org.junit.jupiter.api.Test;

/** The rules' read comes to one view of issues with their related issues, or to none. */
class RuleReadsTest {

    private final BatchesRig rig = new BatchesRig();

    private static Recheck needing(final Set<Recheck.Need> needs, final IssueRef... from) {
        return new Recheck(
                needs,
                java.util.Arrays.stream(from)
                        .map(IssueRef::value)
                        .collect(java.util.stream.Collectors.toSet()),
                d -> {});
    }

    // Harm: a rule that needs nothing and still reads costs a call for no judgment.
    @Test
    void aRuleThatNeedsNothingReadsNothing() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final Seen seen = rig.seen(a);

        final Optional<View.Issues> view =
                RuleReads.view(
                        List.of(Recheck.none(), needing(Set.of(), a)),
                        seen,
                        Map.of(),
                        BatchesRig.board(seen));

        assertThat(view).as("no view").isEmpty();
    }

    // Harm: a blockers' rule that misses a blocker further along the chain judges a circle it
    // cannot see.
    @Test
    void theBlockerChainIsInTheViewWithItsBlockersAsRelated() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        final IssueRef d = rig.tracker.seed("D", "Doing");
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(b));
        rig.tracker.asPerson(b, entry -> entry.blockedBy.add(c));
        final Seen seen = rig.seen(a, b, c, d);

        final View.Issues view =
                RuleReads.view(
                                List.of(needing(Set.of(Recheck.Need.BLOCKERS), a)),
                                seen,
                                Map.of(),
                                BatchesRig.board(seen))
                        .orElseThrow();

        assertThat(view.refs())
                .as("the issue and the chain, not the unrelated one")
                .containsExactlyInAnyOrder(a, b, c);
        assertThat(view.with()).as("with its blockers").containsExactly(Related.BLOCKERS);
    }

    // Harm: blockers a save plans but the tracker does not hold yet leave a circle through them
    // unseen.
    @Test
    void theBlockersASaveWillSetAreWalkedToo() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        final IssueRef c = rig.tracker.seed("C", "Doing");
        rig.tracker.asPerson(b, entry -> entry.blockedBy.add(c));
        final Seen seen = rig.seen(a, b, c);

        final View.Issues view =
                RuleReads.view(
                                List.of(needing(Set.of(Recheck.Need.BLOCKERS), a)),
                                seen,
                                Map.of(a.value(), List.of(b.value())),
                                BatchesRig.board(seen))
                        .orElseThrow();

        assertThat(view.refs())
                .as("a, the planned blocker and its blocker")
                .containsExactlyInAnyOrder(a, b, c);
    }

    // Harm: a story's rule judging a story without its issues closes it with work left.
    @Test
    void aStoriesIssuesAreInTheViewWithTheirParentAndChildren() {
        final IssueRef story = rig.tracker.seed("Story", null);
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef y = rig.tracker.seed("Y", "Doing");
        final IssueRef z = rig.tracker.seed("Z", "Doing");
        rig.tracker.asPerson(story, entry -> entry.children.addAll(List.of(x, y)));
        rig.tracker.asPerson(x, entry -> entry.parent = story);
        rig.tracker.asPerson(y, entry -> entry.parent = story);
        final Seen seen = rig.seen(story, x, y, z);

        final View.Issues view =
                RuleReads.view(
                                List.of(
                                        needing(
                                                Set.of(
                                                        Recheck.Need.STORY_ISSUES,
                                                        Recheck.Need.PARENT),
                                                story,
                                                x),
                                        Recheck.none()),
                                seen,
                                Map.of(),
                                BatchesRig.board(seen))
                        .orElseThrow();

        assertThat(view.refs())
                .as("the story, its issues and the parent of x")
                .containsExactlyInAnyOrder(story, x, y);
        assertThat(view.with())
                .as("children and parent")
                .containsExactlyInAnyOrder(Related.CHILDREN, Related.PARENT);
    }

    // Harm: an issue a rule needs that the board does not hold is judged as the window never saw
    // it, so the rule misses its links.
    @Test
    void anIdTheWindowDidNotSeeIsReadByItsReference() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final Seen seen = rig.seen(a);
        final Recheck recheck =
                new Recheck(Set.of(Recheck.Need.BLOCKERS), Set.of(a.value(), "memory#99"), d -> {});

        final View.Issues view =
                RuleReads.view(List.of(recheck), seen, Map.of(), BatchesRig.board(seen))
                        .orElseThrow();

        assertThat(view.refs())
                .as("the issue seen and the one read by its reference")
                .containsExactlyInAnyOrder(a, new IssueRef("memory#99"));
    }

    // Harm: a view the tracker answers in more than one call defeats its purpose.
    @Test
    void theViewIsOneReadOfTheTracker() {
        final IssueRef a = rig.tracker.seed("A", "Doing");
        final IssueRef b = rig.tracker.seed("B", "Doing");
        rig.tracker.asPerson(a, entry -> entry.blockedBy.add(b));
        final Seen seen = rig.seen(a, b);
        final CountingTracker counted = new CountingTracker(rig.tracker);

        final IssueSet answer =
                counted.read(
                        RuleReads.view(
                                        List.of(needing(Set.of(Recheck.Need.BLOCKERS), a)),
                                        seen,
                                        Map.of(),
                                        BatchesRig.board(seen))
                                .orElseThrow());

        assertThat(counted.reads()).as("one read").hasSize(1);
        assertThat(answer.issues()).as("the blocker came with it").containsKeys(a, b);
    }

    // Harm: a story's rule that reads only the sub-issues judges the story without the issues
    // its body names, and a parent story without its other issues.
    @Test
    void aStorysIssuesTheBodyNamesAndAParentStorysIssuesAreRead() {
        final IssueRef story = rig.story("Story");
        final IssueRef x = rig.tracker.seed("X", "Doing");
        final IssueRef also = rig.tracker.seed("Also", "Doing");
        rig.tracker.asPerson(story, entry -> entry.children.add(x));
        rig.tracker.asPerson(x, entry -> entry.parent = story);
        final Seen seen = rig.seen(story, x, also);
        final org.fuin.porelo.planner.store.Board seenBoard = BatchesRig.board(seen);
        final org.fuin.porelo.planner.store.Story held =
                seenBoard.story(story.value()).orElseThrow();
        final org.fuin.porelo.planner.store.Board board =
                new org.fuin.porelo.planner.store.Board(
                        seenBoard.revision(),
                        seenBoard.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                        held.id(),
                                        held.title(),
                                        held.state(),
                                        held.priority(),
                                        held.size(),
                                        List.of(x.value(), also.value()),
                                        held.description(),
                                        held.link())),
                        seenBoard.issues(),
                        seenBoard.work(),
                        seenBoard.repositories());

        final View.Issues ofStory =
                RuleReads.view(
                                List.of(needing(Set.of(Recheck.Need.STORY_ISSUES), story)),
                                seen,
                                Map.of(),
                                board)
                        .orElseThrow();
        final View.Issues ofParent =
                RuleReads.view(
                                List.of(needing(Set.of(Recheck.Need.PARENT), x)),
                                seen,
                                Map.of(),
                                board)
                        .orElseThrow();

        assertThat(ofStory.refs())
                .as("the sub-issue and the issue only the body names")
                .contains(x, also);
        assertThat(ofParent.refs())
                .as("the parent story and its other issue")
                .contains(story, also);
    }
}
