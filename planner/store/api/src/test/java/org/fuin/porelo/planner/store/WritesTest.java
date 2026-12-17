package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What one save writes, the reasons kept with the items it closes included. */
class WritesTest {

    private static final Writes.Reason WHY = new Writes.Reason("Finished", "Built.");

    @Test
    void anIssueStandingClosedAlreadyKeepsAReasonAndABadIdIsRefused() {
        // Harm: a reason whose comment failed after the close is refused on the retry, or a
        // comment goes to an item no id names.
        final Writes retry =
                new Writes(Map.of(), Map.of(), Map.of(), Map.of(), Map.of("PL1", WHY), Map.of());
        assertThat(retry.issueReasons()).containsOnlyKeys("PL1");
        assertThatThrownBy(
                        () ->
                                new Writes(
                                        Map.of(),
                                        Map.of(),
                                        Map.of(),
                                        Map.of(),
                                        Map.of(),
                                        Map.of("not a story", WHY)))
                .as("a story's reason names a story")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aReasonChecksItsTextAgainWhereItIsKept() {
        // Harm: a caller that skipped the move's check writes a broken or misleading comment.
        for (final String bad :
                List.of(
                        "",
                        "  ",
                        " padded",
                        "one\ntwo",
                        "bell\u0007",
                        "soft\u00ADhyphen",
                        "a".repeat(Writes.Reason.MOST + 1))) {
            assertThatThrownBy(() -> new Writes.Reason("Finished", bad))
                    .as("refused: " + bad.codePoints().boxed().toList())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new Writes.Reason(" ", "Built."))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new Writes.Reason("Finished", "a".repeat(Writes.Reason.MOST)).text())
                .hasSize(Writes.Reason.MOST);
    }

    @Test
    void writesThatKeepOnlyAReasonAreSomethingToSave() {
        // Harm: a reason whose comment failed after the close is dropped by the early return.
        final Writes only =
                new Writes(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of("ST1", WHY));
        assertThat(only.none()).isFalse();
        assertThat(only.reasons()).isTrue();
        assertThat(new Writes(Map.of(), Map.of()).none()).isTrue();
    }

    @Test
    void aMoveOfAnIssueItsTrackerDisagreesWithKeepsWhereItLeavesTheIssue() {
        // Harm: a move told written by its state alone though the issue stays closed under it, or
        // one left closed that was to reopen it.
        final Workflow workflow =
                new Workflow(
                        List.of("Idea", "Backlog", "Finished", "Rejected"),
                        List.of(),
                        List.of("Finished", "Rejected"));
        final Issue closedUnder =
                new Issue("AA1", "porelo", "One", "Backlog", "S", List.of(), null, null, "")
                        .withWarnings(List.of(Warning.closedUnderOpenState()));
        final Issue openUnder =
                new Issue("AA2", "porelo", "Two", "Finished", "S", List.of(), null, null, "")
                        .withWarnings(List.of(Warning.openUnderClosedState()));
        final Issue finished =
                new Issue("AA3", "porelo", "Three", "Finished", "S", List.of(), null, null, "");
        final Issue plain =
                new Issue("AA4", "porelo", "Four", "Backlog", "S", List.of(), null, null, "");
        final Board board =
                new Board(
                        new Revision("r"),
                        workflow,
                        List.of(),
                        List.of(closedUnder, openUnder, finished, plain),
                        new Work(Map.of(), List.of()),
                        ProjectRepository.named(List.of("porelo")));

        final Writes landed =
                new Writes(
                                Map.of(
                                        "AA1", "Idea",
                                        "AA2", "Rejected",
                                        "AA3", "Rejected",
                                        "AA4", "Idea"),
                                Map.of())
                        .landed(board);

        assertThat(landed.landings())
                .as("only the moves its new state alone does not show")
                .containsOnlyKeys("AA1", "AA2", "AA3")
                .containsEntry("AA1", new Writes.Landing(false, false))
                .containsEntry("AA2", new Writes.Landing(false, true))
                .containsEntry("AA3", new Writes.Landing(false, true));
        assertThat(
                        new Writes(Map.of("AA1", "Backlog"), Map.of())
                                .landed(board)
                                .landings()
                                .get("AA1"))
                .as("a move into its own state reopens it")
                .isEqualTo(new Writes.Landing(true, false));
        assertThat(landed.only("AA1").landings()).as("kept with its item").containsKey("AA1");
    }

    @Test
    void anIssuesPlanIsSomethingToSaveKeptWithItsItemAndChecked() {
        // Harm: a write of a plan's claim alone taken as nothing to save, or split off its item, so
        // the release runs with its issues unclaimed.
        final Writes writes = Writes.plans(Map.of("AA1", "host-1/plan-2", "AA2", ""));

        assertThat(writes.none()).as("a plan alone is written").isFalse();
        assertThat(writes.targets()).containsExactly("AA1", "AA2");
        assertThat(writes.only("AA2").plans())
                .as("an empty text clears")
                .isEqualTo(Map.of("AA2", ""));
        assertThat(writes.only("AA2").only("AA1").none()).isTrue();
        assertThatThrownBy(() -> Writes.plans(Map.of("AA1", " host-1/plan-2")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Writes.plans(Map.of("AA1", "host-1/plan-2\nmore")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
