package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WholeNumbersTest {

    private static final JsonMapper JSON = new JsonMapper();

    private static final String SEEN = "{\"ST1\":\"" + "f".repeat(64) + "\"}";

    private static JsonNode reading(final String round) {
        return JSON.readTree(
                "{\"story\":\"ST1\",\"round\":"
                        + round
                        + ",\"choice\":\"REWORK\",\"comment\":\"\",\"seen\":"
                        + SEEN
                        + "}");
    }

    @Test
    void aReadingRoundWrittenWithAZeroFractionIsTakenAsItsWholeNumber() {
        // Harm: a reading choice the contract's integer allows refused as invalid settings.
        assertThat(WorkRequests.reading(reading("2.0")).round())
                .as("the round 2.0 read as 2")
                .isEqualTo(2);
        assertThat(WorkRequests.reading(reading("2")).round()).as("the round 2").isEqualTo(2);
    }

    @Test
    void aReadingRoundWithAFractionOutOfRangeOrNoNumberIsRefused() {
        // Harm: a round of no meaning taken, so the choice lands on a round nobody read.
        for (final String round : List.of("1.5", "-1", "-1.0", "1e300", "2147483648", "\"2\"")) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class, () -> WorkRequests.reading(reading(round)));
            assertThat(refused).as("the round %s is refused", round).isNotNull();
        }
    }

    private static @Nullable Long handedEstimate(final String minutes) {
        final HandedResults.HandIn handIn =
                WorkRequests.resultFromBytes(
                        ("{\"format\":1,\"kind\":\"ESTIMATE\",\"issues\":[{\"id\":\"AA1\","
                                        + "\"estimateMinutes\":"
                                        + minutes
                                        + "}]}")
                                .getBytes(StandardCharsets.UTF_8));
        final HandedResults.File file =
                Objects.requireNonNull(handIn.result(), "the result file read");
        final List<HandedResults.@Nullable Entry> issues =
                Objects.requireNonNull(file.issues(), "the entries read");
        return Objects.requireNonNull(issues.getFirst(), "the entry read").estimateMinutes();
    }

    @Test
    void aStageResultsEstimateWrittenWithAZeroFractionIsTakenAndOneWithAFractionIsNot() {
        // Harm: an estimate the served contract's integer allows refused, or a fraction taken.
        assertThat(handedEstimate("90.0")).as("90.0 read as 90").isEqualTo(90L);
        assertThat(handedEstimate("90")).as("90 read as 90").isEqualTo(90L);
        for (final String bad : List.of("1.5", "1e300", "\"90\"")) {
            assertThat(handedEstimate(bad))
                    .as("%s read as 0, which the check refuses as no estimate", bad)
                    .isEqualTo(0L);
        }
    }

    @Test
    void onlyANumberWithNoFractionalPartWithinAnIntIsAWholeNumber() {
        // Harm: a fraction or a number past an int's range taken as a whole number and written.
        assertThat(WholeNumbers.intValue(JSON.readTree("90.0")))
                .as("90.0")
                .isEqualTo(OptionalInt.of(90));
        assertThat(WholeNumbers.intValue(JSON.readTree("9.0E1")))
                .as("9.0E1")
                .isEqualTo(OptionalInt.of(90));
        assertThat(WholeNumbers.intValue(JSON.readTree("90")))
                .as("90")
                .isEqualTo(OptionalInt.of(90));
        for (final String none :
                List.of(
                        "1.5",
                        "90.000001",
                        "1e300",
                        "2147483648",
                        "2147483648.0",
                        "\"90\"",
                        "null")) {
            assertThat(WholeNumbers.intValue(JSON.readTree(none)))
                    .as("%s is no whole number of an int", none)
                    .isEmpty();
        }
    }
}
