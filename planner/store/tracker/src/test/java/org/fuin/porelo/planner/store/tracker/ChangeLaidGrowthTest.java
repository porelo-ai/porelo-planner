package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.acceptance.growth.Growth;
import org.fuin.porelo.acceptance.growth.GrowthExtension;
import org.fuin.porelo.acceptance.growth.Limits;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** A change of one item laid onto a board held, at the sizes a real board grows to. */
@ExtendWith(GrowthExtension.class)
class ChangeLaidGrowthTest {

    private static final BoardModel.PageInfo LAST = new BoardModel.PageInfo(false, null);

    private static final BoardModel.IssueRefs NONE = new BoardModel.IssueRefs(List.of(), LAST, 0);

    private static final String REPOSITORY = "example-org/example-project";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                            URI.create("https://github.com"),
                            "example-org",
                            "c0ffee0",
                            WORKFLOW,
                            ProjectRepository.named(List.of("example-project", "example-lib")),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private static final Map<String, String> FIELD_NAMES =
            Map.of("F_status", FieldNames.STATUS, "F_rank", FieldNames.RANK);

    /** A story stands in the first state any of its issues stands in. */
    private static final StoryStates STATES = states -> states.isEmpty() ? null : states.getFirst();

    /** Every tenth item is a story; the nine after it are its issues. */
    private static final int STORY_EVERY = 10;

    /** How many changes one measured run lays, so a run is long enough to time. */
    private static final int LAYS = 400;

    private static final Instant WHEN = Instant.parse("2026-11-20T10:00:00Z");

    private static String node(final int index) {
        return REPOSITORY.substring(REPOSITORY.indexOf('/') + 1) + "#" + (index + 1);
    }

    private static BoardModel.IssueRef ref(final int index) {
        return new BoardModel.IssueRef(
                node(index),
                index + 1L,
                REPOSITORY,
                URI.create("https://github.com/" + REPOSITORY + "/issues/" + (index + 1)));
    }

    /** The item at an index of a board of the size given, its issue in the state and rank given. */
    private static BoardModel.ProjectItem item(
            final int index, final int size, final String state, final int rank) {
        final boolean story = index % STORY_EVERY == 0;
        final List<BoardModel.IssueRef> subIssues = new ArrayList<>();
        if (story) {
            for (int sub = index + 1; sub < Math.min(index + STORY_EVERY, size); sub++) {
                subIssues.add(ref(sub));
            }
        }
        final BoardModel.BoardIssue issue =
                new BoardModel.BoardIssue(
                        node(index),
                        index + 1L,
                        new org.fuin.porelo.planner.store.ItemNames(
                                node(index), node(index), "example-org/" + node(index)),
                        (story ? "Story " : "Issue ") + index,
                        "",
                        "open",
                        null,
                        WHEN,
                        REPOSITORY,
                        URI.create("https://github.com/" + REPOSITORY + "/issues/" + (index + 1)),
                        List.of(),
                        story ? null : node(index - index % STORY_EVERY),
                        new BoardModel.IssueRefs(subIssues, LAST, subIssues.size()),
                        NONE,
                        LAST,
                        story ? "Story" : null,
                        null,
                        List.of(),
                        0,
                        List.of(),
                        null,
                        "none");
        final List<BoardModel.ItemValue> values = new ArrayList<>();
        if (!story) {
            values.add(new BoardModel.ItemValue("F_status", "O_" + state, state, null, null, WHEN));
        }
        values.add(new BoardModel.ItemValue("F_rank", null, null, null, (double) rank, null));
        return new BoardModel.ProjectItem(
                "PVTI_" + index, false, issue, values, LAST, values.size());
    }

    private static int rank(final int index) {
        return index % 500 + 1;
    }

    /** A board of stories and issues, each issue in the first state. */
    private static Map<String, BoardModel.ProjectItem> items(final int size) {
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (int index = 0; index < size; index++) {
            final BoardModel.ProjectItem item = item(index, size, "Idea", rank(index));
            items.put(item.id(), item);
        }
        return items;
    }

    private static Snapshot whole(final Map<String, BoardModel.ProjectItem> items) {
        return BoardMapping.mappedSnapshot(
                CONFIG, List.of(), items, FIELD_NAMES, Map.of(), Map.of(), List.of(), STATES);
    }

    /**
     * One issue's item read again, moved to another state and rank, as a save's answer gives it.
     */
    private static Reread moved(final BoardModel.ProjectItem item) {
        final BoardModel.BoardIssue issue = java.util.Objects.requireNonNull(item.issue());
        return new Reread(CONFIG, Map.of(item.id(), item), Set.of(issue.id()), Map.of(), Map.of());
    }

    @Test
    void aChangeLaidOnCostsTheChangeNotTheBoard(final Growth growth) throws Exception {
        // Harm: a look or a save's answer that brings one changed item maps and digests the whole
        // board again, so every change on a board of thousands of issues costs as much as reading
        // it whole, and the planner falls behind the person's moves as the board grows.
        growth.unit("issue")
                .sizes(1000, 2000, 4000)
                // A lay takes well under a millisecond, too short to time on a loaded machine; its
                // bytes hold to the byte, and a lay that maps the board whole doubles them.
                .limits(new Limits(Limits.UNCHECKED, 1.3, Limits.UNCHECKED, 0))
                .check(
                        size -> {
                            final Snapshot base = whole(items(size));
                            // An issue in the middle of the board, never a story.
                            final int changed = size / 2 + 1;
                            final Reread forth =
                                    moved(item(changed, size, "Backlog", rank(changed) + 250));
                            final Reread back = moved(item(changed, size, "Idea", rank(changed)));
                            return () -> {
                                Snapshot board = base;
                                for (int lay = 0; lay < LAYS; lay++) {
                                    board =
                                            BoardMapping.laidOn(
                                                    board, lay % 2 == 0 ? forth : back, STATES);
                                    assertThat(board.board().revision().value()).isNotEmpty();
                                }
                            };
                        });
    }

    @Test
    void aChangeLaidOnGivesTheBoardAWholeMappingGives() {
        // Harm: a change laid on alone leaves a story in the state its issues had before, an issue
        // at its old place in the order, or a revision the window already holds, so the board
        // shown differs from the one a whole read gives.
        final int size = 200;
        final Map<String, BoardModel.ProjectItem> items = items(size);
        final Snapshot base = whole(items);
        final int changed = 41;
        final BoardModel.ProjectItem item = item(changed, size, "Backlog", rank(changed) + 250);
        final Map<String, BoardModel.ProjectItem> after = new LinkedHashMap<>(items);
        after.put(item.id(), item);

        final Snapshot laid = BoardMapping.laidOn(base, moved(item), STATES);
        final Snapshot expected = whole(after);

        assertThat(laid.board()).as("the board").isEqualTo(expected.board());
        assertThat(laid.items()).as("the views").isEqualTo(expected.items());
        assertThat(laid.raw()).as("the items").isEqualTo(expected.raw());
        assertThat(laid.board().revision())
                .as("another revision")
                .isNotEqualTo(base.board().revision());
        final Snapshot again =
                BoardMapping.laidOn(
                        laid, moved(item(changed, size, "Idea", rank(changed))), STATES);
        assertThat(again.board()).as("the board moved back").isEqualTo(base.board());
    }
}
