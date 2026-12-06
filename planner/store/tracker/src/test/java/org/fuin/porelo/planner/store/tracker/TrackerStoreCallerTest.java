package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.junit.jupiter.api.Test;

/**
 * A task's save names the task on what it changed: one comment marked as the planner's on each item
 * the save changed, naming the task and the change; the window's save writes none, and a comment
 * that fails leaves the save standing.
 */
class TrackerStoreCallerTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final String TASK = "task:walk357:coord";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Backlog", "Implementing", "Finished"),
                    List.of(
                            new Workflow.Phase(
                                    "All", List.of("Backlog", "Implementing", "Finished"))),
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

    private static final ItemView ITEM =
            new ItemView(
                    "PVTI_one",
                    "I_one",
                    "example-project",
                    1,
                    "One",
                    "# one",
                    true,
                    null,
                    Map.of(FieldNames.STATUS, "Backlog"),
                    List.of(),
                    null,
                    List.of(),
                    List.of(),
                    URI.create("https://github.com/example-org/example-project/issues/1"),
                    Instant.EPOCH,
                    false);

    private static Snapshot snapshot() {
        return new Snapshot(
                new Board(
                        new Revision("r1"),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        "PL1",
                                        "example-project",
                                        "One",
                                        "Backlog",
                                        "S",
                                        List.of(),
                                        null,
                                        null,
                                        "# one")),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                Map.of("PL1", ITEM),
                CONFIG);
    }

    /** GitHub as read: PL1 in Backlog, whole or by id. */
    private static final class Reads implements BoardReader {

        @Override
        public Snapshot read(final ProjectConfig config) {
            return snapshot();
        }

        @Override
        public Snapshot reread(
                final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
            return held;
        }
    }

    /** A writer that keeps each save and each record comment; a record fails when told. */
    private static final class Writer implements BoardWriter {
        final List<Writes> saved = new ArrayList<>();
        final List<Map.Entry<String, String>> records = new ArrayList<>();
        boolean refuseRecord;

        @Override
        public void save(final Snapshot current, final Basis basis, final Writes writes) {
            saved.add(writes);
        }

        @Override
        public void save(
                final Snapshot current,
                final Basis basis,
                final Writes writes,
                final ReadBefore read) {
            saved.add(writes);
        }

        @Override
        public void record(final Snapshot current, final String item, final String text) {
            if (refuseRecord) {
                throw new StoreException.Unreachable("api.github.com", "refused");
            }
            records.add(Map.entry(item, text));
        }
    }

    private static TrackerStore store(final Writer writer) {
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(new Reads(), states -> null).writer(writer),
                        origin -> TOKEN,
                        Duration.ofMillis(200));
        store.board();
        return store;
    }

    private static CommandGroup move(final String caller) {
        return new CommandGroup(
                        "g1",
                        List.of(
                                new Command.Write(
                                        "c1",
                                        "PL1",
                                        new Writes(Map.of("PL1", "Implementing"), Map.of()),
                                        Basis.none().with("PL1", ItemVersions.of(ITEM)),
                                        Recheck.none())))
                .by(caller);
    }

    @Test
    void aTasksMoveWritesOneMarkedCommentNamingTheTaskAndTheMoveOnTheMovedIssue() {
        // Harm: a task's move in the tracker that reads as the person's own.
        final Writer writer = new Writer();

        final CommandOutcome outcome = new DirectQueue(store(writer)).submit(move(TASK));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(writer.saved).as("the move itself").hasSize(1);
        assertThat(writer.records)
                .containsExactly(
                        Map.entry(
                                "PL1",
                                "<!-- porelo:caller -->\n"
                                        + TASK
                                        + " moved this from Backlog to Implementing"));
    }

    private static Command.Write write(final String id, final String state) {
        return new Command.Write(
                id,
                "PL1",
                new Writes(Map.of("PL1", state), Map.of()),
                Basis.none().with("PL1", ItemVersions.of(ITEM)),
                Recheck.none());
    }

    @Test
    void aBatchMovingAnIssueTwiceNamesEachMoveFromWhereTheOneBeforeLeftIt() {
        // Harm: a record that names a state the issue no longer stood in, read before the batch.
        final Writer writer = new Writer();

        new DirectQueue(store(writer))
                .submit(
                        new CommandGroup(
                                        "g1",
                                        List.of(
                                                write("c1", "Implementing"),
                                                write("c2", "Finished")))
                                .by(TASK));

        assertThat(writer.records)
                .extracting(Map.Entry::getValue)
                .containsExactly(
                        "<!-- porelo:caller -->\n"
                                + TASK
                                + " moved this from Backlog to Implementing",
                        "<!-- porelo:caller -->\n"
                                + TASK
                                + " moved this from Implementing to Finished");
    }

    @Test
    void aMoveIntoTheStateTheIssueStandsInNamesNothing() {
        // Harm: a record of a change that changed nothing, which the person reads as a change.
        final Writer writer = new Writer();

        new DirectQueue(store(writer))
                .submit(new CommandGroup("g1", List.of(write("c1", "Backlog"))).by(TASK));

        assertThat(writer.records).isEmpty();
    }

    @Test
    void theWindowsMoveWritesNoComment() {
        // Harm: the person's own moves buried under records that name nobody.
        final Writer writer = new Writer();

        new DirectQueue(store(writer)).submit(move(""));

        assertThat(writer.saved).as("the move itself").hasSize(1);
        assertThat(writer.records).isEmpty();
    }

    @Test
    void aCommentThatFailsLeavesTheSaveStanding() {
        // Harm: a task told its move failed though it stands, so it moves again.
        final Writer writer = new Writer();
        writer.refuseRecord = true;

        final CommandOutcome outcome = new DirectQueue(store(writer)).submit(move(TASK));

        assertThat(outcome).isInstanceOf(CommandOutcome.Done.class);
        assertThat(writer.saved).hasSize(1);
    }
}
