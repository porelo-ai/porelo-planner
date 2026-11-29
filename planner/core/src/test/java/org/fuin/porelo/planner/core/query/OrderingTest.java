package org.fuin.porelo.planner.core.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.fuin.porelo.planner.core.query.Fixtures.first;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Order, stability, NULL as the largest value, and the projection of the asked columns. */
class OrderingTest {

    // NULL is the largest value, so it ends an ascending order and starts a descending one.
    @Test
    void nullIsTheLargestValue() {
        assertThat(first("SELECT id FROM issues ORDER BY priority"))
                .containsExactly("A1", "A2", "B2", "A3", "B1", "C1");
        assertThat(first("SELECT id FROM issues ORDER BY priority DESC"))
                .containsExactly("B1", "C1", "A3", "A1", "A2", "B2");
    }

    // Ties keep the view's own order, ascending and descending alike.
    @Test
    void severalKeysApplyInTurn() {
        assertThat(first("SELECT id FROM issues ORDER BY priority DESC, id DESC"))
                .containsExactly("C1", "B1", "A3", "B2", "A2", "A1");
        assertThat(first("SELECT id FROM issues ORDER BY atWork, id"))
                .containsExactly("A2", "A3", "B2", "C1", "A1", "B1");
    }

    // The order of a column that is not selected must still apply.
    @Test
    void anOrderByColumnNeedNotBeSelected() {
        assertThat(first("SELECT id FROM issues ORDER BY minutes"))
                .containsExactly("B2", "A2", "A1", "B1", "A3", "C1");
        assertThat(first("SELECT id FROM issues ORDER BY since DESC"))
                .containsExactly("A2", "B2", "C1", "A3", "A1", "B1");
    }

    @Test
    void withoutAnOrderByTheViewsOwnOrderIsKept() {
        assertThat(first("SELECT id FROM issues"))
                .containsExactly("A1", "A2", "A3", "B1", "B2", "C1");
    }

    // The view's row list belongs to the caller; sorting must not reorder it.
    @Test
    void sortingNeverChangesTheViewsOwnRows() {
        final var rows = Fixtures.issueRows();
        final var before = List.copyOf(rows);

        Query.answer("SELECT id FROM issues ORDER BY id DESC", Fixtures.catalog(rows));

        assertThat(rows).containsExactlyElementsOf(before);
    }

    // The columns come back in the order asked, with their cells.
    @Test
    void theProjectionKeepsTheAskedOrderOfColumns() {
        final Answer answer =
                Query.answer(
                        "SELECT state, id, labels FROM issues WHERE id = 'A3'", Fixtures.issues());

        assertThat(answer.columns())
                .extracting(Column::name)
                .containsExactly("state", "id", "labels");
        assertThat(answer.rows()).containsExactly(List.of("Backlog", "A3", List.of("y", "z")));
    }

    // Harm: an id in a repository's own numbering sorts as text, so #54 stands after #403 and an
    // agent reading the newest issues first reads them in the wrong order.
    @Test
    void anIdOfARepositoryAndANumberSortsByRepositoryThenByNumber() {
        final List<@org.jspecify.annotations.Nullable Object[]> rows = new java.util.ArrayList<>();
        for (final String id :
                List.of("porelo#403", "other#9", "porelo#54", "ST5", "porelo#7", "Zeta")) {
            rows.add(Fixtures.row(id, "Backlog", null, null, null, null, false, List.of(), null));
        }
        final Catalog catalog = Fixtures.catalog(rows);

        assertThat(
                        Query.answer("SELECT id FROM issues ORDER BY id", catalog).rows().stream()
                                .map(row -> row.get(0))
                                .toList())
                .as("ascending: other ids keep their text order")
                .containsExactly("ST5", "Zeta", "other#9", "porelo#7", "porelo#54", "porelo#403");
        assertThat(
                        Query.answer("SELECT id FROM issues ORDER BY id DESC", catalog)
                                .rows()
                                .stream()
                                .map(row -> row.get(0))
                                .toList())
                .as("descending is the reverse")
                .containsExactly("porelo#403", "porelo#54", "porelo#7", "other#9", "Zeta", "ST5");
    }
}
