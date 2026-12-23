package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

class FreedBlockersTest {

    @Test
    void aBlockerWhoseBuildingEndsFreesEveryIssueItBlocksInTheSameGroup() {
        // Harm: an issue blocked by one whose building ended waits for the blocker's reading, its
        // rework and the person's review before its own work may start.
        for (final String to : List.of("Reading", "Review")) {
            final List<Command> commands =
                    FreedBlockers.of(board(), new Writes(Map.of("AA1", to), Map.of()), "g", 1);
            assertThat(commands)
                    .as("a move of the blocker from Building into %s", to)
                    .containsExactly(
                            new Command.SetBlockers(
                                    "g/1", "AA2", List.of(), basis("AA2"), Recheck.none()),
                            new Command.SetBlockers(
                                    "g/2", "AA3", List.of("AA9"), basis("AA3"), Recheck.none()));
        }
    }

    @Test
    void noOtherMoveChangesALink() {
        // Harm: a link removed by a move that did not end the blocker's building, or put back by
        // a blocker sent back to building, frees or holds work against what the person set.
        final Board building = board();
        final Board reading = moved(building, "AA1", "Reading");
        final Map<String, Board> boards =
                Map.of(
                        "into Backlog", building,
                        "into Finished from Building", building,
                        "into Reworking from Building, which stands after the review", building,
                        "out of Reading into Review", reading,
                        "back into Building", reading);
        final Map<String, String> targets =
                Map.of(
                        "into Backlog", "Backlog",
                        "into Finished from Building", "Finished",
                        "into Reworking from Building, which stands after the review", "Reworking",
                        "out of Reading into Review", "Review",
                        "back into Building", "Building");
        for (final String name : boards.keySet()) {
            assertThat(
                            FreedBlockers.of(
                                    boards.get(name),
                                    new Writes(Map.of("AA1", targets.get(name)), Map.of()),
                                    "g",
                                    0))
                    .as("a move %s", name)
                    .isEmpty();
        }
        assertThat(
                        FreedBlockers.of(
                                building, new Writes(Map.of("AA2", "Building"), Map.of()), "g", 0))
                .as("a move of an issue that blocks nothing")
                .isEmpty();
    }

    @Test
    void aWorkflowWithoutAMeasuredStateOrWithoutAReviewRemovesNoLink() {
        // Harm: a link removed where the workflow does not say when building ends.
        final Workflow whole = board().workflow();
        for (final Workflow told :
                List.of(
                        new Workflow(
                                whole.states(),
                                whole.phases(),
                                whole.closed(),
                                List.of(),
                                whole.boxes(),
                                whole.working(),
                                whole.review()),
                        new Workflow(
                                whole.states(),
                                whole.phases(),
                                whole.closed(),
                                whole.measured(),
                                whole.boxes(),
                                whole.working(),
                                null))) {
            assertThat(
                            FreedBlockers.of(
                                    with(board(), told),
                                    new Writes(Map.of("AA1", "Review"), Map.of()),
                                    "g",
                                    0))
                    .as("measured %s, review %s", told.measured(), told.review())
                    .isEmpty();
        }
    }

    private static Board with(final Board board, final Workflow workflow) {
        return new Board(
                board.revision(), workflow, board.stories(), board.issues(), board.repositories());
    }

    @Test
    void aRunsSaveOfTheBlockerAndTheBlockedIssueKeepsTheLinkOnTheBlockedIssuesJudgedVersion() {
        // Harm: a run's freed link judged on anything but the version the save saw of the blocked
        // issue, so the store cannot tell the run's own move from another person's change of the
        // blockers.
        final Board judged = board();

        final CommandGroup group =
                RunCommands.group(
                        "g",
                        true,
                        new Writes(Map.of("AA1", "Review", "AA2", "Building"), Map.of()),
                        org.fuin.porelo.planner.store.Basis.of(judged),
                        Recheck.none(),
                        judged);

        assertThat(group.commands())
                .extracting(Command::id)
                .as("the moves first, the links after them")
                .containsExactly("g/0", "g/1", "g/2", "g/3");
        assertThat(group.commands().get(3))
                .isEqualTo(
                        new Command.SetBlockers(
                                "g/3", "AA3", List.of("AA9"), basis("AA3"), Recheck.none()));
        assertThat(group.commands().get(2))
                .as("the link of the issue the run moved too")
                .isEqualTo(
                        new Command.SetBlockers(
                                "g/2", "AA2", List.of(), basis("AA2"), Recheck.none()));
    }

