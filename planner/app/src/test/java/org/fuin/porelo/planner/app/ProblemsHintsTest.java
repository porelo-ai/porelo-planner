package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.app.answers.TrackerProblemParameters;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class ProblemsHintsTest {

    @Test
    void theNativeImageKeepsTheItemsAnItemChangedRefusalNames() {
        // Harm: the native executable cannot write the items an ItemChanged refusal names, which
        // no handler's return type names, so every such refusal reaches the window as a 500.
        final RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, Problems.class);

        assertThat(RuntimeHintsPredicates.reflection().onType(ChangedItem.class).test(hints))
                .as("ChangedItem kept for Jackson")
                .isTrue();
    }

    @Test
    void theNativeImageFindsEveryHandlerOfARefusal() {
        // Harm: a handler the served class inherits is not seen in the native executable, so its
        // refusal reaches the window as an empty 500 while every test on the JVM passes.
        final RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, Problems.class);

        final java.util.List<java.lang.reflect.Method> handlers =
                java.util.stream.Stream.of(Problems.class, RefusalAnswers.class)
                        .flatMap(type -> java.util.Arrays.stream(type.getDeclaredMethods()))
                        .filter(
                                method ->
                                        method.isAnnotationPresent(
                                                org.springframework.web.bind.annotation
                                                        .ExceptionHandler.class))
                        .toList();
        assertThat(handlers).as("the handlers of every refusal").hasSize(6);
        for (final java.lang.reflect.Method handler : handlers) {
            assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(handler).test(hints))
                    .as("%s can be called", handler)
                    .isTrue();
        }
    }

    @Test
    void theNativeImageKeepsTheParametersOfTextAndBoardChangeRefusals() throws Exception {
        // Harm: a refusal loses the part to repair or new item's key in the native executable.
        final RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, Problems.class);

        assertThat(
                        RuntimeHintsPredicates.reflection()
                                .onType(TrackerProblemParameters.class)
                                .test(hints))
                .as("typed problem parameters kept for Jackson")
                .isTrue();
        for (final String field : java.util.List.of("part", "fault", "found", "key")) {
            assertThat(
                            RuntimeHintsPredicates.reflection()
                                    .onMethodInvocation(
                                            TrackerProblemParameters.class.getDeclaredMethod(field))
                                    .test(hints))
                    .as("the %s parameter can be written", field)
                    .isTrue();
        }
        assertThat(
                        RuntimeHintsPredicates.reflection()
                                .onType(
                                        TrackerProblemParameters.class
                                                .getDeclaredMethod("fault")
                                                .getReturnType())
                                .test(hints))
                .as("the fault's enum kept for Jackson")
                .isTrue();
    }
}
