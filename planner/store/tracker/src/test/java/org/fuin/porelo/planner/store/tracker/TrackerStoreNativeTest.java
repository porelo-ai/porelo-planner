package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.issues.CommentView;
import org.fuin.porelo.planner.store.issues.StageComment;
import org.junit.jupiter.api.Test;

/**
 * The GitHub store's stage comments written and read in a native image that holds no metadata but
 * the jars' own, run by {@code -Pnative}.
 */
class TrackerStoreNativeTest {

    // Prevents a native planner from reading its own stage comments as broken, for want of the
    // Jackson metadata the GitHub store must ship itself.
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
        final StageComment.Base base = new StageComment.Base(10, 0.5, 300, 2);

        final String comment = StageComment.write(entry, base);
        final StageComment.Read read =
                StageComment.read(new CommentView("IC_1", comment, end)).orElseThrow();

        assertThat(comment)
                .as("the comment opens with the marker and holds the JSON block")
                .startsWith(StageComment.MARKER)
                .contains("\"key\" : \"task-1:3\"");
        assertThat(read)
                .as("the stage context and the base, ignoring the stage's figures")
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
                                end,
                                base));
    }
}
