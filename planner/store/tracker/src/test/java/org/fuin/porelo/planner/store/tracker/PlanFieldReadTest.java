package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The board's text field Plan read into each issue: the plan that holds it, or none. */
class PlanFieldReadTest {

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
                            ProjectRepository.named(List.of("example-project")),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private static final StoryStates STATES = states -> states.isEmpty() ? null : states.getFirst();

    private static final Instant WHEN = Instant.parse("2026-11-20T10:00:00Z");

    private static final Map<String, String> WITH_PLAN =
            Map.of(
                    "F_status", FieldNames.STATUS,
                    "F_worker", FieldNames.WORKER,
                    "F_risk", FieldNames.RISK,
                    "F_plan", FieldNames.PLAN);

    private static final Map<String, String> WITHOUT_PLAN =
            Map.of(
                    "F_status", FieldNames.STATUS,
                    "F_worker", FieldNames.WORKER,
                    "F_risk", FieldNames.RISK);

    private static String node(final int index) {
        return REPOSITORY.substring(REPOSITORY.indexOf('/') + 1) + "#" + (index + 1);
    }

    private static BoardModel.ProjectItem item(
            final int index,
            final boolean story,
            final @Nullable Integer parent,
            final List<Integer> subIssues,
            final @Nullable String plan) {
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
                        parent == null ? null : node(parent),
                        new BoardModel.IssueRefs(
                                subIssues.stream()
                                        .map(
                                                sub ->
                                                        new BoardModel.IssueRef(
                                                                node(sub),
                                                                sub + 1L,
                                                                REPOSITORY,
                                                                URI.create(
                                                                        "https://github.com/"
                                                                                + REPOSITORY
                                                                                + "/issues/"
                                                                                + (sub + 1))))
                                        .toList(),
                                LAST,
                                subIssues.size()),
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
            values.add(new BoardModel.ItemValue("F_status", "O_Idea", "Idea", null, null, WHEN));
            values.add(new BoardModel.ItemValue("F_worker", "O_Agent", "Agent", null, null, WHEN));
            values.add(new BoardModel.ItemValue("F_risk", "O_small", "small", null, null, WHEN));
        }
        if (plan != null) {
            values.add(new BoardModel.ItemValue("F_plan", null, null, plan, null, WHEN));
        }
        return new BoardModel.ProjectItem(
                "PVTI_" + index, false, issue, values, LAST, values.size(), null);
    }

    /** A story holding three issues: one in a plan, one with the field empty, one never set. */
    private static Map<String, BoardModel.ProjectItem> items() {
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        for (final BoardModel.ProjectItem item :
                List.of(
                        item(0, true, null, List.of(1, 2, 3), null),
                        item(1, false, 0, List.of(), "host-1/plan-7"),
                        item(2, false, 0, List.of(), ""),
                        item(3, false, 0, List.of(), null))) {
            items.put(item.id(), item);
        }
        return items;
    }

    private static Snapshot read(final Map<String, String> fieldNames) {
        return BoardMapping.mappedSnapshot(
                CONFIG,
                faults(fieldNames.containsValue(FieldNames.PLAN)),
                items(),
                fieldNames,
                Map.of(),
                Map.of(),
                List.of(),
                STATES);
    }

    /**
     * The field faults the board's check finds in a project holding every field the store uses,
     * each of its kind, and the text field Plan or not, as a read finds them.
     */
    private static List<String> faults(final boolean plan) {
        final Map<String, String> dataTypes = new LinkedHashMap<>();
        FieldNames.ALL.forEach((name, kind) -> dataTypes.put(name, kind.name()));
        if (plan) {
            dataTypes.put(FieldNames.PLAN, "TEXT");
        } else {
            dataTypes.remove(FieldNames.PLAN);
        }
        final List<String> faults = new ArrayList<>();
        BoardMapping.checkFields(CONFIG, dataTypes, Map.of(), faults);
        return faults;
    }

    private static Issue issue(final Snapshot snapshot, final int index) {
        return snapshot.board().issues().stream()
                .filter(issue -> issue.title().equals("Issue " + index))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void anIssueInAPlanCarriesTheFieldsText() {
        // Harm: an issue a plan holds reads as free, so a second plan takes it and two plans
        // start the same work.
        assertThat(issue(read(WITH_PLAN), 1).plan())
                .as("the plan named on the board")
                .isEqualTo("host-1/plan-7");
    }

    @Test
    void anEmptyOrUnsetFieldReadsAsFree() {
        // Harm: an issue whose field is empty or never set reads as held, so no plan can take it.
        final Snapshot snapshot = read(WITH_PLAN);

        assertThat(issue(snapshot, 2).plan()).as("an empty field").isNull();
        assertThat(issue(snapshot, 3).plan()).as("a field never set").isNull();
    }

    @Test
    void aProjectWithoutTheFieldReadsEveryIssueFreeWithoutAWarning() {
        // Harm: a project that never made the field Plan fails its read or warns on every issue,
        // though nothing about the board is wrong.
        final Snapshot without = read(WITHOUT_PLAN);
        final Snapshot with = read(WITH_PLAN);

        for (final int index : List.of(1, 2, 3)) {
            assertThat(issue(without, index).plan()).as("issue %d", index).isNull();
            assertThat(issue(without, index).warnings())
                    .as("issue %d warns as with the field", index)
                    .isEqualTo(issue(with, index).warnings());
        }
        assertThat(without.board().faults()).as("no fault").isEqualTo(with.board().faults());
        assertThat(without.fieldFaults())
                .as("the board's check finds no fault more without the field")
                .isEqualTo(with.fieldFaults())
                .noneMatch(fault -> fault.contains(FieldNames.PLAN));
    }
}
