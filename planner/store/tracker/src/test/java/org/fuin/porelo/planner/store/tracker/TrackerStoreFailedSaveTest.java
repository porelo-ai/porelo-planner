package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A save that fails or comes back stale keeps the board held, read again by id where the save
 * touched anything, so no call waits behind a whole read of the project.
 */
class TrackerStoreFailedSaveTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    /** A board at [revision] holding the issue PL1, whose issue node is I_one. */
    private static Snapshot board(final String revision) {
        final Board board =
                new Board(
                        new Revision(revision),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        "PL1",
                                        "example-project",
                                        "One",
                                        "Idea",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "# One")),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project")));
        final ItemView item =
                new ItemView(
                        "PVTI_one",
                        "I_one",
                        "example-org/example-project",
                        1,
                        "One",
                        "# One",
                        true,
                        null,
                        Map.of(),
                        List.of(),
                        null,
                        List.of(),
                        List.of(),
                        URI.create("https://github.com/example-org/example-project/issues/1"),
                        java.time.Instant.EPOCH,
                        false);
        return new Snapshot(board, Map.of("PL1", item), CONFIG);
    }

    /** The issue one a save names touched, as the tracker's writer names what it sends. */
    private static void tookOne(final Touched touched) {
        touched.add(new Touched.Ids(Set.of("I_one"), Set.of(), Set.of(), Set.of()));
    }

    /** What the store read: whole reads counted, reads by id recorded, a read by id failing. */
    private static final class Reads implements BoardReader {
        final AtomicInteger whole = new AtomicInteger();
        final List<Touched.Ids> byId = new ArrayList<>();
        @Nullable RuntimeException byIdFailure;
        @Nullable RuntimeException wholeFailure;

        /** The commit a read by id finds the project's files at; another one changes a rule. */
        String commit = CONFIG.commit();

        @Override
        public Snapshot read(final ProjectConfig config) {
            final int count = whole.incrementAndGet();
            if (wholeFailure != null) {
                throw wholeFailure;
            }
            return board("r" + count);
        }

        @Override
        public Snapshot reread(
                final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
            byId.add(touched);
            if (byIdFailure != null) {
                throw byIdFailure;
            }
            final Snapshot read = board(held.board().revision().value() + "+");
            return commit.equals(CONFIG.commit())
                    ? read
                    : new Snapshot(
                            read.board(),
                            read.items(),
                            new ProjectConfig(
                                    CONFIG.forge(),
                                    CONFIG.project(),
                                    commit,
                                    CONFIG.workflow(),
                                    new Work(Map.of(), List.of("A rule changed at " + commit)),
                                    CONFIG.repositories(),
                                    Map.of(),
                                    Map.of()));
        }
    }

    /** A store whose saves run [save] with the record of what the tracker's writes touch. */
    private static TrackerStore store(final Reads reads, final Save save) {
        final Touched touched = new Touched();
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reads, states -> null)
                        .writer(
                                new BoardWriter() {
                                    @Override
                                    public void save(
                                            final Snapshot current,
                                            final Revision revision,
                                            final Writes ignored) {
                                        save.run(current, touched);
                                    }
                                }),
                origin -> TOKEN,
                Duration.ofMillis(200),
                touched);
    }

    /** A save's writes against the board held. */
    private interface Save {
        void run(Snapshot current, Touched touched);
    }

    private static Writes nothing() {
        return new Writes(Map.of(), Map.of());
    }

    @Test
    void aSaveFailingBeforeAnyWriteKeepsTheBoardAndReadsNothingAgain() {
        // Harm: one 502 from GitHub before anything was written drops the board, and every call
        // after it waits behind a whole read of the project, minutes on a large one.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            throw new IllegalStateException("HTTP 502");
                        });
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("the save GitHub refused")
                .isInstanceOf(StoreException.class);
        assertThat(store.board().revision().value()).as("the board held").isEqualTo("r1");
        assertThat(reads.whole.get()).as("whole reads").isEqualTo(1);
        assertThat(reads.byId).as("reads by id of a save that wrote nothing").isEmpty();
    }

    @Test
    void aSaveFailingAfterAWriteReadsAgainOnlyWhatItTouched() {
        // Harm: a save GitHub refused halfway drops the board, and every call waits behind a
        // whole read; or the part written stays unseen on the board held.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            tookOne(touched);
                            throw new IllegalStateException("HTTP 502");
                        });
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("the save GitHub refused halfway")
                .isInstanceOf(StoreException.class);
        assertThat(reads.byId)
                .as("the issues read again")
                .singleElement()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
        assertThat(store.board().revision().value())
                .as("the board held, read again by id")
                .isEqualTo("r1+");
        assertThat(reads.whole.get()).as("whole reads").isEqualTo(1);
    }

    @Test
    void aStaleSaveReadsAgainByIdTheItemNamedAndNamesTheRevisionNow() {
        // Harm: a stale save drops the board and reads it whole under the lock, so every call
        // waits minutes; or the window is told the revision it showed and is refused without end.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            throw new StoreException.StaleRevision(
                                    current.board().revision().value(), "PL1");
                        });
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save over an item a person changed")
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale ->
                                assertThat(stale.current())
                                        .as("the revision named")
                                        .isEqualTo("r1+"));
        assertThat(reads.byId)
                .as("the item named read again")
                .singleElement()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
        assertThat(reads.whole.get()).as("whole reads").isEqualTo(1);
        assertThat(store.board().revision().value()).as("the board held").isEqualTo("r1+");
    }

    @Test
    void aSaveWhoseReadAfterWritingFailsKeepsTheBoardAndNamesWhatItWroteUntilTheNextLook() {
        // Harm: one lost answer from GitHub after a save turns the next request into a whole read
        // of a large project, minutes during which every call waits; or the items written are
        // shown as current although GitHub was never asked for them again.
        final Reads reads = new Reads();
        final TrackerStore store = store(reads, (current, touched) -> tookOne(touched));
        store.board();
        reads.byIdFailure = new IllegalStateException("HTTP 502");

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save written whose read after it failed")
                .isInstanceOf(StoreException.class);
        final Board kept = store.board();
        assertThat(reads.whole.get()).as("whole reads after the failed read").isEqualTo(1);
        assertThat(kept.revision().value()).as("the board held").isEqualTo("r1");
        assertThat(kept.faults())
                .as("the board's fault naming what was written and not read again")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .startsWith(TrackerStore.UNREAD_SAVED)
                                        .contains("PL1"));

        reads.byIdFailure = null;
        store.poll();

        assertThat(reads.byId)
                .as("the items written, read again by id at the next look")
                .last()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
        assertThat(store.board().faults())
                .as("the board's faults once the items were read again")
                .noneSatisfy(fault -> assertThat(fault).startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void anItemReadAnewByRequestIsNoLongerNamedUnreadAfterASaveWhoseReadFailed() {
        // Harm: an item the person had read anew keeps the fault that it was saved and not read
        // again, though the board shows it as GitHub holds it.
        final Reads reads = new Reads();
        final TrackerStore store = store(reads, (current, touched) -> tookOne(touched));
        store.board();
        reads.byIdFailure = new IllegalStateException("HTTP 502");
        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .isInstanceOf(StoreException.class);
        assertThat(store.board().faults())
                .as("the fault while it is unread")
                .anySatisfy(fault -> assertThat(fault).startsWith(TrackerStore.UNREAD_SAVED));
        reads.byIdFailure = null;

        final Board read = store.refreshItem("PL1");

        assertThat(read.faults())
                .as("the faults once the item was read anew")
                .noneSatisfy(fault -> assertThat(fault).startsWith(TrackerStore.UNREAD_SAVED));
        assertThat(store.board().faults())
                .as("the faults of the board held")
                .noneSatisfy(fault -> assertThat(fault).startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void whatASaveLeftUnreadStaysNamedWhenItsReadAgainMeetsFilesOfAnotherShape() {
        // Harm: the items a save wrote and GitHub was never asked for again are forgotten once a
        // read again finds the project's files changed in what shapes the board, so it shows them
        // as
        // current with no fault until the next whole read.
        final Reads reads = new Reads();
        final java.util.concurrent.atomic.AtomicReference<Save> saving =
                new java.util.concurrent.atomic.AtomicReference<>(
                        (current, touched) -> tookOne(touched));
        final TrackerStore store =
                store(reads, (current, touched) -> saving.get().run(current, touched));
        store.board();
        reads.byIdFailure = new IllegalStateException("HTTP 502");
        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save written whose read after it failed")
                .isInstanceOf(StoreException.class);
        reads.byIdFailure = null;
        reads.commit = "c0ffee1";
        // A save that writes nothing and is refused as changed, after it read again what was left
        // unread.
        saving.set(
                (current, touched) -> {
                    throw new StoreException.Changed(List.of("PL1"));
                });

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("the next save, refused")
                .isInstanceOf(StoreException.Changed.class);

        assertThat(reads.byId)
                .as("what was left unread, read again")
                .last()
                .satisfies(ids -> assertThat(ids.issues()).containsExactly("I_one"));
        assertThat(store.board().faults())
                .as("the board's fault naming what was written and not read again")
                .anySatisfy(
                        fault ->
                                assertThat(fault)
                                        .startsWith(TrackerStore.UNREAD_SAVED)
                                        .contains("PL1"));
    }

    @Test
    void aSaveWhoseReadAgainFailsDropsTheBoard() {
        // Harm: a board that may hold a part GitHub never showed is served as current.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            tookOne(touched);
                            throw new IllegalStateException("HTTP 502");
                        });
        store.board();
        reads.byIdFailure = new IllegalStateException("HTTP 502 again");

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("the save GitHub refused halfway")
                .isInstanceOf(StoreException.class);
        assertThat(store.board().revision().value())
                .as("the board read whole anew")
                .isEqualTo("r2");
        assertThat(reads.whole.get()).as("whole reads").isEqualTo(2);
    }

    @Test
    void aSaveWhoseReadAgainMeetsTheTrackersLimitKeepsTheBoardAndNamesWhatItWrote() {
        // Harm: one save whose read back meets the tracker's limit drops the board and its copy,
        // and every call then asks the tracker for a whole read inside that limit, so the planner
        // serves no board for minutes and keeps the limit from running out.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            tookOne(touched);
                            throw new IllegalStateException("HTTP 502");
                        });
        store.board();
        reads.byIdFailure =
                new StoreException.Unreachable(
                        "example-project",
                        "the tracker limits how often it is asked",
                        Duration.ofSeconds(60));

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("the save GitHub refused halfway")
                .isInstanceOf(StoreException.class);
        final Board kept = store.board();

        assertThat(reads.whole.get()).as("whole reads after the limited read").isEqualTo(1);
        assertThat(kept.revision().value()).as("the board held").isEqualTo("r1");
        assertThat(kept.faults())
                .as("the board's fault naming what was written and not read again")
                .anySatisfy(fault -> assertThat(fault).startsWith(TrackerStore.UNREAD_SAVED));
    }

    @Test
    void aStaleSaveWhoseReadAgainFailsNamesNoRevisionToSaveAgainst() {
        // Harm: the window is told the revision it showed is current, saves against it again
        // and is refused again, the board never read anew.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            throw new StoreException.StaleRevision(
                                    current.board().revision().value(), "PL1");
                        });
        store.board();
        reads.byIdFailure = new IllegalStateException("HTTP 502 again");

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save over an item a person changed")
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale -> {
                            assertThat(stale.current())
                                    .as("the revision named")
                                    .isEqualTo(TrackerStore.UNREAD);
                            assertThat(stale.changed()).as("the item named").isEqualTo("PL1");
                        });
        assertThat(store.board().revision().value())
                .as("the board read whole anew")
                .isEqualTo("r2");
    }

    @Test
    void aStaleSaveNamingAnItemTheBoardLacksNamesTheBoardReadWholeAnew() {
        // Harm: an item a person added since the board was read stays off it, and the window is
        // told a revision that does not show it.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            throw new StoreException.StaleRevision(
                                    current.board().revision().value(), "PL9");
                        });
        store.board();

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save over an item the board lacks")
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale ->
                                assertThat(stale.current())
                                        .as("the revision named")
                                        .isEqualTo("r2"));
        assertThat(reads.byId).as("reads by id").isEmpty();
        assertThat(store.board().revision().value()).as("the board held").isEqualTo("r2");
    }

    @Test
    void aStaleSaveNamingAnItemTheBoardLacksNamesNoRevisionWhenTheBoardCannotBeRead() {
        // Harm: the window is told the revision it showed is current and is refused without end.
        final Reads reads = new Reads();
        final TrackerStore store =
                store(
                        reads,
                        (current, touched) -> {
                            throw new StoreException.StaleRevision(
                                    current.board().revision().value(), "PL9");
                        });
        store.board();
        reads.wholeFailure = new IllegalStateException("HTTP 502");

        assertThatThrownBy(() -> store.save(new Revision("r1"), nothing()))
                .as("a save over an item the board lacks")
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale ->
                                assertThat(stale.current())
                                        .as("the revision named")
                                        .isEqualTo(TrackerStore.UNREAD));
    }
}
