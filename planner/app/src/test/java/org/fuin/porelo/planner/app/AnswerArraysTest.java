package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

/** The arrays of the planner's own types are registered for the native image. */
class AnswerArraysTest {

    @Test
    void theArrayOfEveryTypeOfThePlannersOwnIsRegistered() {
        // Harm: in the native executable, a kept record holding a list could not be read, since
        // Jackson could not make the array of the list's element type.
        final RuntimeHints hints = new RuntimeHints();
        new AnswerArrays().registerHints(hints, getClass().getClassLoader());

        for (final Class<?> type :
                new Class<?>[] {
                    Issue.class, Board.class, WorkRun.class, WorkRecord.Document.class
                }) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type.arrayType()))
                    .as("the array of " + type.getSimpleName())
                    .accepts(hints);
        }
    }

    @Test
    void theApplicationImportsTheArrays() {
        assertThat(
                        PlannerApplication.class
                                .getAnnotation(
                                        org.springframework.context.annotation.ImportRuntimeHints
                                                .class)
                                .value())
                .contains(AnswerArrays.class);
    }
}
