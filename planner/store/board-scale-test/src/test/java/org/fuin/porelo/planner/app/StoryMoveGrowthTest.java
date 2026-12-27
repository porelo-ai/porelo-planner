package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.acceptance.growth.Growth;
import org.fuin.porelo.acceptance.growth.GrowthExtension;
import org.fuin.porelo.acceptance.growth.Limits;
import org.fuin.porelo.acceptance.growth.Workload;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.MovePreview;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemList;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.scale.ItemReads;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * A person's move of one story through a box, from its preview to its save, at the sizes a real
 * board grows to: the judgments the planner makes on the board it holds for that move.
 */
@Isolated
@ExtendWith(GrowthExtension.class)
class StoryMoveGrowthTest {

    private static final String REPOSITORY = "repo-01";

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Ready", "Implementing", "Review", "Finished", "Rejected");

    /** A story in Idea dropped on Backlog's box carries its issues standing in Idea along. */
    private static final Workflow WORKFLOW =
            new Workflow(
                            STATES,
                            List.of(new Workflow.Phase("All", STATES)),
                            List.of("Finished", "Rejected"),
                            List.of(),
                            Map.of("Backlog", "Plan"))
                    .marked(List.of("Implementing"), "Review");

    /**
     * The board's stories. As a board grows, its stories grow with it: each holds a hundredth of
     * the board's issues, half of them directly and half as their sub-issues, so the issues one
     * move carries and checks grow with the board as the board itself does.
     */
    private static final int STORIES = 100;

    private static final String TO = "Backlog";

    @TempDir Path files;

    @Test
    void aStorysMoveFromPreviewToSaveGrowsWithTheBoardNotItsSquare(final Growth growth)
            throws Exception {
        // Harm: a person's move on a large board waits for a scan of the whole board per item it
        // moves, so the move the board shows as saving takes seconds once the board holds a few
        // thousand issues, and longer with each story that grows with it.
        growth.unit("issue")
                .sizes(1000, 2000, 4000)
                // Its times are only printed, since they move with the machine's load. Its bytes do
                // not show a scan per id, which allocates as little as an index lookup: the calls
                // counted below do.
                .limits(new Limits(Limits.UNCHECKED, 3.0, Limits.UNCHECKED, 0))
                .check(size -> new MoveWorkload(size, STORIES));
    }

    @Test
    void aStorysMoveReadsTheItemsAsOftenAsTheBoardGrows() throws Exception {
        // Harm: a move that scans the whole board for each item it moves makes the person wait ever
        // longer as the board grows, though it allocates nothing more. A scan over ids already
        // taken out of the items is not seen.
        final long small = reads(ItemReads.SMALL, STORIES);
        final long large = reads(ItemReads.LARGE, STORIES);
        System.out.printf(
                "Reads of items by a story's move, a hundred stories: %d at %d issues, %d at %d%n",
                small, ItemReads.SMALL, large, ItemReads.LARGE);
        assertThat(ItemReads.linear(small, large))
                .as(
                        "the move read the items %d times, then %d, at most 5 times as often",
                        small, large)
                .isTrue();
    }

    @Test
    void aStorysMoveReadsABoardOfMoreStoriesAsOftenAsItGrows() throws Exception {
        // Harm: a move that reads the whole board anew for each of its stories makes the person
        // wait with the square of the board, since a board gets more stories as it grows.
        final long small = reads(ItemReads.SMALL, ItemReads.SMALL / 10);
        final long large = reads(ItemReads.LARGE, ItemReads.LARGE / 10);
        System.out.printf(
                "Reads of items by a story's move, ten issues a story: %d at %d issues, %d at %d%n",
                small, ItemReads.SMALL, large, ItemReads.LARGE);
        assertThat(ItemReads.linear(small, large))
                .as(
                        "the move read the items %d times, then %d, at most 5 times as often",
                        small, large)
                .isTrue();
    }

    private long reads(final int size, final int stories) throws Exception {
        return ItemReads.of(
                List.of(Issue.class, Story.class),
                files.resolve("move-reads-" + size + "-" + stories + ".jfr"),
                new MoveWorkload(size, stories));
    }

