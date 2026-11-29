package org.fuin.porelo.planner.core.views;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Query;
import org.junit.jupiter.api.Test;

/** What a caller sees of the running work: owner, member, non-member. */
class QueryVisibilityTest {

    private final List<String> owned = new ArrayList<>();
    private final List<String> held = new ArrayList<>();

    private Catalog catalog(final Caller caller) {
        return ModelViews.of(
                Fakes.board(),
                Fakes.snapshot(),
                caller,
                run -> {
                    owned.add(run.id());
                    return run.id().equals(Fakes.RUN_ME) ? "me" : "you";
                },
                task -> {
                    held.add(task);
                    return 3;
                },
                List::of);
    }

    private List<List<Object>> rows(final Caller caller, final String text) {
        return List.copyOf(Query.answer(text, catalog(caller)).rows());
    }

    // The owner's columns of another's run must be null, however the text asks for them.
    @Test
    void aMemberSeesEveryRunButOnlyTheOwnersColumnsOfItsOwn() {
        final var rows =
                rows(new Caller("me", true), "SELECT id, comment, held FROM runs ORDER BY since");

        assertThat(rows)
                .containsExactly(
                        java.util.Arrays.asList(Fakes.RUN_ME, "my words", 3L),
                        java.util.Arrays.asList(Fakes.RUN_YOU, null, null));
        assertThat(held).as("held was read for the owned run only").hasSize(1);
    }

    // A condition on a hidden column must not tell the caller anything about the other run.
    @Test
    void aConditionOnAHiddenColumnLeaksNothingOfTheOtherRun() {
        final Caller me = new Caller("me", true);

        assertThat(rows(me, "SELECT id FROM runs WHERE comment LIKE 'your%'")).isEmpty();
        assertThat(rows(me, "SELECT id FROM runs WHERE held IS NOT NULL"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT id FROM runs WHERE held > 0 OR held IS NULL")).hasSize(2);
        assertThat(rows(me, "SELECT id FROM runs ORDER BY held DESC"))
                .extracting(row -> row.get(0))
                .containsExactly(Fakes.RUN_YOU, Fakes.RUN_ME);
        assertThat(rows(me, "SELECT run, answer FROM runIssues WHERE answer IS NOT NULL"))
                .hasSize(1);
    }

    // A non-member must learn nothing of any run: not its rows.
    @Test
    void aNonMemberSeesNoRunInRuns() {
        assertThat(rows(new Caller("out", false), "SELECT id FROM runs")).isEmpty();
    }

    @Test
    void aNonMemberSeesNoRunInRunIssues() {
        assertThat(rows(new Caller("out", false), "SELECT run FROM runIssues")).isEmpty();
    }

    // An issue shown at work would tell a non-member that a run exists and what it works.
    @Test
    void aNonMemberSeesNoIssueAtWorkYetSeesTheIssues() {
        final Caller outsider = new Caller("out", false);

        assertThat(rows(outsider, "SELECT id FROM issues WHERE atWork = TRUE")).isEmpty();
        assertThat(rows(outsider, "SELECT id FROM issues")).hasSize(6);
        assertThat(Query.answer("SHOW COLUMNS FROM runs", catalog(outsider)).rows()).hasSize(19);
    }

    // Nothing is asked of the owners lookup or the held counts for a caller who sees no run.
    @Test
    void nothingIsAskedOfOwnersOrHeldForANonMember() {
        final Caller outsider = new Caller("out", false);

        rows(outsider, "SELECT id, comment, held FROM runs");
        rows(outsider, "SELECT run, answer FROM runIssues");
        rows(outsider, "SELECT id FROM issues WHERE atWork = TRUE");

        assertThat(owned).isEmpty();
        assertThat(held).isEmpty();
    }

    // Each owner-only column of a run must be null for another's run and filled for one's own.
    @Test
    void everyOwnerOnlyColumnOfARunIsNullForARunTheCallerDoesNotOwn() {
        final var runs =
                rows(
                        new Caller("me", true),
                        "SELECT id, comment, held, heldBack, placeOffers FROM runs ORDER BY since");

        assertThat(runs.get(0).subList(1, 5)).doesNotContainNull();
        assertThat(runs.get(1).subList(1, 5)).containsOnlyNulls();
    }

    // The same for the issues of a run: answer, kept place, its task and the reviewed head.
    @Test
    void everyOwnerOnlyColumnOfARunIssueIsNullForARunTheCallerDoesNotOwn() {
        final var issues =
                rows(
                        new Caller("me", true),
                        "SELECT run, answer, place, task, head FROM runIssues ORDER BY run");

        assertThat(issues.get(0).subList(1, 5)).doesNotContainNull();
        assertThat(issues.get(1).subList(1, 5)).containsOnlyNulls();
    }

    // Each of the eight owner-only columns alone, so a mask taken from one cannot hide behind the
    // others: filled for the caller's run, null for the other's, and no condition on it finds the
    // other's value.
    @Test
    void eachOwnerOnlyColumnAloneIsNullForAnothersRunAndNoConditionFindsItsValue() {
        final Caller me = new Caller("me", true);
        for (final String column : List.of("comment", "held", "heldBack", "placeOffers")) {
            assertThat(rows(me, "SELECT id, " + column + " FROM runs ORDER BY since"))
                    .as("runs.%s", column)
                    .satisfiesExactly(
                            mine -> assertThat(mine.get(1)).isNotNull(),
                            other -> assertThat(other.get(1)).isNull());
            assertThat(rows(me, "SELECT id FROM runs WHERE " + column + " IS NOT NULL"))
                    .as("a condition on runs.%s", column)
                    .containsExactly(List.of(Fakes.RUN_ME));
            assertThat(rows(me, "SELECT id FROM runs WHERE " + column + " IS NULL"))
                    .as("the other run only for a null runs.%s", column)
                    .containsExactly(List.of(Fakes.RUN_YOU));
        }
        for (final String column : List.of("answer", "place", "task", "head")) {
            assertThat(rows(me, "SELECT run, " + column + " FROM runIssues ORDER BY run"))
                    .as("runIssues.%s", column)
                    .satisfiesExactly(
                            mine -> {
                                assertThat(mine.get(0)).isEqualTo(Fakes.RUN_ME);
                                assertThat(mine.get(1)).isNotNull();
                            },
                            other -> {
                                assertThat(other.get(0)).isEqualTo(Fakes.RUN_YOU);
                                assertThat(other.get(1)).isNull();
                            });
            assertThat(rows(me, "SELECT run FROM runIssues WHERE " + column + " IS NOT NULL"))
                    .as("a condition on runIssues.%s", column)
                    .containsExactly(List.of(Fakes.RUN_ME));
        }
        assertThat(rows(me, "SELECT run FROM runIssues WHERE task LIKE 'task-%' ORDER BY run"))
                .as("the other's task name is not matched")
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM runIssues WHERE head LIKE '2%'"))
                .as("the other's head, forty 2s, is not matched")
                .isEmpty();
        assertThat(rows(me, "SELECT run FROM runIssues WHERE head LIKE '1%'"))
                .as("the caller's own head is")
                .containsExactly(List.of(Fakes.RUN_ME));
    }

    // The owner's lookup must be asked of the runs a member sees, never held-counts of the others.
    @Test
    void heldIsNeverReadForARunTheCallerDoesNotOwn() {
        rows(new Caller("you", true), "SELECT held FROM runs");

        assertThat(held).hasSize(1);
    }
}
