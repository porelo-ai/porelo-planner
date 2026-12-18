package org.fuin.porelo.planner.core.views;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The views reach the language only by its public boundary and know nothing of the app. */
class ViewsLayeringTest {

    private static final JavaClasses CLASSES =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("org.fuin.porelo.planner");

    private static final String QUERY = "org.fuin.porelo.planner.core.query.";

    private static final Set<String> BOUNDARY =
            Set.of(
                    QUERY + "Query",
                    QUERY + "Catalog",
                    QUERY + "View",
                    QUERY + "Column",
                    QUERY + "Type",
                    QUERY + "Answer",
                    QUERY + "QueryRefusal");

    // Harm: a view that reaches the parser's inner types ties the model to the language's workings.
    @Test
    void theViewsDependOnTheModelAndOnTheLanguagesPublicTypesOnly() {
        assertThat(CLASSES.contain("org.fuin.porelo.planner.core.views.TrackerViews"))
                .as("the views' classes are imported")
                .isTrue();

        classes()
                .that()
                .resideInAPackage("org.fuin.porelo.planner.core.views..")
                .should()
                .onlyDependOnClassesThat(
                        DescribedPredicate.describe(
                                "are java, jspecify, the store, the core model, its work records and its plan, the"
                                        + " views or the language's public types",
                                (JavaClass target) ->
                                        target.getPackageName().startsWith("java")
                                                || target.getPackageName()
                                                        .startsWith("org.jspecify")
                                                || target.getPackageName()
                                                        .startsWith("org.fuin.porelo.planner.store")
                                                || target.getPackageName()
                                                        .equals("org.fuin.porelo.planner.core")
                                                || target.getPackageName()
                                                        .equals("org.fuin.porelo.planner.core.work")
                                                || target.getPackageName()
                                                        .equals("org.fuin.porelo.planner.core.plan")
                                                || target.getPackageName()
                                                        .startsWith(
                                                                "org.fuin.porelo.planner.core.views")
                                                || BOUNDARY.contains(target.getName())))
                .check(CLASSES);
    }
}
