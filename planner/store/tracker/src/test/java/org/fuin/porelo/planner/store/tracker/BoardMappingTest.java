package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.junit.jupiter.api.Test;

/** The mapping of a board's items, as the tracker gives them, into the planner's own terms. */
class BoardMappingTest {

    private static final BoardModel.PageInfo LAST = new BoardModel.PageInfo(false, null);

    private static final BoardModel.IssueRefs NONE = new BoardModel.IssueRefs(List.of(), LAST, 0);

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Backlog", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef("example-org", 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    ProjectRepository.named(List.of("example-project", "example-lib")),
                    Map.of(),
                    Map.of());

    private static final Map<String, String> NAMES =
            Map.of("F_status", FieldNames.STATUS, "F_priority", FieldNames.PRIORITY);

    private static BoardModel.BoardIssue issue(
            final String id,
            final String repository,
            final BoardModel.IssueRefs blockedBy,
            final List<BoardModel.IssueFieldOption> options,
            final BoardModel.PageInfo labelsPage) {
        return new BoardModel.BoardIssue(
                id,
                1L,
                1,
                "One",
                null,
                "OPEN",
                null,
                Instant.parse("2026-11-20T10:00:00Z"),
                repository,
                List.of(),
                null,
                NONE,
                blockedBy,
                labelsPage,
                null,
                null,
                options,
                0,
                List.of(),
                null,
                "NONE");
    }

    private static BoardModel.BoardIssue issue(final String id, final String repository) {
        return issue(id, repository, NONE, List.of(), LAST);
    }

    private static BoardModel.ProjectItem item(final BoardModel.BoardIssue issue) {
        return new BoardModel.ProjectItem("PVTI_" + issue.id(), false, issue, List.of(), LAST, 0);
    }

    private static BoardModel.IssueRef ref(final String id, final String repository) {
        return new BoardModel.IssueRef(id, 9L, 9, repository);
    }

    /** Every field the store uses, of its kind, each select with every option it writes. */
    private static Map<String, String> dataTypes() {
        final Map<String, String> types = new LinkedHashMap<>();
        FieldNames.ALL.forEach((name, kind) -> types.put(name, kind.name()));
        return types;
    }

    private static Map<String, Map<String, String>> optionIds() {
        final Map<String, Map<String, String>> options = new LinkedHashMap<>();
        options.put(FieldNames.STATUS, ids(WORKFLOW.states()));
        options.put(FieldNames.SIZE, ids(IssueMapping.SIZES));
        options.put(FieldNames.WORKER, ids(List.of("Agent", "Manual")));
        options.put(FieldNames.RISK, ids(Arrays.stream(Risk.values()).map(Risk::spelled).toList()));
        return options;
    }

    private static Map<String, String> ids(final List<String> options) {
        final Map<String, String> ids = new LinkedHashMap<>();
        options.forEach(option -> ids.put(option, "O_" + option));
        return ids;
    }

    private static List<String> faults(
            final Map<String, String> dataTypes, final Map<String, Map<String, String>> options) {
        final List<String> faults = new ArrayList<>();
        BoardMapping.checkFields(CONFIG, dataTypes, options, faults);
        return faults;
    }

    @Test
    void aProjectWithEveryFieldAndOptionHasNoFault() {
        assertThat(faults(dataTypes(), optionIds())).as("a whole project").isEmpty();
    }

    @Test
    void aFieldTheProjectLacksOrHoldsOfAnotherKindIsAFaultNamedOnce() {
        // Harm: a save writes to a field the project lacks, or one field of another kind named as
        // lacking every option besides.
        final Map<String, String> types = dataTypes();
        types.remove(FieldNames.ESTIMATE);
        types.put(FieldNames.WORKER, "TEXT");

        assertThat(faults(types, optionIds()))
                .as("one fault for each field")
                .containsExactly(
                        "The project has no field Estimate",
                        "The project's field Worker is not of the kind used");
    }

    @Test
    void anOptionTheStoreWritesThatAFieldLacksIsAFault() {
        // Harm: a save of a state or a risk the project's field cannot hold, found only when it
        // fails halfway.
        final Map<String, Map<String, String>> options = optionIds();
        options.put(FieldNames.STATUS, ids(List.of("Idea", "Finished")));
        options.put(FieldNames.RISK, ids(List.of("harm", "ordinary")));

        assertThat(faults(dataTypes(), options))
                .as("each option missing")
                .containsExactly(
                        "The project's field Status has no option Backlog",
                        "The project's field Risk has no option small");
    }

    @Test
    void aClosedStateTheStatusFieldLacksIsAFault() {
        // Harm: a project whose Status holds the open states alone read without a word, so an
        // issue's closed state, which is its Status, cannot be written.
        final Map<String, Map<String, String>> options = optionIds();
        options.put(FieldNames.STATUS, ids(List.of("Idea", "Backlog")));

        assertThat(faults(dataTypes(), options))
                .as("the closed state named as missing")
                .containsExactly("The project's field Status has no option Finished");
    }

    private static final Workflow RENAMED =
            new Workflow(
                    List.of("Idea", "Backlog check", "Backlog", "Finished"),
                    List.of(
                            new Workflow.Phase(
                                    "All",
                                    List.of("Idea", "Backlog check", "Backlog", "Finished"))),
                    List.of("Finished"));

    private static ProjectConfig renamedConfig(final Map<String, Map<String, String>> options) {
        return new ProjectConfig(
                CONFIG.forge(),
                CONFIG.project(),
                CONFIG.commit(),
                RENAMED,
                CONFIG.work(),
                CONFIG.repositories(),
                Map.of(),
                options);
    }

    private static Map<String, Map<String, String>> statusBeforeTheRename() {
        final Map<String, Map<String, String>> options = optionIds();
        options.put(
                FieldNames.STATUS,
                ids(List.of("Idea", "Preparing for Backlog", "Backlog", "Finished")));
        return options;
    }

    private static final String RENAME_FAULT =
            "The project's field Status has no option Backlog check:"
                    + " rename the option Preparing for Backlog to Backlog check";

    @Test
    void aStatusOptionUnderTheStateNameBeforeItsRenameIsNamedToBeRenamed() {
        // Harm: a board left out with only the missing option named, so the person adds a second
        // option beside the old one and the items standing in the old one lose their state.
        final Map<String, Map<String, String>> options = statusBeforeTheRename();
        final List<String> faults = new ArrayList<>();
        BoardMapping.checkFields(renamedConfig(options), dataTypes(), options, faults);

        assertThat(faults)
                .as("the option to rename and its new name")
                .containsExactly(RENAME_FAULT);
    }

    @Test
    void aCopyNamingTheMissingStateAloneNamesTheOptionToRename() {
        // Harm: a board copy written before the hint keeps naming the missing option alone after a
        // restart, or names it twice.
        final List<String> copied =
                List.of("The project's field Status has no option Backlog check", "other fault");

        assertThat(BoardMapping.withStatusOptions(copied, renamedConfig(statusBeforeTheRename())))
                .as("the copy's own fault replaced by the hint, once")
                .containsExactlyInAnyOrder("other fault", RENAME_FAULT);
    }

    @Test
    void noRenameIsNamedWhenTheOldNameIsAStateOfTheProjectsOwnWorkflow() {
        // Harm: following the hint moves every item of the project's own state into another one.
        final Workflow both =
                new Workflow(
                        List.of("Idea", "Preparing for Backlog", "Backlog check", "Finished"),
                        List.of(
                                new Workflow.Phase(
                                        "All",
                                        List.of(
                                                "Idea",
                                                "Preparing for Backlog",
                                                "Backlog check",
                                                "Finished"))),
                        List.of("Finished"));
        final Map<String, Map<String, String>> options = optionIds();
        options.put(FieldNames.STATUS, ids(List.of("Idea", "Preparing for Backlog", "Finished")));
        final ProjectConfig config =
                new ProjectConfig(
                        CONFIG.forge(),
                        CONFIG.project(),
                        CONFIG.commit(),
                        both,
                        CONFIG.work(),
                        CONFIG.repositories(),
                        Map.of(),
                        options);
        final List<String> faults = new ArrayList<>();
        BoardMapping.checkFields(config, dataTypes(), options, faults);

        assertThat(faults)
                .as("the missing option named alone")
                .containsExactly("The project's field Status has no option Backlog check");
        assertThat(
                        BoardMapping.withStatusOptions(
                                List.of("The project's field Status has no option Backlog check"),
                                config))
                .as("a copy's fault named alone too")
                .containsExactly("The project's field Status has no option Backlog check");
    }

    @Test
    void aCopysStatusFaultForAnOptionAddedSinceIsDropped() {
        // Harm: a board stays left out for an option the person has added since its copy was
        // written.
        final List<String> copied =
                List.of("The project's field Status has no option Backlog check");

        assertThat(BoardMapping.withStatusOptions(copied, renamedConfig(optionIdsOf(RENAMED))))
                .as("no fault once the field holds every state")
                .isEmpty();
    }

    private static Map<String, Map<String, String>> optionIdsOf(final Workflow workflow) {
        final Map<String, Map<String, String>> options = optionIds();
        options.put(FieldNames.STATUS, ids(workflow.states()));
        return options;
    }

    @Test
    void aMissingStatusOptionWithoutItsOldNameIsNamedAlone() {
        // Harm: a rename named for an option the board never held, which the person cannot find.
        final Map<String, Map<String, String>> options = optionIds();
        options.put(FieldNames.STATUS, ids(List.of("Idea", "Backlog", "Finished")));
        final List<String> faults = new ArrayList<>();
        BoardMapping.checkFields(renamedConfig(options), dataTypes(), options, faults);

        assertThat(faults)
                .as("no rename offered for an option the board never held")
                .containsExactly("The project's field Status has no option Backlog check");
    }

    @Test
    void theIssuePriorityWinsOverAProjectPriority() {
        // Harm: a priority set on the board's own field shown over the one the issue holds, so
        // the person's choice on the issue is lost.
        final BoardModel.BoardIssue held =
                issue(
                        "I_1",
                        "example-org/example-project",
                        NONE,
                        List.of(new BoardModel.IssueFieldOption(FieldNames.PRIORITY, "High")),
                        LAST);
        final List<BoardModel.ItemValue> values =
                List.of(
                        new BoardModel.ItemValue("F_status", "O_idea", "Idea", null, null, null),
                        new BoardModel.ItemValue("F_priority", "O_low", "Low", null, null, null));

        assertThat(BoardMapping.values(values, NAMES, held))
                .as("the issue's own priority and the status")
                .containsExactly(Map.entry("Status", "Idea"), Map.entry("Priority", "High"));
        assertThat(BoardMapping.heldPriority(issue("I_2", "example-org/example-project")))
                .as("an issue without a priority of its own")
                .isNull();
    }

    @Test
    void aFieldNotNamedAndTheTitleFieldAreNoValues() {
        // Harm: a title a save wrote looks like a field somebody else changed.
        final Map<String, String> names = Map.of("F_title", FieldNames.TITLE);
        final List<BoardModel.ItemValue> values =
                List.of(
                        new BoardModel.ItemValue("F_title", null, null, "One", null, null),
                        new BoardModel.ItemValue("F_other", null, null, "x", null, null));

        assertThat(BoardMapping.values(values, names)).as("no value taken").isEmpty();
    }

    @Test
    void blockersOffTheBoardAreNamedOnceInTheOrderTheItemsNameThem() {
        // Harm: a blocker outside the project never read, so its issue shows free; or a blocker on
        // the board read twice.
        final BoardModel.IssueRef far = ref("I_far", "other-org/elsewhere");
        final BoardModel.IssueRef near = ref("I_lib", "example-org/example-lib");
        final BoardModel.IssueRefs both = new BoardModel.IssueRefs(List.of(far, near), LAST, 2);
        final Map<String, BoardModel.ProjectItem> items = new LinkedHashMap<>();
        items.put(
                "PVTI_1", item(issue("I_1", "example-org/example-project", both, List.of(), LAST)));
        items.put(
                "PVTI_2",
                item(
                        issue(
                                "I_2",
                                "example-org/example-project",
                                new BoardModel.IssueRefs(List.of(far), LAST, 1),
                                List.of(),
                                LAST)));
        // A repository the tracker names in capitals is the project's own.
        items.put("PVTI_lib", item(issue("I_lib", "Example-Org/Example-Lib")));

        assertThat(BoardMapping.offBoard(items, CONFIG))
                .as("the blocker outside, once")
                .containsOnlyKeys("I_far");
    }

    @Test
    void aWholePageCountsTheIssuesTheTrackerLeavesOutAndASecondPageNone() {
        // Harm: an item cut at one page of blockers is shown with waits not readable for the
        // blockers after, or a blocker the person cannot see is taken as none.
        final List<BoardModel.IssueRef> one = List.of(ref("I_far", "other-org/elsewhere"));

        assertThat(BoardMapping.unseen(new BoardModel.IssueRefs(one, LAST, 3)))
                .as("two counted but not named")
                .isEqualTo(2);
        assertThat(
                        BoardMapping.unseen(
                                new BoardModel.IssueRefs(
                                        one, new BoardModel.PageInfo(true, "more"), 150)))
                .as("none counted unseen past one page")
                .isZero();
    }

    @Test
    void anItemWithLabelsOrValuesPastOnePageIsPartial() {
        // Harm: an item read past one page kept in the copy as though it were whole.
        final BoardModel.PageInfo more = new BoardModel.PageInfo(true, "next");
        final BoardModel.BoardIssue whole = issue("I_1", "example-org/example-project");
        final BoardModel.BoardIssue labels =
                issue("I_1", "example-org/example-project", NONE, List.of(), more);

        assertThat(BoardMapping.partial(LAST, whole)).as("whole").isFalse();
        assertThat(BoardMapping.partial(more, whole)).as("values past one page").isTrue();
        assertThat(BoardMapping.partial(LAST, labels)).as("labels past one page").isTrue();
    }

    @Test
    void aDraftItemIsLeftOutWithoutAFault() {
        // Harm: a draft or pull request on the board shown as an issue, or named as a fault.
        final List<String> faults = new ArrayList<>();
        final Set<String> overflowing = new HashSet<>();
        final BoardModel.ProjectItem draft =
                new BoardModel.ProjectItem("PVTI_draft", false, null, List.of(), LAST, 0);

        assertThat(BoardMapping.view(draft, CONFIG, NAMES, faults, overflowing))
                .as("no view")
                .isNull();
        assertThat(faults).as("no fault").isEmpty();
        assertThat(overflowing).as("nothing overflowing").isEmpty();
    }
}
