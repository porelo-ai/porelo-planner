package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A window's write in the merge's terms, and back. */
class CommandWritesTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Ready", "Building", "Done", "Rejected"),
                    List.of(),
                    List.of("Done", "Rejected"));

    private static Command.Write write(final Writes writes) {
        return new Command.Write("c1", "PL1", writes, Basis.none(), Recheck.none());
    }

    @Test
    void aMoveIntoTheSecondClosedStateClosesTheIssueAsNotPlanned() {
        // Harm: a rejection merged as a plain close, so GitHub shows it completed.
        final MergeTargets targets =
                CommandWrites.targets(
                        write(new Writes(Map.of("PL1", "Rejected"), Map.of())), false, WORKFLOW);

        assertThat(targets.state())
                .as("a closed state is the issue's status too")
                .isEqualTo(new MergeTargets.State("Rejected", false, true));
        assertThat(
                        CommandWrites.targets(
                                        write(new Writes(Map.of("PL1", "Building"), Map.of())),
                                        false,
                                        WORKFLOW)
                                .state())
                .as("an open state is the issue's status")
                .isEqualTo(new MergeTargets.State("Building", true, false));
    }

    @Test
    void theWritesLeftKeepTheCommandsOwnValues() {
        // Harm: a merged write sending another value than the person chose, or a worker turned
        // around.
        final Writes writes =
                new Writes(
                        Map.of("PL1", "Rejected"),
                        Map.of(),
                        Map.of("PL1", Worker.MANUAL),
                        Map.of(),
                        Map.of("PL1", new Writes.Reason("Rejected", "Not needed after all.")),
                        Map.of());
        final Command.Write write = write(writes);

        assertThat(CommandWrites.writes(CommandWrites.targets(write, false, WORKFLOW), write))
                .isEqualTo(writes);
    }

    @Test
    void aPlaceWhoseNameIsNoPlainWordIsNamedByItsKindAlone() {
        // Harm: a field name another chose carried as free words to the owner account.
        assertThat(
                        CommandWrites.names(
                                new TreeSet<>(
                                        List.of(
                                                Place.STATE,
                                                Place.field("Size"),
                                                Place.field("Risk‮!")))))
                .containsExactlyInAnyOrder("STATE", "FIELD:Size", "FIELD");
    }

    @Test
    void aCloseWhoseReasonOnTheTrackerIsNotTheOneItLandsOnIsNeverToldDoneByTheBoard() {
        // Harm: a move into Rejected told done because the board shows the state, while GitHub
        // has the issue closed as completed, so it counts as built.
        final Writes.Landing landing = new Writes.Landing(false, true);
        final Command.Write reject =
                write(
                        new Writes(
                                Map.of("PL1", "Rejected"),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of("PL1", landing)));
        final Board board =
                new Board(
                        new Revision("r"),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        "PL1",
                                        "porelo",
                                        "One",
                                        "Rejected",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "")),
                        new Work(Map.of(), List.of()),
                        ProjectRepository.named(List.of("porelo")));

        assertThat(CommandWrites.decide(reject, null, item("completed"), board, WORKFLOW))
                .as("closed as completed")
                .isEqualTo(new CommandWrites.Conflict(List.of("ITEM")));
        assertThat(CommandWrites.decide(reject, null, item("not_planned"), board, WORKFLOW))
                .as("closed as not planned, as it was to be")
                .isInstanceOf(CommandWrites.Done.class);
    }

    private static ItemView item(final @Nullable String stateReason) {
        return new ItemView(
                "PVTI_1",
                "I_1",
                "porelo",
                1,
                "One",
                "",
                false,
                stateReason,
                Map.of("Status", "Rejected"),
                List.of(),
                null,
                List.of(),
                List.of(),
                URI.create("https://github.com/example-org/porelo/issues/1"),
                Instant.parse("2026-11-20T10:00:00Z"),
                false,
                List.of(),
                0,
                null,
                null,
                0,
                0,
                false,
                0,
                0);
    }
}
