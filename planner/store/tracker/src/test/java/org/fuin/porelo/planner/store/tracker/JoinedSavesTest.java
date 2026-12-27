package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The saves that are ready when a call ends go out together in the next, each answered alone. */
@Timeout(60)
class JoinedSavesTest {

    private final TrackerBoards boards = new TrackerBoards();

    /** Issues of no story, so no save's rules read what another writes. */
    private final List<IssueRef> refs = new ArrayList<>();

    private final PlanningStore store = boards.store();

    private final Map<String, Object> told = new ConcurrentHashMap<>();

    private final List<Thread> threads = new ArrayList<>();

    private final CountDownLatch underWay = new CountDownLatch(1);

    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void seed() {
        for (int at = 0; at < 6; at++) {
            refs.add(boards.memory.seed("Issue " + at, "Idea"));
        }
        store.refresh();
        boards.counting.reset();
    }

    @AfterEach
    void everyThreadEnds() throws InterruptedException {
        release.countDown();
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(20));
            assertThat(thread.isAlive()).as("%s still waits", thread.getName()).isFalse();
        }
    }

    private static Command.Write move(final IssueRef ref) {
        final String id = ref.value();
        return new Command.Write(
                "move",
                id,
                new Writes(Map.of(id, "Backlog"), Map.of(), Map.of(), Map.of()),
                Basis.none(),
                new Recheck(Set.of(Recheck.Need.BLOCKERS), Set.of(id), dependencies -> {}));
    }

    private Thread start(final String name, final Runnable save) {
        final Thread thread =
                Thread.ofPlatform()
                        .name(name)
                        .start(
                                () -> {
                                    try {
                                        save.run();
                                    } catch (final RuntimeException e) {
                                        told.put(name, e);
                                    }
                                });
        threads.add(thread);
        return thread;
    }

    private Runnable saving(final String name, final Command command) {
        return () -> {
            final List<Command> all = List.of(command);
            told.put(name, store.write(store.judgment(new CommandGroup(name, all)), all));
        };
    }

    /**
     * Has one save's call under way until {@link #release}; then the hook given runs once, right
     * before the next call is sent.
     */
    private void callUnderWay(final Runnable beforeNext) throws InterruptedException {
        boards.beforeExecute.set(
                () -> {
                    underWay.countDown();
                    try {
                        assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
                    } catch (final InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    boards.beforeExecute.set(beforeNext);
                });
        start("under way", saving("under way", move(refs.getFirst())));
        assertThat(underWay.await(20, TimeUnit.SECONDS)).isTrue();
    }

    /** Starts a save and returns once it waits for the board's turn. */
    private void ready(final String name, final Runnable save) throws InterruptedException {
        final Thread thread = start(name, save);
        while (thread.getState() != Thread.State.WAITING) {
            assertThat(thread.isAlive()).as("%s waits for its turn", name).isTrue();
            Thread.sleep(1);
        }
    }

    private void ended() throws InterruptedException {
        release.countDown();
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(20));
        }
    }

    private CommandWritten outcome(final String name) {
        assertThat(told.get(name)).as("what %s is told", name).isInstanceOf(GroupWritten.class);
        return ((GroupWritten) told.get(name)).commands().getFirst();
    }

    private String column(final IssueRef ref) {
        return boards.memory.copyOf(ref).column;
    }

    /** The issue the batch at a place of the last call is on. */
    private IssueRef issueOfLastCall(final int at) {
        final Batch batch = boards.counting.executes().getLast().get(at);
        return (IssueRef)
                ((org.fuin.porelo.issues.api.command.Command.OnIssue) batch.commands().getFirst())
                        .issue();
    }

    private List<Integer> batchesOfEachCall() {
        return boards.counting.executes().stream().map(List::size).toList();
    }

    @Test
    void fourReadySavesStandAfterOneFurtherCall() throws Exception {
        // Harm: a save waits a whole call for each one that was ready before it.
        callUnderWay(null);
        boards.counting.reset();
        for (int at = 1; at <= 4; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        assertThat(batchesOfEachCall()).as("the batches of each call").containsExactly(1, 4);
        assertThat(boards.counting.reads(View.Issues.class))
                .as("the reads of the four")
                .singleElement()
                .satisfies(
                        read ->
                                assertThat(read.refs())
                                        .containsExactlyInAnyOrderElementsOf(refs.subList(1, 5)));
        for (int at = 1; at <= 4; at++) {
            assertThat(outcome("save " + at)).isInstanceOf(CommandWritten.Done.class);
            assertThat(column(refs.get(at))).isEqualTo("Backlog");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aSaveRefusedInASharedCallTouchesNoOtherWhereverItStands(final int refused)
            throws Exception {
        // Harm: a save is told refused though it stands, or told saved in place of the refused one.
        final java.util.concurrent.atomic.AtomicReference<IssueRef> of =
                new java.util.concurrent.atomic.AtomicReference<>();
        callUnderWay(
                () -> {
                    boards.executeAnswered.set(
                            results -> {
                                of.set(issueOfLastCall(refused));
                                final List<BatchResult> answered = new ArrayList<>(results);
                                answered.set(
                                        refused,
                                        new BatchResult.NotWritten(
                                                results.get(refused).batch(),
                                                null,
                                                new Failure.Refused(null, "Not in this state.")));
                                return answered;
                            });
                });
        for (int at = 1; at <= 3; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        assertThat(batchesOfEachCall()).containsExactly(1, 3);
        for (int at = 1; at <= 3; at++) {
            if (refs.get(at).equals(of.get())) {
                assertThat(outcome("save " + at))
                        .as("the refused one")
                        .isNotInstanceOf(CommandWritten.Done.class);
            } else {
                assertThat(outcome("save " + at)).isInstanceOf(CommandWritten.Done.class);
            }
        }
    }

    @Test
    void ofTwoCommentsNamedAlikeOnlyTheRefusedOneIsToldSo() throws Exception {
        // Harm: both comments go out under one name, and one's answer is taken for the other's.
        callUnderWay(
                () ->
                        boards.executeAnswered.set(
                                results ->
                                        List.of(
                                                results.getFirst(),
                                                new BatchResult.NotWritten(
                                                        results.getLast().batch(),
                                                        null,
                                                        new Failure.Refused(null, "Locked.")))));
        for (int at = 1; at <= 2; at++) {
            final IssueRef ref = refs.get(at);
            ready(
                    "comment " + at,
                    () -> {
                        store.comment(ref.value(), "A note.");
                        told.put("comment on " + ref.value(), "written");
                    });
        }

        ended();

        final List<Batch> shared = boards.counting.executes().getLast();
        assertThat(shared).hasSize(2);
        assertThat(shared).extracting(Batch::id).doesNotHaveDuplicates();
        final String written = issueOfLastCall(0).value();
        final String refused = issueOfLastCall(1).value();
        assertThat(told)
                .containsKey("comment on " + written)
                .doesNotContainKey("comment on " + refused);
        assertThat(told.values().stream().filter(StoreException.class::isInstance))
                .as("the refused one's own")
                .hasSize(1);
    }

    @Test
    void aSharedCallWithoutAnAnswerLeavesEachSaveUnknown() throws Exception {
        // Harm: one save is told lost, and the others wait for ever or are told saved.
        callUnderWay(
                () ->
                        boards.executeThrows.set(
                                new TrackerException(new Failure.Unreachable("Lost."))));
        for (int at = 1; at <= 3; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        for (int at = 1; at <= 3; at++) {
            assertThat(outcome("save " + at))
                    .isNotInstanceOf(CommandWritten.Done.class)
                    .isNotInstanceOf(CommandWritten.Unchanged.class);
        }
        saving("after", move(refs.get(5))).run();
        assertThat(outcome("after"))
                .as("the board after it")
                .isInstanceOf(CommandWritten.Done.class);
    }

    @Test
    void aReadRefusedForOneSaveIsMadeAgainForEachAlone() throws Exception {
        // Harm: an issue one save names and the tracker will not give refuses the others.
        callUnderWay(null);
        boards.beforeIssuesRead.set(
                () -> {
                    throw new TrackerException(new Failure.Refused(null, "Not this one."));
                });
        for (int at = 1; at <= 3; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        assertThat(batchesOfEachCall()).containsExactly(1, 3);
        for (int at = 1; at <= 3; at++) {
            assertThat(outcome("save " + at)).isInstanceOf(CommandWritten.Done.class);
        }
    }

    @Test
    void savesOfOneIssueStandInTheirOrderAndNeverShareACall() throws Exception {
        // Harm: the later of two moves is written first, or both are judged on the same version.
        callUnderWay(null);
        final IssueRef one = refs.get(1);
        final Map<String, String> states = new LinkedHashMap<>();
        states.put("first", "Backlog");
        states.put("second", "Finished");
        for (final Map.Entry<String, String> each : states.entrySet()) {
            ready(
                    each.getKey(),
                    saving(
                            each.getKey(),
                            new Command.Write(
                                    "move",
                                    one.value(),
                                    new Writes(
                                            Map.of(one.value(), each.getValue()),
                                            Map.of(),
                                            Map.of(),
                                            Map.of()),
                                    Basis.none(),
                                    Recheck.none())));
        }
        ready("other", saving("other", move(refs.get(2))));

        ended();

        assertThat(batchesOfEachCall()).as("the other shares the first's").containsExactly(1, 2, 1);
        assertThat(column(one)).isEqualTo("Finished");
    }

    @Test
    void aSaveThatMakesAnIssueHasItsCallAlone() throws Exception {
        // Harm: a create whose answer is lost with others' is taken for another item.
        callUnderWay(null);
        ready(
                "create",
                saving(
                        "create",
                        new Command.CreateIssue(
                                "create",
                                new NewIssue("example-project", "Made", "It must be true.", null),
                                Basis.none(),
                                Recheck.none())));
        ready("save 1", saving("save 1", move(refs.get(1))));
        ready("save 2", saving("save 2", move(refs.get(2))));

        ended();

        assertThat(batchesOfEachCall()).containsExactly(1, 1, 2);
    }

    @Test
    void savesWhoseSharedCallMetNoCacheAreWrittenOnceItIsFilled() throws Exception {
        // Harm: each save waits for the others while one fills the adapter's cache, for ever, or is
        // told refused though a second try would write it.
        final List<Integer> unloaded = new ArrayList<>();
        callUnderWay(
                () -> {
                    boards.executeSends.set(0);
                    boards.executeAnswered.set(
                            results -> {
                                unloaded.add(results.size());
                                return results.stream()
                                        .<BatchResult>map(
                                                each ->
                                                        new BatchResult.NotWritten(
                                                                each.batch(),
                                                                null,
                                                                new Failure.NotLoaded("No cache.")))
                                        .toList();
                            });
                });
        for (int at = 1; at <= 3; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        assertThat(unloaded).as("the shared call that met no cache").containsExactly(3);
        assertThat(batchesOfEachCall())
                .as("each save again by itself, its turn given up to fill")
                .containsExactly(1, 0, 1, 1, 1);
        for (int at = 1; at <= 3; at++) {
            assertThat(((GroupWritten) told.get("save " + at)).commands())
                    .as("save %s", at)
                    .allMatch(CommandWritten.Done.class::isInstance);
        }
    }

    @Test
    void aSharedFailureIsToldWithTheTokensOfTheSaveThatSentIt() throws Exception {
        // Harm: a save that sent nothing itself shows the token the failure's words hold.
        final JoinedSaves joined = new JoinedSaves(2, System::nanoTime);
        final Map<String, List<String>> scrubbed = new ConcurrentHashMap<>();
        for (final String name : List.of("one", "other")) {
            start(
                    name,
                    () ->
                            CallHold.outside(
                                    () -> {
                                        try {
                                            joined.execute(
                                                    List.of(),
                                                    batches -> {
                                                        CallHold.handed("the lent one");
                                                        throw new IllegalStateException(
                                                                "with the lent one");
                                                    });
                                        } catch (final IllegalStateException e) {
                                            scrubbed.put(name, CallHold.handedOut());
                                        }
                                        return null;
                                    }));
        }
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(20));
        }

        assertThat(scrubbed)
                .containsOnly(
                        Map.entry("one", List.of("the lent one")),
                        Map.entry("other", List.of("the lent one")));
    }

    @Test
    void everySaveOfATurnIsGivenTheWholeTimeOfOneWrite() throws Exception {
        // Harm: four saves in one call run into a limit meant for a part of it.
        callUnderWay(null);
        for (int at = 1; at <= 4; at++) {
            ready("save " + at, saving("save " + at, move(refs.get(at))));
        }

        ended();

        assertThat(boards.counting.times())
                .containsOnly(TrackerLimits.WRITE_WITHIN)
                .allMatch(time -> time.compareTo(Duration.ofSeconds(90)) <= 0);
    }
}
