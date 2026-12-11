package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;

/** Which refused group a caller that judges again gives up. */
class BoardSavesTest {

    private final List<String> forgotten = new ArrayList<>();

    private final CommandQueue queue =
            new CommandQueue() {
                @Override
                public CommandOutcome submit(final CommandGroup group) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void forget(final String group) {
                    forgotten.add(group);
                }
            };

    private static Command write(final String id) {
        return new Command.Write(
                id,
                "AB1",
                new Writes(Map.of("AB1", "Review"), Map.of()),
                Basis.none(),
                Recheck.none());
    }

    @Test
    void aGroupRefusedBeforeAnyOfItWasWrittenIsGivenUpAndItsRefusalThrown() {
        // Harm: the first try held beside the next one the same call writes.
        final StoreException.Changed changed = new StoreException.Changed(List.of("AB1"));
        assertThatThrownBy(
                        () ->
                                BoardSaves.givenUpWhenChanged(
                                        queue,
                                        "g1",
                                        new CommandOutcome.Refused(
                                                write("c1"), changed, false, List.of(), List.of()),
                                        false))
                .isSameAs(changed);
        final Moves.Refused rules = new Moves.Refused("MoveNotAllowed", "changed", Map.of());
        assertThatThrownBy(
                        () ->
                                BoardSaves.givenUpWhenChanged(
                                        queue,
                                        "g2",
                                        new CommandOutcome.Refused(
                                                write("c2"), rules, false, List.of(), List.of()),
                                        false))
                .as("the queue's own check of the rules, nothing written")
                .isSameAs(rules);
        assertThat(forgotten).containsExactly("g1", "g2");
    }

    @Test
    void aGroupPartOfWhichStandsOrMayStandIsKept() {
        // Harm: a group whose first command was written forgotten, so the call answers changed
        // instead of saved in part and the record of what stands is lost.
        final StoreException.Changed changed = new StoreException.Changed(List.of("AB1"));
        BoardSaves.givenUpWhenChanged(
                queue,
                "written",
                new CommandOutcome.Refused(
                        write("c2"), changed, false, List.of(write("c1")), List.of()),
                false);
        BoardSaves.givenUpWhenChanged(
                queue,
                "unknown",
                new CommandOutcome.Refused(write("c1"), changed, true, List.of(), List.of()),
                true);
        BoardSaves.givenUpWhenChanged(
                queue,
                "other",
                new CommandOutcome.Refused(
                        write("c1"),
                        new StoreException.Unreadable("porelo-store", "gone"),
                        false,
                        List.of(),
                        List.of()),
                true);
        assertThat(forgotten).as("none given up").isEmpty();
    }

    @Test
    void aStageThatJudgesWhatStandsANoOpGivesUpAGroupPartOfWhichStands() {
        // Harm: a stage's command never sent kept beside the one its next try sends again.
        final StoreException.Changed changed = new StoreException.Changed(List.of("AB4"));
        assertThatThrownBy(
                        () ->
                                BoardSaves.givenUpWhenChanged(
                                        queue,
                                        "stage",
                                        new CommandOutcome.Refused(
                                                write("c2"),
                                                changed,
                                                false,
                                                List.of(write("c1")),
                                                List.of()),
                                        true))
                .isSameAs(changed);
        assertThat(forgotten).containsExactly("stage");
    }
}