    /** One issue of the board, standing in Idea under its parent. */
    private static Issue issue(final int number, final String parent) {
        return new Issue(
                REPOSITORY + "#" + number,
                REPOSITORY,
                "Issue " + number,
                "Idea",
                "M",
                List.of(),
                parent,
                null,
                "## What must be true\n\nThe board keeps its work.\n");
    }

    /**
     * A board of the size given in stories of equal size, built as a board the store holds: its
     * stories and issues as item lists, each with its half of the board's index.
     */
    private static Board board(final int size, final int count) {
        final int perStory = size / count;
        final int direct = perStory / 2;
        final List<Story> stories = new ArrayList<>();
        final List<Issue> issues = new ArrayList<>();
        int number = count;
        for (int at = 1; at <= count; at++) {
            final String story = REPOSITORY + "#" + at;
            final List<String> children = new ArrayList<>();
            for (int child = 0; child < direct; child++) {
                number++;
                children.add(REPOSITORY + "#" + number);
                issues.add(issue(number, story));
            }
            for (int sub = 0; sub < perStory - direct; sub++) {
                number++;
                issues.add(issue(number, children.get(sub % direct)));
            }
            stories.add(new Story(story, "Story " + at, "Idea", "High", null, children, "", null));
        }
        final Board board = new Board(new Revision("r-0"), WORKFLOW, stories, issues);
        assertThat(board.issues()).as("the board's issues").hasSize(size);
        assertThat(board.issues())
                .as("the issues held as the store holds them")
                .isInstanceOf(ItemList.class);
        assertThat(board.stories())
                .as("the stories held as the store holds them")
                .isInstanceOf(ItemList.class);
        return board;
    }

    /**
     * One story move on a board of the size given, judged as the planner judges it: the preview the
     * window asks for, and the save the person confirms with that preview's digest and versions. A
     * run neither writes nor changes the board, so every run judges the same move.
     */
    private static final class MoveWorkload implements Workload {

        private final Board board;

        /** The story the person moves, one in the middle of the board. */
        private final String moved;

        private final List<Moves.Move> moves;
        private final int carried;

        MoveWorkload(final int size, final int stories) {
            this.board = board(size, stories);
            this.moved = REPOSITORY + "#" + stories / 2;
            this.moves = List.of(new Moves.Move(true, moved, TO));
            this.carried = size / stories;
        }

        @Override
        public void run() {
            // The preview: whether the batch changes nothing is judged first, then it is
            // previewed.
            assertThat(unchanging()).as("the move changes the board").isFalse();
            final MovePreview preview = Moves.preview(board, moves);
            final String digest = preview.digest(REPOSITORY, null);
            assertThat(preview.issues())
                    .as("the preview's issues the story carries along")
                    .hasSize(carried);
            assertThat(preview.stories()).as("the preview's stories").hasSize(1);

            // The save: judged again the same way, then under the lock against the versions the
            // person saw and the digest of the preview the person confirmed.
            assertThat(unchanging()).as("the move saved changes the board").isFalse();
            final MovePreview again = Moves.preview(board, moves);
            Edits.unchanged(board, preview.basis(), again.targets().keySet());
            assertThat(again.digest(REPOSITORY, null))
                    .as("the digest of the preview judged under the lock")
                    .isEqualTo(digest);
            assertThat(Moves.touched(board, moves))
                    .as("the issues the move touches")
                    .hasSize(carried);
            assertThat(Moves.stories(board, moves)).as("the stories it moves under").hasSize(1);
            final Moves.Planned planned = Moves.check(board, moves);
            assertThat(planned.issues()).as("the issues the save writes").hasSize(carried);
            assertThat(planned.stories())
                    .as("the stories the save writes")
                    .containsExactly(Map.entry(moved, TO));
            assertThat(Moves.touched(board, moves))
                    .as("the issues the queued save rechecks")
                    .hasSize(carried);
            assertThat(Moves.stories(board, moves))
                    .as("the stories the queued save rechecks")
                    .hasSize(1);
        }

        /** Whether the batch changes nothing, judged as a preview and a save judge it first. */
        private boolean unchanging() {
            final MovePreview quick = Moves.preview(board, moves);
            return quick.warnings().isEmpty() && Moves.check(board, moves).none();
        }
    }
}
