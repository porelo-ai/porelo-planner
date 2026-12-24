package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Candidate;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Next;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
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
    private final FakeStartsHolds holds = new FakeStartsHolds();
    private final MutableClock clock = new MutableClock();
    private final List<String> asked = new ArrayList<>();
    private final OfferStarts.KeyAsk keyAsk =
            new OfferStarts.KeyAsk(
                    Duration.ofMinutes(3),
                    clock,
                    (project, offer, on) -> asked.add(project + "/" + offer));
    private final OfferStarts rule =
            new OfferStarts(
                    starts, lookup, refused::add, "box", new StockEnds(stocks), holds, keyAsk);

    /** A clock the test moves. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(final Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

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
        starts.usedKeys().then(new PoreloStarts.UsedKey.Ran("task-1"));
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
    void a_start_that_may_have_made_its_task_is_not_sent_again() {
        // Harm: an answer to a refusal sends an offer again whose task Porelo runs already.
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        rule.pass("p", List.of(unattended("k1")));

        rule.again("p", "k1");
        rule.pass("p", List.of(unattended("k1")));

        assertThat(starts.script().calls()).as("one Start").hasSize(1);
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

    private static StartsHolds.Held restart() {
        return new StartsHolds.Held.Standing(
                List.of(
                        new StartsHolds.Hold(
                                "restart", "boot-1", Instant.parse("2026-12-01T08:00:00Z"), null)));
    }

    @Test
    void a_hold_keeps_every_offer_attended_ones_too_and_the_next_read_without_one_starts_them() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        holds.script().then(restart());
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Started("task-1"),
                        new PoreloStarts.Outcome.Started("task-9"));

        assertThat(rule.pass("p", List.of(unattended("k1"), pressed)))
                .as("the offers wait, so the pass is asked for again")
                .isEqualTo(Next.AGAIN);

        assertThat(starts.script().calls())
                .as("no start is made, the person's press included, while a hold stands")
                .isEmpty();
        assertThat(lookup.script().calls()).as("nobody is looked up").isEmpty();
        assertThat(refused).as("no refusal is shown for a hold").isEmpty();
        assertThat(stocks.ends().calls()).as("no press's stock ends while it waits").isEmpty();

        assertThat(rule.pass("p", List.of(unattended("k1"), pressed)))
                .as("with no hold left both start")
                .isEqualTo(Next.DONE);
        assertThat(starts.script().calls())
                .as("each offer, once, by its own id")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly("k1", "k9");
    }

    // Harm: a hold that arrives while a pass runs lets that pass still start a task.
    @Test
    void a_hold_that_arrives_during_a_pass_keeps_that_pass_s_start() {
        holds.script().then(new StartsHolds.Held.None(), restart());
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("the offer waits, so the pass is asked for again")
                .isEqualTo(Next.AGAIN);

        assertThat(starts.script().calls()).as("no start is made once the hold stands").isEmpty();
    }

    @Test
    void a_hold_of_a_kind_not_known_or_a_hold_not_readable_keeps_the_offers_as_well() {
        holds.script()
                .then(
                        new StartsHolds.Held.Standing(
                                List.of(
                                        new StartsHolds.Hold(
                                                "maintenance",
                                                "m-1",
                                                Instant.parse("2026-12-01T08:00:00Z"),
                                                "someone"))),
                        new StartsHolds.Held.NotReadable());

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("an unknown kind is a hold")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a read that failed is a hold")
                .isEqualTo(Next.AGAIN);

        assertThat(starts.script().calls()).as("nothing was started").isEmpty();
    }

    @Test
    void a_hold_standing_with_nothing_to_start_asks_for_no_further_pass() {
        holds.script().then(restart());

        assertThat(rule.pass("p", List.of()))
                .as("no offer waits, so nothing is kept")
                .isEqualTo(Next.DONE);
        assertThat(holds.script().calls()).as("the holds are read at each pass").hasSize(1);
    }

    @Test
    void an_offer_whose_task_came_back_after_a_restart_is_not_started_again() {
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        rule.pass("p", List.of(unattended("k1")));
        holds.script().then(restart());
        rule.pass("p", List.of(unattended("k1")));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a settled offer is no candidate whatever the holds say")
                .isEqualTo(Next.DONE);

        assertThat(starts.script().calls()).as("one start in all").hasSize(1);
    }

    @Test
    void a_start_refused_for_a_hold_keeps_its_offer_and_is_started_when_the_hold_is_gone() {
        holds.script().then(new StartsHolds.Held.None());
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.StartsHeld(List.of())),
                        new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1")))).isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("started once the hold is gone")
                .isEqualTo(Next.DONE);

        assertThat(refused).as("the hold was no refusal to show").isEmpty();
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
        new OfferStarts(second, lookup, refused::add, "box", new StockEnds(stocks), holds, keyAsk)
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

    private static Candidate inRepository(final String key, final String repository) {
        return new Candidate(
                new Offered(
                        key,
                        new WorkOrder.Task(
                                repository,
                                List.of(repository + "#1"),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r1",
                false);
    }

    @Test
    void an_offer_whose_repository_is_not_released_waits_while_another_of_its_run_starts() {
        // Harm: a start refused for a repository the release does not name is given up for good,
        // so the person who certifies keys for it later sees nothing start.
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NotReleased(
                                        "p", "planner/r1", "porelo-frontend")),
                        new PoreloStarts.Outcome.Started("task-2"));

        assertThat(
                        rule.pass(
                                "p",
                                List.of(
                                        inRepository("k1", "porelo-frontend"),
                                        inRepository("k2", "porelo"))))
                .as("the offer not released is asked for again")
                .isEqualTo(Next.AGAIN);

        assertThat(rule.result("p", "k1"))
                .as("it waits for a release")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NOT_RELEASED));
        assertThat(rule.result("p", "k2"))
                .as("the other offer of the run starts in the same pass")
                .isEqualTo(new StartResult.Started("task-2", "box"));
        assertThat(refused).as("nothing is reported refused").isEmpty();

        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        rule.pass("p", List.of(inRepository("k1", "porelo-frontend")));

        assertThat(rule.result("p", "k1"))
                .as("once a fitting key is there it starts, and the wait is gone")
                .isEqualTo(new StartResult.Started("task-1", "box"));
    }

    @Test
    void the_plan_stock_of_a_run_that_ended_is_ended_once() {
        rule.runsEnded("p", List.of("r1"));
        rule.pass("p", List.of());
        rule.runsEnded("p", List.of("r1"));
        rule.pass("p", List.of());

        assertThat(stocks.ends().calls())
                .as("the plan's purpose, once")
                .containsExactly(List.of("p", "planner/r1"));
    }

    @Test
    void a_locked_vault_waits_for_the_person_to_unlock_it_and_is_no_refusal() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked()),
                        new PoreloStarts.Outcome.Started("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a locked vault is asked again, like a hold")
                .isEqualTo(Next.AGAIN);
        assertThat(refused).as("nothing is shown as a refusal").isEmpty();
        assertThat(rule.result("p", "k1"))
                .as("the answer says what the start waits on")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.VAULT_LOCKED));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("started once the vault is open")
                .isEqualTo(Next.DONE);
        assertThat(rule.result("p", "k1"))
                .as("the later truth replaces the wait")
                .isEqualTo(new StartResult.Started("task-1", "box"));
    }

    @Test
    void a_held_start_and_a_missing_key_are_told_by_what_they_wait_on() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.StartsHeld(List.of())),
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/r1")));

        rule.pass("p", List.of(unattended("k1")));
        assertThat(rule.result("p", "k1"))
                .as("a hold")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD));
        rule.pass("p", List.of(unattended("k1")));

        assertThat(rule.result("p", "k1"))
                .as("an empty stock")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NO_CERTIFIED_KEY));
    }

    private void noKey(final int times) {
        final List<PoreloStarts.Outcome> outcomes = new ArrayList<>();
        for (int at = 0; at < times; at++) {
            outcomes.add(
                    new PoreloStarts.Outcome.Refused(
                            new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/r1")));
        }
        starts.script().then(outcomes.toArray(new PoreloStarts.Outcome[0]));
    }

    @Test
    void an_offer_without_a_key_asks_at_each_pass_once_one_polling_period_is_over() {
        // Harm: an offer waits for a key for ever and nobody is told, or, once told, never told
        // again after the record's ask was cleared by a person's move.
        noKey(5);
        rule.pass("p", List.of(unattended("k1")));
        clock.advance(Duration.ofMinutes(2));
        rule.pass("p", List.of(unattended("k1")));

        assertThat(asked).as("not yet, the period is not over").isEmpty();

        clock.advance(Duration.ofMinutes(1));
        rule.pass("p", List.of(unattended("k1")));
        rule.pass("p", List.of(unattended("k1")));
        rule.pass("p", List.of(unattended("k1")));

        assertThat(asked)
                .as("asked at every pass after the period, which the record answers by itself")
                .containsExactly("p/k1", "p/k1", "p/k1");
    }

    @Test
    void a_start_that_draws_a_key_asks_nobody_and_a_later_wait_counts_its_own_period() {
        // Harm: an offer that got its key after a short wait asks the person for a key it has, or
        // a later wait is counted from the first.
        noKey(1);
        rule.pass("p", List.of(unattended("k1")));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        clock.advance(Duration.ofMinutes(10));
        rule.pass("p", List.of(unattended("k1")));

        assertThat(asked).as("it started, so nobody is asked").isEmpty();

        final OfferStarts again =
                new OfferStarts(
                        starts, lookup, refused::add, "box", new StockEnds(stocks), holds, keyAsk);
        noKey(3);
        again.pass("p", List.of(unattended("k2")));
        clock.advance(Duration.ofMinutes(2));
        again.pass("p", List.of(unattended("k2")));

        assertThat(asked).as("the new wait has not lasted a period").isEmpty();

        clock.advance(Duration.ofMinutes(1));
        again.pass("p", List.of(unattended("k2")));

        assertThat(asked).as("the new wait asks after its own period").containsExactly("p/k2");
    }

    @Test
    void a_pressed_offer_without_a_key_asks_nobody_for_the_plans_keys() {
        // Harm: the person is sent to certify the plan's stock, which gives the pressed start no
        // key, since it draws from the stock of its own press.
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        noKey(3);
        rule.pass("p", List.of(pressed));
        clock.advance(Duration.ofMinutes(10));
        rule.pass("p", List.of(pressed));
        rule.pass("p", List.of(pressed));

        assertThat(asked).as("nobody is asked for the plan's keys").isEmpty();
        assertThat(rule.result("p", "k9"))
                .as("the press's own answer says it waits for a key")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NO_CERTIFIED_KEY));
    }

    @Test
    void a_hold_between_two_missing_keys_does_not_count_as_waiting_for_a_key() {
        // Harm: the time an offer was held back is taken as time without a key.
        noKey(1);
        rule.pass("p", List.of(unattended("k1")));
        clock.advance(Duration.ofMinutes(2));
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.StartsHeld(List.of())));
        rule.pass("p", List.of(unattended("k1")));
        clock.advance(Duration.ofMinutes(2));
        noKey(1);
        rule.pass("p", List.of(unattended("k1")));

        assertThat(asked).as("less than a period without a key since the hold").isEmpty();
    }

    @Test
    void an_ask_that_throws_is_made_again_at_the_next_pass() {
        // Harm: one failed record loses the person's ask for good.
        final int[] failures = {1};
        final OfferStarts failing =
                new OfferStarts(
                        starts,
                        lookup,
                        refused::add,
                        "box",
                        new StockEnds(stocks),
                        holds,
                        new OfferStarts.KeyAsk(
                                Duration.ofMinutes(3),
                                clock,
                                (project, offer, on) -> {
                                    if (failures[0]-- > 0) {
                                        throw new IllegalStateException("echo marker");
                                    }
                                    asked.add(project + "/" + offer);
                                }));
        noKey(4);
        failing.pass("p", List.of(unattended("k1")));
        clock.advance(Duration.ofMinutes(4));

        assertThat(failing.pass("p", List.of(unattended("k1"))))
                .as("the pass comes back after the failed ask")
                .isEqualTo(Next.AGAIN);
        failing.pass("p", List.of(unattended("k1")));

        assertThat(asked).as("made at the next pass, once").containsExactly("p/k1");
    }

    @Test
    void a_run_that_ends_forgets_the_wait_of_its_offers() {
        // Harm: a wait kept for an offer whose run is over asks for a key nobody will draw.
        noKey(3);
        rule.pass("p", List.of(unattended("k1")));
        rule.runsEnded("p", List.of("r1"));
        clock.advance(Duration.ofMinutes(4));
        rule.pass("p", List.of(unattended("k1")));

        assertThat(asked).as("the wait began again with the new pass").isEmpty();
    }

    @Test
    void a_refusal_is_told_with_porelos_name_parameters_and_words_and_a_sign_in_is_one() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.Other(
                                        "SignInNeeded",
                                        List.of(new PoreloStarts.Parameter("agent", "claude")),
                                        "sign in to claude")));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("a sign-in is a refusal the planner does not ask again")
                .isEqualTo(Next.DONE);

        assertThat(rule.result("p", "k1"))
                .as("Porelo's own words reach the answer")
                .isEqualTo(
                        new StartResult.Refused(
                                new StartRefusal(
                                        "SignInNeeded",
                                        java.util.Map.of("agent", "claude"),
                                        "sign in to claude")));
    }

    @Test
    void a_started_task_is_told_with_its_container_and_the_machine_also_when_found_by_its_key() {
        starts.usedKeys().then(new PoreloStarts.UsedKey.Ran("task-3"));
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Started("task-1"),
                        new PoreloStarts.Outcome.NoAnswer(),
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.CallerKeyUsed(
                                        "task-3", Instant.EPOCH, false)));
        lookup.script().then(new TaskLookup.Found.Task("task-2", TaskLookup.State.RUNNING));

        rule.pass("p", List.of(unattended("k1"), unattended("k2"), unattended("k3")));

        assertThat(rule.result("p", "k1"))
                .as("answered")
                .isEqualTo(new StartResult.Started("task-1", "box"));
        assertThat(rule.result("p", "k2"))
                .as("found by its key after a lost answer")
                .isEqualTo(new StartResult.Started("task-2", "box"));
        assertThat(rule.result("p", "k3"))
                .as("found by the used key")
                .isEqualTo(new StartResult.Started("task-3", "box"));
    }

    private static PoreloStarts.Outcome used() {
        return new PoreloStarts.Outcome.Refused(
                new PoreloStarts.Refusal.CallerKeyUsed("task-1", Instant.EPOCH, true));
    }

    @Test
    void a_used_key_with_no_run_asks_the_person_once_and_says_what_still_stands() {
        // Harm: what is left of a failed start is taken for a running task, and nobody is asked.
        starts.script().then(used(), used());
        starts.usedKeys()
                .then(
                        new PoreloStarts.UsedKey.Free(),
                        new PoreloStarts.UsedKey.Kept("task-1 holds work"));
        final List<Candidate> both = List.of(unattended("k1"), unattended("k2"));

        rule.pass("p", both);
        rule.pass("p", both);

        assertThat(starts.script().calls()).as("one Start each").hasSize(2);
        assertThat(refused).as("the person is asked once each").hasSize(2);
        assertThat(
                        refused.stream()
                                .map(each -> java.util.Objects.requireNonNull(each.refusal()))
                                .toList())
                .as("why, and what still stands")
                .satisfiesExactly(
                        free -> {
                            assertThat(free.name()).isEqualTo(OfferStarts.KEY_USED);
                            assertThat(free.detail()).doesNotContain("task-1");
                        },
                        kept -> {
                            assertThat(kept.name()).isEqualTo(OfferStarts.KEY_USED);
                            assertThat(kept.detail()).contains("task-1 holds work");
                        });
    }

    @Test
    void a_used_key_waits_while_nobody_can_say_what_it_stands_for() {
        // Harm: one read of Porelo fails, and the person is asked for a task that runs.
        starts.script().then(used(), used());
        starts.usedKeys()
                .then(new PoreloStarts.UsedKey.Unsettled(), new PoreloStarts.UsedKey.Ran("task-1"));

        assertThat(rule.pass("p", List.of(unattended("k1"))))
                .as("asked again")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.result("p", "k1"))
                .as("nobody knows yet")
                .isEqualTo(new StartResult.Starting());
        rule.pass("p", List.of(unattended("k1")));

        assertThat(rule.result("p", "k1"))
                .as("its run is known")
                .isEqualTo(new StartResult.Started("task-1", "box"));
        assertThat(refused).as("nobody is asked").isEmpty();
    }

    @Test
    void an_offer_not_answered_and_not_found_is_still_starting_and_an_unknown_one_too() {
        lookup.script().then(new TaskLookup.Found.NotFound());

        rule.pass("p", List.of(unattended("k1")));

        assertThat(rule.result("p", "k1"))
                .as("nobody knows yet")
                .isEqualTo(new StartResult.Starting());
        assertThat(rule.result("p", "never"))
                .as("an offer no pass looked at")
                .isEqualTo(new StartResult.Starting());
    }

    @Test
    void an_offer_the_planner_never_starts_is_told_refused_by_the_planner_with_its_reason() {
        rule.pass("p", List.of(candidate("b", "UNATTENDED", STARTER)));

        assertThat(rule.result("p", "b"))
                .as("a role that starts others is the person's to start")
                .isInstanceOfSatisfying(
                        StartResult.Refused.class,
                        result -> {
                            assertThat(result.refusal().name())
                                    .as("the planner's own name")
                                    .isEqualTo("NotStartedByPlanner");
                            assertThat(result.refusal().detail())
                                    .as("with its reason")
                                    .isNotBlank();
                        });
        assertThat(refused).as("recorded on the offer, so its issues ask the person").hasSize(1);
        assertThat(starts.script().calls()).as("Start is not called").isEmpty();
    }

    @Test
    void a_candidate_no_longer_wanted_when_its_turn_comes_is_not_started() {
        // Harm: a run the person stopped mid-pass still starts its later offers, unattended.
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Started("task-1"),
                        new PoreloStarts.Outcome.Started("task-2"));

        rule.pass(
                "p",
                List.of(unattended("k1"), unattended("k2")),
                each -> !each.offered().offer().equals("k2"));

        assertThat(starts.script().calls())
                .as("only the offer still wanted is started")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly("k1");
    }

    @Test
    void under_a_hold_the_planner_finds_the_answer_waits_on_it_and_a_stale_refusal_is_gone() {
        // Harm: the person's pressed order reads starting or refused while it is only held.
        final Candidate unpressed = candidate("k9", "AGENT", AUTHOR);
        final Candidate pressed = new Candidate(unpressed.offered(), null, "r1", true);
        rule.pass("p", List.of(unpressed));
        assertThat(rule.result("p", "k9"))
                .as("an offer nobody pressed is the planner's own refusal")
                .isInstanceOf(StartResult.Refused.class);
        rule.forget("p", "k9");
        assertThat(rule.result("p", "k9"))
                .as("pressing it clears that refusal")
                .isEqualTo(new StartResult.Starting());
        holds.script().then(restart());

        rule.pass("p", List.of(pressed));

        assertThat(rule.result("p", "k9"))
                .as("held by Porelo, said so")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD));
    }

    @Test
    void a_report_that_throws_loses_neither_the_result_nor_the_later_offers_and_is_made_again() {
        // Harm: one failed report ends the pass, forgets the refusal and asks Start again.
        final List<Report> taken = new ArrayList<>();
        final int[] failures = {1};
        final OfferStarts failing =
                new OfferStarts(
                        starts,
                        lookup,
                        report -> {
                            if (failures[0]-- > 0) {
                                throw new IllegalStateException("echo marker");
                            }
                            taken.add(report);
                        },
                        "box",
                        new StockEnds(stocks),
                        holds,
                        keyAsk);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.Other("Nope", List.of(), "no")),
                        new PoreloStarts.Outcome.Started("task-2"));

        assertThat(failing.pass("p", List.of(unattended("k1"), unattended("k2"))))
                .as("the report is to be made again")
                .isEqualTo(Next.AGAIN);
        assertThat(failing.result("p", "k1"))
                .as("the refusal is kept")
                .isInstanceOf(StartResult.Refused.class);
        assertThat(failing.result("p", "k2"))
                .as("the later offer was started")
                .isEqualTo(new StartResult.Started("task-2", "box"));
        assertThat(failing.pass("p", List.of(unattended("k1"))))
                .as("the second pass reports and is done")
                .isEqualTo(Next.DONE);

        assertThat(taken).as("the report came through, once").hasSize(1);
        assertThat(starts.script().calls())
                .as("Start was not asked again for the refused offer")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly("k1", "k2");
    }

    @Test
    void a_lookup_that_throws_is_asked_again_and_leaves_the_other_offers_started() {
        // Harm: one failing lookup ends the pass for every offer after it.
        starts.script()
                .then(
                        new PoreloStarts.Outcome.NoAnswer(),
                        new PoreloStarts.Outcome.Started("task-2"));
        final OfferStarts throwing =
                new OfferStarts(
                        starts,
                        (project, key) -> {
                            throw new IllegalStateException("echo marker");
                        },
                        refused::add,
                        "box",
                        new StockEnds(stocks),
                        holds,
                        keyAsk);

        assertThat(throwing.pass("p", List.of(unattended("k1"), unattended("k2"))))
                .as("asked again")
                .isEqualTo(Next.AGAIN);

        assertThat(throwing.result("p", "k2"))
                .as("the second offer started")
                .isEqualTo(new StartResult.Started("task-2", "box"));
    }

    @Test
    void a_refusal_outside_the_contracts_bounds_is_clipped_before_it_is_reported_or_told() {
        // Harm: Porelo's long words make the report throw, and the person is never told.
        final String longWords = "x".repeat(1500);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.Other(
                                        "Not valid!", List.of(), longWords)));

        rule.pass("p", List.of(unattended("k1")));

        assertThat(refused)
                .singleElement()
                .satisfies(
                        report -> {
                            assertThat(report.refusal().name())
                                    .as("letters and digits only, 1 to 64")
                                    .matches("[A-Za-z0-9]{1,64}");
                            assertThat(report.refusal().detail())
                                    .as("at most 1000 characters")
                                    .hasSize(1000);
                        });
    }

    @Test
    void a_role_that_starts_or_stops_is_refused_on_the_offer_naming_the_right() {
        // Harm: such an offer stays offered for good and nobody is told.
        rule.pass("p", List.of(candidate("b", "UNATTENDED", STARTER)));
        rule.pass("p", List.of(candidate("c", "UNATTENDED", STOPPER)));
        rule.pass("p", List.of(candidate("d", "UNATTENDED", null)));
        rule.pass("p", List.of(candidate("b", "UNATTENDED", STARTER)));

        assertThat(refused)
                .as("one report for each, none twice")
                .extracting(r -> r.offer())
                .containsExactly("b", "c", "d");
        assertThat(refused.get(0).refusal().detail()).as("names start").contains("start");
        assertThat(refused.get(1).refusal().detail()).as("names stop").contains("stop");
        assertThat(refused.get(2).refusal().detail())
                .as("a missing role has its own reason")
                .contains("no role");
        assertThat(starts.script().calls()).as("none is started").isEmpty();
    }

    @Test
    void a_press_not_settled_when_the_planner_ends_has_its_stock_ended() {
        // Harm: the planner said nothing is lost, and a press's keys stay drawn for ever.
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/press/k9")));
        rule.pass("p", List.of(pressed));

        rule.endPresses("p");

        assertThat(stocks.ends().calls())
                .as("the press's stock, once")
                .containsExactly(List.of("p", "planner/press/k9"));
    }

    @Test
    void an_offer_whose_agent_the_rules_no_longer_offer_is_refused_on_the_offer_and_not_started() {
        // Harm: an offer made before a rule change still starts the agent the rules dropped.
        final Candidate old = candidate("k1", "UNATTENDED", AUTHOR);

        rule.pass(
                "p",
                List.of(
                        new Candidate(
                                old.offered(),
                                null,
                                "r1",
                                false,
                                "No work rule offers claude.",
                                null)));

        assertThat(starts.script().calls()).as("not started").isEmpty();
        assertThat(refused)
                .singleElement()
                .satisfies(
                        report ->
                                assertThat(report.refusal().detail())
                                        .as("names the agent")
                                        .contains("claude"));
    }

    private static Run run(final String id, final boolean stopped, final boolean halted) {
        return new Run(
                id,
                "story-" + id,
                "Review",
                "UNATTENDED",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                "2026-12-01T08:00:00Z",
                List.of(),
                java.util.Map.of(),
                stopped,
                halted,
                null,
                java.util.Map.of(),
                List.of());
    }

    // Harm: a halted run goes on when a person moves its issue, but its stock was ended, so its
    // later offers wait for a key that Porelo no longer holds.
    @Test
    void only_a_stopped_run_is_over_and_a_halted_one_may_go_on() {
        final Snapshot snapshot =
                new Snapshot(
                        1,
                        java.util.Map.of(
                                "a", run("a", true, false),
                                "b", run("b", false, true),
                                "c", run("c", false, false)),
                        java.util.Map.of(),
                        java.util.Map.of(),
                        java.util.Map.of(),
                        java.util.Map.of());

        final org.fuin.porelo.planner.store.Board board =
                new org.fuin.porelo.planner.store.Board(
                        new org.fuin.porelo.planner.store.Revision("r1"),
                        new org.fuin.porelo.planner.store.Workflow(
                                        List.of("Review", "Finished"),
                                        List.of(),
                                        List.of("Finished"))
                                .marked(List.of(), "Review"),
                        List.of(),
                        List.of(),
                        org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));

        assertThat(
                        OfferStarts.waiting(
                                        snapshot,
                                        board,
                                        new org.fuin.porelo.planner.core.Work(
                                                java.util.Map.of(), List.of()),
                                        Set.of())
                                .ended())
                .as("the stopped run alone, whose offers can never start again")
                .containsExactly("a");
    }

    // Harm: the keys certified for a press stay drawable after the run they were for is over.
    @Test
    void a_pressed_offer_whose_run_ends_has_its_press_stock_ended_with_the_plans() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/press/k9")));
        rule.pass("p", List.of(pressed));

        rule.runsEnded("p", List.of("r1"));
        rule.pass("p", List.of());
        rule.runsEnded("p", List.of("r1"));
        rule.pass("p", List.of());

        assertThat(stocks.ends().calls())
                .as("the plan's stock and the press's, each once")
                .containsExactlyInAnyOrder(
                        List.of("p", "planner/r1"), List.of("p", "planner/press/k9"));
    }

    // Harm: the keys certified for a press stay drawable after its offer went void.
    @Test
    void a_pressed_offer_that_goes_void_has_its_press_stock_ended_once_in_the_same_pass() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", AUTHOR).offered(), null, "r1", true);
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/press/k9")));
        rule.pass("p", List.of(pressed));

        rule.offersVoid("p", List.of("k9"));
        rule.pass("p", List.of());
        rule.offersVoid("p", List.of("k9"));
        rule.pass("p", List.of());

        assertThat(stocks.ends().calls())
                .as("the press's stock alone, once")
                .containsExactly(List.of("p", "planner/press/k9"));
    }

    // Harm: a pressed offer the planner never starts keeps its press stock valid for good.
    @Test
    void a_pressed_offer_the_planner_does_not_start_has_its_press_stock_ended() {
        final Candidate pressed =
                new Candidate(candidate("k9", "AGENT", STARTER).offered(), null, "r1", true);

        rule.pass("p", List.of(pressed));
        rule.pass("p", List.of(pressed));

        assertThat(starts.script().calls()).as("no Start for a role that starts others").isEmpty();
        assertThat(stocks.ends().calls())
                .as("the press stock ends, once, since nothing will draw from it")
                .containsExactly(List.of("p", "planner/press/k9"));
    }

    // Harm: a stock whose end failed stays open on a quiet project until something else changes.
    @Test
    void a_pass_asks_for_another_while_a_stocks_end_has_not_gone_through() {
        stocks.ends().then(new KeyStocks.EndStock.Failed("porelod is down"));
        rule.runsEnded("p", List.of("r1"));

        assertThat(rule.pass("p", List.of()))
                .as("nothing waits to be started, but the end must be tried again")
                .isEqualTo(Next.AGAIN);
        assertThat(rule.pass("p", List.of()))
                .as("done once the end went through")
                .isEqualTo(Next.DONE);
    }

    private static Candidate ofPlan(
            final String key,
            final @org.jspecify.annotations.Nullable String plan,
            final @org.jspecify.annotations.Nullable String rerun,
            final org.fuin.porelo.planner.core.@org.jspecify.annotations.Nullable RunPlace place) {
        final Offered plain = unattended(key).offered();
        return new Candidate(
                place == null ? plain : new Offered(key, plain.task().again(place)),
                rerun,
                "r1",
                false,
                null,
                plan);
    }

    // Harm: a task of a plan misses the chat, or one that may not be in it is put there.
    @Test
    void a_start_names_the_plans_chat_for_a_new_task_at_no_other_place_alone() {
        rule.pass(
                "p",
                List.of(
                        ofPlan("new", "a1", null, null),
                        ofPlan(
                                "push",
                                "a1",
                                null,
                                org.fuin.porelo.planner.core.RunPlace.gate("repo", "task-1")),
                        ofPlan(
                                "pull",
                                "a1",
                                null,
                                new org.fuin.porelo.planner.core.RunPlace(
                                        null, "https://github.com/owner/shop/pull/7", null)),
                        ofPlan(
                                "again",
                                "a1",
                                "task-2",
                                org.fuin.porelo.planner.core.RunPlace.own()),
                        ofPlan("unplaced", "a1", "task-3", null),
                        ofPlan("alone", null, null, null)));

        assertThat(starts.script().calls())
                .extracting(PoreloStarts.Offer::callerKey, PoreloStarts.Offer::conversation)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("new", "plan-a1"),
                        org.assertj.core.groups.Tuple.tuple("push", null),
                        org.assertj.core.groups.Tuple.tuple("pull", null),
                        org.assertj.core.groups.Tuple.tuple("again", null),
                        org.assertj.core.groups.Tuple.tuple("unplaced", null),
                        org.assertj.core.groups.Tuple.tuple("alone", null));
    }

    // Harm: a chat that is down for a minute asks the person for every task of the plan, or its
    // tasks start beside the chat and never agree.
    @Test
    void an_unreachable_chat_waits_with_porelos_words_and_is_tried_again_with_the_same_chat() {
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.ConversationUnreachable(
                                        "The homeserver does not answer.")),
                        new PoreloStarts.Outcome.Started("task-1"));
        final List<Candidate> one = List.of(ofPlan("k1", "a1", null, null));

        assertThat(rule.pass("p", one)).isEqualTo(Next.AGAIN);
        assertThat(rule.result("p", "k1"))
                .isEqualTo(
                        new StartResult.Waiting(
                                StartResult.WaitsOn.CONVERSATION_UNREACHABLE,
                                "The homeserver does not answer."));
        assertThat(rule.pass("p", one)).isEqualTo(Next.DONE);

        assertThat(refused).as("nobody is asked").isEmpty();
        assertThat(starts.script().calls())
                .as("never started without its chat")
                .extracting(PoreloStarts.Offer::conversation)
                .containsExactly("plan-a1", "plan-a1");
    }

    // Harm: a plan whose chat cannot be named starts its tasks without one, unseen.
    @Test
    void a_plan_whose_id_names_no_chat_starts_nothing_and_says_why() {
        rule.pass("p", List.of(ofPlan("k1", "a".repeat(44), null, null)));

        assertThat(starts.script().calls()).isEmpty();
        assertThat(refused)
                .singleElement()
                .satisfies(
                        report ->
                                assertThat(report.refusal().detail())
                                        .contains("cannot name the plan's chat"));
    }

    // Harm: work that needs no chat is refused for a chat's name, so a plan's last work stands.
    @Test
    void a_plan_whose_id_names_no_chat_still_starts_what_is_in_no_chat() {
        final String plan = "a".repeat(44);
        rule.pass(
                "p",
                List.of(
                        ofPlan(
                                "push",
                                plan,
                                null,
                                org.fuin.porelo.planner.core.RunPlace.gate("repo", "task-1")),
                        ofPlan(
                                "again",
                                plan,
                                "task-2",
                                org.fuin.porelo.planner.core.RunPlace.own())));

        assertThat(refused).isEmpty();
        assertThat(starts.script().calls())
                .extracting(PoreloStarts.Offer::callerKey, PoreloStarts.Offer::conversation)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("push", null),
                        org.assertj.core.groups.Tuple.tuple("again", null));
    }
}
