package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What one call of several saves read of its items, and what its later saves are judged by. */
class CallReadsTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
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

    @Test
    void aStoryReadAfterTheCallWroteItsIssueLeavesTheIssueJudgedByTheCallsOwnRead() {
        // Harm: a call that sizes an issue and then moves its story rereads the story, which lays
        // the issue as it stands after the call's own write; the call's next save on the issue is
        // then judged anew and refused as changed by somebody, though only the call changed it.
        final AtomicLong nanos = new AtomicLong();
        final CallReads reads = new CallReads(nanos::get);
        final Snapshot held = board("M", "Story");
        final BiFunction<Snapshot, Touched.Ids, Snapshot> tracker =
                (base, ids) -> ids.issues().contains("I_story") ? board("L", "Story") : base;

        reads.read(held, Set.of("I_issue"), tracker);
        reads.writes(held, "PL2", CallReads.FIELD + "Size");
        reads.read(held, Set.of("I_story"), tracker);
        final BoardWriter.ReadBefore before =
                reads.before(
                        held,
                        new Basis(Map.of("PL2", ItemVersions.of(held.items().get("PL2")))),
                        Set.of("PL2"),
                        tracker);

        assertThat(before.issueIds())
                .as("the issue the call wrote, judged by the call's own read")
                .contains("I_issue");
    }

    @Test
    void anIssueSomebodyElseChangedSinceTheCallReadItIsLeftToTheSavesOwnRead() {
        // Harm: a title a person changed meanwhile is written over, since the call's old read
        // still judges the save.
        final AtomicLong nanos = new AtomicLong();
        final CallReads reads = new CallReads(nanos::get);
        final Snapshot held = board("M", "Story");
        final BiFunction<Snapshot, Touched.Ids, Snapshot> tracker =
                (base, ids) -> ids.issues().contains("I_story") ? board("M", "Renamed") : base;

        reads.read(held, Set.of("I_issue"), tracker);
        reads.writes(held, "PL2", CallReads.FIELD + "Size");
        reads.read(held, Set.of("I_story"), tracker);
        final BoardWriter.ReadBefore before =
                reads.before(
                        held,
                        new Basis(Map.of("PL2", ItemVersions.of(held.items().get("PL2")))),
                        Set.of("PL2"),
                        tracker);

        assertThat(before.issueIds())
                .as("the issue whose title another changed, left to the save's own read")
                .doesNotContain("I_issue");
    }

    @Test
    void theReadASaveIsJudgedByNamesWhatTheCallWroteBeforeItAndNothingTheSaveWrites() {
        // Harm: a save judged by the call's read either takes a person's edit for the call's own
        // and writes over it, or takes the call's own write for a person's and is refused.
        final AtomicLong nanos = new AtomicLong();
        final CallReads reads = new CallReads(nanos::get);
        final Snapshot held = board("M", "Story");
        final BiFunction<Snapshot, Touched.Ids, Snapshot> tracker = (base, ids) -> base;

        reads.read(held, Set.of("I_issue", "I_story"), tracker);
        reads.writes(held, "PL2", CallReads.FIELD + "Size");
        final BoardWriter.ReadBefore before =
                reads.before(
                        held,
                        new Basis(Map.of("PL2", ItemVersions.of(held.items().get("PL2")))),
                        Set.of("PL2"),
                        tracker);
        reads.writes(held, "PL2", CallReads.TITLE);

        assertThat(before.own())
                .as("the size the call wrote before the save, not the title the save writes")
                .isEqualTo(Map.of("I_issue", Set.of(CallReads.FIELD + "Size")));
    }

    /** A story and its issue, the issue of the size and title given. */
    private static Snapshot board(final String size, final String issueTitle) {
        final Map<String, ItemView> items = new LinkedHashMap<>();
        items.put("PL1", item("PL1", "I_story", 1, "Story", Map.of(), null, List.of("I_issue")));
        items.put(
                "PL2",
                item("PL2", "I_issue", 2, issueTitle, Map.of("Size", size), "I_story", List.of()));
        return new Snapshot(
                new Board(
                        new Revision(size + issueTitle),
                        WORKFLOW,
                        List.of(),
                        List.of(),
                        new Work(Map.of(), List.of()),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("example-project"))),
                items,
                CONFIG);
    }

    private static ItemView item(
            final String itemId,
            final String node,
            final int number,
            final String title,
            final Map<String, String> fields,
            final @Nullable String parent,
            final List<String> subIssues) {
        return new ItemView(
                itemId,
                node,
                "example-project",
                number,
                title,
                "# " + title,
                true,
                null,
                fields,
                List.of(),
                parent,
                subIssues,
                List.of(),
                URI.create("https://github.com/example-org/example-project/issues/" + number),
                Instant.EPOCH,
                false);
    }
}
