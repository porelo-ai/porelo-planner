package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StandingTaskRule;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A planner takes an offer's issues on the board before it hands the offer to Porelo's Start. */
class ClaimBeforeStartTest extends WorkRunSupport {

    /** This planner's host id. */
    private static final String HOST = "host-1";

    /** The first pause before a start is tried again though nobody signed in. */
    private static final Duration FIRST_PAUSE = Duration.ofSeconds(5);

    /** The Plan field of an issue the plan of this test's records holds. */
    private static final String MARK = "host-1/plan-1";

    /** A planner over a work record: its run, its starter and what Porelo was asked. */
    private static final class Planner {
        final Memory record;
        final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        final WorkRun run;
        final List<PoreloStarts.Offer> calls = new ArrayList<>();
        final List<Report> refusals = new ArrayList<>();

        /** What the planner says of an offer while Porelo still works on its Start. */
        final List<StartResult> toldMeanwhile = new ArrayList<>();

        PoreloStarts.Outcome answer = new PoreloStarts.Outcome.Started("box-1");
        TaskLookup.Found found = new TaskLookup.Found.NotFound();
        java.time.Instant now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        int keys = 1;
        List<KeyStocks.Release> released = List.of();
        java.time.@Nullable Instant until;
        final org.fuin.porelo.planner.core.porelo.FakeOfferedFunctions functions =
                new org.fuin.porelo.planner.core.porelo.FakeOfferedFunctions();

        /** What Porelo says of the memory, asked before a take, and how often it was asked. */
        org.fuin.porelo.planner.core.porelo.MemoryLooks.Look look =
                new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Goes();

        /** What Porelo says of the agents' sign-ins, asked before a take. */
        org.fuin.porelo.planner.core.porelo.SignInLooks.Look signIns =
                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(Map.of());

        int looks;

        /** Whether the record cannot be told that a Start made no task. */
        boolean unsentFails;

        /** What happens while Porelo is asked for the memory. */
        Runnable onLook = () -> {};

        final OfferStarts starts;

        Planner(final Fixture f, final Memory record) {
            this(
                    f,
                    record,
                    new WorkRun(
                            f.store, f.store.rules, record, f.clock, new ArrayList<String>()::add));
        }

        Planner(final Fixture f, final Memory record, final WorkRun run) {
            this.record = record;
            this.run = run;
            final KeyStocks stocks =
                    new KeyStocks() {
                        @Override
                        public StockLeft left(final String project, final String purpose) {
                            return new StockLeft.Count(keys, released, until);
                        }

                        @Override
                        public EndStock end(final String project, final String purpose) {
                            return new EndStock.Done();
                        }
                    };
            starts =
                    new OfferStarts(
                            offer -> {
                                calls.add(offer);
                                toldMeanwhile.add(tells(offer.callerKey()));
                                return StandingTaskRule.answer(offer, answer);
                            },
                            (project, key) -> found,
                            refused -> {
                                refusals.add(refused);
                                this.run.report(refused.offer(), refused);
                            },
                            "box",
                            new StockEnds(stocks),
                            StartsHolds.Held.None::new,
                            new OfferStarts.KeyAsk(
                                    Duration.ofMinutes(3),
                                    new java.time.Clock() {
                                        @Override
                                        public java.time.ZoneId getZone() {
                                            return java.time.ZoneOffset.UTC;
                                        }

                                        @Override
                                        public java.time.Clock withZone(
                                                final java.time.ZoneId zone) {
                                            return this;
                                        }

                                        @Override
                                        public java.time.Instant instant() {
                                            return now;
                                        }
                                    },
                                    (p, o, on) -> {}),
                            null,
                            takes(run, () -> unsentFails),
                            org.fuin.porelo.planner.core.porelo.StartPlaces.NONE,
                            functions,
                            offer -> {
                                looks++;
                                onLook.run();
                                return look;
                            },
                            new org.fuin.porelo.planner.core.porelo.SignInAsks(
                                    () -> {
                                        looks++;
                                        onLook.run();
                                        return signIns;
                                    },
                                    FIRST_PAUSE,
                                    java.time.Duration.ofMinutes(5)));
        }

        private StartResult tells(final String offer) {
            return starts.result("alpha", offer);
        }

