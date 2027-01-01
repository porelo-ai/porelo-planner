package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.IssueWrites.Difference;
import org.fuin.porelo.planner.analysis.IssueWrites.Known;
import org.fuin.porelo.planner.analysis.IssueWrites.Part;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What a person changed in an issue since its analysis began. */
class DifferencesTest {

    private static final String BEGAN =
            "Covers.\n\n## Plan\n\nOld.\n\n## Acceptance\n\nIt opens.\n\n## To be checked\n\n- a\n";

    private static final Map<Part, String> WRITES =
            IssueWrites.parts(
                    new Result.IssueAnalysis(
                            "i1", "AA1", "New.", "M", 60, List.of("b", "c"), "It closes."));

    private static List<Difference> of(
            final String text,
            final @Nullable String size,
            final @Nullable Double estimate,
            final Map<Part, String> own,
            final @Nullable Double exact) {
        final Issue issue =
                new Issue(
                        "AA1",
                        "alpha",
                        "Another title",
                        "Done",
                        size,
                        List.of(),
                        null,
                        null,
                        text,
                        Worker.AGENT,
                        Risk.ORDINARY,
                        estimate,
                        null);
        final Board board =
                new Board(
                        new Revision("r2"),
                        new Workflow(List.of("Backlog", "Done"), List.of(), List.of()),
                        List.of(),
                        List.of(issue),
                        ProjectRepository.named(List.of("alpha")));
        final Story.Issue began =
                new Story.Issue("AA1", "Issue", "alpha", BEGAN, "S", 30, "v1", exact);
        return Differences.of(board, Map.of("AA1", WRITES), Map.of("AA1", new Known(began, own)));
    }

    private static List<String> words(final List<Difference> differences) {
        return differences.stream().map(Difference::words).toList();
    }

    // Harm: a person's own text, size or estimate is replaced without a word.
    @Test
    void eachChangedPartIsNamedAndASizeAndAnEstimateWithBothValues() {
        final String text =
                BEGAN.replace("Old.", "Mine.")
                        .replace("It opens.", "It stays open.")
                        .replace("- a", "- mine");

        assertThat(words(of(text, "L", 45.0, Map.of(), null)))
                .containsExactly(
                        "AA1: estimate 45 min, the analysis writes 60 min",
                        "AA1: size L, the analysis writes M",
                        "AA1: its plan",
                        "AA1: its acceptance",
                        "AA1: its points to be checked");
        assertThat(words(of("Covers.\n", null, null, Map.of(), null)))
                .as("taken out")
                .containsExactly(
                        "AA1: no estimate, the analysis writes 60 min",
                        "AA1: no size, the analysis writes M",
                        "AA1: its plan",
                        "AA1: its acceptance",
                        "AA1: its points to be checked");
    }

    // Harm: the person is asked about changes nobody made, and answers yes without reading.
    @Test
    void aMoveATitleTheOwnSaveAndOtherLineEndsAreNoChange() {
        assertThat(of(BEGAN, "S", 30.0, Map.of(), null)).as("moved and renamed").isEmpty();
        assertThat(of(BEGAN.replace("\n", "\r\n"), "S", 30.0, Map.of(), null))
                .as("other line ends")
                .isEmpty();
        assertThat(
                        of(
                                BEGAN.replace("Old.", "New.").replace("- a", "- b\n- c\n"),
                                "M",
                                60.0,
                                Map.of(),
                                null))
                .as("what it writes")
                .isEmpty();
        assertThat(
                        of(
                                BEGAN.replace("Old.", "Before."),
                                "L",
                                90.0,
                                Map.of(Part.PLAN, "Before.", Part.SIZE, "L", Part.ESTIMATE, "90"),
                                null))
                .as("what it wrote itself")
                .isEmpty();
    }

    // Harm: the person is asked whether the plan the acceptance itself wrote may be written over,
    // only because its heading stands there as text.
    @Test
    void aPlanWrittenWithItsHeadingAsTextIsNoChange() {
        assertThat(
                        of(
                                BEGAN.replace("Old.", "Add:\n\n\\## How they belong together"),
                                "S",
                                30.0,
                                Map.of(Part.PLAN, "Add:\n\n## How they belong together"),
                                null))
                .isEmpty();
    }

    // Harm: a change of less than a minute is written over unseen, or shown as none.
    @Test
    void anEstimateIsComparedExactlyAndShownRoundedUnlessBothWouldReadAlike() {
        assertThat(words(of(BEGAN, "S", 30.4, Map.of(), null)))
                .containsExactly("AA1: estimate 30 min, the analysis writes 60 min");
        assertThat(words(of(BEGAN, "S", 60.4, Map.of(), null)))
                .containsExactly("AA1: estimate 60.4 min, the analysis writes 60 min");
        assertThat(of(BEGAN, "S", 30.4, Map.of(), 30.4)).as("as it began").isEmpty();
        assertThat(of(BEGAN, "S", 30.4, Map.of(), null).getFirst().key())
                .as("another value, another key")
                .isNotEqualTo(of(BEGAN, "S", 30.3, Map.of(), null).getFirst().key());
    }
}
