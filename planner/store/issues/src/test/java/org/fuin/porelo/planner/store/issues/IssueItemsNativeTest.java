package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.fuin.porelo.planner.store.StageEntry;
import org.junit.jupiter.api.Test;

/**
 * The stage comments of an issue item written and read in a native image that holds no metadata but
 * the jars' own, run by {@code -Pnative}.
 */
class IssueItemsNativeTest {

    // Prevents a native planner from reading its own stage comments as broken, for want of the
    // Jackson metadata the issue items must ship themselves.
    @Test
    void aStageCommentIsReadBackAsTheStageThatWasWritten() {
        final Instant end = Instant.parse("2026-11-20T09:44:45Z");
        final StageEntry entry =
                new StageEntry(
                        "task-1:3",
                        "implement",
                        "done",
                        "agent",
                        "claude-opus",
                        "high",
                        30,
                        2,
                        Map.of("claude_input_tokens", 100L));

        final String comment = StageComment.write(entry);
        final StageComment.Read read =
                StageComment.read(new CommentView("IC_1", comment, end)).orElseThrow();

        assertThat(comment)
                .as("the comment opens with the marker and holds the JSON block")
                .startsWith(StageComment.MARKER)
                .contains("\"key\" : \"task-1:3\"");
        assertThat(read)
                .as("the stage context, ignoring the stage's figures")
                .isEqualTo(
                        new StageComment.Stage(
                                new StageEntry(
                                        "task-1:3",
                                        "implement",
                                        "done",
                                        "agent",
                                        "claude-opus",
                                        "high",
                                        0,
                                        0,
                                        Map.of()),
                                end));
    }

    // Prevents a native planner from refusing every run's figures, since it cannot read the entry
    // it kept of the run before.
    @Test
    void aFiguresCommentIsReadBackAsTheEntryThatWasWritten() {
        final FiguresEntry entry =
                new FiguresEntry("task", 1, 12.5, 100L, 100L, new FiguresEntry.Base(1.5, 2, 3));

        assertThat(
                        FiguresComment.read(
                                new CommentView(
                                        "IC_1", FiguresComment.write(entry), Instant.EPOCH)))
                .as("the entry read back")
                .contains(new FiguresComment.Kept(entry));
    }
}
