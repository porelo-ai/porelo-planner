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
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.junit.jupiter.api.Test;

/**
 * A blockers command written after the moves of its own group: the issue stands at a version no
 * board answered, so the write is merged onto the issue as it stands when only another place
 * changed, and refused for the owner account when the blockers did.
 */
class TrackerStoreBlockersTest {

    private static final String TOKEN = "invented-token-0123456789";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Ready", "Building", "Done"),
                    List.of(new Workflow.Phase("All", List.of("Ready", "Building", "Done"))),
                    List.of("Done"));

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

    private static ItemView item(
            final String status, final String title, final List<String> blockedBy) {
        return new ItemView(
                "PVTI_one",
                "I_one",
                "example-project",
                1,
                title,
                "# one",
                true,
                null,
                Map.of(FieldNames.STATUS, status),
                List.of(),
                null,
                List.of(),
                blockedBy,
                URI.create("https://github.com/example-org/example-project/issues/1"),
                Instant.EPOCH,
                false);
    }

    private static Snapshot snapshot(final String revision, final ItemView one) {
        return new Snapshot(
                new Board(
                        new Revision(revision),
                        WORKFLOW,
                        List.of(),
                        List.of(
                                new Issue(
                                        "PL1",
                                        "example-project",
                                        one.title(),
                                        one.fields().get(FieldNames.STATUS),
                                        "S",
                                        List.of("PL2"),
                                        null,
                                        null,
                                        "# one")),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                Map.of("PL1", one),
                CONFIG);
    }

    /** The item as the group was judged on it, blocked by one issue. */
    private static final ItemView JUDGED = item("Ready", "One", List.of("I_two"));

    /** GitHub as read: the whole read holds the judged item; a read by id gives {@link #now}. */
    private static final class Reads implements BoardReader {
        ItemView now = JUDGED;

        @Override
        public Snapshot read(final ProjectConfig config) {
            return snapshot("r1", JUDGED);
        }

        @Override
        public Snapshot reread(
                final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
            return touched.issues().contains("I_one") ? snapshot("r2", now) : held;
        }
    }

    /** A writer that records each blockers write; the first is refused as Changed. */
    private static final class Saves implements BoardWriter {
        final List<List<String>> blockers = new ArrayList<>();
        final List<Basis> bases = new ArrayList<>();

        @Override
        public boolean setBlockedBy(
                final Snapshot current,
                final Basis basis,
                final String issue,
                final List<String> blockedBy) {
            if (bases.isEmpty() && blockers.isEmpty() && !refused) {
                refused = true;
                throw new StoreException.Changed(List.of("PL1"));
            }
            bases.add(basis);
            blockers.add(blockedBy);
            return true;
        }

        private boolean refused;
    }

    private static TrackerStore store(final Reads reads, final Saves saves) {
        final TrackerStore store =
                new TrackerStore(
                        CONFIG,
                        () -> CONFIG,
                        TrackerStore.Parts.reading(reads, states -> null).writer(saves),
                        origin -> TOKEN,
                        Duration.ofMillis(200));
        store.board();
        return store;
    }

    /** The command that frees the link, judged on the item before the group's own move. */
    private static Command.SetBlockers free() {
        return new Command.SetBlockers(
                "g1/1",
                "PL1",
                List.of(),
                Basis.none().with("PL1", ItemVersions.of(JUDGED)),
                Recheck.none());
    }

    private static CommandGroup group() {
        return new CommandGroup("g1", List.of(free()));
    }

    @Test
    void aLinkIsRemovedOnTheIssueAsTheGroupsOwnMoveLeftIt() {
        // Harm: a move of several issues refused whole, or its freed link left, because the
        // group's own move changed the version the link was judged on.
        final Reads reads = new Reads();
        final Saves saves = new Saves();
        final TrackerStore store = store(reads, saves);
        store.judge(group());
        reads.now = item("Building", "One", List.of("I_two"));

        assertThat(store.writeAlone(free())).isInstanceOf(Written.Done.class);

        assertThat(saves.blockers).containsExactly(List.of());
        assertThat(saves.bases.getLast().of("PL1")).isEqualTo(ItemVersions.of(reads.now));
    }

    @Test
    void aForeignChangeOfTheBlockersIsRefusedAndNothingIsWrittenOverIt() {
        // Harm: the full list sent over blockers another person added, which removes their link.
        final Reads reads = new Reads();
        final Saves saves = new Saves();
        final TrackerStore store = store(reads, saves);
        store.judge(group());
        reads.now = item("Building", "One", List.of("I_two", "I_three"));

        assertThat(store.writeAlone(free())).isEqualTo(new Written.Conflict(List.of("BLOCKERS")));

        assertThat(saves.blockers).isEmpty();
    }

    @Test
    void aForeignChangeOfTheTitleIsKeptAndTheLinkIsRemoved() {
        // Harm: a link left standing, or a rename lost, because another changed something besides
        // the blockers.
        final Reads reads = new Reads();
        final Saves saves = new Saves();
        final TrackerStore store = store(reads, saves);
        store.judge(group());
        reads.now = item("Building", "One renamed", List.of("I_two"));

        assertThat(store.writeAlone(free())).isInstanceOf(Written.Done.class);

        assertThat(saves.blockers).containsExactly(List.of());
        assertThat(saves.bases.getLast().of("PL1")).isEqualTo(ItemVersions.of(reads.now));
    }

    @Test
    void aMovedIssueWithoutItsJudgedViewIsAConflictOfTheItem() {
        // Harm: blockers written over an issue on a guess of what they were judged on, after a
        // restart forgot it.
        final Reads reads = new Reads();
        final Saves saves = new Saves();
        final TrackerStore store = store(reads, saves);
        reads.now = item("Building", "One", List.of("I_two"));

        assertThat(store.writeAlone(free())).isEqualTo(new Written.Conflict(List.of("ITEM")));

        assertThat(saves.blockers).isEmpty();
    }
}
