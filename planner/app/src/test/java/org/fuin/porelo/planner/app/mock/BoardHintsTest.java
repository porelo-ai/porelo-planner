package org.fuin.porelo.planner.app.mock;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Arrays;
import org.fuin.porelo.planner.store.Issue;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class BoardHintsTest {

    @Test
    void theNativeImageCanInvokeTheFactoryTheMockBoardsIssuesAreReadBy() {
        // Harm: the native executable started with --mock fails at start, since Jackson reads the
        // mock board's issues through Issue.read, which it reaches only by reflection.
        final RuntimeHints hints = new RuntimeHints();
        new MockController.BoardHints().registerHints(hints, getClass().getClassLoader());

        final Method read =
                Arrays.stream(Issue.class.getDeclaredMethods())
                        .filter(method -> method.getName().equals("read"))
                        .findFirst()
                        .orElseThrow();
        assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(read).test(hints))
                .as("Issue.read can be invoked")
                .isTrue();
    }

    @Test
    void theNativeImageHoldsTheMockPlansTheListOfEveryPlanReads() {
        // Harm: the native executable started with --mock fails the list of every plan, as the
        // image holds no resource it is not told of.
        final RuntimeHints hints = new RuntimeHints();
        new MockController.BoardHints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.resource().forResource("mock/plans.json").test(hints))
                .as("mock/plans.json is in the image")
                .isTrue();
    }
}
