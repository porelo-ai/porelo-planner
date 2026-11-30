package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reference spellings remain distinct and outside-wait words keep their text order. */
class IdOrderTest {

    @Test
    void twoIdsCompareEqualOnlyWhenTheyAreTheSameText() {
        // Harm: two different ids that compare equal fall in an order no one chose, which can move
        // between two pages of one answer.
        assertThat(Values.compareIds("porelo#007", "porelo#7")).isNotZero();
        assertThat(Math.signum(Values.compareIds("porelo#007", "porelo#7")))
                .isEqualTo(-Math.signum(Values.compareIds("porelo#7", "porelo#007")));
        assertThat(Values.compareIds("porelo#7", "porelo#7")).isZero();
    }

    @Test
    void wordsThatEndInANumberKeepTheirTextOrder() {
        // Harm: an outside wait's words sort as if they named an issue of a repository called by
        // those words.
        final List<String> ids =
                new ArrayList<>(List.of("waits for review #12", "waits for review #3"));
        ids.sort(Values::compareIds);
        assertThat(ids).containsExactly("waits for review #12", "waits for review #3");
    }
}
