package org.fuin.porelo.planner.core.query;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** The language knows nothing of the planner's model, and the model's root knows nothing of it. */
class QueryLayeringTest {

    private static final JavaClasses CLASSES =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("org.fuin.porelo.planner");

    // Harm: a language that knows the board or a store cannot be tested alone and turns into the
    // model.
    @Test
    void theLanguageDependsOnlyOnJavaJspecifyAndItself() {
        assertThat(CLASSES.contain("org.fuin.porelo.planner.core.query.Query"))
                .as("the language's classes are imported")
                .isTrue();

        classes()
                .that()
                .resideInAPackage("org.fuin.porelo.planner.core.query..")
                .should()
                .onlyDependOnClassesThat()
                .resideInAnyPackage(
                        "java..", "org.jspecify..", "org.fuin.porelo.planner.core.query..")
                .check(CLASSES);
    }

    // Harm: a model class that reaches into the language lets a rule of the language decide a rule
    // of the flow.
    @Test
    void theCoreRootDependsOnNeitherTheLanguageNorTheViews() {
        assertThat(CLASSES.contain("org.fuin.porelo.planner.core.WorkRun"))
                .as("the core root's classes are imported")
                .isTrue();

        noClasses()
                .that()
                .resideInAPackage("org.fuin.porelo.planner.core")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.fuin.porelo.planner.core.query..",
                        "org.fuin.porelo.planner.core.views..")
                .check(CLASSES);
    }
}