    @Test
    void anIssueARunningPlanHoldsKeepsItsLinkUntilTheBlockerStandsInReviewOrIsClosed() {
        // Harm: a plan's blocked issue starts while its blocker's reading may still send it back,
        // whoever moves the blocker.
        final Board building = marked(board(), "AA2");
        final Board reading =
                marked(WorkRunSupport.changed(board(), "AA1", i -> i.withState("Reading")), "AA2");

        assertThat(freed(building, "Reading")).as("the building's end").containsExactly("AA3");
        assertThat(freed(building, "Review")).containsExactly("AA2", "AA3");
        assertThat(freed(reading, "Review")).as("the reading's end").containsExactly("AA2");
        assertThat(freed(reading, "Finished")).as("closed").containsExactly("AA2");
    }

    @Test
    void anIssueARunningPlanHoldsLosesItsLinkOnceTheBlockerPassesReviewAndNotByARework() {
        // Harm: the issue waits for good on a blocker past review, or starts on work sent back.
        final Board building = marked(later(board()), "AA2");
        final Board rework =
                marked(
                        WorkRunSupport.changed(later(board()), "AA1", i -> i.withState("Rework")),
                        "AA2");

        assertThat(freed(building, "Finishing")).as("straight past review").contains("AA2");
        assertThat(freed(rework, "Finishing")).as("out of rework").containsExactly("AA2");
        assertThat(freed(building, "Rework")).as("into rework").doesNotContain("AA2");
    }

    /** The board with an unmeasured and a measured open state after review. */
    private static Board later(final Board board) {
        final Workflow given = board.workflow();
        final List<String> states = new java.util.ArrayList<>(given.states());
        states.addAll(states.indexOf("Review") + 1, List.of("Rework", "Finishing"));
        return with(
                board,
                new Workflow(
                        states,
                        given.phases(),
                        given.closed(),
                        List.of("Building", "Reading", "Review", "Finishing"),
                        given.boxes(),
                        given.working(),
                        given.review()));
    }

    /** The issues that lose their link to AA1 when it moves into the state. */
    private static List<String> freed(final Board board, final String to) {
        return FreedBlockers.of(board, new Writes(Map.of("AA1", to), Map.of()), "g", 0).stream()
                .map(command -> ((Command.SetBlockers) command).issue())
                .toList();
    }

    private static Board marked(final Board board, final String id) {
        return WorkRunSupport.changed(board, id, i -> i.withPlan("host-1/plan-1"));
    }

    private static org.fuin.porelo.planner.store.Basis basis(final String id) {
        return new org.fuin.porelo.planner.store.Basis(
                Map.of(id, board().issue(id).orElseThrow().version()));
    }

    /** AA1 in Building blocks AA2 and AA3; AA3 is blocked by AA9 as well. */
    private static Board board() {
        final Board source = NextStepTest.board("Backlog", "Finished");
        final Workflow given = source.workflow();
        return new Board(
                source.revision(),
                new Workflow(
                        given.states(),
                        given.phases(),
                        given.closed(),
                        List.of("Building", "Reading", "Review"),
                        given.boxes(),
                        given.working(),
                        given.review()),
                List.of(
                        new Story(
                                "ST1",
                                "Story",
                                "Building",
                                "High",
                                null,
                                List.of("AA1", "AA2", "AA3", "AA9"),
                                "",
                                null)),
                List.of(
                        issue("AA1", "Building", List.of()),
                        issue("AA2", "Backlog", List.of("AA1")),
                        issue("AA3", "Backlog", List.of("AA1", "AA9")),
                        issue("AA9", "Backlog", List.of())),
                source.repositories());
    }

    private static Board moved(final Board board, final String id, final String state) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(i -> i.id().equals(id) ? i.withState(state) : i)
                        .toList(),
                board.repositories());
    }

    private static Issue issue(final String id, final String state, final List<String> blockedBy) {
        return new Issue(id, "alpha", id, state, null, blockedBy, null, null, "");
    }
}
