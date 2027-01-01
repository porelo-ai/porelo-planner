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
                  - {name: Rework, closed: false, review: true}
                  - {name: Reworking, closed: false, measured: true, working: true}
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
                "# leading comment\nstates: # states comment\n  - {name: Building, closed: false, working: true} # state comment\n  - {name: Review, closed: false, review: true}\nphases: [] # phases comment\n");
        assertThat(Workflow.read(inline).states()).containsExactly("Building", "Review");
    }

    @Test
    void readsWhichStatesAreWorkingAndWhichOneWaitsForReview() throws Exception {
        // Harm: a board that takes a hand move into a state a run works in.
        final org.fuin.porelo.planner.store.Workflow board =
                Workflow.read(Path.of("src/test/resources/workflow.yml")).board();
        assertThat(board.working())
                .as("the states marked working, in the workflow's order")
                .containsExactly(
                        "In analysis", "Under estimation", "Implementing", "Reading", "Reworking");
        assertThat(board.review()).as("the state marked review").isEqualTo("Review");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"working", "review"})
    void refusesAWorkflowThatMarksNoStateSo(String mark) {
        // Harm: a project read without the mark lets a hand move into a state a run works in, or
        // gives no story its review.
        for (final String without :
                java.util.List.of(
                        workflow().replace(", " + mark + ": true", ""),
                        workflow().replace(mark + ": true", mark + ": false"))) {
            assertThatThrownBy(() -> Workflow.read(without))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("stories/workflow.yml:")
                    .hasMessageContaining("no state is marked " + mark + ": true");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "Finished, closed: true | Finished, closed: true, working: true | 5 | Finished is closed and cannot be marked working",
                "Finished, closed: true | Finished, closed: true, review: true | 5 | Finished is closed and cannot be marked review",
                "Rework, closed: false, review: true | Rework, closed: false, review: true, working: true | 3 | Rework is marked both working and review",
                "Idea, closed: false | Idea, closed: false, review: true | 3 | Idea and Rework are both marked review"
            })
    void refusesMarksThatContradictNamingThePlace(
            String given, String marked, int line, String fault) {
        // Harm: closed work worked on again, or two places to wait for the person's review.
        assertThatThrownBy(() -> Workflow.read(workflow().replace(given, marked)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stories/workflow.yml:" + line + ":")
                .hasMessageContaining(fault);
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

    private static String talking() {
        return """
                states:
                  - {name: Idea, closed: false}
                  - {name: Talking, closed: false, working: true, pre-analysis: true}
                  - {name: Accepted, closed: false}
                  - {name: Building, closed: false, measured: true, working: true}
                  - {name: Review, closed: false, measured: true, review: true}
                  - {name: Finished, closed: true}
                phases: []
                """;
    }

    @Test
    void aProjectMarksItsOwnPreAnalysisAndOneThatMarksNoneHasNone() throws Exception {
        // Harm: a project's own workflow can never have a story pre-analyzed, or gets a state it
        // never named.
        assertThat(Workflow.read(talking()).board().preAnalysis())
                .as("the state marked")
                .isEqualTo("Talking");
        assertThat(Workflow.read(workflow()).board().preAnalysis()).as("none marked").isNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "pre-analysis: true | pre-analysis: maybe | 3 | expected true or false",
                "pre-analysis: true | preanalysis: true | 3 | preanalysis",
                "'working: true, pre-analysis' | pre-analysis | 3 | Talking is marked pre-analysis and not marked working",
                "Finished, closed: true | Finished, closed: true, pre-analysis: true | 7 | Finished is closed and cannot be marked pre-analysis",
                "measured: true, working: true | measured: true, working: true, pre-analysis: true | 5 | Talking and Building are both marked pre-analysis",
                "Accepted, closed: false | Accepted, closed: false, working: true | 3 | Talking is marked pre-analysis and is not followed by a waiting state"
            })
    void refusesAPreAnalysisMarkedWrongNamingThePlace(
            String given, String marked, int line, String fault) {
        // Harm: a story is moved where its issues cannot follow, or nobody learns why it is not.
        assertThatThrownBy(() -> Workflow.read(talking().replace(given, marked)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stories/workflow.yml:" + line + ":")
                .hasMessageContaining(fault);
    }
}
