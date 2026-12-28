package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.assertj.core.groups.Tuple;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanList;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.junit.jupiter.api.Test;

/** The tokens a plan's tasks used are named only where every task of it is counted. */
class PlanTokensTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aTaskOfThePlanThatRanWithNoRecordMakesTheTokensUnknownNeverZero() {
        // Harm: a plan whose task Porelo keeps no record of, pruned or never keyed, is shown as
        // having used none, or only its other tasks' tokens.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                Map.of("ST1@plan-1", in(run, "plan-1")),
                                Set.of(),
                                List.of()))
                .as("the task ran and no record names it")
                .isNull();
        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                Map.of("ST1@plan-1", in(run, "plan-1")),
                                Set.of(),
                                List.of(record("build-1", offer, 1_200L))))
                .as("its record counted")
                .isEqualTo(1_200L);
    }

    @Test
    void anAssistantsTokensCountWhileThePlanHasNoRunOfItsOwn() {
        // Harm: a plan whose issues a person works spends past its bound on being watched, unseen.
        final TaskRecord watched =
                record("assistant-1", PlanTaskKeys.ASSISTANT.next("plan-1"), 1_200L);

        assertThat(PlanList.tokensUsed(plan("ST1"), Map.of(), Set.of(), List.of(watched)))
                .as("the plan's tokens")
                .isEqualTo(1_200L);
        assertThat(
                        Objects.requireNonNull(
                                        PlanUsage.of(
                                                plan("ST1"), Map.of(), Set.of(), List.of(watched)))
                                .total()
                                .tokens())
                .as("against its bound")
                .isEqualTo(1_200L);
    }

    @Test
    void aTaskThatRanAgainForAReworkIsCountedOnceUnderItsOneRecord() {
        // Harm: the plan stops for good after its first rework, as the tokens count as unknown, or
        // the task's tokens count twice.
        final Run run = started();
        final org.fuin.porelo.planner.core.work.Offer build = run.offers().getFirst();
        final org.fuin.porelo.planner.core.work.Offer rework =
                new org.fuin.porelo.planner.core.work.Offer(
                        "11111111-2222-4333-8444-555555555555",
                        build.arguments().again(RunPlace.own()),
                        build.binding(),
                        build.status(),
                        build.task(),
                        build.containerId(),
                        build.machine(),
                        build.since(),
                        build.ended(),
                        build.fingerprint(),
                        build.following(),
                        build.deferred(),
                        build.refusal(),
                        build.reviewAnyway(),
                        build.reworkComment(),
                        build.rework(),
                        build.startRefusal(),
                        build.claim(),
                        build.judged());
        final Map<String, Run> runs =
                Map.of("ST1@plan-1", with(run, "plan-1", List.of(build, rework)));

        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                runs,
                                Set.of(build.id(), rework.id()),
                                List.of(record("build-1", build.id(), 1_200L))))
                .as("one record for both runs")
                .isEqualTo(1_200L);
        assertThat(PlanList.tokensUsed(plan("ST1"), runs, Set.of(), List.of()))
                .as("without its record still unknown")
                .isNull();
    }

    @Test
    void aStoryOfThePlanWhoseRunAnotherPlanReplacedMakesTheTokensUnknown() {
        // Harm: a plan of two stories, one since run again in another plan, is shown with the
        // tokens of its other story alone.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1", "ST2"),
                                Map.of(
                                        "ST1@plan-2",
                                        in(run, "plan-2"),
                                        "ST2@plan-1",
                                        in(run, "plan-1")),
                                Set.of(),
                                List.of(record("build-1", offer, 1_200L))))
                .as("ST1's run now another plan's")
                .isNull();
    }

    @Test
    void aTaskOfARunALaterOrderReplacedStillCountsAgainstThePlansBound() {
        // Harm: a story ordered anew in its plan spends the plan's bound a second time, as the
        // tasks of the run before are no longer named by any run.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        final PlanUsage usage =
                Objects.requireNonNull(
                        PlanUsage.of(
                                plan("ST1"),
                                Map.of("ST1@plan-1", in(run, "plan-1")),
                                Set.of("replaced"),
                                List.of(
                                        record("build-1", offer, 1_200L),
                                        record("build-0", "replaced", 800L),
                                        record("other", "another-plans", 9_000L))));

        assertThat(usage.total().tokens()).as("both tasks and no other plan's").isEqualTo(2_000L);
    }

    @Test
    void aTaskOfAnEarlierPlanThisOneWentOnInCountsByItsNameOnceItsRunWasReplaced() {
        // Harm: the plan starts nothing more after its story is ordered anew, as no record names
        // the rework's offer; or its sum falls and it spends its bound a second time.
        final Run run = started();
        final String offer = run.offers().getFirst().id();
        final Map<String, Run> runs = Map.of("ST1@plan-1", in(run, "plan-1"));
        final TaskRecord own = record("build-1", offer, 1_200L);
        final TaskRecord stood = record("build-0", "another-plans", 800L);

        assertThat(PlanList.tokensUsed(plan("ST1"), runs, Set.of("build-0"), List.of(own, stood)))
                .as("the standing task's one record beside its own")
                .isEqualTo(2_000L);
        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                runs,
                                Set.of("another-plans", "build-0"),
                                List.of(own, stood)))
                .as("counted once, though the log names its first start too")
                .isEqualTo(2_000L);
        assertThat(PlanList.tokensUsed(plan("ST1"), runs, Set.of("build-0"), List.of(own)))
                .as("unknown without its record, never fewer")
                .isNull();
    }

    @Test
    void aTaskCarriedVoidFromAnotherPlansRunIsNoneOfThisPlans() {
        // Harm: a new plan is charged with what the plan before it spent, or starts nothing at all,
        // as a task that ended before it has no record of its time.
        final Run run = started();
        final String offer = run.offers().getFirst().id();
        final Map<String, Run> runs = Map.of("ST1@plan-1", in(carried(run), "plan-1"));

        assertThat(
                        Objects.requireNonNull(PlanUsage.of(plan("ST1"), runs, Set.of(), List.of()))
                                .total()
                                .tokens())
                .as("no record is missing")
                .isZero();
        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                runs,
                                Set.of(),
                                List.of(record("build-1", offer, 1_200L))))
                .as("its tokens are the other plan's")
                .isZero();
        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                runs,
                                Set.of(offer),
                                List.of(record("build-1", offer, 1_200L))))
                .as("one this plan started itself, as its log names it, counts")
                .isEqualTo(1_200L);
    }

    @Test
    void theTokensOfAModelAreItsTasksAloneAndUnknownWhereATaskNamesNone() {
        // Harm: a model's bound counts the other models' tasks, or misses one whose model its
        // agent chose itself.
        final Run run = started();
        final String offer = run.offers().getFirst().id();
        final Plan plan = plan(Map.of("opus", 1_000L), "ST1");
        final Map<String, Run> runs = Map.of("ST1@plan-1", in(run, "plan-1"));

        final PlanUsage told =
                Objects.requireNonNull(
                        PlanUsage.of(
                                plan,
                                runs,
                                Set.of("second"),
                                List.of(
                                        record("build-1", offer, 900L).withModel("opus"),
                                        record("build-2", "second", 5_000L).withModel("haiku"))));
        final PlanUsage untold =
                Objects.requireNonNull(
                        PlanUsage.of(
                                plan, runs, Set.of(), List.of(record("build-1", offer, 900L))));

        final PlanUsage blank =
                Objects.requireNonNull(
                        PlanUsage.of(
                                plan,
                                runs,
                                Set.of(),
                                List.of(record("build-1", offer, 900L).withModel(""))));
        assertThat(blank.reached())
                .as("a blank name is no model's")
                .extracting(PlanUsage.Used::model, PlanUsage.Used::tokens)
                .containsExactly(Tuple.tuple("opus", null));
        assertThat(told.models()).extracting(PlanUsage.Used::tokens).containsExactly(900L);
        assertThat(told.reached()).as("under its bound").isEmpty();
        assertThat(untold.reached())
                .as("a task of no named model may be the bound's")
                .extracting(PlanUsage.Used::model, PlanUsage.Used::tokens)
                .containsExactly(Tuple.tuple("opus", null));
    }

    @Test
    void noAnswerOfPoreloCountsAsReachedAndAPlanOfNoRunIsNotJudged() {
        // Harm: a plan spends on while Porelo does not answer, or one just released never starts.
        final Run run = started();

        assertThat(
                        Objects.requireNonNull(
                                        PlanUsage.of(
                                                plan("ST1"),
                                                Map.of("ST1@plan-1", in(run, "plan-1")),
                                                Set.of(),
                                                null))
                                .reached())
                .hasSize(1);
        assertThat(PlanUsage.of(plan("ST1"), Map.of(), Set.of(), null)).isNull();
    }

    /** ST1's run of the fixture with one offer whose task started. */
    private static Run started() {
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        final Offered offered = f.order().tasks().getFirst();
        f.run.report(
                "build-1", new Report(offered.offer(), Event.STARTED, "box", "workstation", null));
        final Run run = Objects.requireNonNull(f.run.work("ST1"), "run");
        assertThat(run.offers().getFirst().task()).as("the task started").isNotNull();
        return run;
    }

    /** The run with its offers carried void, as a run that replaces it keeps them. */
    private static Run carried(final Run run) {
        return with(
                run,
                Objects.requireNonNull(run.plan() == null ? "plan-0" : run.plan()),
                run.offers().stream().map(offer -> RunSaves.withStatus(offer, "VOID")).toList());
    }

    /** The run as a run of the plan given. */
    private static Run in(final Run r, final String plan) {
        return with(r, plan, r.offers());
    }

    private static Run with(
            final Run r,
            final String plan,
            final List<org.fuin.porelo.planner.core.work.Offer> offers) {
        return new Run(
                r.id(),
                plan,
                r.story(),
                r.to(),
                r.mode(),
                r.comment(),
                r.coordinator(),
                r.readingRounds(),
                r.issueReadingRounds(),
                r.repositories(),
                r.since(),
                offers,
                r.issues(),
                r.stopped(),
                r.halted(),
                r.pending(),
                r.places(),
                r.placeOffers(),
                r.heldBack());
    }

    /** A running plan {@code plan-1} of one issue of each story given. */
    private static Plan plan(final String... stories) {
        return plan(Map.of(), stories);
    }

    /** The same with a usage bound for each model given. */
    private static Plan plan(final Map<String, Long> perModel, final String... stories) {
        final List<Scope.Entry> entries = new java.util.ArrayList<>();
        for (final String story : stories) {
            entries.add(new Scope.Entry("I-" + story, story));
        }
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                T0,
                new Scope(entries),
                new Bounds(T0.plus(Duration.ofHours(12)), 600_000_000L, perModel, Map.of()),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    private static TaskRecord record(final String task, final String offer, final long tokens) {
        return record(task, offer, new TaskTokens(tokens, 1, 0));
    }

    private static TaskRecord record(
            final String task, final String offer, final TaskTokens tokens) {
        return new TaskRecord(
                        task,
                        task,
                        "project",
                        null,
                        List.of("AA1"),
                        T0,
                        null,
                        null,
                        List.of(),
                        null,
                        null,
                        null,
                        offer)
                .withTokens(tokens);
    }

    @Test
    void theTokensOfAPlansAssistantsCountAlsoThoseOfOneThatWasReplaced() {
        // Harm: the assistant of a plan spends past the plan's bound, and nobody sees it.
        final Run run = started();
        final String offer = run.offers().getFirst().id();
        final Map<String, Run> runs = Map.of("ST1@plan-1", in(run, "plan-1"));

        assertThat(
                        PlanList.tokensUsed(
                                plan("ST1"),
                                runs,
                                Set.of(),
                                List.of(
                                        record("build-1", offer, 1_200L),
                                        record(
                                                "helper-1",
                                                PlanTaskKeys.ASSISTANT.next("plan-1"),
                                                300L),
                                        record(
                                                "helper-2",
                                                PlanTaskKeys.ASSISTANT.next("plan-1"),
                                                50L),
                                        record(
                                                "helper-3",
                                                PlanTaskKeys.ASSISTANT.next("plan-10"),
                                                7_000L))))
                .as("its two assistants and no other plan's")
                .isEqualTo(1_550L);
    }

    @Test
    void theTokensOfAPlansDeputiesReachItsBoundAlsoThoseOfOneThatWasReplaced() {
        // Harm: the deputies of a plan spend past the bound the person set, and nobody sees it.
        final Plan plan = plan(Map.of("opus", 1_000L, "haiku", 1_000L), "ST1");
        final List<TaskRecord> records =
                List.of(
                        record("deputy-1", PlanTaskKeys.DEPUTY.next("plan-1"), 599_999_000L)
                                .withModel("opus"),
                        record("deputy-2", PlanTaskKeys.DEPUTY.next("plan-1"), 1_000L)
                                .withModel("opus"),
                        record("deputy-3", PlanTaskKeys.DEPUTY.next("plan-10"), 7_000L)
                                .withModel("haiku"));

        final PlanUsage used =
                Objects.requireNonNull(PlanUsage.of(plan, Map.of(), Set.of(), records));

        assertThat(used.total().tokens())
                .as("its two deputies and no other plan's")
                .isEqualTo(600_000_000L);
        assertThat(used.models())
                .as("each model's own")
                .extracting(PlanUsage.Used::model, PlanUsage.Used::tokens)
                .containsExactlyInAnyOrder(
                        Tuple.tuple("opus", 600_000_000L), Tuple.tuple("haiku", 0L));
        assertThat(Objects.requireNonNull(used.held()).code())
                .as("why the plan starts nothing more")
                .isEqualTo(PlanHeld.Code.PLAN_USAGE_REACHED);
        assertThat(PlanList.tokensUsed(plan, Map.of(), Set.of(), records))
                .as("the tokens shown for the plan")
                .isEqualTo(600_000_000L);
    }

    @Test
    void aPlanGoesOnAfterARequestWithoutCountsAndStopsAtItsBoundWithTheGapEstimated() {
        // Harm: one request that broke off stops the plan for good, or a plan whose requests are
        // no longer counted spends past its bound.
        final Run run = started();
        final String offer = run.offers().getFirst().id();
        final Map<String, Run> runs = Map.of("ST1@plan-1", in(run, "plan-1"));
        final Plan plan = plan(Map.of("opus", 600_000_000L), "ST1");

        for (final long uncounted : List.of(1L, 199L)) {
            final PlanUsage under = broken(plan, runs, offer, uncounted);
            assertThat(under.total().tokens())
                    .as("%s requests taken as an average one", uncounted)
                    .isEqualTo((100 + uncounted) * 2_000_000L);
            assertThat(under.held()).as("the plan starts its next task").isNull();
            assertThat(under.known()).as("no sum left to ask for again").isTrue();
        }
        final PlanUsage reached = broken(plan, runs, offer, 200);
        assertThat(reached.total().tokens()).as("at the bound").isEqualTo(600_000_000L);
        assertThat(Objects.requireNonNull(reached.held()).code())
                .as("why the plan starts nothing more")
                .isEqualTo(PlanHeld.Code.PLAN_USAGE_REACHED);
    }

    /** A plan of 100 requests of 2,000,000 tokens each, and some without a count. */
    private static PlanUsage broken(
            final Plan plan,
            final Map<String, Run> runs,
            final String offer,
            final long uncounted) {
        return Objects.requireNonNull(
                PlanUsage.of(
                        plan,
                        runs,
                        Set.of(),
                        List.of(
                                record("build-1", offer, new TaskTokens(180_000_000L, 90, 0))
                                        .withModel("opus"),
                                record(
                                                "deputy-1",
                                                PlanTaskKeys.DEPUTY.next("plan-1"),
                                                new TaskTokens(
                                                        20_000_000L, 10 + uncounted, uncounted))
                                        .withModel("opus"))));
    }

    @Test
    void aPlanWithoutAnyCountedRequestCountsAsAtItsBound() {
        // Harm: a plan none of whose requests Porelo counts goes on without end.
        final Run run = started();
        final String offer = run.offers().getFirst().id();

        final PlanUsage usage =
                Objects.requireNonNull(
                        PlanUsage.of(
                                plan("ST1"),
                                Map.of("ST1@plan-1", in(run, "plan-1")),
                                Set.of(),
                                List.of(record("build-1", offer, new TaskTokens(0, 3, 3)))));

        assertThat(usage.total().tokens()).as("nothing to estimate by").isNull();
        assertThat(usage.held()).as("the plan is held").isNotNull();
    }
}
