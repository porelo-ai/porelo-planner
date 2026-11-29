package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The text is checked against the catalog before a row is built. */
class BinderTest {

    private static QueryRefusal refused(final String text) {
        // The rows of every view throw if built: a refusal must come first.
        return catchThrowableOfType(
                QueryRefusal.class, () -> Query.answer(text, Fixtures.unbuilt()));
    }

    // An agent that misspells a view needs the list of views to correct it.
    @Test
    void anUnknownViewIsRefusedWithTheViewsListed() {
        final QueryRefusal refusal = refused("SELECT id FROM nosuch");

        assertThat(refusal.name()).isEqualTo("UnknownView");
        assertThat(refusal.getMessage())
                .isEqualTo("No view named nosuch. The views are: issues, other.");
        assertThat(refusal.parameters())
                .containsEntry("view", "nosuch")
                .containsEntry("views", List.of("issues", "other"));
    }

    // View names are case-sensitive like column names.
    @Test
    void aViewNameKeepsItsCase() {
        assertThat(refused("SELECT id FROM Issues").name()).isEqualTo("UnknownView");
    }

    // An agent that misspells a column needs the view's columns to correct it.
    @Test
    void anUnknownColumnIsRefusedInSelectWhereAndOrderBy() {
        for (final String text :
                List.of(
                        "SELECT nosuch FROM issues",
                        "SELECT id FROM issues WHERE nosuch = 'x'",
                        "SELECT id FROM issues ORDER BY nosuch",
                        "SELECT id FROM issues WHERE id = nosuch",
                        "SELECT id FROM issues WHERE nosuch IS NULL")) {
            final QueryRefusal refusal = refused(text);
            assertThat(refusal.name()).as(text).isEqualTo("UnknownColumn");
            assertThat(refusal.getMessage())
                    .as(text)
                    .isEqualTo(
                            "The view issues has no column nosuch. Its columns are: id, state, priority,"
                                    + " size, minutes, count, atWork, labels, since.");
            assertThat(refusal.parameters())
                    .containsEntry("view", "issues")
                    .containsEntry("column", "nosuch");
        }
    }

    // Names are resolved before types, in text order, so one mistake is reported at a time and
    // stably.
    @Test
    void anUnknownColumnComesBeforeAWrongTypeAndTheFirstInTheTextIsNamed() {
        final QueryRefusal refusal =
                refused("SELECT id FROM issues WHERE size = 5 AND late = 1 ORDER BY other");

        assertThat(refusal.name()).isEqualTo("UnknownColumn");
        assertThat(refusal.parameters()).containsEntry("column", "late");
    }

    // A value of another type would compare as never equal and hide the mistake.
    @Test
    void aValueOfAnotherTypeIsWrongTypeAtItsPosition() {
        final String text = "SELECT id FROM issues WHERE size = 5";

        final QueryRefusal refusal = refused(text);

        assertThat(refusal.name()).isEqualTo("WrongType");
        assertThat(refusal.getMessage())
                .isEqualTo(
                        "Column size of issues is STRING; the value at position "
                                + (text.indexOf('5') + 1)
                                + " is not a STRING value.");
        assertThat(refusal.parameters())
                .containsEntry("expected", List.of("STRING"))
                .containsEntry("position", text.indexOf('5') + 1);
    }

    @Test
    void numbersTakeNumbersOnlyBooleansTakeBooleansOnlyAndTimeTakesATimeString() {
        for (final String text :
                List.of(
                        "SELECT id FROM issues WHERE minutes = 'x'",
                        "SELECT id FROM issues WHERE count IN (1, 'x')",
                        "SELECT id FROM issues WHERE atWork = 1",
                        "SELECT id FROM issues WHERE since > 'yesterday'",
                        "SELECT id FROM issues WHERE since > 5",
                        "SELECT id FROM issues WHERE id = count",
                        "SELECT id FROM issues WHERE size BETWEEN 1 AND 2")) {
            assertThat(refused(text).name()).as(text).isEqualTo("WrongType");
        }
    }

    // LIKE and the ordering operators mean nothing for these types.
    @Test
    void anOperatorTheTypeDoesNotTakeIsWrongType() {
        assertThat(refused("SELECT id FROM issues WHERE count LIKE 'a%'").getMessage())
                .isEqualTo("Column count of issues is INTEGER; LIKE does not apply to it.");
        assertThat(refused("SELECT id FROM issues WHERE atWork < TRUE").getMessage())
                .isEqualTo("Column atWork of issues is BOOLEAN; < does not apply to it.");
        assertThat(refused("SELECT id FROM issues WHERE atWork BETWEEN TRUE AND FALSE").name())
                .isEqualTo("WrongType");
        assertThat(refused("SELECT id FROM issues WHERE since LIKE '2%'").name())
                .isEqualTo("WrongType");
    }

    // A list has no order and no equality here; only whether it is present can be asked.
    @Test
    void aListColumnTakesOnlyIsNullAndNoOrderBy() {
        assertThat(refused("SELECT id FROM issues WHERE labels = 'x'").getMessage())
                .isEqualTo("Column labels of issues is LIST; it takes only IS [NOT] NULL.");
        assertThat(refused("SELECT id FROM issues WHERE labels IN ('x')").name())
                .isEqualTo("WrongType");
        assertThat(refused("SELECT id FROM issues ORDER BY labels").name()).isEqualTo("WrongType");
        assertThat(
                        catchThrowableOfType(
                                QueryRefusal.class,
                                () ->
                                        Query.answer(
                                                "SELECT labels FROM issues WHERE labels IS NULL",
                                                Fixtures.issues())))
                .isNull();
    }

    // SHOW answers from the catalog and must never build a row.
    @Test
    void showNeverBuildsARow() {
        assertThat(Query.answer("SHOW VIEWS", Fixtures.unbuilt()).rows()).hasSize(2);
        assertThat(Query.answer("SHOW COLUMNS FROM issues", Fixtures.unbuilt()).rows()).hasSize(9);
    }
}