        Offered order(final Fixture f) {
            return run.order(
                            "ST1",
                            "Building",
                            new WorkOrder.Decision(
                                    "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                            org.fuin.porelo.planner.core.work.Start.NONE)
                    .tasks()
                    .getFirst();
        }

        OfferStarts.Next pass(final Offered offered) {
            final Run standing = Objects.requireNonNull(run.work("ST1"));
            return starts.pass(
                    "alpha",
                    List.of(new OfferStarts.Candidate(offered, null, standing.id(), true)));
        }

        /** Passes over the offer as the rework of a standing task, which runs that task again. */
        OfferStarts.Next rerun(final Offered offered) {
            final Run standing = Objects.requireNonNull(run.work("ST1"));
            return starts.pass(
                    "alpha",
                    List.of(new OfferStarts.Candidate(offered, "task-0", standing.id(), true)));
        }

        Offer offer(final Offered offered) {
            return offerOf(Objects.requireNonNull(run.work("ST1")), offered.offer());
        }
    }

    private static String state(final Fixture f) {
        return f.store.board().issue("AA1").orElseThrow().state();
    }

    @Test
    void theSecondPlannersTakeIsRefusedByTheFirstsVersionAndItStartsNothing() {
        // Harm: two persons' planners both start a task on one issue, as both read it free.
        final Fixture f = new Fixture();
        final Planner first = new Planner(f, f.record, f.run);
        final Planner second = new Planner(f, new Memory());
        final Offered mine = first.order(f);
        final Offered theirs = second.order(f);
        // The first planner's take lands right after the second read the issue's version.
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    assertThat(first.run.take(mine.offer()))
                            .as("the first planner's take stands")
                            .isEqualTo(new OfferTakes.Take.Taken(false, true));
                };

        final int saves = f.store.saves;

        second.pass(theirs);

        assertThat(f.store.onSave).as("the second planner's take reached the store").isNull();
        assertThat(f.store.saves)
                .as("only the first planner's take is written")
                .isEqualTo(saves + 1);
        assertThat(second.calls).as("the second planner starts nothing").isEmpty();
        assertThat(second.offer(theirs).status())
                .as("its offer is void, as its issues are the first planner's")
                .isEqualTo("VOID");
        assertThat(second.offer(theirs).claim()).as("it took nothing").isNull();
        assertThat(Objects.requireNonNull(second.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the loss asks nobody")
                .isFalse();
        assertThat(Objects.requireNonNull(second.run.work("ST1")).halted())
                .as("the loss halts nothing")
                .isFalse();

        first.pass(mine);

        assertThat(first.calls).as("the first planner starts its offer once").hasSize(1);
        assertThat(first.offer(mine).claim())
                .as("its take stands with its Start sent")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());
        assertThat(state(f)).as("the issue stands in the working state").isEqualTo("Building");
    }

    @Test
    void theLosingPlannersPlanPlacesTheGroupElsewhere() {
        // Harm: the plan of the planner that lost the take shows the group as its own work to
        // start, so the person waits for a start that never comes.
        final Fixture f = new Fixture();
        f.store.current = changed(f.store.current, "AA1", i -> i.withPlan(MARK));
        final Planner first = new Planner(f, f.record, f.run);
        final Planner second = new Planner(f, new Memory());
        final Offered mine = first.order(f);
        final Offered theirs = second.order(f);
        assertThat(reason(f, second))
                .as("before the take the group is the second planner's to start")
                .isNotEqualTo("ELSEWHERE");
        first.pass(mine);

        second.pass(theirs);

        assertThat(reason(f, second))
                .as("the group reads elsewhere from the board and the record")
                .isEqualTo("ELSEWHERE");
    }

    /** The reason the planner's plan places the group holding AA1 by. */
    private static String reason(final Fixture f, final Planner planner) {
        final java.time.Instant now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final org.fuin.porelo.planner.core.plan.Plan plan =
                new org.fuin.porelo.planner.core.plan.Plan(
                        "plan-1",
                        org.fuin.porelo.planner.core.plan.PlanState.RUNNING,
                        1,
                        now,
                        org.fuin.porelo.planner.core.plan.Scope.of(Map.of("ST1", List.of("AA1"))),
                        org.fuin.porelo.planner.core.plan.Bounds.of(now.plusSeconds(43_200), 1),
                        new org.fuin.porelo.planner.core.plan.Inputs(
                                List.of("AA1"), Map.of(), Map.of(), Map.of(), null, Map.of()),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);
        return new org.fuin.porelo.planner.core.plan.PlanSchedule(f.store::board)
                        .place(plan, inPlan(planner.record.latest(), plan.id()), HOST, now)
                        .placements()
                        .stream()
                        .findFirst()
                        .orElseThrow()
                        .reason()
                        .code();
    }

    /**
     * The record with each run belonging to the plan: these runs are ordered without a plan's
     * setup, and a plan places only its own runs' work.
     */
    private static org.fuin.porelo.planner.core.work.Snapshot inPlan(
            final org.fuin.porelo.planner.core.work.Snapshot work, final String plan) {
        final Map<String, Run> runs = new java.util.LinkedHashMap<>();
        work.runs()
                .forEach(
                        (story, run) ->
                                runs.put(
                                        story + "@" + plan,
                                        new Run(
                                                run.id(),
                                                plan,
                                                run.story(),
                                                run.to(),
                                                run.mode(),
                                                run.comment(),
                                                run.coordinator(),
                                                run.readingRounds(),
                                                run.issueReadingRounds(),
                                                run.repositories(),
                                                run.since(),
                                                run.offers(),
                                                run.issues(),
                                                run.stopped(),
                                                run.halted(),
                                                run.pending(),
                                                run.places(),
                                                run.placeOffers(),
                                                run.heldBack())));
        return work.withRuns(work.generation(), runs);
    }

    /**
     * A planner that keeps plans, with the host id {@link #HOST}, over the fixture's record: its
     * run keeps the plans' events beside the record, as the work service wires it.
     */
    private static Planner hosted(final Fixture f) {
        final FakePlanCodec codec = new FakePlanCodec();
        return new Planner(
                f,
                f.record,
                new WorkRun(
                        f.store,
                        f.store.rules,
                        new PlannedRecord(f.record, codec, f.clock),
                        f.clock,
                        f.told::add,
                        f.queue,
                        new org.fuin.porelo.planner.core.plan.PlanSetup(
                                codec,
                                new org.fuin.porelo.planner.core.plan.PlanSchedule(f.store::board),
                                work -> org.fuin.porelo.planner.core.plan.Maker.PERSON,
                                () -> org.fuin.porelo.planner.core.plan.PlanRules.DEFAULT,
                                () -> "plan-1",
                                f.told::add,
                                HOST)));
    }

    @Test
    void aPlansOfferWhoseIssueNamesItsOwnHostAndPlanIsTakenAndStarted() {
        // Harm: a plan never starts the issues its release marked, so the person waits forever.
        final Fixture f = new Fixture();
        f.store.current = changed(f.store.current, "AA1", i -> i.withPlan(MARK));
        final Planner planner = hosted(f);
        final Offered offered = planner.order(f);
        f.record.value = inPlan(f.record.value, "plan-1");

        planner.pass(offered);

        assertThat(planner.calls).as("the offer is started once").hasSize(1);
        assertThat(state(f)).as("the issue stands in the working state").isEqualTo("Building");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"host-1/plan-2", "host-2/plan-1", "marker"})
    void aPlansOfferWhoseIssueNamesNotItsOwnHostAndPlanStartsNothingWhateverItsState(
            final @Nullable String field) {
        // Harm: a plan takes and starts an issue whose Plan field a person cleared or wrote over
        // by hand, or which another plan or another computer's planner holds, though the issue
        // still waits in the state the plan's rule takes from.
        final Fixture f = new Fixture();
        f.store.current = changed(f.store.current, "AA1", i -> i.withPlan(MARK));
        final Planner planner = hosted(f);
        final Offered offered = planner.order(f);
        f.record.value = inPlan(f.record.value, "plan-1");
        f.store.current = changed(f.store.current, "AA1", i -> i.withPlan(field));
        final int saves = f.store.saves;

        planner.pass(offered);

        assertThat(planner.calls).as("nothing is started").isEmpty();
        assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        assertThat(state(f)).as("the issue stays where it waits").isEqualTo("Backlog");
        assertThat(planner.offer(offered).status())
                .as("the plan's offer is lost")
                .isEqualTo("VOID");
    }

    @Test
    void aPlansOfferWhoseIssueAPersonMovedByHandToAnotherWorkingStateStartsNothing() {
        // Harm: a plan starts a task on a waiting issue a person moved by hand out of the backlog
        // to another working state, or still shows it as the plan's to start.
        final Fixture f = new Fixture();
        f.store.current = changed(f.store.current, "AA1", i -> i.withPlan(MARK));
        final Planner planner = hosted(f);
        final Offered offered = planner.order(f);
        f.record.value = inPlan(f.record.value, "plan-1");
        f.store.current = changed(f.store.current, "AA1", i -> i.withState("Reading"));
        final int saves = f.store.saves;

        planner.pass(offered);

        assertThat(planner.calls).as("nothing is started").isEmpty();
        assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        assertThat(planner.offer(offered).status())
                .as("the plan's offer is lost")
                .isEqualTo("VOID");
        assertThat(reason(f, planner)).as("worked elsewhere").isEqualTo("ELSEWHERE");
    }

    @Test
    void aTakeThatWritesNothingStartsNothing() {
        // Harm: a planner starts a task on an issue another planner moved to its working state.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.store.current = moved(f.store.current, "AA1", "Building");
        final int saves = f.store.saves;

        planner.pass(offered);

        assertThat(planner.calls).as("nothing is started").isEmpty();
        assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        assertThat(planner.offer(offered).status())
                .as("the offer is void, quietly")
                .isEqualTo("VOID");
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the loss asks nobody")
                .isFalse();
    }

    @Test
    void theTakeIsWrittenBeforeTheStartIsSent() {
        // Harm: the Start goes out before the board shows the issue taken, so another planner
        // reads it free and starts it too.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        final List<String> seen = new ArrayList<>();
        final PoreloStarts.Outcome started = planner.answer;
        planner.answer = new PoreloStarts.Outcome.NoAnswer();
        final OfferStarts watched =
                new OfferStarts(
                        offer -> {
                            seen.add(state(f));
                            final Claim claim = planner.offer(offered).claim();
                            seen.add(claim == null ? "no claim" : "sent " + claim.startSent());
                            return started;
                        },
                        (project, key) -> new TaskLookup.Found.NotFound(),
                        report -> {},
                        "box",
                        new StockEnds(
                                new KeyStocks() {
                                    @Override
                                    public StockLeft left(final String p, final String purpose) {
                                        return new StockLeft.Count(1);
                                    }

                                    @Override
                                    public EndStock end(final String p, final String purpose) {
                                        return new EndStock.Done();
                                    }
                                }),
                        StartsHolds.Held.None::new,
                        new OfferStarts.KeyAsk(Duration.ofMinutes(3), f.clock, (p, o, on) -> {}),
                        null,
                        takes(f.run));

        watched.pass(
                "alpha",
                List.of(
                        new OfferStarts.Candidate(
                                offered,
                                null,
                                Objects.requireNonNull(f.run.work("ST1")).id(),
                                true)));

        assertThat(seen)
                .as("at the Start the issue stands taken and the record keeps the Start sent")
                .containsExactly("Building", "sent true");
    }

    @Test
    void aRecordReopenedBetweenTakeAndStartStartsOnce() {
        // Harm: a planner that stopped after its take never starts the task, or starts it twice.
        final Fixture f = new Fixture();
        final Planner before = new Planner(f, f.record, f.run);
        final Offered offered = before.order(f);
        assertThat(f.run.take(offered.offer()))
                .as("the take stands before the planner stops")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));
        final int saves = f.store.saves;

        final Planner after = new Planner(f, f.record);
        after.pass(offered);
        after.pass(offered);

