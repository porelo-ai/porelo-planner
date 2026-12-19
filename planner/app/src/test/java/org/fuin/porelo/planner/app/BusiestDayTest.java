package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The load's file is public: nothing of an issue and no person may ever reach it. */
class BusiestDayTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "call 12 text agent i1 0 Tag the stories",
                "call 12 text agent example-app#4 0",
                "call 12 text alice i1 0",
                "call 12 Alice agent i1 0",
                "call 12 text agent i1 0 ",
                "time Alice 3 1 2 3 4 5 6 7 8 9",
                "Tag the stories",
                ""
            })
    void aLineThatCouldCarryATextOrANameIsRefusedAndNotRepeated(final String line) {
        assertThatThrownBy(() -> BusiestDay.read(List.of("# The load", line)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Line 2 of the load")
                .hasMessageNotContainingAny("Tag", "example", "lice");
    }

    @Test
    void callsOutOfTheirOrderAreRefusedSoNoDistanceIsNegative() {
        assertThatThrownBy(
                        () ->
                                BusiestDay.read(
                                        List.of(
                                                "call 9 text agent i1 0",
                                                "call 8 text agent i1 0")))
                .hasMessageContaining("Line 2");
    }

    @Test
    void theShippedLoadHoldsTheCallsItsOwnWordsCount() {
        final BusiestDay load = BusiestDay.shipped();
        final String words =
                BusiestDay.shippedLines().stream()
                        .filter(line -> line.startsWith("#"))
                        .map(line -> line.substring(1).strip())
                        .collect(Collectors.joining(" "));

        assertThat(words)
                .contains(load.calls().size() + " calls")
                .contains(
                        load.calls().stream().filter(call -> !call.item().isEmpty()).count()
                                + " of them naming their item");
        for (final BusiestDay.Kind kind : BusiestDay.Kind.values()) {
            assertThat(words)
                    .contains(
                            kind.word()
                                    + " "
                                    + load.calls().stream()
                                            .filter(call -> call.kind() == kind)
                                            .count());
        }
    }

    @Test
    void aDrawnTimeLiesAsOftenBelowTheMedianAsAboveIt() {
        final BusiestDay.Times times =
                BusiestDay.read(List.of("time read 9 0 10 25 50 75 90 95 99 1000")).time("read");
        final Random random = new Random(1);

        final List<Long> drawn =
                java.util.stream.IntStream.range(0, 10_000)
                        .mapToObj(i -> times.drawn(random))
                        .toList();

        assertThat(drawn).allMatch(each -> each >= 0 && each <= 1000);
        assertThat(drawn.stream().filter(each -> each < 50).count()).isBetween(4_800L, 5_200L);
    }
}
