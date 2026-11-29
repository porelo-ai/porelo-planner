package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The whole language over two hand-made views. */
class QueryTest {

    // The first question an agent asks of the planner; it must be answered exactly.
    @Test
    void aSelectAnswersItsColumnsAndRows() {
        final Answer answer =
                Query.answer(
                        "SELECT id, state FROM issues WHERE priority = 'High' AND size IN ('XS','S','M') ORDER BY id",
                        Fixtures.issues());

        assertThat(answer.view()).isEqualTo("issues");
        assertThat(answer.columns()).extracting(Column::name).containsExactly("id", "state");
        assertThat(answer.rows())
                .containsExactly(
                        List.of("A1", "Implementing"),
                        List.of("A2", "Backlog"),
                        List.of("B2", "Finished"));
        assertThat(answer.total()).isEqualTo(3);
    }

    // The agent needs the columns even when no row matched.
    @Test
    void anEmptyResultKeepsItsColumns() {
        final Answer answer =
                Query.answer("SELECT id, size FROM issues WHERE id = 'none'", Fixtures.issues());

        assertThat(answer.rows()).isEmpty();
        assertThat(answer.total()).isZero();
        assertThat(answer.columns()).extracting(Column::name).containsExactly("id", "size");
    }

    // A caller must not be able to change an answer another holds.
    @Test
    void theAnswersRowsAreUnmodifiable() {
        final Answer answer = Query.answer("SELECT id FROM issues", Fixtures.issues());

        assertThatThrownBy(() -> answer.rows().add(List.of("x")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> answer.rows().get(0).add("x"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void showViewsListsTheViewsWithTheirColumnCount() {
        final Answer answer = Query.answer("SHOW VIEWS", Fixtures.issues());

        assertThat(answer.view()).isEqualTo("views");
        assertThat(answer.columns())
                .extracting(Column::name)
                .containsExactly("view", "description", "columns");
        assertThat(answer.rows())
                .containsExactly(
                        List.of("issues", "The issues.", 9L),
                        List.of("other", "Another view.", 1L));
    }

    @Test
    void showColumnsListsTheColumnsWithTypeAndNullability() {
        final Answer answer = Query.answer("show columns from issues;", Fixtures.issues());

        assertThat(answer.view()).isEqualTo("columns");
        assertThat(answer.columns())
                .extracting(Column::name)
                .containsExactly("column", "type", "nullable", "description");
        assertThat(answer.rows().get(2)).containsExactly("priority", "STRING", true, "How soon.");
        assertThat(answer.rows()).hasSize(9);
    }

    @Test
    void showColumnsOfAMissingViewIsUnknownView() {
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class,
                        () -> Query.answer("SHOW COLUMNS FROM nosuch", Fixtures.issues()));

        assertThat(refusal.name()).isEqualTo("UnknownView");
    }

    // A text beyond the bound is refused by length whether or not it could parse.
    @Test
    void aTextBeyondTheBoundIsTooLongByCodePoints() {
        final String emoji = "😀";
        final String fits = "SELECT id FROM issues WHERE id = '" + emoji.repeat(3900) + "'";
        assertThat(fits.codePointCount(0, fits.length())).isLessThanOrEqualTo(4000);
        assertThat(Query.answer(fits, Fixtures.issues()).rows()).isEmpty();

        final String tooMuch = "SELECT id FROM issues WHERE id = '" + emoji.repeat(3970) + "'";
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class, () -> Query.answer(tooMuch, Fixtures.issues()));

        assertThat(refusal.name()).isEqualTo("QueryTooLong");
        assertThat(refusal.parameters())
                .containsEntry("characters", tooMuch.codePointCount(0, tooMuch.length()));
    }

    // Positions count code points, so an emoji before the error counts as one.
    @Test
    void positionsCountCodePointsAfterAnEmoji() {
        final String text = "SELECT id FROM issues WHERE id = '😀' AND AND";

        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class, () -> Query.answer(text, Fixtures.issues()));

        assertThat(refusal.parameters())
                .containsEntry("position", text.codePointCount(0, text.lastIndexOf("AND")) + 1);
    }

    @Test
    void anEmptyTextIsRefusedAsSyntax() {
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class, () -> Query.answer("  ", Fixtures.issues()));

        assertThat(refusal.getMessage())
                .isEqualTo(
                        "Syntax error at position 3: expected SELECT or SHOW, found end of text.");
    }
}
