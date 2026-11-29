package org.fuin.porelo.planner.core.views;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Query;
import org.junit.jupiter.api.Test;

/** The view of the offers: which role works where, for the runs a caller sees. */
class OfferRowsTest {

    /** The run of the fakes, its one started offer given a container and a machine. */
    private static WorkRun.Run placed(final WorkRun.Run run) {
        final List<WorkRun.Offer> offers = new ArrayList<>();
        for (final WorkRun.Offer offer : run.offers()) {
            offers.add(
                    new WorkRun.Offer(
                            offer.id(),
                            offer.arguments(),
                            offer.binding(),
                            offer.status(),
                            offer.task(),
                            "container-" + run.id().charAt(0),
                            "machine-" + run.id().charAt(0),
                            offer.since(),
                            null,
                            "",
                            List.of(),
                            List.of(),
                            null));
        }
        // An offer not started yet knows no task, container or machine.
        final WorkRun.Offer first = offers.getFirst();
        offers.add(
                new WorkRun.Offer(
                        "offered1",
                        first.arguments(),
                        first.binding(),
                        "OFFERED",
                        null,
                        null,
                        null,
                        null,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null));
        return new WorkRun.Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    private static Catalog catalog(final Caller caller) {
        final WorkRun.Snapshot base = Fakes.snapshot();
        return ModelViews.of(
                Fakes.board(),
                new WorkRun.Snapshot(
                        base.generation(),
                        Map.of(
                                "own#100",
                                placed(base.runs().get("own#100")),
                                "own#200",
                                placed(base.runs().get("own#200"))),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of()),
                caller,
                run -> run.id().equals(Fakes.RUN_ME) ? "me" : "you",
                task -> 1,
                List::of);
    }

    private static List<List<Object>> rows(final Caller caller, final String text) {
        return List.copyOf(Query.answer(text, catalog(caller)).rows());
    }

    @Test
    void theViewIsListedWithItsColumns() {
        // Harm: a query cannot ask which role works where, because the view is not offered.
        assertThat(Query.answer("SHOW VIEWS", catalog(new Caller("me", true))).rows())
                .anySatisfy(row -> assertThat(row.getFirst()).isEqualTo("offers"));
        assertThat(Query.answer("SHOW COLUMNS FROM offers", catalog(new Caller("me", true))).rows())
                .hasSize(18);
    }

    @Test
    void aMemberAsksWhichRoleWorksWhereAndAnOfferNotStartedKnowsNoPlace() {
        // Harm: the role is not told with the place, or an offer not started is given a place.
        final var rows =
                rows(
                        new Caller("me", true),
                        "SELECT run, offer, role, status, task, container, machine FROM offers"
                                + " WHERE run = '"
                                + Fakes.RUN_ME
                                + "' ORDER BY status");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0))
                .containsExactly(Fakes.RUN_ME, "offered1", "author", "OFFERED", null, null, null);
        assertThat(rows.get(1).subList(2, 7))
                .containsExactly("author", "STARTED", "task-1111", "container-1", "machine-1");
    }

    @Test
    void taskContainerAndMachineAreNullForARunTheCallerDoesNotOwn() {
        // Harm: where another person's task runs is told to every member, by a column or by a
        // condition or an order on it.
        final Caller me = new Caller("me", true);

        assertThat(
                        rows(
                                me,
                                "SELECT offer, fromPlace, atWork, task, container, machine FROM"
                                        + " offers WHERE run = '"
                                        + Fakes.RUN_YOU
                                        + "'"))
                .hasSize(2)
                .allSatisfy(row -> assertThat(row).containsOnlyNulls());
        assertThat(rows(me, "SELECT run FROM offers WHERE machine = 'machine-2'")).isEmpty();
        assertThat(rows(me, "SELECT run FROM offers WHERE machine IS NOT NULL"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE container LIKE 'container%'"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE offer IS NOT NULL"))
                .hasSize(2)
                .allSatisfy(row -> assertThat(row).containsExactly(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE offer LIKE 'offered%'"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE fromPlace = TRUE"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE atWork = TRUE"))
                .containsExactly(List.of(Fakes.RUN_ME));
        assertThat(rows(me, "SELECT run FROM offers WHERE fromPlace IS NULL OR atWork IS NULL"))
                .hasSize(2)
                .allSatisfy(row -> assertThat(row).containsExactly(Fakes.RUN_YOU));
    }

    @Test
    void theOwnerSeesWhetherAKeptPlaceMadeAnOfferAndWhetherItsTaskWorks() {
        // Harm: the owner's own columns are lost or wrong for the owner.
        final var rows =
                rows(
                        new Caller("me", true),
                        "SELECT offer, status, fromPlace, atWork, lead, again, issues FROM offers"
                                + " WHERE run = '"
                                + Fakes.RUN_ME
                                + "' ORDER BY status");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0))
                .containsExactly("offered1", "OFFERED", false, false, true, false, 1L);
        assertThat(rows.get(1))
                .containsExactly(
                        Fakes.RUN_ME.substring(0, 8), "STARTED", true, true, true, false, 1L);
    }

    @Test
    void anOfferOfAnIdeaHasNoRoleAndARunWithNoOfferHasNoRow() {
        // Harm: an idea's offer is given a role, or a run without offers is given a row.
        final WorkRun.Snapshot base = Fakes.snapshot();
        final WorkRun.Run run = base.runs().get("own#100");
        final WorkRun.Offer started = run.offers().getFirst();
        final WorkOrder.Task task = started.arguments();
        final WorkOrder.Task idea =
                new WorkOrder.Task(
                        task.repository(),
                        task.issues(),
                        null,
                        task.agent(),
                        task.model(),
                        task.effort(),
                        task.mode(),
                        task.prompt(),
                        task.readLanded(),
                        task.basis(),
                        task.used(),
                        task.result(),
                        task.given(),
                        task.work(),
                        task.lead(),
                        task.again(),
                        task.place());
        final WorkRun.Run discussing =
                withOffers(
                        run,
                        List.of(
                                new WorkRun.Offer(
                                        "idea0001",
                                        idea,
                                        started.binding(),
                                        "OFFERED",
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        "",
                                        List.of(),
                                        List.of(),
                                        null)));
        final WorkRun.Run empty = withOffers(base.runs().get("own#200"), List.of());
        final Catalog catalog =
                ModelViews.of(
                        Fakes.board(),
                        new WorkRun.Snapshot(
                                base.generation(),
                                Map.of("own#100", discussing, "own#200", empty),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of()),
                        new Caller("me", true),
                        r -> "me",
                        t -> 1,
                        List::of);

        assertThat(Query.answer("SELECT run, role FROM offers", catalog).rows())
                .containsExactly(java.util.Arrays.asList(Fakes.RUN_ME, null));
    }

    private static WorkRun.Run withOffers(final WorkRun.Run run, final List<WorkRun.Offer> offers) {
        return new WorkRun.Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    @Test
    void aNonMemberSeesNoOffer() {
        // Harm: an outsider learns that a run exists and what role works it.
        assertThat(rows(new Caller("out", false), "SELECT run FROM offers")).isEmpty();
    }

    @Test
    void anEndedOfferStaysInTheView() {
        // Harm: a query cannot ask which role worked where once the task ended.
        final WorkRun.Snapshot base = Fakes.snapshot();
        final WorkRun.Run run = base.runs().get("own#100");
        final WorkRun.Offer started = run.offers().getFirst();
        final WorkRun.Run ended =
                new WorkRun.Run(
                        run.id(),
                        run.story(),
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        List.of(
                                new WorkRun.Offer(
                                        started.id(),
                                        started.arguments(),
                                        started.binding(),
                                        "ENDED",
                                        started.task(),
                                        "c",
                                        "m",
                                        started.since(),
                                        null,
                                        "",
                                        List.of(),
                                        List.of(),
                                        null)),
                        run.issues(),
                        run.stopped(),
                        run.halted(),
                        run.pending(),
                        run.places(),
                        run.placeOffers(),
                        run.heldBack());
        final Catalog catalog =
                ModelViews.of(
                        Fakes.board(),
                        new WorkRun.Snapshot(
                                base.generation(),
                                Map.of("own#100", ended),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of()),
                        new Caller("me", true),
                        r -> "me",
                        t -> 1,
                        List::of);

        assertThat(Query.answer("SELECT status, machine FROM offers", catalog).rows())
                .containsExactly(java.util.Arrays.asList("ENDED", "m"));
    }
}
