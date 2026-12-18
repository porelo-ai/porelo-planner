package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.junit.jupiter.api.Test;

/**
 * Compares a value a tracker answers as text, while it does not know the field's definition yet,
 * with the same value in its own kind.
 */
class FieldValuesTest {

    private static final FieldValue FIVE = new FieldValue.Number(new BigDecimal("5"));
    private static final FieldValue DAY = new FieldValue.Date(LocalDate.of(2000, 1, 2));

    @Test
    void aValueAnsweredAsTextIsTheSameInEveryKind() {
        // Harm: an issue only the planner wrote taken for one a person changed, so its next write
        // is refused as changed, or a second new issue is laid onto the first.
        assertThat(
                        List.of(
                                FieldValues.same(text("Medium"), new FieldValue.Option("Medium")),
                                FieldValues.same(FIVE, text("5")),
                                FieldValues.same(text("5.0"), FIVE),
                                FieldValues.same(DAY, text("2000-01-02")),
                                FieldValues.same(
                                        text("Round 3"), new FieldValue.Iteration("Round 3"))))
                .as("an option, a number, one with a fraction of zero, a day and an iteration")
                .containsOnly(true);
        assertThat(FieldValues.same(FIVE, new FieldValue.Number(new BigDecimal("5.0"))))
                .as("a number and the same with a fraction of zero")
                .isTrue();
        assertThat(
                        FieldValues.same(
                                Map.of(new FieldName("Estimate"), FIVE),
                                Map.of(new FieldName("Estimate"), text("5"))))
                .as("an issue's fields")
                .isTrue();
    }

    @Test
    void valuesThatDifferStayDifferent() {
        // Harm: a person's change of a field taken for the planner's own write and overwritten.
        assertThat(
                        List.of(
                                FieldValues.same(text("medium"), new FieldValue.Option("Medium")),
                                FieldValues.same(text("6"), FIVE),
                                FieldValues.same(text("five"), FIVE),
                                FieldValues.same(text(""), FIVE),
                                FieldValues.same(text("2000-01-03"), DAY),
                                FieldValues.same(null, text("5")),
                                FieldValues.same(null, FIVE),
                                FieldValues.same(FIVE, new FieldValue.Option("5"))))
                .as("other words, another number, no number, another day, none, another kind")
                .containsOnly(false);
        assertThat(FieldValues.same(Map.of(new FieldName("Estimate"), FIVE), Map.of()))
                .as("a field one of them lacks")
                .isFalse();
    }

    private static FieldValue text(final String value) {
        return new FieldValue.Text(value);
    }
}
