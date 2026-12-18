package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class PlanningStoreWriteTest {

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Ready", "Building"), List.of(), List.of())
                            .marked(List.of("Building"), null),
                    List.of(),
                    List.of(),
                    new Work(Map.of(), List.of()));

    /** A store that writes each command alone, answering each as told. */
    private static class Fake implements PlanningStore {

        final List<String> calls = new ArrayList<>();

        Function<Command, Written> onWrite = command -> new Written.Done(null, null);

        @Override
        public Board board() {
            return BOARD;
        }

        @Override
        public Board refresh() {
            return BOARD;
        }

        @Override
        public Written writeAlone(final Command command) {
            calls.add("write " + command.id());
            return onWrite.apply(command);
        }
    }

    private static Command.Write move(final String id, final String issue) {
        return move(id, issue, Recheck.none());
    }

    private static Command.Write move(final String id, final String issue, final Recheck rule) {
        return new Command.Write(
                id, issue, new Writes(Map.of(issue, "Building"), Map.of()), Basis.none(), rule);
    }

    private static GroupWritten write(final Fake store, final Command... commands) {
        final CommandGroup group = new CommandGroup("g1", List.of(commands));
        return store.write(store.judgment(group), group.commands());
    }

    @Test
    void aConflictOnOneOfThreeIndependentMovesLetsTheOtherTwoBeWritten() {
        // Harm: one item changed by another writer keeps the person's moves of other items unsaved.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command.id().equals("c2")
                                ? new Written.Conflict(List.of("STATE"))
                                : new Written.Done(null, null);

        final GroupWritten written =
                write(store, move("c1", "AA1"), move("c2", "AB2"), move("c3", "AC3"));

        assertThat(written.commands())
                .as("each command answered on its own")
                .containsExactly(
                        new CommandWritten.Done("c1", null),
                        new CommandWritten.Conflict("c2", List.of("STATE")),
                        new CommandWritten.Done("c3", null));
        assertThat(store.calls)
                .as("the move after the conflict is sent")
                .containsExactly("write c1", "write c2", "write c3");
    }

    @Test
    void aCommandOnTheItemThatConflictedIsNeverSent() {
        // Harm: a second write of an item written over a change the owner account must decide.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command.id().equals("c1")
                                ? new Written.Conflict(List.of("STATE"))
                                : new Written.Done(null, null);

        final GroupWritten written =
                write(store, move("c1", "AA1"), move("c2", "AA1"), move("c3", "AB2"));

        assertThat(written.commands())
                .as("the second command on the item waits on the first")
                .containsExactly(
                        new CommandWritten.Conflict("c1", List.of("STATE")),
                        new CommandWritten.NotSent("c2"),
                        new CommandWritten.Done("c3", null));
        assertThat(store.calls).as("nothing sent for the item").doesNotContain("write c2");
    }

    @Test
    void aCommandWhoseRuleReadsBeyondItsItemIsNeverSentAfterAConflict() {
        // Harm: a story closed by a rule that read an issue whose move did not stand.
        final Fake store = new Fake();
        store.onWrite =
                command ->
                        command.id().equals("c1")
                                ? new Written.Conflict(List.of("STATE"))
                                : new Written.Done(null, null);
        final Recheck readsIssues =
                new Recheck(Set.of(Recheck.Need.STORY_ISSUES), Set.of("AB2"), found -> {});

        final GroupWritten written =
                write(store, move("c1", "AA1"), move("c2", "AB2", readsIssues));

        assertThat(written.commands())
                .as("the rule may have read the item that conflicted")
                .containsExactly(
                        new CommandWritten.Conflict("c1", List.of("STATE")),
                        new CommandWritten.NotSent("c2"));
        assertThat(store.calls).as("only the first sent").containsExactly("write c1");
    }

    @Test
    void aFailureThatMayHaveWrittenIsUnknownAndNothingAfterItIsSent() {
        // Harm: a command that may stand sent again unseen, or later ones written past a failure
        // whose effect is not known.
        final Fake store = new Fake();
        final IllegalStateException cut = new IllegalStateException("marker");
        store.onWrite =
                command -> {
                    if (command.id().equals("c1")) {
                        throw cut;
                    }
                    return new Written.Done(null, null);
                };

        final GroupWritten written =
                write(store, move("c1", "AA1"), move("c2", "AB2"), move("c3", "AC3"));

        assertThat(written.commands())
                .as("the failed one unknown, the rest unsent")
                .containsExactly(
                        new CommandWritten.Unknown("c1", cut),
                        new CommandWritten.NotSent("c2"),
                        new CommandWritten.NotSent("c3"));
        assertThat(store.calls).as("nothing after the failure").containsExactly("write c1");
    }

    @Test
    void aRefusalBeforeWritingIsFailedForCertain() {
        // Harm: a command refused before it wrote held as if it might stand.
        final Fake store = new Fake();
        final StoreException.NotSavable refused =
                new StoreException.NotSavable("porelo-lib", "marker");
        store.onWrite =
                command -> {
                    throw refused;
                };

        final GroupWritten written = write(store, move("c1", "AA1"), move("c2", "AB2"));

        assertThat(written.commands())
                .as("refused for certain, the rest unsent")
                .containsExactly(
                        new CommandWritten.Failed("c1", refused), new CommandWritten.NotSent("c2"));
    }

    @Test
    void aCallThatAnswersFewerWritesThanItWasSentLeavesTheRestUnknownAndSendsThemNoMore() {
        // Harm: a write the store's call left unanswered is sent again and stands twice.
        final Fake store =
                new Fake() {
                    @Override
                    public WrittenTogether writeTogether(final List<Command.Write> commands) {
                        calls.add("together " + commands.size());
                        return WrittenTogether.answered(List.of(new Written.Done(null, null)));
                    }
                };

        final GroupWritten written = write(store, move("c1", "AA1"), move("c2", "AB2"));

        assertThat(written.commands().getFirst())
                .as("the answered write")
                .isEqualTo(new CommandWritten.Done("c1", null));
        assertThat(written.commands().get(1))
                .as("the write left unanswered may stand")
                .isInstanceOf(CommandWritten.Unknown.class);
        assertThat(store.calls).as("one call, nothing sent again").containsExactly("together 2");
    }
}
