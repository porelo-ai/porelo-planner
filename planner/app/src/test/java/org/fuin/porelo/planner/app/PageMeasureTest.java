package org.fuin.porelo.planner.app;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.ObjectMapper;

/** No page class serializes a whole candidate page to measure it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PageMeasureTest {

    /**
     * Let go of with the class, since it is large and every test of the module shares one memory.
     */
    private final JavaClasses imports =
            new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    // A module's test jar on this class path holds test classes too.
                    .withImportOption(location -> !location.contains("-tests.jar"))
                    .importPackages("org.fuin.porelo.planner");

    /**
     * The page code's own serializing methods: its one per-item measure, which the pager hands an
     * empty answer or an answer of one item, and the selection's identity, a list of names.
     */
    private static final DescribedPredicate<JavaCodeUnit> MEASURE =
            DescribedPredicate.describe(
                    "the per-item measure PageReads.characters or the selection's identity"
                            + " PageReads.selection",
                    (JavaCodeUnit unit) ->
                            unit.getOwner().isEquivalentTo(PageReads.class)
                                    && List.of("characters", "selection").contains(unit.getName()));

    private static final DescribedPredicate<JavaMethodCall> SERIALIZES =
            DescribedPredicate.describe(
                    "serialize with AnswerJson.write or ObjectMapper.writeValueAsString"
                            + " outside "
                            + MEASURE.getDescription(),
                    (JavaMethodCall call) -> serializes(call) && !MEASURE.test(call.getOrigin()));

    private static boolean serializes(final JavaMethodCall call) {
        return call.getTargetOwner().isEquivalentTo(AnswerJson.class)
                        && call.getName().equals("write")
                || call.getTargetOwner().isAssignableTo(ObjectMapper.class)
                        && call.getName().equals("writeValueAsString");
    }

    // Harm: a page measured by serializing each growing candidate costs k*k/2 serializations for k
    // items, so a long page of large items takes seconds and the window's read times out.
    @Test
    void noPageClassSerializesAWholeCandidateToMeasureIt() {
        assertThat(imports.contain(PageReads.class)).as("the page code is imported").isTrue();
        assertThat(
                        imports.get(PageReads.class).getMethodCallsFromSelf().stream()
                                .filter(PageMeasureTest::serializes)
                                .map(call -> call.getOrigin().getName())
                                .distinct()
                                .sorted()
                                .toList())
                .as("the page code's methods that serialize")
                .containsExactly("characters", "selection");

        noClasses()
                .that()
                .haveSimpleNameEndingWith("Reads")
                .should()
                .callMethodWhere(SERIALIZES)
                .because(
                        "a page measures each item once and its envelope once, never a whole"
                                + " candidate")
                .check(imports);
    }
}
