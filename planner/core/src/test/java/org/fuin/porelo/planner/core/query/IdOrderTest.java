package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Ids stand in the order their tracker sorts them in, never in one read from their form. */
class IdOrderTest {

    private static final Map<String, String> KEYS =
            Map.of(
                    "NOMBA-99", "NOMBA-0000000099",
                    "NOMBA-502", "NOMBA-0000000502",
                    "a-one", "same",
                    "b-two", "same");

    private static List<String> sorted(final String... ids) {
        final List<String> sorted = new ArrayList<>(List.of(ids));
        sorted.sort((a, b) -> Values.compareIds(a, b, KEYS::get));
        return sorted;
    }

    @Test
    void idsStandInTheOrderOfTheirSortKeys() {
        // Harm: a person looks for NOMBA-99 before NOMBA-502 and finds it behind, or not at all.
        assertThat(sorted("NOMBA-502", "NOMBA-99")).containsExactly("NOMBA-99", "NOMBA-502");
    }

    @Test
    void twoIdsCompareEqualOnlyWhenTheyAreTheSameText() {
        // Harm: two different ids that compare equal fall in an order no one chose, which can move
        // between two pages of one answer.
        assertThat(sorted("b-two", "a-one")).containsExactly("a-one", "b-two");
        assertThat(Values.compareIds("a-one", "a-one", KEYS::get)).isZero();
    }

    @Test
    void anIdOfNoSortKeyStandsAfterTheOthersInTheOrderOfItsText() {
        // Harm: an outside wait's words sort as if they named an issue of the board.
        assertThat(sorted("waits for #3", "NOMBA-502", "waits for #12"))
                .containsExactly("NOMBA-502", "waits for #12", "waits for #3");
    }
}
