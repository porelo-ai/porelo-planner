package org.fuin.porelo.planner.store.issues;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.StageEntry;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A stage written as its comment and read back. */
class StageCommentTest {

    private static final Instant END = Instant.parse("2026-11-20T09:44:45Z");

    @Test
    void anOldCommentWithFiguresAndABaseIsReadAsItsStageWhateverTheySay() {
        // Harm: a stage an older planner wrote is not recognized, so its comment is posted twice.
        final StageEntry entry = stage("task-1:3", "implement", "agent", 30);

        final String written = commentWithFigures();
        for (final String comment :
                List.of(
                        written,
                        written.replaceFirst("\"wall_min\" : [0-9.]+", "\"wall_min\" : -30.0"),
                        written.replaceFirst("\"vm_min\" : [0-9.]+", "\"vm_min\" : 1e999"),
                        written.replaceFirst(
                                "\"claude_input_tokens\" : [0-9]+",
                                "\"claude_input_tokens\" : 99999999999999999999999"),
                        written.replaceFirst(
                                "\"claude_input_tokens\" : [0-9]+",
                                "\"claude_input_tokens\" : 9007199254740992"),
                        written.replace("\"stages\" : 2.0", "\"stages\" : \"two\""))) {
            final StageComment.Read read =
                    StageComment.read(new CommentView("IC_1", comment, END)).orElseThrow();

            assertThat(read)
                    .as("the stage context alone")
                    .isEqualTo(new StageComment.Stage(withoutFigures(entry), END));
        }
    }

    @Test
    void aStageWrittenAndReadBackKeepsItsContextWithoutItsFigures() {
        // Harm: stage figures in comments are taken for the project's authoritative fields.
        final StageEntry entry = stage("task-1:3", "implement", "agent", 30);

        final StageComment.Read read =
                StageComment.read(new CommentView("IC_1", StageComment.write(entry), END))
                        .orElseThrow();

        assertThat(read)
                .as("the stage, its end the comment's createdAt")
                .isEqualTo(new StageComment.Stage(withoutFigures(entry), END));
        assertThat(StageComment.write(entry))
                .as("the marker as the first line, then the words, then the JSON block")
                .startsWith(StageComment.MARKER + "\nimplement: done\n```json\n{");
    }

    @Test
    void aCommentWithoutTheMarkerAsItsFirstLineIsNoStageComment() {
        // Harm: a person's own comment counted, or named as broken, in an issue's sums.
        final String written = StageComment.write(stage("task-1:3", "implement", "agent", 30));

        assertThat(StageComment.read(new CommentView("IC_1", "Looks fine to me.", END)))
                .as("a person's comment")
                .isEmpty();
        assertThat(StageComment.read(new CommentView("IC_1", "Quoted:\n" + written, END)))
                .as("a stage comment quoted below a line of its own")
                .isEmpty();
    }

    @Test
    void aHandEditedStageCommentIsReadAsBrokenAndNeverEchoed() {
        // Harm: a hand edit on GitHub crashes a stage read or leaks its text into a fault.
        final String written = commentWithFigures();
        final Map<String, String> edits = new LinkedHashMap<>();
        edits.put(
                "an unknown field",
                written.replace("\"key\" :", "\"leaked_field_name\" : 1,\n  \"key\" :"));
        edits.put("broken JSON", written.replace("\"stage\" :", "\"stage\" leaked-json-text"));
        edits.put("a renamed field", written.replace("\"model\" :", "\"leaked_model_name\" :"));
        // Blank lines after the block are allowed, so only the bound refuses this one.
        edits.put("a huge comment", written + " \n".repeat(StageComment.LONGEST / 2));
        edits.put("no closing fence", written.replace("}\n```\n", "}\n"));
        int number = 0;
        for (final Map.Entry<String, String> edit : edits.entrySet()) {
            assertThat(edit.getValue())
                    .as("the edit %s changes the comment", edit.getKey())
                    .isNotEqualTo(written);
            final String id = "IC_" + ++number;
            final CommentView comment = new CommentView(id, edit.getValue(), END);
            assertThat(StageComment.read(comment))
                    .as("a stage comment with %s", edit.getKey())
                    .get()
                    .isInstanceOfSatisfying(
                            StageComment.Broken.class,
                            broken ->
                                    assertThat(broken.fault())
                                            .as("the fault for %s", edit.getKey())
                                            .contains(id)
                                            .doesNotContain("leaked")
                                            .doesNotContain("task-1:3"));
        }
        assertThat(StageComment.read(new CommentView("IC_99", written, END)))
                .as("the intact stage")
                .get()
                .isInstanceOf(StageComment.Stage.class);
    }

    @Test
    void aCommentIdThatIsNoGitHubIdIsNotNamedInAFault() {
        // Harm: a fake or forged id carrying text into a fault the window shows.
        final StageComment.Read read =
                StageComment.read(
                                new CommentView(
                                        "leaked id <script>", StageComment.MARKER + "\nx", END))
                        .orElseThrow();

        assertThat(((StageComment.Broken) read).fault())
                .as("the fault for a comment with an odd id")
                .startsWith("A stage comment")
                .doesNotContain("leaked");
    }

    private static StageEntry stage(
            final String key, final String kind, final String actor, final double minutes) {
        final @Nullable String model = "person".equals(actor) ? null : "claude-opus";
        final Map<String, Long> tokens = new LinkedHashMap<>();
        if (model != null) {
            tokens.put("claude_input_tokens", 100L);
            tokens.put("claude_output_tokens", 20L);
            tokens.put("claude_cache_read_tokens", 9_000L);
            tokens.put("claude_cache_write_tokens", 5L);
        }
        return new StageEntry(
                key, kind, "done", actor, model, model == null ? null : "high", minutes, 2, tokens);
    }

    private static StageEntry withoutFigures(final StageEntry entry) {
        return new StageEntry(
                entry.key(),
                entry.stage(),
                entry.result(),
                entry.actor(),
                entry.model(),
                entry.effort(),
                0,
                0,
                Map.of());
    }

    private static String commentWithFigures() {
        return """
                <!-- porelo:stage -->
                implement: done
                ```json
                {
                  "key" : "task-1:3",
                  "stage" : "implement",
                  "result" : "done",
                  "actor" : "agent",
                  "model" : "claude-opus",
                  "effort" : "high",
                  "wall_min" : 30.0,
                  "vm_min" : 2.0,
                  "tokens" : {
                    "claude_input_tokens" : 100,
                    "claude_output_tokens" : 20,
                    "claude_cache_read_tokens" : 9000,
                    "claude_cache_write_tokens" : 5
                  },
                  "base" : {
                    "wall_min" : 10.0,
                    "vm_min" : 0.5,
                    "tokens" : 300.0,
                    "stages" : 2.0
                  }
                }
                ```
                """;
    }
}
