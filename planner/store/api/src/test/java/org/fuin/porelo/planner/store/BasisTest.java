package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A caller's edit basis and the complete ids of refusals cannot change after construction. */
class BasisTest {

    @Test
    void aBasisKeepsTheVersionsSeenEvenWhenItsInputsAreChanged() {
        // Harm: mutable request data changes which edits a write is allowed to overwrite.
        final Version seen = new Version("seen");
        final Map<String, Version> input = new HashMap<>(Map.of("AB1", seen));
        final Basis basis = new Basis(input);
        input.clear();
        assertThat(basis.of("AB1")).as("the captured version").isEqualTo(seen);
        assertThat(basis.of("AB2")).as("a missing version stays missing").isNull();
        assertThat(Basis.none().items()).as("an empty basis").isEmpty();
        final Basis replaced = basis.with("AB1", new Version("new")).with("AB2", seen);
        assertThat(basis.items())
                .as("with leaves the original basis intact")
                .containsExactlyEntriesOf(Map.of("AB1", seen));
        assertThat(replaced.items())
                .as("with captures both replacements and additions")
                .containsExactlyInAnyOrderEntriesOf(Map.of("AB1", new Version("new"), "AB2", seen));
        assertThatThrownBy(() -> basis.items().clear())
                .as("the captured map cannot be changed")
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void refusalsKeepEveryIdAndCannotNameNoItem() {
        // Harm: an empty or mutable refusal hides which items must be reread before retrying.
        final List<String> ids = new ArrayList<>(List.of("AB1", "ST1"));
        final StoreException.Changed changed = new StoreException.Changed(ids);
        final StoreException.BasisIncomplete missing = new StoreException.BasisIncomplete(ids);
        ids.clear();
        assertThat(changed.ids()).as("changed targets are captured").containsExactly("AB1", "ST1");
        assertThat(missing.missing())
                .as("missing targets are captured")
                .containsExactly("AB1", "ST1");
        assertThatThrownBy(() -> changed.ids().clear())
                .as("changed ids are immutable")
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> missing.missing().clear())
                .as("missing ids are immutable")
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new StoreException.Changed(List.of()))
                .as("a change names a target")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StoreException.BasisIncomplete(List.of()))
                .as("incompleteness names a target")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** A board of one issue of no story and the given story under the issue's own id. */
    private static Board standingFor(final Version storyVersion) {
        final Issue issue =
                new Issue(
                                "porelo-planner#7",
                                "porelo-planner",
                                "Alone",
                                "Idea",
                                null,
                                List.of(),
                                null,
                                null,
                                "Text")
                        .withVersion(new Version("v1"));
        return new Board(
                new Revision("r1"),
                new Workflow(
                        List.of("Idea", "Finished"),
                        List.of(new Workflow.Phase("Open", List.of("Idea"))),
                        List.of("Finished")),
                List.of(
                        new Story(
                                        issue.id(),
                                        "Alone",
                                        "Idea",
                                        "",
                                        null,
                                        List.of(issue.id()),
                                        "",
                                        null)
                                .withVersion(storyVersion)),
                List.of(issue),
                new Work(Map.of(), List.of()),
                ProjectRepository.named(List.of("porelo-planner")));
    }

    @Test
    void aStoryStandingForItsOneIssueOfNoStoryIsThatIssue() {
        // Harm: the story a run of an issue of no story is worked under makes its id read as held
        // twice, so every order and save of the run is refused as changed, or the issue's version
        // drops out of the basis and a change by someone else is overwritten unchecked.
        final Board board = standingFor(new Version("v1"));

        final Basis basis = Basis.of(board);

        assertThat(basis.of("porelo-planner#7"))
                .as("the issue's version")
                .isEqualTo(new Version("v1"));
        basis.unchanged(board, java.util.Set.of("porelo-planner#7"));
        assertThatThrownBy(
                        () ->
                                new Basis(Map.of("porelo-planner#7", new Version("v0")))
                                        .unchanged(board, java.util.Set.of("porelo-planner#7")))
                .as("a change of the issue is still seen")
                .isInstanceOf(StoreException.Changed.class);
    }

    @Test
    void aStoryAtAnotherVersionThanTheIssueOfItsIdIsASecondItem() {
        // Harm: two items under one id read as one, so a write to either checks the other's
        // version.
        final Board board = standingFor(new Version("v2"));

        assertThat(Basis.of(board).of("porelo-planner#7")).as("held twice, left out").isNull();
        assertThatThrownBy(
                        () ->
                                new Basis(Map.of("porelo-planner#7", new Version("v1")))
                                        .unchanged(board, java.util.Set.of("porelo-planner#7")))
                .as("refused as held twice")
                .isInstanceOf(StoreException.Changed.class);
    }
}
