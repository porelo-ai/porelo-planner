package org.fuin.porelo.planner.app;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** The app reaches the query language and the model's views only by their public boundary. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueryLayeringTest {

    /**
     * Let go of with the class, since it is large and every test of the module shares one memory.
     */
    private final JavaClasses imports =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("org.fuin.porelo.planner.app");

    private static final String QUERY = "org.fuin.porelo.planner.core.query.";
    private static final String VIEWS = "org.fuin.porelo.planner.core.views.";

    private static final Set<String> ALLOWED =
            Set.of(
                    QUERY + "Query",
                    QUERY + "Catalog",
                    QUERY + "View",
                    QUERY + "Column",
                    QUERY + "Type",
                    QUERY + "Answer",
                    QUERY + "QueryRefusal",
                    VIEWS + "TrackerViews",
                    VIEWS + "PlanViews",
                    VIEWS + "Caller",
                    VIEWS + "Owners",
                    VIEWS + "Held",
                    VIEWS + "Records",
                    VIEWS + "PlanReads");

    // Harm: an app class that reaches a parser or row builder ties the HTTP layer to the language's
    // workings, so the language could no longer change behind its boundary.
    @Test
    void theAppUsesOnlyTheBoundaryTypesOfTheLanguageAndTheViews() {
        assertThat(imports.contain("org.fuin.porelo.planner.app.TrackerQueryController"))
                .as("the app's classes are imported")
                .isTrue();

        noClasses()
                .that()
                .resideInAPackage("org.fuin.porelo.planner.app..")
                .should()
                .dependOnClassesThat(
                        DescribedPredicate.describe(
                                "are inside the language or the views, but not their boundary",
                                (JavaClass target) ->
                                        (target.getPackageName()
                                                                .startsWith(
                                                                        "org.fuin.porelo.planner.core.query")
                                                        || target.getPackageName()
                                                                .startsWith(
                                                                        "org.fuin.porelo.planner.core.views"))
                                                && !ALLOWED.contains(target.getName())))
                .check(imports);
    }
}
