package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The lines a project file lacks, whole, so that they can be copied as they are. */
class ProjectFileLinesTest {

    private static List<String> missing(final String text, final String... tools) {
        return ProjectFileLines.missing(text, "planner", List.of(tools));
    }

    @Test
    void aFileThatNamesNothingLacksEveryLineWithItsParents() {
        // Harm: a line copied without its parents makes a file Porelo refuses.
        assertThat(missing("project: {name: p}\n", "getStory", "comment"))
                .containsExactly(
                        "signed: [planner]",
                        "tools:",
                        "    planner:",
                        "        tools:",
                        "            - getStory",
                        "            - comment");
    }

    @Test
    void aLineNamesAgainWhatStandsInItAndAKeyThatLacksNothingIsLeftOut() {
        // Harm: a line that takes the place of the file's own drops what other tasks need.
        assertThat(
                        missing(
                                """
                                signed: [ledger, planner]
                                tools:
                                  ledger: {tools: [getEntry]}
                                  planner:
                                    access: read
                                    tools: [answerNeedsYou, comment]
                                """,
                                "getStory",
                                "comment"))
                .containsExactly(
                        "tools:",
                        "    planner:",
                        "        access: read",
                        "        tools:",
                        "            - answerNeedsYou",
                        "            - comment",
                        "            - getStory");
        assertThat(missing("signed: [ledger]\ntools: {planner: {tools: [comment]}}", "comment"))
                .containsExactly("signed: [ledger, planner]");
        assertThat(missing("signed: [planner]\ntools: {planner: {tools: [comment]}}", "comment"))
                .as("nothing lacking")
                .isEmpty();
    }

    @Test
    void theLinesReadBackHoldEveryNameAsItStood() {
        // Harm: a name YAML reads as something else is written plain and breaks the file.
        final String text =
                "signed: [planner]\ntools: {planner: {tools: ['no', 'a: b', '12', '\"']}}";

        final String copied = String.join("\n", missing(text, "comment"));

        assertThat(Project.yaml(copied, "project.yml").at("/tools/planner/tools"))
                .extracting(name -> name.textValue())
                .containsExactly("no", "a: b", "12", "\"", "comment");
    }

    @Test
    void aLongListIsWrittenOneNameALineWithinTheBound() {
        // Harm: a line longer than the contract allows is refused whole, so the person sees none.
        final String many =
                String.join(
                        ", ",
                        IntStream.range(0, 20).mapToObj(i -> "t" + i + "x".repeat(30)).toList());

        final List<String> lines =
                missing("signed: [planner]\ntools: {planner: {tools: [" + many + "]}}", "comment");

        assertThat(lines).allSatisfy(line -> assertThat(line).hasSizeLessThanOrEqualTo(512));
        assertThat(Project.yaml(String.join("\n", lines), "project.yml").at("/tools/planner/tools"))
                .hasSize(21);
    }

    @Test
    void moreNamesThanTheLinesHoldStandOnOneLine() {
        // Harm: a file that names many tools already refuses the assistant for the lines' form.
        final String many =
                String.join(", ", IntStream.range(0, 30).mapToObj(i -> "tool" + i).toList());

        assertThat(
                        missing(
                                "signed: [planner]\ntools: {planner: {tools: [" + many + "]}}",
                                "comment"))
                .containsExactly(
                        "tools:", "    planner:", "        tools: [" + many + ", comment]");
    }

    @Test
    void aFileThatCannotBeReadIsRefusedAndShowsNothingOfItself() {
        // Harm: a file nobody could read is taken for one that lacks nothing.
        for (final String text :
                List.of(
                        "",
                        "tools: [",
                        "tools: secret-1",
                        "signed: secret-1",
                        "tools: {planner: {tools: [{a: secret-1}]}}")) {
            assertThatThrownBy(() -> missing(text, "comment"))
                    .as("the file '%s'", text)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("secret-1");
        }
    }
}
