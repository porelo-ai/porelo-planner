package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;

/** A project's work runs under a plan whose every change is one event with its maker. */
class PlanTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** A clock the test moves. */
    static final class Moving extends Clock {
        volatile Instant now = T0;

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

    /** A run of the fixture's board that writes its plan. */
    static final class Planned {
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        final Moving clock = new Moving();
        final FakePlanCodec codec = new FakePlanCodec();
        final AtomicReference<Maker> maker = new AtomicReference<>(Maker.PERSON);
        final AtomicReference<PlanRules> rules = new AtomicReference<>(PlanRules.DEFAULT);
        final PlannedRecord record = new PlannedRecord(f.record, codec, clock);
        final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        final WorkRun run;
        private int drawn;

        Planned() {
            this(Map::of);
        }

        /** A run whose plan reads the velocity samples given. */
        Planned(
                final Supplier<
                                java.util.@org.jspecify.annotations.Nullable Map<
                                        String, Map<String, List<Double>>>>
                        samples) {
            run =
                    new WorkRun(
                            f.store,
                            f.store.rules,
                            record,
                            clock,
                            told::add,
                            f.queue,
                            new PlanSetup(
                                    codec,
                                    new org.fuin.porelo.planner.core.plan.PlanSchedule(
                                            f.store::board, samples),
                                    work -> maker.get(),
                                    rules::get,
                                    new Supplier<>() {

                                        @Override
                                        public String get() {
                                            return "plan-" + (drawn + 1);
                                        }
                                    },
                                    told::add,
                                    "host-1"));
        }

        Plans plans() {
            return Objects.requireNonNull(run.plans("plan-" + drawn), "plans");
        }

        Plan plan() {
            return Objects.requireNonNull(plans().plan(), "plan");
        }

        /**
         * Orders the story's work as a draft's release does: its run enters a new plan of its own,
         * unless the run it replaces belongs to a plan that runs on.
         */
        List<Offered> order(final String story) {
            final String next = "plan-" + (drawn + 1);
            // The release writes the plan's mark on its issues before the plan runs.
            f.store.mark(story, "host-1/" + next);
            final List<Offered> tasks = order(story, Start.into(next));
            final @org.jspecify.annotations.Nullable String into =
                    Objects.requireNonNull(run.work(story), "run").plan();
            if (next.equals(into)) {
                drawn++;
            } else if (into != null) {
                // The run stays in the plan that runs on, whose mark its issues keep.
                f.store.mark(story, "host-1/" + into);
            }
            return tasks;
        }

        List<Offered> order(final String story, final Start start) {
            return run.order(
                            story,
                            "Building",
                            new org.fuin.porelo.planner.core.WorkOrder.Decision(
                                    "AGENT", Basis.of(f.store.board()), null, "", 1, null),
                            start)
                    .tasks();
        }

        void report(final Offered offer, final Event event) {
            report(offer.offer(), event);
        }

        void report(final String offer, final Event event) {
            report("task", offer, event);
        }

        void report(final String task, final String offer, final Event event) {
            run.report(
                    task,
                    new Report(
                            offer,
                            event,
                            "box",
                            "workstation",
                            event == Event.ENDED
                                    ? WorkRunSupport.ended("Built\nFindings: none")
                                    : null));
        }

        List<PlanEvent> events() {
            return record.plan(plan().id()).read(1, Integer.MAX_VALUE).lines().stream()
                    .map(line -> codec.event(line.line()))
                    .toList();
        }

        List<PlanEvent> events(final EventKind kind) {
            return events().stream().filter(event -> event.kind() == kind).toList();
        }
    }

    @Test
    void startingOneStoryWithNoPlanRunningMakesARunningPlanThatPlacesItsGroupsWithReasons() {
        // Harm: work starts outside any plan, or a placement says nothing of why it stands there.
        final Planned p = new Planned();

        final List<Offered> offered = p.order("ST1");

        final Plan plan = p.plan();
        assertThat(plan.state()).as("the plan's state").isEqualTo(PlanState.RUNNING);
        assertThat(plan.scope().stories()).as("the plan's scope").containsExactly("ST1");
        assertThat(offered).as("the offers").isNotEmpty();
        assertThat(plan.placements())
                .as("one placement per issue, its task starting now, ending last")
                .containsExactly(
                        new Placement(
                                "ST1:AA1",
                                "alpha",
                                null,
                                "alpha",
                                Placement.GROUP,
                                1,
                                PlanReasons.LANE_FREE,
                                true,
                                T0,
                                T0,
                                null,
                                null,
                                java.util.List.of(),
                                true,
                                true));
    }

    @Test
    void aStorysForecastCarriesItsEightiethPercentileEndOnceTheRecordsMeasuredItsSize() {
        // Harm: the plan never shows how late a story may end, though its size was measured.
        final VelocitySamples samples =
                new VelocitySamples(
                        PlanTest::measured,
                        PlanTest::measuredBoard,
                        Clock.fixed(T0, ZoneOffset.UTC),
                        Runnable::run,
                        Duration.ofMinutes(5),
                        why -> {});
        final Planned p = new Planned(samples);
        p.f.store.current = measuredBoard();

        p.order("ST1");

        assertThat(p.plan().forecasts().get("ST1"))
                .as("the story's forecast")
                .isNotNull()
                .extracting(
                        org.fuin.porelo.planner.core.plan.Forecast::endByEstimates,
                        org.fuin.porelo.planner.core.plan.Forecast::endWithEveryIssueAtP80)
                .as(
                        "its end by the estimate of 60, and at 60 times the p80 of 40 over the median 30")
                .containsExactly(T0.plus(Duration.ofMinutes(60)), T0.plus(Duration.ofMinutes(80)));
    }

    /** The fixture's board with AA1 of size M estimated at an hour, beside five finished of M. */
    static org.fuin.porelo.planner.store.Board measuredBoard() {
        final org.fuin.porelo.planner.store.Board source =
                NextStepTest.board("Backlog", "Finished");
        final org.fuin.porelo.planner.store.Issue first = source.issues().getFirst();
        final List<org.fuin.porelo.planner.store.Issue> issues = new java.util.ArrayList<>();
        issues.add(
                new org.fuin.porelo.planner.store.Issue(
                        first.id(),
                        first.repository(),
                        first.title(),
                        first.state(),
                        "M",
                        first.blockedBy(),
                        first.parent(),
                        first.link(),
                        first.text(),
                        first.worker(),
                        first.risk(),
                        60.0,
                        null));
        for (int i = 0; i < 5; i++) {
            issues.add(
                    new org.fuin.porelo.planner.store.Issue(
                            "EX" + i,
                            "alpha",
                            "EX" + i,
                            "Finished",
                            "M",
                            List.of(),
                            null,
                            null,
                            ""));
        }
        return new org.fuin.porelo.planner.store.Board(
                source.revision(),
                source.workflow(),
                source.stories(),
                issues,
                source.repositories());
    }

    /** One ended task per finished issue of M, of 10, 20, 30, 40 and 50 minutes. */
    static List<TaskRecord> measured() {
        final List<TaskRecord> records = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            records.add(
                    new TaskRecord(
                            "t" + i,
                            "t" + i,
                            "example",
                            "alpha",
                            List.of("EX" + i),
                            T0.minus(Duration.ofDays(1)),
                            T0.minus(Duration.ofDays(1)).plus(Duration.ofMinutes(10L * (i + 1))),
                            TaskRecord.End.DONE,
                            List.of()));
        }
        return records;
    }

    @Test
    void theMakerOfPlanStartedIsThePersonAndATasksWriteIsThatTaskByItsRole() {
        // Harm: a plan's history names the wrong author, so a task's change reads as the person's.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();

        p.maker.set(Maker.task("author", offer.offer()));
        p.report(offer, Event.STARTED);

        assertThat(p.events(EventKind.PLAN_STARTED))
                .as("the plan's start")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON);
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.STARTED_WORK);
                        });
        assertThat(p.events(EventKind.TASK_STARTED))
                .as("the task's start")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker())
                                    .as("its maker")
                                    .isEqualTo(Maker.task("author", offer.offer()));
                            assertThat(event.subject()).as("its subject").isEqualTo(offer.offer());
                        });
    }

    @Test
    void aStartOnAStoryMakesNoPlanAndJoinsNoneWithTheHomeserver() {
        // Harm: a Start on a story makes a plan or joins the one running, so its tasks wait on
        // a plan's lanes and limits the person never released.
        final Planned p = new Planned();
        p.order("ST1");
        final String running = p.plan().id();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);

        final List<Offered> offered = p.order("ST2", Start.NONE);

        assertThat(offered).as("the Start's tasks").isNotEmpty();
        assertThat(Objects.requireNonNull(p.run.work("ST2")).plan())
                .as("the Start's run belongs to no plan")
                .isNull();
        assertThat(p.record.planIds()).as("no plan made").containsExactly(running);
        assertThat(Objects.requireNonNull(p.plan().scope()).stories())
                .as("the running plan joined by none")
                .containsExactly("ST1");
    }

    @Test
    void twoStoriesReleasedMakeTwoPlansWithTheirOwnIdsJournalsAndScopesAndNoStoryJoins() {
        // Harm: a release while a plan runs adds its story to that plan, so two pieces of work
        // share one plan's bounds, events and end.
        final Planned p = new Planned();
        p.order("ST1");
        final Plans first = p.plans();
        final Plan before = p.plan();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.clock.now = T0.plus(Duration.ofHours(1));

        p.order("ST2");

        final Plans other = p.plans();
        final Plan second = p.plan();
        assertThat(second.id()).as("the second plan's id").isNotEqualTo(before.id());
        assertThat(Objects.requireNonNull(p.run.work("ST1")).plan())
                .as("the first run's plan")
                .isEqualTo(before.id());
        assertThat(Objects.requireNonNull(p.run.work("ST2")).plan())
                .as("the second run's plan")
                .isEqualTo(second.id());
        assertThat(p.record.planIds())
                .as("a journal of each plan")
                .containsExactlyInAnyOrder(before.id(), second.id());
        assertThat(Objects.requireNonNull(first.plan()).scope().stories())
                .as("the first plan's scope")
                .containsExactly("ST1");
        assertThat(second.scope().stories()).as("the second plan's scope").containsExactly("ST2");
        assertThat(Objects.requireNonNull(first.plan()).state())
                .as("the first plan runs on")
                .isEqualTo(PlanState.RUNNING);
        assertThat(first.kept())
                .as("the first journal's events")
                .extracting(PlanEvent::kind)
                .contains(EventKind.PLAN_STARTED)
                .doesNotContain(EventKind.SCOPE_CHANGED);
        assertThat(other.kept())
                .as("the second journal's events")
                .extracting(PlanEvent::kind)
                .contains(EventKind.PLAN_STARTED)
                .doesNotContain(EventKind.SCOPE_CHANGED);
        assertThat(first.kept())
                .as("the first journal names no event of the second story")
                .noneMatch(event -> "ST2".equals(event.change().get("story")));
    }

    @Test
    void aDamagedPlanMissesItsOwnEventsAloneAndIsPassedOverWhereAnotherPlanCanBeRead() {
        // Harm: one plan whose files are damaged takes every other plan of the project with it:
        // their events of a write are lost, and the project's plan cannot be read at all.
        final Planned p = new Planned();
        p.order("ST1");
        final String damaged = p.plan().id();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.clock.now = T0.plus(Duration.ofHours(1));
        final Offered second = p.order("ST2").getFirst();
        final String sound = p.plan().id();
        p.record.damage(damaged);

        p.report(second, Event.STARTED);

        assertThat(p.events(EventKind.TASK_STARTED))
                .as("the sound plan's event of the write")
                .extracting(PlanEvent::subject)
                .containsExactly(second.offer());
        assertThat(p.events(EventKind.PLAN_STARTED)).as("the sound plan started once").hasSize(1);
        assertThat(Objects.requireNonNull(p.run.plans(), "the project's plan").id())
                .as("the plan the project's reads answer")
                .isEqualTo(sound);
        assertThat(p.told)
                .as("the damaged plan is told")
                .anySatisfy(line -> assertThat(line).contains(damaged));
    }

    @Test
    void aSecondStoryKeepsItsOwnBaselineFrozenWhileTheFirstPlansRunChanges() {
        // Harm: a second story changes the first plan, or another run moves its frozen baseline.
        final Planned p = new Planned();
        final Offered first = p.order("ST1").getFirst();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        final String id = p.plan().id();
        p.clock.now = T0.plus(Duration.ofHours(1));

        p.order("ST2");

        final Plan plan = p.plan();
        assertThat(plan.id()).as("the second plan's id").isNotEqualTo(id);
        assertThat(plan.scope().stories()).as("the scope").containsExactly("ST2");
        assertThat(p.events(EventKind.PLAN_STARTED)).as("plans started").hasSize(1);
        assertThat(p.events(EventKind.SCOPE_CHANGED)).as("no automatic join").isEmpty();
        final var baseline = plan.baselines().get("ST2");
        assertThat(baseline).as("the second plan's baseline").isNotNull();
        assertThat(Objects.requireNonNull(baseline).at())
                .as("frozen when it started")
                .isEqualTo(T0.plus(Duration.ofHours(1)));

        p.clock.now = T0.plus(Duration.ofHours(2));
        p.report(first, Event.STARTED);

        assertThat(p.plan().baselines().get("ST2"))
                .as("the baseline after later events")
                .isEqualTo(baseline);
    }

    @Test
    void eachStartEndStopAndAttentionIsOneEventWithItsMakerAndReason() {
        // Harm: a run's change leaves no trace in the plan, or leaves two.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        p.report(offer, Event.STARTED);
        p.run.stop("ST1");

        assertThat(p.events(EventKind.TASK_STARTED)).as("starts, a repeat included").hasSize(1);
        assertThat(p.events(EventKind.ATTENTION_RAISED))
                .as("the stop asks the person")
                .isNotEmpty()
                .allSatisfy(
                        event -> {
                            assertThat(event.reason().code()).as("its code").isEqualTo("STOPPED");
                            assertThat(event.reason().text()).as("its text").isNotBlank();
                        });
        p.report(offer, Event.STOPPED);
        assertThat(p.events(EventKind.TASK_STOPPED))
                .as("the task's stop")
                .singleElement()
                .satisfies(
                        event -> assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON));
    }

    @Test
    void aTasksLandingStopAndUnfinishedEndNameTheOffersIssuesAndChangeNothingElseOfThePlan() {
        // Harm: the person reads that work landed or stopped, not which issues it was; or the
        // plan counts those issues as ordered a second time.
        final Planned landed = new Planned();
        final Offered built = landed.order("ST1").getFirst();
        landed.report(built, Event.STARTED);
        landed.report(built, Event.ENDED);
        final Planned stopped = new Planned();
        final Offered left = stopped.order("ST1").getFirst();
        stopped.report(left, Event.STARTED);
        stopped.report(left, Event.STOPPED);
        final Planned failed = new Planned();
        final Offered broken = failed.order("ST1").getFirst();
        failed.report(broken, Event.STARTED);
        failed.run.report(
                "task",
                new Report(
                        broken.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new org.fuin.porelo.planner.core.work.Ended(
                                "2026-01-01T00:00:00Z", false, "It broke", "", 0, List.of())));

        assertThat(landed.events(EventKind.TASK_ENDED).getFirst().change())
                .as("an end the report does not show")
                .doesNotContainKey("issues");
        for (final PlanEvent event :
                List.of(
                        landed.events(EventKind.WORK_LANDED).getFirst(),
                        stopped.events(EventKind.TASK_STOPPED).getFirst(),
                        failed.events(EventKind.TASK_ENDED).getFirst())) {
            assertThat(event.change()).as("%s", event.kind()).containsEntry("issues", "AA1");
            final Map<String, String> without = new java.util.HashMap<>(event.change());
            without.remove("issues");
            final Plan before = landed.plan();
            assertThat(PlanFold.apply(before, event))
                    .as("the plan after %s", event.kind())
                    .isEqualTo(
                            PlanFold.apply(
                                    before,
                                    new PlanEvent(
                                            event.revision(),
                                            event.at(),
                                            event.kind(),
                                            event.maker(),
                                            event.reason(),
                                            event.rule(),
                                            event.subject(),
                                            without)));
        }
    }

    @Test
    void aStopWhoseIssuesMakeItsEventTooLongIsToldWithoutThem() {
        // Harm: the names of very many issues push the event over its size, so the write of the
        // task's stop is refused and the stop is lost.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        p.codec.tooLong =
                event ->
                        event.kind() == EventKind.TASK_STOPPED
                                && event.change().containsKey("issues");
        p.report(offer, Event.STOPPED);

        assertThat(p.events(EventKind.TASK_STOPPED))
                .as("the stop")
                .singleElement()
                .satisfies(
                        event ->
                                assertThat(event.change())
                                        .doesNotContainKey("issues")
                                        .containsEntry("story", "ST1"));
    }

    @Test
    void workOrderedNamesTheWorkRuleItWasOrderedUnder() {
        // Harm: the person reads that work was ordered and cannot tell by which of the project's
        // rules.
        final Planned p = new Planned();
        p.order("ST1");
        assertThat(p.events(EventKind.PLAN_STARTED).getFirst().rule())
                .as("the plan a Start makes")
                .isEqualTo("Building");
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        final String plan = p.plan().id();
        p.f.store.mark("ST2", "host-1/" + plan);

        p.order("ST2", Start.into(plan));

        assertThat(p.events(EventKind.RUN_ORDERED))
                .as("the order")
                .singleElement()
                .satisfies(event -> assertThat(event.rule()).isEqualTo("Building"));
    }

    @Test
    void anEndedTaskIsOneEventWhoseRevisionsFollowWithoutAGap() {
        // Harm: two writers take one revision, or an end is lost between the record and the log.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        p.report(offer, Event.ENDED);

        assertThat(p.events(EventKind.TASK_ENDED)).as("the end").hasSize(1);
        assertThat(p.events().stream().map(PlanEvent::revision).toList())
                .as("the revisions")
                .containsExactlyElementsOf(
                        java.util.stream.LongStream.rangeClosed(1, p.events().size())
                                .boxed()
                                .toList());
    }

    @Test
    void withoutWorkRulesAPlanEndsAfterTwelveHoursAndShowsItsTokenBound() {
        // Harm: a plan without an end runs on, or its usage bound is unknown to the person.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();

        assertThat(p.plan().bounds().end()).as("the end").isEqualTo(T0.plus(Duration.ofHours(12)));
        assertThat(p.plan().bounds().tokens()).as("the token bound").isEqualTo(600_000_000L);

        p.clock.now = T0.plus(Duration.ofHours(12));
        assertThat(p.plan().state()).as("the state read after its end").isEqualTo(PlanState.ENDED);
        assertThat(p.plan().ended()).as("why it ended").isEqualTo(PlanReasons.ENDED_TIME);

        p.report(offer, Event.STARTED);
        assertThat(p.events(EventKind.PLAN_ENDED))
                .as("the end written by the next write")
                .singleElement()
                .satisfies(
                        event ->
                                assertThat(event.maker()).as("its maker").isEqualTo(Maker.PLANNER));
        assertThat(p.run.active("ST1")).as("the task runs on").isNotEmpty();
        // Harm: a task of an ended plan runs on with no trace of its start or end in the plan.
        assertThat(p.events(EventKind.TASK_STARTED))
                .as("the start of the ended plan's task, kept in it")
                .hasSize(1);
        p.report(offer, Event.ENDED);
        assertThat(p.events(EventKind.TASK_ENDED))
                .as("the end of the ended plan's task, kept in it")
                .hasSize(1);
    }

    @Test
    void aSaveTheStoreRefusedBeforeWritingMovesNothingInThePlan() {
        // Harm: the plan's log says a task's items moved on the board when nothing was written.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        final int moved = p.events(EventKind.ISSUE_MOVED).size();
        assertThat(moved).as("the start's save moved its items").isPositive();

        p.f.store.failure = new StoreException.NotSavable("AA1", "failed");
        assertThatThrownBy(() -> p.report(offer, Event.ENDED))
                .as("the end's save is refused before writing")
                .isInstanceOf(StoreException.NotSavable.class);
        p.f.store.failure = null;

        assertThat(p.events(EventKind.ISSUE_MOVED))
                .as("no move for the refused save")
                .hasSize(moved);
    }

    @Test
    void aTaskOfARoleNamedAsTheWorkRulesAllowMakesItsEvents() {
        // Harm: every write of a task whose role is named with a capital or a space loses its
        // plan's events.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.maker.set(Maker.task("Code Review", offer.offer()));

        p.report(offer, Event.STARTED);

        assertThat(p.events(EventKind.TASK_STARTED))
                .as("the start, made by the task of that role")
                .singleElement()
                .satisfies(
                        event ->
                                assertThat(event.maker().role())
                                        .as("its role")
                                        .isEqualTo("Code Review"));
    }

    @Test
    void theWorkRulesBoundsReplaceTheDefaults() {
        // Harm: the person's own bounds are ignored.
        final Planned p = new Planned();
        p.rules.set(new PlanRules(2, 1000));

        p.order("ST1");

        assertThat(p.plan().bounds().end()).as("the end").isEqualTo(T0.plus(Duration.ofHours(2)));
        assertThat(p.plan().bounds().tokens()).as("the token bound").isEqualTo(1000);
    }

    @Test
    void thePersonEndsThePlanTheySawAndTheNextStartMakesANewPlan() {
        // Harm: a plan is ended on a stale view, or an ended plan takes new work.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        final Plan seen = p.plan();

        assertThatThrownBy(() -> p.plans().end(seen.revision() - 1, "project"))
                .as("a stale revision")
                .isInstanceOf(WorkRefusal.class)
                .extracting(refused -> ((WorkRefusal) refused).name())
                .isEqualTo("PlanChanged");
        final Plan ended = p.plans().end(seen.revision(), "project");

        assertThat(ended.state()).as("the state").isEqualTo(PlanState.ENDED);
        assertThat(ended.ended()).as("why").isEqualTo(PlanReasons.ENDED_BY_PERSON);
        assertThat(p.plan()).as("the plan read").isEqualTo(ended);
        assertThat(p.events(EventKind.PLAN_ENDED).getFirst().maker())
                .as("the end's maker")
                .isEqualTo(Maker.PERSON);
        assertThat(p.run.active("ST1")).as("its running task").isNotEmpty();
        assertThatThrownBy(() -> p.plans().end(ended.revision(), "project"))
                .as("an end of no running plan")
                .isInstanceOf(WorkRefusal.class)
                .extracting(refused -> ((WorkRefusal) refused).name())
                .isEqualTo("NoPlan");

        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2");
        assertThat(p.plan().id()).as("the next plan").isNotEqualTo(seen.id());
        assertThat(p.plan().state()).as("its state").isEqualTo(PlanState.RUNNING);
    }

    @Test
    void anEndTheRecordCarriesAndThePlansLogHasNotTakenIsWhenThePlanEnded() {
        // Harm: the plan list names the plan's bound end as when it ended, hours away from its
        // real end, while the end is not yet in the plan's log.
        final Planned p = new Planned();
        p.order("ST1");
        final String id = p.plan().id();
        final Instant end = T0.plus(Duration.ofMinutes(30));
        p.record.logsFail = true;
        p.record.carry(
                Map.of(
                        id,
                        List.of(
                                new org.fuin.porelo.planner.store.PlanStore.Line(
                                        0,
                                        p.codec.line(
                                                new PlanEvent(
                                                        0,
                                                        end,
                                                        EventKind.PLAN_ENDED,
                                                        Maker.PLANNER,
                                                        PlanReasons.ENDED_REVIEWED,
                                                        null,
                                                        id,
                                                        Map.of()))))));

        final Plans.Listed listed = Objects.requireNonNull(p.plans().listed(), "listed");

        assertThat(listed.plan().state()).as("ended").isEqualTo(PlanState.ENDED);
        assertThat(listed.ended()).as("when, from the carried end").isEqualTo(end);
    }

    @Test
    void aPlanEndsOnceItsOwnRunBroughtEveryIssueToReview() {
        // Harm: a plan whose work is done runs on until its end time, holding its keys.
        final Planned p = new Planned();
        p.order("ST1");
        // Each offer is started and ended, the readers its builder's end offers too.
        for (int round = 0; round < 5; round++) {
            for (final var offer : Objects.requireNonNull(p.run.work("ST1")).offers()) {
                if (offer.status().equals("OFFERED")) {
                    p.report("task-" + round, offer.id(), Event.STARTED);
                    p.report("task-" + round, offer.id(), Event.ENDED);
                }
            }
        }

        assertThat(p.plan().state())
                .as("the state, of %s", p.run.work("ST1"))
                .isEqualTo(PlanState.ENDED);
        assertThat(p.plan().ended()).as("why").isEqualTo(PlanReasons.ENDED_REVIEWED);
    }

    @Test
    void aRunWithoutAPlanSetupWritesNoEventAndWorksAsBefore() {
        // Harm: a person who never looks at a plan sees the board change.
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

        f.order();

        assertThat(f.run.plans()).as("the plans").isNull();
        assertThat(f.record.latest().planEvents()).as("the events carried").isEmpty();
    }

    @Test
    void theEventsNameNoContainerMachineOrTaskLabel() {
        // Harm: the plan's files carry what is bound to an account.
        final Planned p = new Planned();
        final Offered offer = p.order("ST1").getFirst();
        p.report(offer, Event.STARTED);
        p.report(offer, Event.ENDED);

        assertThat(p.events())
                .as("the events")
                .isNotEmpty()
                .allSatisfy(
                        event ->
                                assertThat(event.toString())
                                        .as("event %s", event.kind())
                                        .doesNotContain("box", "workstation", "task,", "=task"));
    }

    @Test
    void thePersonSetsTheInputsTheySawAsOneEventAndTheGroupsArePlacedAnewWithoutTheBoard() {
        // Harm: the person's order is lost or ignored, or setting it writes the board.
        final Planned p = new Planned();
        p.order("ST1");
        final Plans first = p.plans();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2");
        final Plan firstSeen = Objects.requireNonNull(first.plan(), "the first plan");
        final Plan seen = p.plan();
        final int saves = p.f.store.saves;

        final Plan set =
                p.plans()
                        .setInputs(
                                seen.revision(),
                                new org.fuin.porelo.planner.core.plan.InputsChange(
                                        List.of("AA3"),
                                        java.util.Map.of("alpha", 1),
                                        1,
                                        null,
                                        null,
                                        null,
                                        null),
                                "project");

        assertThat(p.events(EventKind.INPUT_CHANGED))
                .as("one event of the inputs, the person's")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON);
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.INPUTS_SET);
                        });
        assertThat(set.inputs().order()).as("the order kept").containsExactly("AA3");
        assertThat(set.inputs().wip()).as("the WIP limit kept").isEqualTo(1);
        assertThat(set.placements().getFirst())
                .as("the issue now first starts now")
                .extracting(Placement::group, Placement::startsNow)
                .containsExactly("ST2:AA3", true);
        assertThat(set.placements())
                .as("the other plan's story is absent")
                .filteredOn(placement -> placement.group().startsWith("ST1:"))
                .extracting(Placement::group, Placement::startsNow)
                .isEmpty();
        assertThat(p.plan()).as("the plan read").isEqualTo(set);
        assertThat(first.plan()).as("the other plan, untouched").isEqualTo(firstSeen);
        assertThat(p.f.store.saves).as("no save of the board").isEqualTo(saves);
    }

    @Test
    void settingAnInputKeepsTheAgentWhoseLaneWorksEachRepository() {
        // Harm: a changed WIP limit dissolves the agents' lanes, and one agent works two tasks.
        final Planned p = new Planned();
        p.rules.set(new PlanRules(12, 1_000, Map.of("alpha", "Builder")));
        p.order("ST1");

        final Plan set =
                p.plans()
                        .setInputs(
                                p.plan().revision(),
                                new org.fuin.porelo.planner.core.plan.InputsChange(
                                        null, null, 2, null, null, null, null),
                                "project");

        assertThat(set.bounds().owners())
                .as("the owners after the change")
                .containsExactly(Map.entry("alpha", "Builder"));
        assertThat(set.placements())
                .as("the lane of the issue")
                .extracting(Placement::lane)
                .containsExactly("Builder");
    }

    @Test
    void inputsOnAStaleRevisionOrNamingAnIssueWronglyOrTooManySubAgentsAreRefused() {
        // Harm: the person's change lands on a plan they never saw, or on issues it does not hold.
        final Planned p = new Planned();
        p.order("ST1");
        final long seen = p.plan().revision();

        assertThat(refused(p, seen - 1, List.of("AA1"), java.util.Map.of()))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        assertThat(refused(p, seen, List.of("AA9"), java.util.Map.of()))
                .as("an issue the plan does not hold")
                .isEqualTo("InvalidInput");
        assertThat(refused(p, seen, List.of("ST1"), java.util.Map.of()))
                .as("a story where the order names issues")
                .isEqualTo("InvalidInput");
        assertThat(refused(p, seen, List.of("AA1", "AA1"), java.util.Map.of()))
                .as("an issue named twice")
                .isEqualTo("InvalidInput");
        assertThat(refused(p, seen, null, java.util.Map.of("alpha", 5)))
                .as("more sub-agents than the most")
                .isEqualTo("InvalidInput");
        assertThat(refused(p, seen, null, java.util.Map.of("Nobody", 1)))
                .as("a lane the plan does not know")
                .isEqualTo("InvalidInput");
        assertThat(p.events(EventKind.INPUT_CHANGED)).as("nothing set").isEmpty();
    }

    @Test
    void aPreviewAnswersWhatSettingTheInputsWouldAndWritesNothing() {
        // Harm: a caller weighing inputs changes the plan, its events or the board, or is shown
        // placements that setting the same inputs would not give.
        final Planned p = new Planned();
        p.order("ST1");
        final Plans first = p.plans();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2");
        final Plan firstSeen = Objects.requireNonNull(first.plan(), "the first plan");
        final Plan seen = p.plan();
        final List<PlanEvent> events = p.events();
        final int saves = p.f.store.saves;
        final org.fuin.porelo.planner.core.plan.InputsChange change =
                new org.fuin.porelo.planner.core.plan.InputsChange(
                        List.of("AA3"), null, 1, null, null, null, null);

        p.record.latestReads.set(0);

        final org.fuin.porelo.planner.core.plan.PlanPreview preview =
                p.plans().preview(seen.revision(), change, null, "project");

        // Harm: the plan checked against `seen` and the work it is placed over come from two
        // reads, between which a write may land.
        assertThat(p.record.latestReads.get()).as("reads of the work record").isEqualTo(1);

        assertThat(p.plan()).as("the plan read after").isEqualTo(seen);
        assertThat(p.events()).as("the plan's events after").isEqualTo(events);
        assertThat(p.f.store.saves).as("no save of the board").isEqualTo(saves);
        assertThat(preview.plan().revision())
                .as("the revision the preview was computed at")
                .isEqualTo(seen.revision());
        assertThat(preview.moved())
                .as("what the order moved, of this plan's work alone")
                .extracting(org.fuin.porelo.planner.core.plan.PlanPreview.Moved::group)
                .noneMatch(group -> group.startsWith("ST1:"));
        assertThat(first.plan()).as("the other plan, untouched").isEqualTo(firstSeen);

        final Plan set = p.plans().setInputs(seen.revision(), change, "project");

        assertThat(preview.plan().placements())
                .as("the placements setting the inputs gives")
                .isEqualTo(set.placements());
        assertThat(preview.plan().inputs()).as("the inputs").isEqualTo(set.inputs());
    }

    @Test
    void aPreviewWithAFurtherStoryPlacesItsIssuesWithoutItJoiningThePlan() {
        // Harm: a story weighed for the plan joins it, or the preview leaves it out.
        final Planned p = new Planned();
        p.order("ST1");
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        final Plan seen = p.plan();

        final org.fuin.porelo.planner.core.plan.PlanPreview preview =
                p.plans()
                        .preview(
                                seen.revision(),
                                new org.fuin.porelo.planner.core.plan.InputsChange(
                                        List.of("AA3", "AA1"), null, 1, null, null, null, null),
                                "ST2",
                                "project");

        assertThat(preview.plan().scope().stories())
                .as("the preview's scope")
                .containsExactly("ST1", "ST2");
        assertThat(preview.plan().placements())
                .as("the further story's issues placed")
                .extracting(Placement::group)
                .contains("ST2:AA3");
        assertThat(seen.placements())
                .as("the running plan, without them")
                .extracting(Placement::group)
                .doesNotContain("ST2:AA3");
        assertThat(p.plan()).as("the plan read after").isEqualTo(seen);
        assertThat(p.events(EventKind.SCOPE_CHANGED)).as("no story joined").isEmpty();
    }

    @Test
    void aPreviewOnAStaleRevisionOrOfAStoryTheBoardDoesNotHoldIsRefused() {
        // Harm: a caller weighs inputs against a plan it never saw, or against a story that is not.
        final Planned p = new Planned();
        p.order("ST1");
        final long seen = p.plan().revision();
        final org.fuin.porelo.planner.core.plan.InputsChange none =
                new org.fuin.porelo.planner.core.plan.InputsChange(
                        null, null, null, null, null, null, null);

        assertThat(previewRefused(p, seen - 1, none, null))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        assertThat(previewRefused(p, seen, none, "ST9"))
                .as("a story the board does not hold")
                .isEqualTo("InvalidInput");
        assertThat(
                        previewRefused(
                                p,
                                seen,
                                new org.fuin.porelo.planner.core.plan.InputsChange(
                                        List.of("AA1", "AA3"), null, null, null, null, null, null),
                                null))
                .as("an order naming an issue neither the plan nor the preview holds")
                .isEqualTo("InvalidInput");
    }

    private static String previewRefused(
            final Planned p,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change,
            final @org.jspecify.annotations.Nullable String story) {
        try {
            p.plans().preview(seen, change, story, "project");
        } catch (final WorkRefusal refusal) {
            return refusal.name();
        }
        return "previewed";
    }

    @Test
    void beforeAnyAnalysisALaneTakesThreeSubAgents() {
        // Harm: the person cannot give a lane the sub-agents its work needs.
        final Planned p = new Planned();
        p.order("ST1");

        assertThat(refused(p, p.plan().revision(), null, java.util.Map.of("alpha", 3)))
                .as("three sub-agents on a lane the plan places on")
                .isEqualTo("set");
        assertThat(p.plan().inputs().subAgents()).as("kept").containsEntry("alpha", 3);
    }

    @Test
    void thePersonRenamesThePlanTheySawAsOneEventWithoutPlacingAnewOrTheBoard() {
        // Harm: the person's name is lost on the next read, or renaming moves groups or writes the
        // board.
        final Planned p = new Planned();
        p.order("ST1");
        final Plan seen = p.plan();
        final int saves = p.f.store.saves;
        final int placed = p.events(EventKind.PLACED).size();
        assertThat(seen.name()).as("a plan never named").isNull();

        final Plan renamed = p.plans().rename(seen.revision(), "  The host round ", "project");

        assertThat(p.events(EventKind.PLAN_RENAMED))
                .as("one event of the rename, the person's")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON);
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.RENAMED);
                            assertThat(event.change())
                                    .as("its change")
                                    .containsExactly(java.util.Map.entry("name", "The host round"));
                        });
        assertThat(renamed.name()).as("the name, its ends' blanks off").isEqualTo("The host round");
        assertThat(renamed.revision()).as("one revision on").isEqualTo(seen.revision() + 1);
        assertThat(renamed.placements()).as("nothing placed anew").isEqualTo(seen.placements());
        assertThat(p.events(EventKind.PLACED)).as("no placement written").hasSize(placed);
        assertThat(p.plan()).as("the plan read").isEqualTo(renamed);
        assertThat(p.f.store.saves).as("no save of the board").isEqualTo(saves);
    }

    @Test
    void aRenameOnAStaleRevisionOrWithANameOutsideItsRulesIsRefused() {
        // Harm: a name lands on a plan the person never saw, or one the window cannot show on a
        // line.
        final Planned p = new Planned();
        p.order("ST1");
        final long seen = p.plan().revision();

        assertThat(renameRefused(p, seen - 1, "Named"))
                .as("a stale revision")
                .isEqualTo("PlanChanged");
        assertThat(renameRefused(p, seen, "")).as("an empty name").isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "   ")).as("only blanks").isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a".repeat(121)))
                .as("too long")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "two\nlines"))
                .as("a line break")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\ttab")).as("a tab").isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\u0000b")).as("a NUL").isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\u0085b")).as("a NEL").isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\u2028b"))
                .as("a line separator")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\u2029b"))
                .as("a paragraph separator")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a\uD800b"))
                .as("a lone surrogate")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "\uD83D\uDE00".repeat(121)))
                .as("121 code points")
                .isEqualTo("InvalidInput");
        assertThat(renameRefused(p, seen, "a".repeat(120))).as("the longest").isEqualTo("renamed");
        assertThat(renameRefused(p, p.plan().revision(), "\uD83D\uDE00".repeat(120)))
                .as("120 code points, 240 UTF-16 units")
                .isEqualTo("renamed");
        assertThat(p.events(EventKind.PLAN_RENAMED))
                .as("only the longest names renamed")
                .hasSize(2);
    }

    private static String renameRefused(final Planned p, final long seen, final String name) {
        try {
            p.plans().rename(seen, name, "project");
        } catch (final WorkRefusal refusal) {
            return refusal.name();
        }
        return "renamed";
    }

    private static String refused(
            final Planned p,
            final long seen,
            final java.util.@org.jspecify.annotations.Nullable List<String> order,
            final java.util.Map<String, Integer> subAgents) {
        try {
            p.plans()
                    .setInputs(
                            seen,
                            new org.fuin.porelo.planner.core.plan.InputsChange(
                                    order, subAgents, null, null, null, null, null),
                            "project");
        } catch (final WorkRefusal refusal) {
            return refusal.name();
        }
        return "set";
    }
}
