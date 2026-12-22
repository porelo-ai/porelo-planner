package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.junit.jupiter.api.Test;

class WholeNumbersTest {

    private static final String SEEN = "{\"ST1\":\"" + "f".repeat(64) + "\"}";

    private static SentBody reading(final String round) {
        return SentBody.of(
                ("{\"story\":\"ST1\",\"round\":"
                                + round
                                + ",\"choice\":\"REWORK\",\"comment\":\"\",\"seen\":"
                                + SEEN
                                + "}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aReadingRoundWrittenWithAZeroFractionIsTakenAsItsWholeNumber() {
        // Harm: a reading choice the contract's integer allows refused as invalid settings.
        assertThat(PlanRequests.reading(reading("2.0")).round())
                .as("the round 2.0 read as 2")
                .isEqualTo(2);
        assertThat(PlanRequests.reading(reading("2")).round()).as("the round 2").isEqualTo(2);
    }

    @Test
    void aReadingRoundWithAFractionOutOfRangeOrNoNumberIsRefused() {
        // Harm: a round of no meaning taken, so the choice lands on a round nobody read.
        for (final String round : List.of("1.5", "-1", "-1.0", "1e300", "2147483648", "\"2\"")) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class, () -> PlanRequests.reading(reading(round)));
            assertThat(refused).as("the round %s is refused", round).isNotNull();
        }
    }
}
