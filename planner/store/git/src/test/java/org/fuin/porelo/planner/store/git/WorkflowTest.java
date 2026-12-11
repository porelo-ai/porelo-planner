package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Guards the workflow a project names against a silent fallback. */
class WorkflowTest {
    @TempDir Path root;

    static String workflow() {
        return """
                states:
                  - {name: Idea, closed: false}
                  - {name: Rework, closed: false}
                  - {name: Reworking, closed: false, measured: true}
                  - {name: Finished, closed: true}
                  - {name: Rejected, closed: true}
                phases:
                  - {name: Early, states: [Idea]}
                  - {name: Working, states: [Rework, Reworking]}
                  - {name: Done, states: [Finished, Rejected]}
                """;
    }

    @Test
    void rejectionIsTheSharedExceptionToDoneWork() throws Exception {
        final Path file = root.resolve("workflow.yml");
        Files.writeString(file, workflow());
        final Workflow workflow = Workflow.read(file);
        for (final String state : workflow.states()) {
            assertThat(workflow.rejected(state)).isEqualTo(state.equals("Rejected"));
        }
    }

    // Prevents a misspelled phase from silently losing progress on the board.
    @Test
    void refusesAPhaseNamingAnUnknownState() throws Exception {
        final Path file = root.resolve("workflow.yml");
        Files.writeString(file, workflow().replace("[Idea]", "[Unknown]"));
        assertThatThrownBy(() -> Workflow.read(file))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining(file + ":8:")
                .hasMessageContaining("Unknown");
    }

    // Prevents ambiguous configuration from assigning different meanings to the same state.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "unknown-root",
                "unknown-state-key",
                "unknown-phase-key",
                "duplicate-key",
                "duplicate-state",
                "duplicate-phase",
                "duplicate-member",
                "two-phases",
                "empty-name",
                "multiline-name",
                "folded-name",
                "boolean",
                "two-documents",
                "empty-states"
            })
    void refusesMalformedWorkflowsWithFileAndLine(String defect) throws Exception {
        String yaml = workflow();
        yaml =
                switch (defect) {
                    case "unknown-root" -> yaml + "extra: false\n";
                    case "unknown-state-key" ->
                            yaml.replace("name: Idea", "extra: true, name: Idea");
                    case "unknown-phase-key" ->
                            yaml.replace("name: Early", "extra: true, name: Early");
                    case "duplicate-key" -> yaml.replace("name: Idea", "name: Idea, name: Idea");
                    case "duplicate-state" -> yaml.replace("name: Rework,", "name: Idea,");
                    case "duplicate-phase" -> yaml.replace("name: Working", "name: Early");
                    case "duplicate-member" -> yaml.replace("[Idea]", "[Idea, Idea]");
                    case "two-phases" ->
                            yaml.replace("[Rework, Reworking]", "[Idea, Rework, Reworking]");
                    case "empty-name" -> yaml.replace("name: Idea", "name: ''");
                    case "multiline-name" -> yaml.replace("name: Idea", "name: \"one\\ntwo\"");
                    case "folded-name" ->
                            yaml.replace(
                                    "  - {name: Idea, closed: false}",
                                    "  - name: >-\n      one\n      two\n    closed: false");
                    case "boolean" -> yaml.replace("closed: false", "closed: 'false'");
                    case "two-documents" -> yaml + "---\nstates: []\nphases: []\n";
                    case "empty-states" -> "states: []\nphases: []\n";
                    default -> throw new AssertionError(defect);
                };
        final Path file = root.resolve("workflow.yml");
        Files.writeString(file, yaml);
        assertThatThrownBy(() -> Workflow.read(file))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageMatching(java.util.regex.Pattern.quote(file.toString()) + ":[0-9]+:.*");
    }

    @Test
    void readsFlagsOrderAndImmutablePhases() throws Exception {
        final Path file = root.resolve("workflow.yml");
        Files.writeString(file, workflow());
        final Workflow workflow = Workflow.read(file);
        assertThat(workflow.states())
                .containsExactly("Idea", "Rework", "Reworking", "Finished", "Rejected");
        assertThat(workflow.order("Reworking")).isEqualTo(2);
        assertThat(workflow.measured("Idea")).isFalse();
        assertThat(workflow.measured("Reworking")).isTrue();
        assertThat(workflow.closed("Finished")).isTrue();
        assertThat(workflow.phases().get(1).states()).containsExactly("Rework", "Reworking");
        assertThatThrownBy(() -> workflow.states().add("Other"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> workflow.phases().get(1).states().add("Other"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> workflow.order("Unknown")).hasMessageContaining(file.toString());
    }

    // Prevents the shared workflow's comments or new states from making callers use a fallback.
    @Test
    void readsTheSettledWorkflowWithComments() throws Exception {
        final Path file = Path.of("src/test/resources/workflow.yml");
        final Workflow workflow = Workflow.read(file);
        assertThat(workflow.states())
                .containsExactly(
                        "Idea",
                        "Accepted",
                        "In analysis",
                        "Analyzed",
                        "Under estimation",
                        "Estimated",
                        "Backlog",
                        "Implementing",
                        "Reading",
                        "Reworking",
                        "Review",
                        "Rework",
                        "Finishing",
                        "Finished",
                        "Rejected");
        assertThat(workflow.phases().stream().map(Workflow.Phase::name))
                .containsExactly("Ideas", "Analysis", "Estimation", "Backlog", "Build", "Done");
        assertThat(workflow.states().stream().filter(workflow::measured))
                .containsExactly(
                        "Implementing", "Reading", "Reworking", "Review", "Finishing", "Finished");
        final Path inline = root.resolve("inline.yml");
        Files.writeString(
                inline,
                "# leading comment\nstates: # states comment\n  - {name: Idea, closed: false} # state comment\nphases: [] # phases comment\n");
        assertThat(Workflow.read(inline).states()).containsExactly("Idea");
    }

    @Test
    void readsABoxAndRefusesOneLongerThanItsLimit() throws Exception {
        // Harm: a label too long for its box clips on the board, or a box read silently as none.
        final String boxed =
                workflow()
                        .replace(
                                "{name: Finished, closed: true}",
                                "{name: Finished, closed: true, box: Prepare finished}");
        assertThat(Workflow.read(boxed).board().boxes())
                .as("the box the state names")
                .containsExactly(java.util.Map.entry("Finished", "Prepare finished"));
        assertThatThrownBy(() -> Workflow.read(boxed.replace("Prepare finished", "x".repeat(41))))
                .as("a label over 40 characters fails the load naming its line")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("workflow.yml:5:")
                .hasMessageContaining("at most 40");
    }
}
