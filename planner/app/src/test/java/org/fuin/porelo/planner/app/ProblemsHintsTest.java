package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class ProblemsHintsTest {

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
        assertThat(handlers).as("the handlers of every refusal").hasSize(5);
        for (final java.lang.reflect.Method handler : handlers) {
            assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(handler).test(hints))
                    .as("%s can be called", handler)
                    .isTrue();
        }
    }
}
