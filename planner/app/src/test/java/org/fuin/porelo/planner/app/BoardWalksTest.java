package org.fuin.porelo.planner.app;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Only the board's index looks items up across the whole board: a class that walks {@link
 * Board#issues()} or {@link Board#stories()} does so once per answer or change, and is named here
 * with why.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BoardWalksTest {

    private static final String PLANNER = "org.fuin.porelo.planner.";

    /** The classes that walk the whole board once per answer or change, each with why. */
    private static final Map<String, String> ALLOWED =
            Map.ofEntries(
                    entry("app.BoardChangeWrites", "maps the board once for a change's preview"),
                    entry(
                            "app.BoardViews",
                            "the issues in no story, once per answer, and one walk per detail"),
                    entry("app.BoardLog", "counts the board's items once per read for the log"),
                    entry(
                            "app.FrameAnswers",
                            "finds a frame's changed items where two boards' lists stop matching,"
                                    + " once per frame; maps only those"),
                    entry("app.IssueCreation", "copies the board once with a new issue in it"),
                    entry("app.MoveService", "maps the board once per step of a staged move"),
                    entry("app.PendingBoard", "lays the queued states over the board once"),
                    entry("app.PlanService", "keys the board's items once for a plan's facts"),
                    entry(
                            "app.ProposalChecks",
                            "keys every issue's blockers once per acceptance for circles, and maps"
                                    + " the board once per blocker an analysis proposes"),
                    entry(
                            "app.UnknownOutcomes",
                            "looks a held create up by its title over all items, only for a held"
                                    + " save whose write the tracker did not tell, past the lag:"
                                    + " once per judgment and once per such save in an answer"),
                    entry("app.BoardItemReads", "filters the stories once for the stories' page"),
                    entry(
                            "app.WorkService",
                            "finds the stories in their pre-analysis once per frame, those no start"
                                    + " of this planner is known for too"),
                    entry("app.BoardAnswers", "the board answer's own one walk"),
                    entry(
                            "app.WorkingIssues",
                            "finds the issues in work once per read of the project's work; a"
                                    + " frame takes them from its own walk"),
                    entry("app.mock.MockStore", "the mock store, which copies its board per save"),
                    entry(
                            "app.RunAccounts",
                            "keys the issues by the name tasks give them, once per pass that finds"
                                    + " a run to add"),
                    entry("core.AgentReads", "the outline walks the board once per answer"),
                    entry("core.BoardChanges", "keys every issue's blockers once for circles"),
                    entry("core.Edits", "keys every holder and every blocker once per edit"),
                    entry("core.FieldsOfMany", "lays a call's story lists over the board once"),
                    entry("core.FreedBlockers", "a rule over all issues, once per change"),
                    entry("core.GiveBacks", "maps the board once per offer owed back"),
                    entry("core.MinutesLeft", "samples all finished issues once per board"),
                    entry("core.MoveIssues", "maps the board once per step of a batch"),
                    entry("core.Moves", "plans a batch over all issues, once per batch"),
                    entry(
                            "core.NearestIssue",
                            "reads every finished issue's words once per start of an analysis"),
                    entry("core.NextStep", "a rule over all sub-issues, once per writes"),
                    entry(
                            "core.PlanReleases",
                            "maps the board once per count of a draft's keys, only for a draft"
                                    + " with blockers of its own, laid on as its release will"),
                    entry("core.RunReads", "a run's reads over all issues, once per judgment"),
                    entry("core.RunSaves", "maps the board once per staged save"),
                    entry("core.SearchIndex", "builds the search index once per board"),
                    entry("core.StartAcceptance", "maps the board once with the waits laid on"),
                    entry("core.StartOrders", "a rule over all issues, once per start"),
                    entry("core.StoryRules", "the stories' rules over the board, once per answer"),
                    entry("core.Targets", "a new story's title over all stories, once per edit"),
                    entry("core.Velocity", "samples all finished issues once"),
                    entry("core.Workers", "a rule over all issues, once per worker change"),
                    entry("core.WrittenVersions", "the holders of what a save wrote, once"),
                    entry(
                            "core.plan.Candidates",
                            "judges every issue for a draft once per answer, and searches them"),
                    entry("core.plan.PlanFacts", "a plan's sub-issues over all issues, once"),
                    entry("core.views.BlockerRows", "a view's rows, one walk per query"),
                    entry("core.views.IssueRows", "a view's rows, one walk per query"),
                    entry("core.views.Lookup", "a query's lookups, each built once"),
                    entry("core.views.StoryRows", "a view's rows, one walk per query"),
                    entry("store.Basis", "the versions seen of every item, once per check"),
                    entry("store.PlanningStore", "the finished stories, once per read"),
                    entry(
                            "store.tracker.LaidItems",
                            "keeps the stories' places and the sub-issues' parents once per whole"
                                    + " mapping; a change only looks one up"),
                    entry(
                            "store.tracker.ReadDependencies",
                            "lays the tracker's read over it once"));

    /**
     * Let go of with the class, since it is large and every test of the module shares one memory.
     */
    private final JavaClasses imports =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    // A module's test jar on this class path holds test classes too.
                    .withImportOption(location -> !location.contains("-tests.jar"))
                    .importPackages("org.fuin.porelo.planner");

    /** A class of the list, an inner class or a lambda's own counted with its outer class. */
    private static final DescribedPredicate<JavaClass> LISTED =
            DescribedPredicate.describe(
                    "are named as walking the whole board once per answer",
                    (JavaClass type) -> ALLOWED.containsKey(outer(type)));

    // Harm: an answer that looks an item up by walking the whole board once per item costs items
    // times board, so a board of a thousand items answers a thousand times slower than its index
    // would, and the window waits on every read.
    @Test
    void onlyTheIndexLooksItemsUpAcrossTheWholeBoard() {
        assertThat(imports.contain(BoardIndex.class))
                .as("the store's classes are imported")
                .isTrue();
        assertThat(imports.contain(PLANNER + "core.views.Lookup"))
                .as("the core's classes are imported")
                .isTrue();

        noClasses()
                .that()
                .resideInAPackage("org.fuin.porelo.planner..")
                .and()
                .doNotHaveFullyQualifiedName(BoardIndex.class.getName())
                .and(not(LISTED))
                .should()
                .callMethod(Board.class, "issues")
                .orShould()
                .callMethod(Board.class, "stories")
                .because(
                        "a story's issues and an issue's stories are found through the board's"
                                + " index, built once per board")
                .check(imports);
    }

    // Harm: a class that no longer walks the board but stays on the list lets a per-item walk
    // come back into it unseen.
    @Test
    void theListNamesExactlyTheClassesThatStillWalkTheBoard() {
        final Set<String> walking =
                imports.stream()
                        .filter(type -> !type.isEquivalentTo(BoardIndex.class))
                        .filter(
                                type ->
                                        type.getMethodCallsFromSelf().stream()
                                                .anyMatch(BoardWalksTest::walksTheBoard))
                        .map(BoardWalksTest::outer)
                        .collect(Collectors.toCollection(TreeSet::new));

        assertThat(walking).as("the classes that walk the whole board").isNotEmpty();
        assertThat(walking)
                .as("the classes that walk the whole board, as the list names them")
                .isEqualTo(new TreeSet<>(ALLOWED.keySet()));
    }

    private static boolean walksTheBoard(final JavaMethodCall call) {
        return call.getTargetOwner().isEquivalentTo(Board.class)
                && Set.of("issues", "stories").contains(call.getName())
                && call.getTarget().getRawParameterTypes().isEmpty();
    }

    /** The class's name below the planner's package, an inner class's as its outer class's. */
    private static String outer(final JavaClass type) {
        final String name = type.getName();
        final int inner = name.indexOf('$');
        return (inner < 0 ? name : name.substring(0, inner)).substring(PLANNER.length());
    }
}
