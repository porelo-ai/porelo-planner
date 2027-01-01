package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What a run's figures may hold. */
class RunFiguresTest {

    @Test
    void figuresNoIssueCanTakeAreRefused() {
        // Harm: one wrong figure is added to an issue's sums for good, and its entry cannot be
        // read back, so every later run of the issue is refused.
        final List<ThrowingCallable> wrong =
                List.of(
                        () -> figures("", 1, 1.0, 0, 1, 1L),
                        () -> figures("a task", 1, 1.0, 0, 1, 1L),
                        () -> figures("t".repeat(201), 1, 1.0, 0, 1, 1L),
                        () -> figures("t", 0, 1.0, 0, 1, 1L),
                        () -> figures("t", 1, -0.1, 0, 1, 1L),
                        () -> figures("t", 1, Double.NaN, 0, 1, 1L),
                        () -> figures("t", 1, StageEntry.MOST_MINUTES + 1, 0, 1, 1L),
                        () -> figures("t", 1, 1.0, -0.1, 1, 1L),
                        () -> figures("t", 1, 1.0, 0, 1.1, 1L),
                        () -> figures("t", 1, 1.0, 0.6, 0.5, 1L),
                        () -> figures("t", 1, 1.0, Double.NaN, 1, 1L),
                        () -> figures("t", 1, 1.0, 0, 1, -1L),
                        () -> figures("t", 1, 1.0, 0, 1, RunFigures.MOST_TOKENS + 1));
        for (int at = 0; at < wrong.size(); at++) {
            assertThatIllegalArgumentException()
                    .as("the wrong figures at %s", at)
                    .isThrownBy(wrong.get(at));
        }
        assertThat(figures("a/b:1-2", 1, null, 0.5, 0.5, null).minutes())
                .as("figures of which nothing is known are taken")
                .isNull();
    }

    private static RunFigures figures(
            final String task,
            final int run,
            final @Nullable Double minutes,
            final double from,
            final double to,
            final @Nullable Long taskTokens) {
        return new RunFigures(task, run, minutes, from, to, taskTokens);
    }
}
