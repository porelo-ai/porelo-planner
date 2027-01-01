package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.StageEntry;
import org.junit.jupiter.api.Test;

/** What a run added to an issue, written as its comment and read back. */
class FiguresCommentTest {

    private static final FiguresEntry ENTRY =
            new FiguresEntry(
                    "porelo/task-1:2026-11-20T09:44:45Z",
                    2,
                    12.5,
                    1_500_000_000L,
                    3_000_000_000L,
                    new FiguresEntry.Base(7.25, 20_000_000L, 3));

    @Test
    void anEntryIsReadBackAsItWasWrittenBelowItsWords() {
        // Harm: a run whose comment reads back otherwise is added twice or never finished.
        final FiguresEntry unknown =
                new FiguresEntry("task", 1, null, null, null, new FiguresEntry.Base(0, 0, 0));
        for (final FiguresEntry entry : List.of(ENTRY, unknown)) {
            assertThat(read(FiguresComment.write(entry)))
                    .as("the entry read back")
                    .isEqualTo(new FiguresComment.Kept(entry));
        }
        assertThat(FiguresComment.write(ENTRY))
                .as("the marker, the words, then the block")
                .startsWith(
                        FiguresComment.MARKER
                                + "\nWork: 13 minutes, 1500000000 new tokens\n```json\n{");
    }

    @Test
    void anEditedEntryIsBrokenAndItsTextNeverEchoed() {
        // Harm: a figure edited by hand is taken for what was added, so the next write sets a
        // field to a wrong sum; or the text of the edit reaches a fault the window shows.
        final String written = FiguresComment.write(ENTRY);
        for (final String edited :
                List.of(
                        written.replace("\"run\" : 2", "\"run\" : \"leaked\""),
                        written.replace("\"run\" : 2", "\"run\" : 0"),
                        written.replace("\"run\" : 2", "\"run\" : 2, \"leaked\" : 1"),
                        written.replace("\"minutes\" : 12.5", "\"minutes\" : -1"),
                        written.replace("\"tokens\" : 1500000000", "\"tokens\" : 1.5"),
                        written.replace("\"tokens\" : 1500000000", "\"tokens\" : null"),
                        written.replace("\"stages\" : 3", "\"stages\" : 3.5"),
                        written.replace("\"base\" :", "\"leaked\" :"),
                        written.replace("}\n```", "leaked\n```"))) {
            assertThat(edited).as("the edit changes the comment").isNotEqualTo(written);
            assertThat(read(edited))
                    .as("the comment edited to %s", edited)
                    .isInstanceOfSatisfying(
                            FiguresComment.Broken.class,
                            broken ->
                                    assertThat(broken.fault())
                                            .startsWith("The figures comment IC_1 ")
                                            .doesNotContain("leaked"));
        }
    }

    @Test
    void aStagesCommentAndAPersonsAreNoFigures() {
        // Harm: an older stage's base is taken for a run's, so its figures are added again.
        final String stage =
                StageComment.write(
                        new StageEntry("k1", "plan", "done", "agent", null, null, 7, 0, Map.of()));

        for (final String body :
                List.of(stage, "Fine.", "Quoted:\n" + FiguresComment.write(ENTRY))) {
            assertThat(FiguresComment.read(new CommentView("IC_1", body, Instant.EPOCH)))
                    .as("the comment %s", body)
                    .isEmpty();
        }
    }

    private static FiguresComment.Read read(final String body) {
        return FiguresComment.read(new CommentView("IC_1", body, Instant.EPOCH)).orElseThrow();
    }
}
