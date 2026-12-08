package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Candidate;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Next;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Role;
import org.junit.jupiter.api.Test;

class OfferStartsTest {

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    private static final Role STARTER =
            new Role(
                    "lead",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.START));

    private static final Role STOPPER =
            new Role(
                    "lead",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.STOP));

    private final FakePoreloStarts starts = new FakePoreloStarts();
    private final FakeTaskLookup lookup = new FakeTaskLookup();
    private final List<Report> refused = new ArrayList<>();
    private final FakeKeyStocks stocks = new FakeKeyStocks();
    private final OfferStarts rule =
            new OfferStarts(starts, lookup, refused::add, "box", new StockEnds(stocks));

    private static Candidate candidate(final String key, final String mode, final Role role) {
        return new Candidate(
                new Offered(
                        key,
                        new WorkOrder.Task(
                                "repo",
                                List.of("repo#1"),
                                role,
                                "claude",
                                "opus",
                                null,
                                mode,
                                "go")),
                null,
                "r1",
                false);
    }

    private static Candidate unattended(final String key) {
        return candidate(key, "UNATTENDED", AUTHOR);
    }

    @Test
    void an_unattended_offer_is_started_once_by_its_own_id_as_the_caller_key() {
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("nothing waits on Porelo once the task started")
                .isEqualTo(Next.DONE);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("the offer is still offered until the follow tells it started")
                .isEqualTo(Next.DONE);

        assertThat(starts.script().calls())
                .as("one Start, whatever the passes")
                .hasSize(1)
                .allSatisfy(
                        offer -> {
                            assertThat(offer.callerKey())
                                    .as("the key is the offer's id")
                                    .isEqualTo("k1");
                            assertThat(offer.project()).as("in its project").isEqualTo("p");
                            assertThat(offer.runMinutes())
                                    .as("with the planner's run length")
                                    .isEqualTo(OfferStarts.RUN_MINUTES);
                            assertThat(offer.certifiedAhead())
                                    .as("the run's stock")
                                    .isEqualTo("planner/r1");
                        });
    }

    @Test
    void an_attended_offer_and_one_whose_role_may_start_or_stop_are_never_started() {
        rule.pass(
                "p",
                List.of(
                        candidate("a", "AGENT", AUTHOR),
                        candidate("b", "UNATTENDED", STARTER),
                        candidate("c", "UNATTENDED", STOPPER),
                        candidate("d", "UNATTENDED", null)));

        assertThat(starts.script().calls())
                .as("the person's attended starts and tasks that start or stop others are not ours")
                .isEmpty();
    }

    @Test
    void a_refused_start_is_reported_once_with_porelos_words_and_not_asked_again() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.Other(
                                        "AgentRefused",
                                        List.of(new PoreloStarts.Parameter("agent", "claude")),
                                        "no such agent")));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a refusal waits for the person, not for Porelo")
                .isEqualTo(Next.DONE);
        rule.pass("p", List.of(unattended("k1")));

        assertThat(refused)
                .as("one REFUSED report")
                .singleElement()
                .satisfies(
                        report -> {
                            assertThat(report.event()).as("the event").isEqualTo(Event.REFUSED);
                            assertThat(report.offer()).as("the offer").isEqualTo("k1");
                            assertThat(report.machine()).as("the machine").isEqualTo("box");
                            assertThat(report.refusal().name())
                                    .as("Porelo's name")
                                    .isEqualTo("AgentRefused");
                            assertThat(report.refusal().parameters())
                                    .as("its parameters")
                                    .containsEntry("agent", "claude");
                            assertThat(report.refusal().detail())
                                    .as("its words")
                                    .isEqualTo("no such agent");
                        });
        assertThat(starts.script().calls()).as("asked once").hasSize(1);
    }

    @Test
    void a_key_already_used_is_the_planners_own_start_found_again() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.CallerKeyUsed(
                                        "task-1", Instant.EPOCH, false)));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("nothing more to do")
                .isEqualTo(Next.DONE);
        rule.pass("p", List.of(unattended("k1")));

        assertThat(refused).as("no refusal to the person").isEmpty();
        assertThat(starts.script().calls()).as("asked once").hasSize(1);
    }

    @Test
    void a_held_start_and_a_missing_key_wait_for_porelo_and_are_no_refusal() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.StartsHeld(List.of())),
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/r")),
                        new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a hold asks for another pass")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a missing key asks for another pass")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("started at last")
                .isEqualTo(Next.DONE);

        assertThat(refused).as("neither was shown to the person as a refusal").isEmpty();
        assertThat(starts.script().calls()).as("the same offer each time").hasSize(3);
    }

    @Test
    void a_start_with_no_answer_is_found_by_its_key_and_never_made_twice() {
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("the task stands, so nothing is left")
                .isEqualTo(Next.DONE);
        rule.pass("p", List.of(unattended("k1")));

        assertThat(lookup.script().calls())
                .as("looked up by the project and the key")
                .containsExactly(List.of("p", "k1"));
        assertThat(starts.script().calls()).as("Start asked once").hasSize(1);
    }

    @Test
    void a_start_with_no_answer_whose_task_is_not_found_or_not_readable_is_tried_again() {
        lookup.script().then(new TaskLookup.Found.NotFound(), new TaskLookup.Found.NotReadable());

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("not found: the start did not happen")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("not readable: nobody knows")
                .isEqualTo(Next.AGAIN);

        assertThat(starts.script().calls())
                .as("Start asked again with the same key, which Porelo claims once")
                .hasSize(2)
                .allSatisfy(offer -> assertThat(offer.callerKey()).isEqualTo("k1"));
    }

    @Test
    void a_planner_started_anew_asks_again_with_the_same_key_which_porelo_answers_as_used() {
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        rule.pass("p", List.of(unattended("k1")));

        final FakePoreloStarts second = new FakePoreloStarts();
        new OfferStarts(second, lookup, refused::add, "box", new StockEnds(stocks))
                .pass("p", List.of(unattended("k1")));

        assertThat(second.script().calls())
                .as("a crash forgets what was sent; the key is what keeps it once")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly("k1");
    }

    @Test
    void a_plans_offer_draws_its_key_from_the_stock_of_its_run() {
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        rule.pass("p", List.of(unattended("k1")));

        assertThat(starts.script().calls())
                .as("the purpose is the plan's, never another run's or a press's")
                .extracting(PoreloStarts.Offer::certifiedAhead)
                .containsExactly("planner/r1");
    }

    @Test
    void a_pressed_start_draws_from_its_own_stock_even_attended_and_ends_it_once_answered() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.NoAnswer(),
                        new PoreloStarts.Outcome.Started("task-9"));
        lookup.script().then(new TaskLookup.Found.NotFound());

        rule.pass("p", List.of(pressed));
        assertThat(stocks.ends().calls()).as("no answer yet: the key may still be drawn").isEmpty();
        rule.pass("p", List.of(pressed));

        assertThat(starts.script().calls())
                .as("the press's own purpose")
                .extracting(PoreloStarts.Offer::certifiedAhead)
                .containsExactly("planner/press/k9", "planner/press/k9");
        assertThat(stocks.ends().calls())
                .as("the press's stock ends once Start answered, and only that one")
                .containsExactly(List.of("p", "planner/press/k9"));
    }

    @Test
    void a_missing_key_keeps_a_pressed_start_and_its_stock() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/press/k9")));

        assertThat(rule.pass("p", List.of(pressed)))
                .as("it waits for the person to certify")
                .isEqualTo(Next.AGAIN);

        assertThat(stocks.ends().calls()).as("the stock is not ended while it waits").isEmpty();
        assertThat(refused).as("no refusal shown").isEmpty();
    }

    @Test
    void the_plan_stock_of_a_run_that_ended_is_ended_once() {
        rule.runsEnded("p", List.of("r1"));
        rule.runsEnded("p", List.of("r1"));

        assertThat(stocks.ends().calls())
                .as("the plan's purpose, once")
                .containsExactly(List.of("p", "planner/r1"));
    }
}
