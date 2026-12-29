package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue.Known;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a project's queue tells of a save by its id, after a stop of the planner too. */
class KnownGroupsTest {

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(),
                    List.of());

    @TempDir Path directory;

    /** Every queue opened, drained after the test, so none writes into the folder being deleted. */
    private final List<ProjectQueue> queues = new ArrayList<>();

    @AfterEach
    void drained() {
        queues.forEach(queue -> queue.drain(java.time.Duration.ofSeconds(5)));
    }

    private @Nullable Throwable failure;

    /** How often an idea's create reached the store. */
    private int creates;

    /** The board read afresh as a queue opens. */
    private Board shown = BOARD;

    private ProjectQueue opened() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return BOARD;
                    }

                    @Override
                    public Board refresh() {
                        return BOARD;
                    }

                    @Override
                    public NewIdea.Added createIdea(
                            final Basis basis, final NewIdea idea, final Recheck recheck) {
                        creates++;
                        failed();
                        return new NewIdea.Added("porelo-lib#7", List.of("porelo-lib#8"), BOARD);
                    }

                    @Override
                    public Board saveResult(
                            final Basis basis,
                            final org.fuin.porelo.planner.store.StageResult result,
                            final org.fuin.porelo.planner.store.@Nullable StageEntry stage,
                            final Recheck recheck) {
                        failed();
                        return BOARD;
                    }

                    @Override
                    public Board save(
                            final Basis basis,
                            final org.fuin.porelo.planner.store.Writes writes,
                            final Recheck recheck) {
                        failed();
                        return BOARD;
                    }
                };
        final ProjectQueue queue =
                new RunnerQueues()
                        .queue(
                                new ProjectQueues.Place(
                                        Map.of("XDG_STATE_HOME", directory.toString()),
                                        directory,
                                        "planning",
                                        "porelo-lib",
                                        "main",
                                        org.fuin.porelo.planner.store.files.PrivateFiles
                                                .ofSystem()),
                                store,
                                () -> {});
        queues.add(queue);
        queue.open(ids -> shown);
        return queue;
    }

    private void failed() {
        final Throwable refused = failure;
        if (refused instanceof Error error) {
            throw error;
        }
        if (refused != null) {
            throw (RuntimeException) refused;
        }
    }

    private static Board story(final String state) {
        return new Board(
                new Revision("r1"),
                BOARD.workflow(),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "porelo-lib#1",
                                "Story",
                                state,
                                "Medium",
                                null,
                                List.of(),
                                "",
                                null)),
                List.of());
    }

    @Test
    void anIdeaBegunBeforeAStopIsNeverToldAsNeverTaken() {
        // Harm: the story stands on the tracker, and the report's next read makes it again.
        failure = new OutOfMemoryError("stopped in the middle of the write");
        opened().submit(idea("g1"));
        failure = null;

        assertThat(opened().known("g1")).as("after the stop").isEqualTo(new Known.Untold());
        assertThat(opened().known("g1")).as("after one more").isEqualTo(new Known.Untold());
    }

    @Test
    void aSaveFoundStandingAfterAStopIsNeverToldAsNeverTaken() {
        // Harm: the opening drops the save it finds written without a trace, and whoever asks for
        // it by its id sends it a second time.
        shown = story("Idea");
        failure = new OutOfMemoryError("stopped in the middle of the write");
        opened().submit(
                        new CommandGroup(
                                "g1",
                                List.of(
                                        new Command.Write(
                                                "c1",
                                                "porelo-lib#1",
                                                new org.fuin.porelo.planner.store.Writes(
                                                        Map.of(),
                                                        Map.of("porelo-lib#1", "Finished")),
                                                Basis.of(shown),
                                                Recheck.none()))));
        failure = null;
        shown = story("Finished");

        assertThat(opened().known("g1"))
                .as("after the stop")
                .isEqualTo(new Known.Written(List.of("porelo-lib#1")));
        assertThat(opened().known("g1"))
                .as("after one more")
                .isEqualTo(new Known.Written(List.of("porelo-lib#1")));
    }

    @Test
    void aClosedQueueSendsNothingBesideTheOneOpenedAfterIt() {
        // Harm: a reader of the closed project goes on from its note to its save while the
        // reopened one takes the same report, and the idea is made twice.
        final ProjectQueue closed = opened();
        closed.drain(java.time.Duration.ofSeconds(5));
        final ProjectQueue reopened = opened();
        assertThat(reopened.known("g1")).isEqualTo(new Known.NeverTaken());
        assertThat(reopened.submit(idea("g2"))).isInstanceOf(CommandOutcome.Done.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> closed.submit(idea("g1")))
                .isInstanceOf(StoreException.Busy.class);

        assertThat(creates).as("ideas made").isEqualTo(1);
    }

    @Test
    void onlyAGroupRefusedWithNothingWrittenIsLetGo() {
        // Harm: an idea that may stand is made again, or one that surely does not never is.
        failure = new StoreException.NotSavable("porelo-lib#1", "no");
        final ProjectQueue queue = opened();
        queue.submit(idea("g1"));
        failure = new StoreException.Unreachable("porelo-lib", "timed out");
        queue.submit(idea("g2"));
        queue.drain(java.time.Duration.ofSeconds(5));
        final ProjectQueue after = opened();

        assertThat(after.letGo("g2")).as("one that may stand").isFalse();
        assertThat(after.letGo("g1")).as("one refused before it wrote").isTrue();
        assertThat(after.held().groups())
                .as("kept for the owner account")
                .singleElement()
                .satisfies(each -> assertThat(each.id()).isEqualTo("g2"));
        assertThat(after.known("g1")).isEqualTo(new Known.NeverTaken());
    }

    @Test
    void aGroupThatMayStandUnseenHasNotEndedUntilItIsGivenUp() {
        // Harm: a caller takes back what it sees of a save whose write shows only later, or waits
        // for ever for one that is refused or given up.
        failure = new StoreException.Unreachable("porelo-lib", "timed out");
        final ProjectQueue queue = opened();
        queue.submit(idea("g1"));
        failure = new StoreException.NotSavable("porelo-lib#1", "no");
        queue.submit(idea("g2"));

        assertThat(queue.ends("g1")).as("one that may stand").isFalse();
        assertThat(queue.held().groups()).as("it stays for the owner account").hasSize(1);
        assertThat(queue.ends("g2")).as("one refused").isTrue();
        queue.held().drop("g1");
        assertThat(queue.ends("g1")).as("one given up").isTrue();
        assertThat(queue.ends("g3")).as("one that never came").isTrue();
    }

    private static CommandGroup idea(final String group) {
        return new CommandGroup(
                group,
                List.of(
                        new Command.CreateIdea(
                                group + "/0",
                                new NewIdea("Idea", "Gain", "Test", "Medium", List.of()),
                                Basis.none(),
                                Recheck.none())));
    }

    @Test
    void aWrittenIdeaIsToldWithItsStoryFirstBeforeAndAfterAStop() {
        // Harm: the report's reader makes the idea again, or tells another item as its story.
        final ProjectQueue queue = opened();
        assertThat(queue.submit(idea("g1"))).isInstanceOf(CommandOutcome.Done.class);

        assertThat(queue.known("g1"))
                .isInstanceOfSatisfying(
                        Known.Written.class,
                        written ->
                                assertThat(written.items())
                                        .startsWith("porelo-lib#7", "porelo-lib#8"));
        queue.drain(java.time.Duration.ofSeconds(5));

        assertThat(opened().known("g1"))
                .as("after a stop")
                .isInstanceOfSatisfying(
                        Known.Written.class,
                        written -> assertThat(written.items()).startsWith("porelo-lib#7"));
    }

    @Test
    void aRunsStageResultIsToldAsWrittenBeforeAndAfterAStop() {
        // Harm: a result written just before a stop is not known as written, so it is written
        // again over what a person made of its issue since.
        final ProjectQueue queue = opened();
        final CommandGroup result =
                new CommandGroup(
                        "r1",
                        List.of(
                                new Command.SaveResult(
                                        "r1/0",
                                        "porelo-lib#2",
                                        new org.fuin.porelo.planner.store.StageResult(
                                                org.fuin.porelo.planner.store.StageResult.Kind
                                                        .READINESS,
                                                List.of(),
                                                List.of(
                                                        new org.fuin.porelo.planner.store
                                                                .StageResult.Verdict(
                                                                "porelo-lib#2",
                                                                "Idea",
                                                                "Idea",
                                                                null))),
                                        null,
                                        Basis.none(),
                                        Recheck.none())),
                        true);
        assertThat(queue.submit(result)).isInstanceOf(CommandOutcome.Done.class);

        assertThat(queue.known("r1")).as("at once").isInstanceOf(Known.Written.class);
        queue.drain(java.time.Duration.ofSeconds(5));

        assertThat(opened().known("r1")).as("after a stop").isInstanceOf(Known.Written.class);
    }

    @Test
    void aGroupThatNeverCameIsToldSoAfterAStopToo() {
        // Harm: an idea noted before a stop and never sent is refused for ever.
        final ProjectQueue queue = opened();
        assertThat(queue.known("g1")).isEqualTo(new Known.NeverTaken());
        queue.drain(java.time.Duration.ofSeconds(5));

        assertThat(opened().known("g1")).as("after a stop").isEqualTo(new Known.NeverTaken());
    }

    @Test
    void aGroupThatMayStandOrThatThePersonDroppedIsNeverToldAsNeverTaken() {
        // Harm: an idea whose write was not told, or that the person dropped, is made again.
        failure = new StoreException.Unreachable("porelo-lib", "timed out");
        final ProjectQueue queue = opened();
        queue.submit(idea("g1"));

        assertThat(queue.known("g1")).as("held").isEqualTo(new Known.Untold());
        queue.held().drop("g1");
        assertThat(queue.known("g1")).as("dropped").isEqualTo(new Known.Untold());
    }
}