        assertThat(after.calls).as("the reopened planner starts the offer once").hasSize(1);
        assertThat(f.store.saves).as("the take is not written again").isEqualTo(saves);
        assertThat(after.offer(offered).claim())
                .as("the take stands with its Start sent")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());
    }

    @Test
    void aStartSentBeforeTheRestartThatPoreloDoesNotKnowAsksThePersonAndStartsNothing() {
        // Harm: a Start whose fate a restart lost is sent again and runs the work twice, or the
        // issue waits in its working state with nobody asked.
        final Fixture f = new Fixture();
        final Planner before = new Planner(f, f.record, f.run);
        final Offered offered = before.order(f);
        f.run.take(offered.offer());
        assertThat(f.run.startSent(offered.offer(), null)).as("the Start is kept as sent").isTrue();

        final Planner after = new Planner(f, f.record);
        after.found = new TaskLookup.Found.NotFound();
        after.pass(offered);

        assertThat(after.calls).as("nothing is started").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the issue asks the person")
                .isTrue();
        assertThat(after.offer(offered).claim())
                .as("the take stands for the person to judge, not owed back")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent());
    }

    @Test
    void aStartSentBeforeTheRestartThatPoreloFindsGoesOnWithoutAnotherStart() {
        // Harm: a task that runs is started again after a restart.
        final Fixture f = new Fixture();
        final Planner before = new Planner(f, f.record, f.run);
        final Offered offered = before.order(f);
        f.run.take(offered.offer());
        f.run.startSent(offered.offer(), null);

        final Planner after = new Planner(f, f.record);
        after.found = new TaskLookup.Found.Task("box-9", TaskLookup.State.RUNNING);
        after.pass(offered);

        assertThat(after.calls).as("nothing is started again").isEmpty();
        assertThat(after.starts.result("alpha", offered.offer()))
                .as("the offer stands started by the task found")
                .isEqualTo(
                        new org.fuin.porelo.planner.core.porelo.StartResult.Started(
                                "box-9", "box"));
    }

    @Test
    void aStartSentBeforeTheRestartWaitsWhilePorelosAnswerIsUnreadable() {
        // Harm: a lookup that could not be read is taken for a lost Start, so the person is asked
        // or the task started twice.
        final Fixture f = new Fixture();
        final Planner before = new Planner(f, f.record, f.run);
        final Offered offered = before.order(f);
        f.run.take(offered.offer());
        f.run.startSent(offered.offer(), null);

        final Planner after = new Planner(f, f.record);
        after.found = new TaskLookup.Found.NotReadable();

        assertThat(after.pass(offered)).as("the pass comes back").isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(after.calls).as("nothing is started").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("nobody is asked yet")
                .isFalse();
    }

    @Test
    void aRefusedStartOwesTheTakeBack() {
        // Harm: a Start Porelo refused leaves its issues in the working state for good, so no
        // planner ever takes them again.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NoSuchAgent", List.of(), "no"));

        planner.pass(offered);

        assertThat(planner.calls).as("the Start was sent once").hasSize(1);
        final Offer refused = planner.offer(offered);
        assertThat(refused.startRefusal()).as("the refusal stands on the offer").isNotNull();
        assertThat(refused.claim())
                .as("the take is owed back in the same write")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).sent().owed());
    }

    @Test
    void aTakenOfferThatPoreloHoldsKeepsItsTakeForOnePeriodAndThenOwesItBackOnce() {
        // Harm: a Start Porelo keeps waiting holds its issues in the working state for good, or
        // gives them back at the first short hold.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));

        planner.pass(offered);

        assertThat(planner.offer(offered).claim())
                .as("a short hold keeps the take, its Start kept as having made no task")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")));

        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);
        planner.pass(offered);

        assertThat(planner.offer(offered).claim())
                .as("after one period the take is owed back")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).owed());
        assertThat(planner.calls)
                .as("an offer whose take is owed back is not sent again")
                .hasSize(2);
    }

    @Test
    void anOfferThatFoundNoKeyTakesNothingAgainUntilItsStockHoldsOne() {
        // Harm: an offer without a key takes its issues, owes them back and takes them again at
        // each pass, so they move back and forth on the board.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NoCertifiedKey("alpha", "planner"));
        // Another start draws the last key between the look at the stock and this Start.
        planner.pass(offered);
        planner.keys = 0;
        // The give-back writes the issue back and clears the take, as for a key timeout.
        f.store.current = moved(f.store.current, "AA1", "Backlog");
        final Run given = Objects.requireNonNull(f.run.work("ST1"));
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                given,
                                given.offers().stream().map(o -> o.withClaim(null)).toList()));
        final int saves = f.store.saves;

        planner.pass(offered);

        assertThat(f.store.saves).as("no take is written while no key is there").isEqualTo(saves);
        assertThat(planner.calls).as("nor is the Start sent again").hasSize(1);

        planner.keys = 1;
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.pass(offered);

        assertThat(planner.calls).as("with a key in the stock it is taken and started").hasSize(2);
        assertThat(planner.toldMeanwhile)
                .as("while Porelo starts it, nothing is said to be missing any more")
                .last()
                .isEqualTo(new StartResult.Starting());
        assertThat(state(f)).as("the issue is taken again").isEqualTo("Building");
    }

    @Test
    void aStartPressedBeforeItsKeysAreCertifiedWaitsUnsentAndGoesOnceOneIsThere() {
        // Harm: the window certifies only once the run stands, so the first Start of every press
        // came too early: its issues moved on the board and the person read a refusal.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.keys = 0;
        final String before = state(f);
        final int saves = f.store.saves;

        planner.pass(offered);

        assertThat(planner.calls).as("no Start Porelo would refuse is sent").isEmpty();
        assertThat(f.store.saves).as("nothing is written on the board").isEqualTo(saves);
        assertThat(state(f)).as("the issue stays where it stands").isEqualTo(before);
        assertThat(planner.tells(offered.offer()))
                .as("it waits for a key")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NO_CERTIFIED_KEY));
        assertThat(planner.refusals).as("no refusal is told").isEmpty();

        planner.keys = 1;
        planner.pass(offered);

        assertThat(planner.calls).as("once certified it is started").hasSize(1);
        assertThat(state(f)).as("and its issue taken").isEqualTo("Building");
    }

    @Test
    void anOfferNoKeyLeftIsReleasedForTakesNothingOverSeveralPassesAndStartsOnceOneFits() {
        // Harm: an offer whose repository no key left is released for takes its issues, is
        // refused and gives them back at each pass, so they move back and forth on the board.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.released = List.of(new KeyStocks.Release(java.util.Set.of("elsewhere"), false));
        final String before = state(f);
        final int saves = f.store.saves;

        for (int pass = 0; pass < 3; pass++) {
            planner.pass(offered);
            planner.now = planner.now.plus(Duration.ofMinutes(2));
        }

        assertThat(f.store.saves).as("no take and no give-back is written").isEqualTo(saves);
        assertThat(state(f)).as("the issue stays where it stands").isEqualTo(before);
        assertThat(planner.calls).as("no Start is sent").isEmpty();
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("it waits for a release")
                .isEqualTo(
                        new org.fuin.porelo.planner.core.porelo.StartResult.Waiting(
                                org.fuin.porelo.planner.core.porelo.StartResult.WaitsOn
                                        .NOT_RELEASED));

        planner.released = List.of();
        planner.pass(offered);

        assertThat(planner.calls).as("with a key that fits it is started").hasSize(1);
        assertThat(planner.toldMeanwhile)
                .as("while Porelo starts it, nothing is said to be missing any more")
                .last()
                .isEqualTo(new StartResult.Starting());
        assertThat(state(f)).as("and its issue taken").isEqualTo("Building");
    }

    /** Writes the give-back of the offer's take, as the store does once it is owed. */
    private static void givenBack(final Fixture f) {
        f.store.current = moved(f.store.current, "AA1", "Backlog");
        final Run given = Objects.requireNonNull(f.run.work("ST1"));
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                given,
                                given.offers().stream().map(o -> o.withClaim(null)).toList()));
    }

    @Test
    void aReworkThatFoundNoKeyTakesNothingAgainUntilItsStockHoldsOne() {
        // Harm: the rework of a standing task without a key takes its issues, owes them back and
        // takes them again at each pass, so they move back and forth on the board.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NoCertifiedKey("alpha", "planner"));
        planner.keys = 0;
        planner.rerun(offered);
        givenBack(f);
        final int saves = f.store.saves;

        planner.rerun(offered);
        planner.rerun(offered);

        assertThat(f.store.saves).as("no take is written while no key is there").isEqualTo(saves);
        assertThat(planner.calls).as("nor is the Start sent again").hasSize(1);

        planner.keys = 1;
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.rerun(offered);

        assertThat(planner.calls).as("with a key in the stock it is taken and started").hasSize(2);
        assertThat(state(f)).as("the issue is taken again").isEqualTo("Building");
    }

    @Test
    void aReworkRefusedAsNotReleasedTakesNothingAgainUntilAKeyFits() {
        // Harm: the rework of a standing task whose repository no key is released for takes its
        // issues, is refused and gives them back at each pass.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NotReleased("alpha", "planner", "alpha"));
        planner.released = List.of(new KeyStocks.Release(java.util.Set.of("elsewhere"), false));
        planner.rerun(offered);
        givenBack(f);
        final int saves = f.store.saves;

        planner.rerun(offered);
        planner.rerun(offered);

        assertThat(f.store.saves).as("no take is written while no key fits").isEqualTo(saves);
        assertThat(planner.calls).as("nor is the Start sent again").hasSize(1);

        planner.released = List.of();
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.rerun(offered);

        assertThat(planner.calls).as("with a key that fits it is taken and started").hasSize(2);
        assertThat(state(f)).as("the issue is taken again").isEqualTo("Building");
    }

    @Test
    void aStartRefusedAsNotReleasedWhileTheStockNamesNoReleaseTakesNothingUntilTheStockChanges() {
        // Harm: a Porelo that refuses a start as not released but names no release in its stock
        // has the offer take its issues, be refused and give them back at each period.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NotReleased("alpha", "planner", "alpha"));
        planner.pass(offered);
        givenBack(f);
        final int saves = f.store.saves;

        for (int pass = 0; pass < 3; pass++) {
            planner.now = planner.now.plus(Duration.ofMinutes(2));
            planner.pass(offered);
        }

        assertThat(f.store.saves)
                .as("no take is written while the stock reads the same")
                .isEqualTo(saves);
        assertThat(planner.calls).as("nor is the Start sent again").hasSize(1);
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("it waits for a release")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NOT_RELEASED));

        planner.keys = 2;
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.pass(offered);

        assertThat(planner.calls).as("once the stock changed it is taken and started").hasSize(2);
        assertThat(state(f)).as("the issue is taken again").isEqualTo("Building");
    }

    @Test
    void anOfferShortOfMemoryGivesItsTakeBackOnceAndTakesNothingUntilEnoughIsFree() {
        // Harm: the issues of a plan move back and forth on the board, each move written at the
        // tracker, or the plan stops for good for a shortage that passes.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.MemoryShort("2 GB free"));
        planner.look = new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Short("1 GB free");

        planner.pass(offered);

        assertThat(planner.looks).as("no offer is asked about before its first try").isZero();
        assertThat(planner.calls).as("the first try").hasSize(1);
        planner.pass(offered);
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("it waits, in Porelo's latest words")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.MEMORY_SHORT, "1 GB free"));

        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);
        assertThat(Objects.requireNonNull(planner.offer(offered).claim()).owedBack())
                .as("the take is owed back after one period")
                .isTrue();
        f.run.giveBack();
        assertThat(state(f)).as("the take is given back").isEqualTo("Backlog");
        final int saves = f.store.saves;
        for (int pass = 0; pass < 3; pass++) {
            planner.now = planner.now.plus(Duration.ofMinutes(2));
            planner.pass(offered);
        }
        planner.look = new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Unanswered();
        planner.pass(offered);

        assertThat(f.store.saves).as("nothing is written meanwhile").isEqualTo(saves);
        assertThat(state(f)).as("the issue stays where it was given back").isEqualTo("Backlog");
        assertThat(planner.calls).as("nor is a Start sent").hasSize(1);
        assertThat(planner.refusals).as("nothing is reported as refused").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("nobody is asked")
                .isFalse();

        planner.look = new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Goes();
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.pass(offered);

        assertThat(state(f)).as("taken again once enough is free").isEqualTo("Building");
        assertThat(planner.toldMeanwhile)
                .as("while Porelo starts it, nothing is said to be missing any more")
                .last()
                .isEqualTo(new StartResult.Starting());
        assertThat(planner.calls)
                .as("and started under the same key")
                .hasSize(2)
                .extracting(PoreloStarts.Offer::callerKey)
                .containsOnly(offered.offer());
    }

    @Test
    void anOfferWhoseAgentIsNotSignedInTakesNothingUntilItIsAndStartsOnceUnderItsKey() {
        // Harm: the issue asks the person and stays there after the sign-in, or its issues move
        // back and forth on the board while nobody signs in.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        final String agent = offered.task().agent();
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.SignInNeeded(agent));
        planner.signIns =
                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                        Map.of(
                                agent,
                                org.fuin.porelo.planner.core.porelo.SignInLooks.State.SIGNED_OUT));

        assertThat(planner.pass(offered))
                .as("the pass comes back by itself")
                .isEqualTo(OfferStarts.Next.AGAIN);
        planner.pass(offered);
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("it waits and names the agent")
                .isEqualTo(StartResult.Waiting.forSignIn(agent));

        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);
        assertThat(Objects.requireNonNull(planner.offer(offered).claim()).owedBack())
                .as("the take is owed back after one period")
                .isTrue();
        f.run.giveBack();
        assertThat(state(f)).as("the take is given back").isEqualTo("Backlog");
        final int saves = f.store.saves;
        for (int pass = 0; pass < 3; pass++) {
            planner.now = planner.now.plus(Duration.ofMinutes(2));
            planner.pass(offered);
        }
        planner.signIns = new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Unanswered();
        planner.pass(offered);

        assertThat(f.store.saves).as("nothing is written meanwhile").isEqualTo(saves);
        assertThat(planner.calls).as("no Start but the first").hasSize(1);
        assertThat(planner.refusals).as("nothing is reported as refused").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("nobody is asked")
                .isFalse();

        planner.signIns =
                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(Map.of());
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.pass(offered);
        planner.pass(offered);

        assertThat(state(f)).as("taken again after the sign-in").isEqualTo("Building");
        assertThat(planner.toldMeanwhile)
                .as("while Porelo starts it, nothing is said to be missing any more")
                .last()
                .isEqualTo(new StartResult.Starting());
        assertThat(planner.calls)
                .as("and started once under the same key")
                .hasSize(2)
                .extracting(PoreloStarts.Offer::callerKey)
                .containsOnly(offered.offer());
    }

    @Test
    void anOfferTriedAgainThoughNobodySignedInGivesItsTakeBackAfterOnePeriod() {
        // Harm: the issues stand in their working state for days with no task, as Porelo calls the
        // agent signed in for another provider, or does not answer.
        for (final org.fuin.porelo.planner.core.porelo.SignInLooks.Look look :
                List.of(
                        new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Unanswered(),
                        new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                                Map.of(
                                        "claude",
                                        org.fuin.porelo.planner.core.porelo.SignInLooks.State
                                                .SIGNED_IN)))) {
            final Fixture f = new Fixture();
            final Planner planner = new Planner(f, f.record, f.run);
            final Offered offered = planner.order(f);
            planner.answer =
                    new PoreloStarts.Outcome.Refused(
                            new PoreloStarts.Refusal.SignInNeeded("claude"));
            planner.signIns = look;
            planner.pass(offered);
            for (int each = 0; each < 6; each++) {
                f.run.giveBack();
                assertThat(state(f)).as("taken within the period").isEqualTo("Building");
                planner.now = planner.now.plus(Duration.ofSeconds(30));
                planner.pass(offered);
            }
            f.run.giveBack();
            assertThat(state(f)).as("given back after it, with %s", look).isEqualTo("Backlog");

            for (int each = 0; each < 54; each++) {
                planner.now = planner.now.plus(Duration.ofSeconds(30));
                planner.pass(offered);
                f.run.giveBack();
            }
            if (look instanceof org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Unanswered) {
                assertThat(planner.calls).as("no try without an answer").hasSize(1);
            } else {
                assertThat(planner.calls).as("the tries within half an hour").hasSizeBetween(6, 12);
            }

            planner.signIns =
                    new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                            Map.of(
                                    "claude",
                                    org.fuin.porelo.planner.core.porelo.SignInLooks.State
                                            .SIGNED_IN));

            planner.answer = new PoreloStarts.Outcome.Started("box-1");
            planner.now = planner.now.plus(Duration.ofMinutes(5));
            planner.pass(offered);
            assertThat(planner.starts.result("alpha", offered.offer()))
                    .isInstanceOf(StartResult.Started.class);
            assertThat(planner.calls)
                    .as("one key for all of them")
                    .extracting(PoreloStarts.Offer::callerKey)
                    .containsOnly(offered.offer());
        }
    }

    @Test
    void anOfferThatWaitsForASignInStartsAfterARestartThoughItsMarkWasFirstNotWritten() {
        // Harm: the record says for good that the Start was sent, so after a restart the person is
        // asked and the sign-in starts nothing.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        final String agent = offered.task().agent();
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.SignInNeeded(agent));
        planner.signIns =
                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                        Map.of(
                                agent,
                                org.fuin.porelo.planner.core.porelo.SignInLooks.State.SIGNED_OUT));
        planner.unsentFails = true;
        planner.pass(offered);
        planner.pass(offered);
        planner.unsentFails = false;
        planner.pass(offered);
        assertThat(planner.calls).as("no Start but the first").hasSize(1);

        final Planner restarted = new Planner(f, f.record);
        restarted.pass(offered);

        assertThat(restarted.refusals).as("the person is not asked").isEmpty();
        assertThat(restarted.starts.result("alpha", offered.offer()))
                .isInstanceOf(StartResult.Started.class);
    }

    @Test
    void nothingIsKeptOfAnOfferWhoseRunEndedWhilePoreloWasAskedForTheSignIns() {
        // Harm: the plan says for good that it waits for a sign-in, for a run that is over.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        final String agent = offered.task().agent();
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.SignInNeeded(agent));
        planner.signIns =
                new org.fuin.porelo.planner.core.porelo.SignInLooks.Look.Answered(
                        Map.of(
                                agent,
                                org.fuin.porelo.planner.core.porelo.SignInLooks.State.SIGNED_OUT));
        planner.pass(offered);
        final String run = Objects.requireNonNull(planner.run.work("ST1")).id();
        planner.onLook = () -> planner.starts.runsEnded("alpha", List.of(run));

        planner.pass(offered);

        assertThat(planner.looks).as("it was asked for").isEqualTo(1);
        assertThat(planner.calls).as("nothing of the ended run is sent").hasSize(1);
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("the ended run's offer waits for nothing")
                .isNotInstanceOf(StartResult.Waiting.class);
    }

    @Test
    void aTakeIsGivenBackForShortMemoryThoughTheRecordStillSaysItsStartWasSent() {
        // Harm: the issues stand in their working state with no task for as long as memory is
        // short, which can be days.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.MemoryShort("2 GB free"));
        planner.look = new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Short("2 GB free");
        planner.unsentFails = true;

        planner.pass(offered);
        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);

        assertThat(Objects.requireNonNull(planner.offer(offered).claim()).owedBack())
                .as("Porelo refused that Start, so its take is owed back")
                .isTrue();
    }

    @Test
    void aTakeIsGivenBackOnceTheLastKeyIsGoneWhileItsStartWaits() {
        // Harm: a Start waits with its issues taken, its last key runs out, and they stand in
        // their working state with no task until somebody certifies anew.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.MemoryShort("2 GB free"));
        planner.pass(offered);
        assertThat(state(f)).as("taken for its Start").isEqualTo("Building");
        planner.keys = 0;

        planner.pass(offered);
        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);

        assertThat(Objects.requireNonNull(planner.offer(offered).claim()).owedBack())
                .as("its take is owed back")
                .isTrue();
    }

    @Test
    void nothingIsKeptOfAnOfferWhoseRunEndedWhilePoreloWasAskedForTheMemory() {
        // Harm: the plan says for good that it waits for memory, for a run that is over.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.MemoryShort("2 GB free"));
        planner.look = new org.fuin.porelo.planner.core.porelo.MemoryLooks.Look.Short("1 GB free");
        planner.pass(offered);
        final String run = Objects.requireNonNull(planner.run.work("ST1")).id();
        planner.onLook = () -> planner.starts.runsEnded("alpha", List.of(run));

        planner.pass(offered);

        assertThat(planner.looks).as("it was asked for").isEqualTo(1);
        assertThat(planner.starts.result("alpha", offered.offer()))
                .as("the ended run's offer waits for nothing")
                .isNotInstanceOf(StartResult.Waiting.class);
    }

    @Test
    void anOfferWhoseMachineLostAFunctionGivesItsTakeBackAndTakesNothingUntilItIsOffered() {
        // Harm: the issues of a run stay in their working state on a machine that cannot work
        // them, or move back and forth on the board at each period.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));
        planner.pass(offered);
        assertThat(state(f)).as("taken for its Start").isEqualTo("Building");

        planner.functions.lacks("Gate");
        planner.pass(offered);
        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);

        assertThat(Objects.requireNonNull(planner.offer(offered).claim()).owedBack())
                .as("the take is owed back after one period")
                .isTrue();
        givenBack(f);
        final int saves = f.store.saves;
        for (int pass = 0; pass < 3; pass++) {
            planner.now = planner.now.plus(Duration.ofMinutes(2));
            planner.pass(offered);
        }

        assertThat(f.store.saves).as("no take is written meanwhile").isEqualTo(saves);
        assertThat(planner.calls).as("nor is a Start sent").hasSize(1);
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("its issue asks nobody")
                .isFalse();

        planner.functions.lacks();
        planner.answer = new PoreloStarts.Outcome.Started("box-1");
        planner.pass(offered);

        assertThat(state(f)).as("taken again once it is offered").isEqualTo("Building");
        assertThat(planner.calls).as("and started").hasSize(2);
    }

    @Test
    void theRunKeepsTheLatestReleaseEndItsStockHeldWhenAStartWasSent() {
        // Harm: a story whose released keys are used up is told as never released, so the person
        // is asked for a first release instead of for more tasks.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.until = java.time.Instant.parse("2026-12-21T18:00:00Z");

        planner.pass(offered);

        assertThat(f.run.work("ST1").lastReleaseEnd())
                .as("the end of the release seen with the Start")
                .isEqualTo("2026-12-21T18:00:00Z");
    }

    @Test
    void ofTwoReleaseEndsTheRunKeepsTheLaterWhicheverCameFirst() {
        // Harm: a run released anew is told by the end of its earlier release, long past.
        final java.time.Instant early = java.time.Instant.parse("2026-12-21T18:00:00Z");
        final java.time.Instant late = java.time.Instant.parse("2026-12-22T18:00:00Z");
        for (final List<java.time.Instant> order :
                List.of(List.of(early, late), List.of(late, early))) {
            final Fixture f = new Fixture();
            final Offered offered = new Planner(f, f.record, f.run).order(f);

            order.forEach(
                    end ->
                            assertThat(f.run.releaseSeen(offered.offer(), end))
                                    .as("the record takes it")
                                    .isTrue());
            f.run.take(offered.offer());
            f.run.startSent(offered.offer(), early);

            assertThat(f.run.work("ST1").lastReleaseEnd())
                    .as("the later end, seen in the order %s", order)
                    .isEqualTo("2026-12-22T18:00:00Z");
            assertThat(f.run.releaseEnd(offered.offer()))
                    .as("what a starter made anew reads of it")
                    .isEqualTo(late);
        }
    }

    @Test
    void aRunWhoseStockShowedNoKeyEndKeepsNoReleaseEnd() {
        // Harm: a story never released is told as one whose release is used up.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);

        planner.pass(offered);

        assertThat(f.run.work("ST1").lastReleaseEnd()).as("none seen").isNull();
    }

    @Test
    void aKeyWithoutAReleaseLetsAnOfferStartBesideKeysReleasedElsewhere() {
        // Harm: a key certified without a release, which fits every repository, is not used
        // because other keys of the stock are released for other repositories.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.keys = 2;
        planner.released = List.of(new KeyStocks.Release(java.util.Set.of("elsewhere"), false));

        planner.pass(offered);

        assertThat(planner.calls).as("the Start is sent").hasSize(1);
        assertThat(state(f)).as("and its issue taken").isEqualTo("Building");
    }

    @Test
    void anOfferOnAnIssueATakeOwedBackStillHoldsWaitsForTheGiveBack() {
        // Harm: the run's own issue, waiting to be given back, is read as another planner's, so
        // the run's next offer is voided and the group shows elsewhere.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.run.take(offered.offer());
        f.run.oweTake(offered.offer());
        final Run run = Objects.requireNonNull(f.run.work("ST1"));
        final Offer owing = offerOf(run, offered.offer());
        final String next = "0b6c6f1e-1111-4111-8111-111111111111";
        final List<Offer> offers = new ArrayList<>();
        offers.add(RunSaves.withStatus(owing, "VOID"));
        offers.add(
                new Offer(
                        next,
                        owing.arguments(),
                        owing.binding(),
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
        f.record.value = withRun(f.record.value, withOffers(run, offers));

        assertThat(f.run.take(next))
                .as("the offer waits for the give-back")
                .isInstanceOf(OfferTakes.Take.Later.class);
        assertThat(offerOf(Objects.requireNonNull(f.run.work("ST1")), next).status())
                .as("it is not voided")
                .isEqualTo("OFFERED");
    }

    /** When the first move the fake store writes entered its state, each later one a minute on. */
    private static final java.time.Instant STAMPS = java.time.Instant.parse("2026-01-02T00:00:00Z");

    /** A person's move of AA1 to a state, at a time of its own. */
    private static void personMoves(final Fixture f, final String state, final int minute) {
        f.store.current =
                changed(
                        f.store.current,
                        "AA1",
                        i ->
                                moved(f.store.current, "AA1", state)
                                        .issue("AA1")
                                        .orElseThrow()
                                        .withStateSince(STAMPS.plusSeconds(3600 + 60L * minute)));
    }

    @Test
    void aGiveBackAfterAPersonMovedTheIssueBackAndAnotherPlannerTookItMovesNothing() {
        // Harm: the first planner's give-back moves the second planner's newer take of the issue
        // back, under the task the second planner starts on it.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner first = new Planner(f, f.record, f.run);
        final Planner second = new Planner(f, new Memory());
        final Offered mine = first.order(f);
        final Offered theirs = second.order(f);
        first.run.take(mine.offer());
        first.run.oweTake(mine.offer());
        personMoves(f, "Backlog", 1);
        assertThat(second.run.take(theirs.offer()))
                .as("the second planner takes the issue anew")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));
        final int saves = f.store.saves;

        first.run.giveBack();

        assertThat(state(f)).as("the issue stays with the second planner").isEqualTo("Building");
        assertThat(f.store.saves).as("nothing is given back").isEqualTo(saves);
        assertThat(Objects.requireNonNull(first.run.work("ST1")).issues().get("AA1").needsYou())
                .as("the first planner asks the person")
                .isTrue();
    }

    @Test
    void aTakeWhoseIssueWasMovedBackAndTakenByAnotherPlannerStartsNothing() {
        // Harm: both planners run a task on one issue, the first by its older take, which a
        // person's move back and the second planner's take have overtaken.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner first = new Planner(f, f.record, f.run);
        final Planner second = new Planner(f, new Memory());
        final Offered mine = first.order(f);
        final Offered theirs = second.order(f);
        first.run.take(mine.offer());
        personMoves(f, "Backlog", 1);
        second.pass(theirs);

        first.pass(mine);

        assertThat(second.calls).as("the second planner starts its task").hasSize(1);
        assertThat(first.calls).as("the first planner starts nothing").isEmpty();
        assertThat(first.offer(mine).status()).as("its offer is void, quietly").isEqualTo("VOID");
    }

    @Test
    void aStartThatMadeNoTaskBeforeARestartStartsAfterIt() {
        // Harm: a Start Porelo kept waiting reads after a restart as one whose fate is lost, so the
        // person is asked for good and the work never starts.
        final Fixture f = new Fixture();
        final Planner before = new Planner(f, f.record, f.run);
        final Offered offered = before.order(f);
        before.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));
        before.pass(offered);

        final Planner after = new Planner(f, f.record);
        after.found = new TaskLookup.Found.NotFound();
        after.pass(offered);

        assertThat(after.calls).as("the restarted planner starts it").hasSize(1);
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("nobody is asked")
                .isFalse();
    }

    @Test
    void aRetakenOfferWhoseStartWaitsAgainOwesItsTakeBackAgain() {
        // Harm: after its first take was given back, an offer taken again whose Start waits holds
        // its issues for good in the same life of the planner.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));
        planner.pass(offered);
        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);
        f.run.giveBack();
        assertThat(state(f)).as("the first take is given back").isEqualTo("Backlog");

        planner.pass(offered);
        planner.now = planner.now.plus(Duration.ofMinutes(3));
        planner.pass(offered);

        assertThat(planner.offer(offered).claim())
                .as("the second take is owed back too")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).owed());
    }

    /** The fixture's board without AA1, read with a fault. */
    private static org.fuin.porelo.planner.store.Board unread(
            final org.fuin.porelo.planner.store.Board board) {
        return new org.fuin.porelo.planner.store.Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().filter(i -> !i.id().equals("AA1")).toList(),
                board.repositories(),
                List.of("Unreadable"));
    }

    @Test
    void aGiveBackOnABoardReadWithFaultsThatLacksTheIssueStaysOwed() {
        // Harm: an issue a faulty read left out is taken for moved, so its take is dropped and the
        // issue stays in the working state for good.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.run.take(offered.offer());
        f.run.oweTake(offered.offer());
        final org.fuin.porelo.planner.store.Board whole = f.store.current;
        f.store.current = unread(whole);

        f.run.giveBack();

        assertThat(planner.offer(offered).claim())
                .as("the take stays owed")
                .isEqualTo(Claim.taken(Map.of("AA1", "Backlog")).owed());
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").needsYou())
                .as("nobody is asked")
                .isFalse();
    }

    @Test
    void aTakeOnABoardReadWithFaultsThatLacksTheIssueWaitsAndStartsNothing() {
        // Harm: an issue a faulty read left out is started on without its take.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.store.current = unread(f.store.current);

        assertThat(planner.pass(offered))
                .as("the pass comes back")
                .isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(planner.calls).as("nothing is started").isEmpty();
        assertThat(planner.offer(offered).status()).as("the offer waits").isEqualTo("OFFERED");
    }

    @Test
    void aVoidOfferIsNeverStarted() {
        // Harm: an offer voided while its pass ran is handed to Start without its take.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        final Run run = Objects.requireNonNull(f.run.work("ST1"));
        f.record.value =
                withRun(
                        f.record.value,
                        withOffers(
                                run,
                                run.offers().stream()
                                        .map(o -> RunSaves.withStatus(o, "VOID"))
                                        .toList()));

        planner.pass(offered);

        assertThat(planner.calls).as("nothing is started").isEmpty();
    }

    @Test
    void aBusyStoreKeepsTheOfferWaitingAndTheTakeIsTriedAgain() {
        // Harm: a store refusal before writing voids or halts an offer nobody else took, or the
        // Start goes out without its take.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.store.failure = new StoreException.Busy("alpha");
        f.store.failsOnce = true;

        assertThat(planner.pass(offered))
                .as("the pass comes back")
                .isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(planner.calls).as("nothing is started while the store is busy").isEmpty();
        assertThat(planner.offer(offered).status())
                .as("the offer still waits")
                .isEqualTo("OFFERED");

        planner.pass(offered);

        assertThat(planner.calls).as("the next pass takes and starts it").hasSize(1);
        assertThat(state(f)).as("the issue is taken").isEqualTo("Building");
    }

    @Test
    void aTakeThatMayHaveWrittenHaltsTheRunAndStartsNothing() {
        // Harm: a take whose write is unknown starts a task on issues the board may not show as
        // taken, or is sent again over itself.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered offered = planner.order(f);
        f.store.failure = new StoreException.Unreachable("alpha", "timed out");
        f.store.failsOnce = true;

        planner.pass(offered);

        assertThat(planner.calls).as("nothing is started").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).halted()).as("the run halts").isTrue();
    }

    private static OfferTakes takes(final WorkRun run) {
        return takes(run, () -> false);
    }

    private static OfferTakes takes(
            final WorkRun run, final java.util.function.BooleanSupplier unsentFails) {
        return new OfferTakes() {
            @Override
            public Take take(final String project, final String offer) {
                return run.take(offer);
            }

            @Override
            public boolean sent(
                    final String project,
                    final String offer,
                    final java.time.@Nullable Instant releaseEnd) {
                return run.startSent(offer, releaseEnd);
            }

            @Override
            public boolean unsent(final String project, final String offer) {
                return !unsentFails.getAsBoolean() && run.startUnsent(offer);
            }

            @Override
            public boolean unanswered(final String project, final String offer) {
                final Claim claim = offerOf(Objects.requireNonNull(run.work("ST1")), offer).claim();
                return claim != null && claim.startSent() && !claim.owedBack();
            }

            @Override
            public void owe(final String project, final String offer) {
                run.oweTake(offer);
            }
        };
    }

    /** The board with the story's issues as given, as after an edit of its list. */
    private static void listed(final Fixture f, final String... issues) {
        final org.fuin.porelo.planner.store.Board board = f.store.current;
        final org.fuin.porelo.planner.store.Story story = board.story("ST1").orElseThrow();
        f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        List.of(issues),
                                        story.description(),
                                        story.link())),
                        board.issues(),
                        board.repositories());
    }

    @Test
    void anIssueTakenOutOfItsStoryBetweenTheOrderAndTheTakeIsJudgedAnew() {
        // Harm: an agent works an issue that left its story, and the story's run keeps it.
        final Fixture f = twoFree();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        assertThat(both.task().issues()).as("both issues ordered").containsExactly("AA1", "AA2");
        listed(f, "AA2");

        planner.pass(both);

        assertThat(planner.calls).as("nothing starts on the order as it was").isEmpty();
        assertThat(planner.offer(both).status()).as("its offer is void").isEqualTo("VOID");
        assertThat(state(f)).as("the issue that left stays where it stood").isEqualTo("Backlog");

        f.run.freed();

        assertThat(
                        Objects.requireNonNull(f.run.work("ST1")).offers().stream()
                                .filter(o -> o.status().equals("OFFERED"))
                                .flatMap(o -> o.binding().issues().stream())
                                .toList())
                .as("the issue still in the story is offered anew, the other never")
                .containsExactly("AA2");
    }

    @Test
    void anIssueWhoseBlockerOpenedAgainBetweenTheOrderAndTheTakeIsJudgedAnew() {
        // Harm: an agent builds on work that was sent back since the start was judged.
        final Fixture f = heldBack();
        f.store.current = moved(f.store.current, "AA1", "Review");
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered second = planner.order(f);
        assertThat(second.task().issues()).as("free while AA1 is in review").containsExactly("AA2");
        f.store.current = moved(f.store.current, "AA1", "Backlog");

        planner.pass(second);

        assertThat(planner.calls).as("nothing starts on the order as it was").isEmpty();
        assertThat(Objects.requireNonNull(f.run.work("ST1")).heldBack())
                .as("the issue is held back until its blocker is done")
                .containsExactly("AA2");
    }

    @Test
    void anOrderWhoseStoryChangedInNothingItWasJudgedOnStillStarts() {
        // Harm: an edit of a title or a comment keeps the person's start from ever starting.
        final Fixture f = twoFree();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        f.store.current =
                changed(
                        f.store.current,
                        "AA2",
                        i -> i.withVersion(new org.fuin.porelo.planner.store.Version("edited")));

        planner.pass(both);

        assertThat(planner.calls).as("the offer starts as ordered").hasSize(1);
    }

    /** Two free issues a Start checks for readiness, so its rule is not the building one. */
    private static Fixture notBuilding() {
        final Fixture f = twoFree();
        final WorkRule.Result kind = WorkRule.Result.READINESS;
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                List.of("Backlog"),
                                "Review",
                                null,
                                null,
                                WorkRule.Per.REPOSITORY,
                                List.of("AGENT"),
                                "Check {story}: {issues}; {tasks}",
                                Map.of("codex", "model"),
                                Map.of(),
                                kind,
                                Roles.forRule(null, kind)));
        return f;
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "STOPPED"})
    void anIssueWhoseTaskFailedOrThePersonStoppedIsStartedAgainAndAgain(final String reason) {
        // Harm: the person starts a failed or stopped issue again, and the planner takes its own
        // run of before for another planner, so no task ever starts and nothing asks.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        Offered offered = planner.order(f);
        ended(f, planner, offered, reason, 1);

        for (int start = 2; start <= 3; start++) {
            final Run ended = Objects.requireNonNull(f.run.work("ST1"));
            offered = lastOf(again(f, f.passOver(ended, "AA1", reason)));
            ended(f, planner, offered, reason, start);
        }
    }

    @Test
    void anIssueAnotherPlannerTookSinceItsTaskFailedIsNotStartedAgain() {
        // Harm: a start again runs a second task beside the one another planner has on the issue.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        personMoves(f, "Building", 1);

        final Offered second = lastOf(again(f, f.passOver(ended, "AA1", "FAILED")));
        planner.pass(second);

        assertThat(planner.calls).as("no second start").hasSize(1);
        assertThat(planner.offer(second).status()).as("the new offer").isEqualTo("VOID");
    }

    @Test
    void anIssueAnotherPlannerTakesWhileTheStartAgainWaitsIsNotStarted() {
        // Harm: a start again waits hours for a key, and then runs a second task beside the one
        // another planner has put on the issue since.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        final Offered second = lastOf(again(f, f.passOver(ended, "AA1", "FAILED")));
        personMoves(f, "Building", 1);

        planner.pass(second);

        assertThat(planner.calls).as("no second start").hasSize(1);
        assertThat(planner.offer(second).status()).as("the new offer").isEqualTo("VOID");
    }

    @Test
    void aTaskOfTwoIssuesIsNotStartedAgainWhereAnotherPlannerTookOneOfThem() {
        // Harm: the issue the run still holds lends its take to the one another planner works, so
        // two tasks work that one.
        final Fixture f = twoFree();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        assertThat(both.task().issues()).as("one task of both").containsExactly("AA1", "AA2");
        ended(f, planner, both, "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        personMoves(f, "Building", 1);

        final Offered second =
                lastOf(naming(f, f.passOver(ended, "AA1", "FAILED"), List.of("AA1", "AA2")));
        planner.pass(second);

        assertThat(planner.calls).as("no second start").hasSize(1);
        assertThat(planner.offer(second).status()).as("the new offer").isEqualTo("VOID");
    }

    @Test
    void anIssueAnotherPlannerTakesWhileTheStartWaitsWithAnotherIssueTakenIsNotStarted() {
        // Harm: the start waits with one issue taken anew, and the other one, which another planner
        // takes meanwhile, is worked by two tasks.
        final Fixture f = twoFree();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        f.store.current =
                changed(
                        f.store.current,
                        "AA2",
                        i -> i.withState("Backlog").withStateSince(STAMPS.plusSeconds(1800)));
        final Offered second =
                lastOf(naming(f, f.passOver(ended, "AA1", "FAILED"), List.of("AA1", "AA2")));
        planner.answer =
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));
        planner.pass(second);
        assertThat(planner.calls).as("the start Porelo keeps waiting").hasSize(2);
        assertThat(planner.offer(second).claim())
                .as("the issue it took anew")
                .satisfies(claim -> assertThat(claim.from()).containsOnlyKeys("AA2"));
        personMoves(f, "Building", 1);
        planner.answer = new PoreloStarts.Outcome.Started("box-2");

        planner.pass(second);

        assertThat(planner.calls).as("no start beside the other planner's").hasSize(2);
        assertThat(planner.offer(second).status()).as("the new offer").isEqualTo("VOID");
    }

    @Test
    void aStartAgainThatEndsUnstartedLeavesTheIssueAndCanBeMadeOnceMore() {
        // Harm: stopping a start that still waits moves failed work back to the backlog, or takes
        // the run's hold of it, so it never starts again.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        again(f, f.passOver(ended, "AA1", "FAILED"));

        final Run stopped = Objects.requireNonNull(f.run.stop("ST1"));
        f.run.giveBack();

        assertThat(state(f)).as("the issue stays where it was worked").isEqualTo("Building");
        ended(f, planner, lastOf(again(f, f.passOver(stopped, "AA1", "STOPPED"))), "FAILED", 2);
    }

    @Test
    void anIssueStartedAgainIsStillTheRunsOnceItIsRead() {
        // Harm: the reading of work that was started again offers no rework, since the run takes
        // the issue it moved on itself for another planner's.
        final Fixture f = new Fixture();
        f.store.stamps = STAMPS;
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        ended(f, planner, lastOf(again(f, f.passOver(ended, "AA1", "FAILED"))), "FAILED", 2);

        personMoves(f, "Reading", 1);

        assertThat(
                        Takes.held(
                                f.store.board(),
                                Objects.requireNonNull(f.run.work("ST1")).offers(),
                                "AA1"))
                .as("the run's own issue, moved on by the run")
                .isTrue();
    }

    @Test
    void anIssueWhoseTakeKeptNoMarkIsNotStartedAgain() {
        // Harm: a take that cannot be told from another planner's later one starts a second task.
        final Fixture f = new Fixture();
        final Planner planner = new Planner(f, f.record, f.run);
        ended(f, planner, planner.order(f), "FAILED", 1);
        final Run ended = Objects.requireNonNull(f.run.work("ST1"));
        personMoves(f, "Building", 1);

        planner.pass(lastOf(again(f, f.passOver(ended, "AA1", "FAILED"))));

        assertThat(planner.calls).as("no second start").hasSize(1);
    }

    /** The task an order offers, the only one. */
    private static Offered lastOf(final org.fuin.porelo.planner.core.work.Order order) {
        assertThat(order.tasks()).as("the order's tasks").hasSize(1);
        return order.tasks().getFirst();
    }

    /** Starts the offer as the given start of this planner, and ends its task with a reason. */
    private static void ended(
            final Fixture f,
            final Planner planner,
            final Offered offered,
            final String reason,
            final int start) {
        planner.pass(offered);
        assertThat(planner.calls).as("start " + start + " is sent").hasSize(start);
        final String task = "task-" + start;
        final String box = "box-" + start;
        final var by = org.fuin.porelo.planner.core.work.Event.STARTED;
        f.run.report(task, new Report(offered.offer(), by, box, "box", null));
        if (reason.equals("STOPPED")) {
            f.run.stop("ST1");
            f.run.report(
                    task,
                    new Report(
                            offered.offer(),
                            org.fuin.porelo.planner.core.work.Event.STOPPED,
                            box,
                            "box",
                            null));
        } else {
            f.run.report(
                    task,
                    new Report(
                            offered.offer(),
                            org.fuin.porelo.planner.core.work.Event.ENDED,
                            box,
                            "box",
                            new org.fuin.porelo.planner.core.work.Ended(
                                    "2026-01-01T00:00:00Z", false, "Out of time", "", 0)));
        }
        assertThat(state(f)).as("the issue stands where it worked").isEqualTo("Building");
        assertThat(Objects.requireNonNull(f.run.work("ST1")).issues().get("AA1").reason())
                .as("why it asks")
                .isEqualTo(reason);
    }

    @Test
    void aStartThatNoLongerFitsAsksThePersonWithItsReasonAcrossARestartAndCanBeMadeAgain() {
        // Harm: the person's start vanishes: no task runs, nothing says why, and after a restart
        // not even the planner's memory knows it.
        final Fixture f = notBuilding();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        assertThat(both.task().issues()).as("both issues ordered").containsExactly("AA1", "AA2");
        listed(f, "AA2");

        planner.pass(both);

        assertThat(planner.calls).as("nothing starts").isEmpty();
        final WorkRun restarted =
                new WorkRun(f.store, f.store.rules, f.record, f.clock, f.told::add, f.queue);
        restarted.repair();
        final Run run = Objects.requireNonNull(restarted.work("ST1"));
        assertThat(run.issues().get("AA2").reason())
                .as("the issue still in the story asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(run.issues().get("AA1").needsYou())
                .as("the issue that left asks nothing")
                .isFalse();
        final Offer offer = offerOf(run, both.offer());
        assertThat(offer.status()).as("the offer").isEqualTo("VOID");
        assertThat(String.valueOf(offer.startRefusal()))
                .as("why the start was not made")
                .contains("AA1 left the story");

        final org.fuin.porelo.planner.core.work.Order again =
                restarted.order(
                        "ST1",
                        "Building",
                        new WorkOrder.Decision(
                                "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                        new org.fuin.porelo.planner.core.work.Start(
                                null,
                                new org.fuin.porelo.planner.core.work.PassOver(
                                        "AA2", "NEXT_STEP_UNAVAILABLE", run.id())));

        assertThat(again.tasks())
                .as("the person starts what is left")
                .flatExtracting(o -> o.task().issues())
                .containsExactly("AA2");
    }

    @Test
    void aStartWhoseIssuesWereAllMovedByHandAsksThePersonWithItsReason() {
        // Harm: nothing of the order is left to be offered again, so the start vanishes unsaid.
        final Fixture f = twoFree();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        f.store.current = moved(moved(f.store.current, "AA1", "Review"), "AA2", "Review");

        planner.pass(both);

        assertThat(planner.calls).as("nothing starts").isEmpty();
        final Run run = Objects.requireNonNull(f.run.work("ST1"));
        assertThat(run.issues().values())
                .as("each issue asks")
                .extracting(NextStep.Progress::reason)
                .containsOnly("NEXT_STEP_UNAVAILABLE");
        assertThat(String.valueOf(offerOf(run, both.offer()).startRefusal()))
                .as("why")
                .contains("AA1 was moved to Review");
        assertThat(f.told).as("told once for each issue").hasSize(2);
    }

    @Test
    void theSecondOfferOfARunIsTakenAfterTheFirstOnesTakeAndItsStorysMove() {
        // Harm: the run's own first start changes the story's version, and its second offer is
        // voided as if a person had changed the story.
        final Fixture f = new Fixture();
        f.store.current = withSecondIssue(f.store.current, "Backlog");
        final List<Offered> offers = ordered(f);
        final String before = f.store.board().story("ST1").orElseThrow().version().value();

        assertThat(f.run.take(offers.getFirst().offer()))
                .as("the first take")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));
        final org.fuin.porelo.planner.store.Board board = f.store.current;
        final org.fuin.porelo.planner.store.Story story = board.story("ST1").orElseThrow();
        f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                                story.id(),
                                                story.title(),
                                                "Building",
                                                story.priority(),
                                                null,
                                                story.issues(),
                                                story.description(),
                                                story.link())
                                        .withVersion(
                                                new org.fuin.porelo.planner.store.Version(
                                                        "moved"))),
                        board.issues(),
                        board.repositories());
        assertThat(f.store.board().story("ST1").orElseThrow().version().value())
                .as("the story's version moved with its state")
                .isNotEqualTo(before);

        assertThat(f.run.take(offers.getLast().offer()))
                .as("the second take")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));
    }

    @Test
    void theSecondOfferOfARunWaitsForTheSaveOfTheFirstOnesTakeAndIsThenTaken() {
        // Harm: a take judged beside the run's own save under way reads half of it as a change
        // and voids the offer.
        final Fixture f = new Fixture();
        f.store.current = withSecondIssue(f.store.current, "Backlog");
        final List<Offered> offers = ordered(f);
        final List<OfferTakes.Take> beside = new ArrayList<>();
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    beside.add(f.run.take(offers.getLast().offer()));
                };

        assertThat(f.run.take(offers.getFirst().offer()))
                .as("the first take")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));

        assertThat(beside).as("beside the save").hasSize(1);
        assertThat(beside.getFirst()).as("it waits").isInstanceOf(OfferTakes.Take.Later.class);
        assertThat(f.run.take(offers.getLast().offer()))
                .as("after the save")
                .isEqualTo(new OfferTakes.Take.Taken(false, true));
    }

    /** The run's two offers, one for each repository of the story. */
    private static List<Offered> ordered(final Fixture f) {
        final List<Offered> offers =
                f.order().tasks().stream().filter(o -> !o.task().issues().isEmpty()).toList();
        assertThat(offers).as("an offer for each repository").hasSize(2);
        return offers;
    }

    @Test
    void anOfferWhoseRefusalAPersonsMoveClearedIsStillJudgedOnWhatItWasOrderedOn() {
        // Harm: after a refused start and a move by hand, the offer starts on a story that
        // changed, as it forgot what it was judged on.
        final Fixture f = twoFree();
        final Planner planner = new Planner(f, f.record, f.run);
        final Offered both = planner.order(f);
        final Map<String, String> judged = planner.offer(both).judged();
        f.run.report(
                "task",
                Report.refused(
                        both.offer(),
                        "box",
                        new org.fuin.porelo.planner.core.work.StartRefusal(
                                "UnknownForge", Map.of(), "Porelo's words.")));
        assertThat(planner.offer(both).startRefusal()).as("the refusal stands").isNotNull();

        moved(
                f,
                List.of(
                        new Moves.Move(false, "AA1", "Review"),
                        new Moves.Move(false, "AA2", "Review")),
                () ->
                        f.store.save(
                                f.store.current.revision(),
                                new org.fuin.porelo.planner.store.Writes(
                                        Map.of("AA1", "Review", "AA2", "Review"), Map.of())));

        assertThat(planner.offer(both).startRefusal()).as("the move cleared it").isNull();
        assertThat(planner.offer(both).judged()).as("what it was judged on").isEqualTo(judged);
    }
}
