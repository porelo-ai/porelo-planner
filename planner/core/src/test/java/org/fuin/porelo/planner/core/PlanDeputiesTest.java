package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.assertj.core.groups.Tuple;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.deputy.DeputyTasks;
import org.fuin.porelo.planner.core.deputy.DeputyWrites;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.porelo.FakeStartsHolds;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The start, the life and the end of each plan's own deputy, over a Porelo in memory. */
class PlanDeputiesTest {

    private static final String PLAN = "plan-a";

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    /** One task Porelo keeps, by the key of its Start. */
    private static final class Kept {
        final String container;
        boolean runs = true;

        Kept(final String container) {
            this.container = container;
        }
    }

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private final Clock clock =
            new Clock() {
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
            };

    private final Map<String, Kept> porelo = new LinkedHashMap<>();

    /** The Starts Porelo was sent, in order. */
    private final List<PoreloStarts.Offer> sent = new ArrayList<>();

    /** The containers Porelo was asked to stop, in order. */
    private final List<String> stops = new ArrayList<>();

    private final Map<String, PlanDeputies.Standing> plans = new HashMap<>();

    private final Map<String, DeputyTasks.Listed> listed = new HashMap<>();

    private final FakeStartsHolds holds = new FakeStartsHolds();

    private final WorkRunSupport.Memory record = new WorkRunSupport.Memory();

    private final FakePlanCodec codec = new FakePlanCodec();

    private final DeputyWrites writes = new DeputyWrites(record, codec);

    private final List<String> told = new ArrayList<>();

    private Work rules = rules(DEPUTY);

    private int keys = 5;

    /** The releases of the keys left that carry one. */
    private List<KeyStocks.Release> released = List.of();

    private @Nullable String unreleased;

    /** Whether Porelo loses its answer to a Start, and whether it can be asked for a key. */
    private boolean startUnanswered;

    private boolean lookupUnread;

    private boolean stopUnanswered;

    private PoreloStarts.@Nullable Refusal refusal;

    /** How often the plans' starts were asked to be judged anew. */
    private int judged;

    private @Nullable Runnable onStart;

    private ObservedTime observed = new ObservedTime(clock);

    private PlanDeputies deputies = planner();

    PlanDeputiesTest() {
        plans.put(PLAN, PlanDeputies.Standing.RUNNING);
    }

    private static Work rules(final Role... roles) {
        final Map<String, Role> named = new LinkedHashMap<>();
        for (final Role role : roles) {
            named.put(role.name(), role);
        }
        return new Work(Map.of(), List.of(), named, null);
    }

    /** The planner, begun anew over the same record and the same Porelo. */
    private PlanDeputies planner() {
        observed = new ObservedTime(clock);
        return new PlanDeputies(
                new PlanDeputies.Project(
                        "p", () -> plans, () -> rules, () -> "own", () -> false, writes),
                new PlanDeputies.Porelo(
                        this::start,
                        this::find,
                        new RunStops(this::find, this::stop),
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                assertThat(purpose).startsWith("planner/plan-");
                                return new StockLeft.Count(keys, released);
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                throw new AssertionError("a deputy ends no stock");
                            }
                        },
                        holds,
                        (project, key) -> listed.get(key),
                        (project, role) -> unreleased),
                new LiveDeputy(observed, clock),
                clock,
                () -> judged++,
                told::add);
    }

    private PoreloStarts.Outcome start(final PoreloStarts.Offer offer) {
        sent.add(offer);
        if (onStart != null) {
            onStart.run();
        }
        if (refusal != null) {
            return new PoreloStarts.Outcome.Refused(refusal);
        }
        final Kept task = new Kept("deputy-" + sent.size());
        porelo.put(offer.offered().offer(), task);
        return startUnanswered
                ? new PoreloStarts.Outcome.NoAnswer()
                : new PoreloStarts.Outcome.Started(task.container);
    }

    private TaskLookup.Found find(final String project, final String key) {
        if (lookupUnread) {
            return new TaskLookup.Found.NotReadable();
        }
        final Kept task = porelo.get(key);
        return task == null
                ? new TaskLookup.Found.NotFound()
                : new TaskLookup.Found.Task(
                        task.container,
                        task.runs ? TaskLookup.State.RUNNING : TaskLookup.State.ENDED);
    }

    private TaskStops.Outcome stop(final String project, final String container) {
        stops.add(container);
        if (stopUnanswered) {
            return new TaskStops.Outcome.NoAnswer();
        }
        porelo.values().stream()
                .filter(task -> task.container.equals(container))
                .forEach(task -> task.runs = false);
        return new TaskStops.Outcome.Stopped();
    }

    /** Lets time go by as the planner sees it, looking once a minute. */
    private void minutes(final int count) {
        for (int each = 0; each < count; each++) {
            seconds(60);
        }
    }

    private void seconds(final int count) {
        now = now.plusSeconds(count);
        observed.seen();
        deputies.look();
    }

    private String key(final int start) {
        return sent.get(start).offered().offer();
    }

    private Kept task(final int start) {
        return Objects.requireNonNull(porelo.get(key(start)));
    }

    private PlanDeputy kept() {
        return DeputyRecord.of(record.value, PLAN);
    }

    private PlanDeputy.Current current() {
        return Objects.requireNonNull(kept().current());
    }

    private long running() {
        return porelo.values().stream().filter(task -> task.runs).count();
    }

    private boolean held() {
        return deputies.missing(List.of(PLAN)).containsKey(PLAN);
    }

    private String words() {
        return Objects.requireNonNull(deputies.missing(List.of(PLAN)).get(PLAN)).text();
    }

    private List<String> events() {
        return record.value.planEvents().getOrDefault(PLAN, List.of()).stream()
                .map(PlanStore.Line::line)
                .toList();
    }

    private void act(final PlanDeputy.Act act) {
        record.value = DeputyRecord.noted(record.value, PLAN, act);
    }

    @Test
    void theDeputyStartsFirstInNoRepositoryAndThePlanWaitsForItsFirstCall() {
        // Harm: groups start before anybody answers for the person, or the deputy takes a place of
        // theirs or a repository.
        deputies.look();

        assertThat(sent).hasSize(1);
        final PoreloStarts.Offer start = sent.getFirst();
        assertThat(start.certifiedAhead()).as("the plan's own stock").isEqualTo("planner/plan-a");
        assertThat(start.offered().task().repository()).isEmpty();
        assertThat(start.offered().task().issues()).isEmpty();
        assertThat(start.offered().task().agent()).as("Porelo chooses").isEmpty();
        assertThat(start.offered().task().prompt()).contains("plan-a", "every 10 minutes");
        assertThat(record.value.runs()).as("no run and so no place in progress").isEmpty();
        assertThat(held()).as("started, not called yet").isTrue();

        final int before = judged;
        deputies.called(key(0));

        assertThat(held()).as("its first call frees the plan").isFalse();
        assertThat(judged).as("and has the plan judged at once").isGreaterThan(before);
        minutes(5);
        assertThat(sent).as("one deputy").hasSize(1);
    }

    @Test
    void oneSilentDeputyHoldsItsOwnPlanAlone() {
        // Harm: one plan's silent deputy stops every other plan of the project.
        plans.put("plan-b", PlanDeputies.Standing.RUNNING);
        deputies.look();
        assertThat(sent).hasSize(2);
        deputies.called(key(1));

        assertThat(deputies.missing(List.of(PLAN, "plan-b")))
                .isEqualTo(Map.of(PLAN, new PlanHeld(PlanHeld.Code.NO_DEPUTY)));
    }

    @Test
    void withoutADeputyRoleNothingStartsAndNothingIsHeld() {
        // Harm: a project that wants no deputy stands still for want of one.
        rules =
                rules(
                        new Role(
                                "author",
                                Role.End.PUSHES_WORK,
                                Role.Workspace.OWN,
                                false,
                                true,
                                List.of(Role.Right.PUSH)));
        deputies.look();

        assertThat(sent).isEmpty();
        assertThat(held()).isFalse();
        assertThat(deputies.wanted()).isFalse();
    }

    @Test
    void ofSeveralDeputyRolesTheFirstByNameIsTaken() {
        // Harm: which role a deputy has changes with the order of the file.
        final Role other =
                new Role(
                        "answerer", DEPUTY.end(), DEPUTY.workspace(), false, true, DEPUTY.rights());
        rules = rules(DEPUTY, other);
        deputies.look();

        assertThat(sent.getFirst().offered().task().role()).isEqualTo(other);
    }

    @Test
    void oneLateCallHoldsNothingAndTwoIntervalsReplaceTheDeputy() {
        // Harm: one late call stops a plan for the night, or a deputy that hangs does for good.
        final Instant began = now;
        deputies.look();
        deputies.called(key(0));
        minutes(10);
        seconds(1);
        assertThat(held()).as("just over one interval").isFalse();
        assertThat(stops).isEmpty();

        minutes(9);
        seconds(59);
        assertThat(stops).as("two intervals to the second").isEmpty();
        final Instant stopped = now.plusSeconds(1);
        seconds(1);

        assertThat(stops).as("just over two").containsExactly("deputy-1");
        assertThat(sent).as("the new one starts once the old one is gone").hasSize(2);
        assertThat(running()).isEqualTo(1);
        assertThat(held()).as("until the new one's first call").isTrue();
        assertThat(kept().ran())
                .as("the old one ran until its stop")
                .containsExactly(
                        new PlanDeputy.Ran(began, stopped), new PlanDeputy.Ran(stopped, null));
        assertThat(events()).hasSize(1);
        final PlanEvent stop = codec.event(events().getFirst());
        assertThat(stop.kind()).isEqualTo(EventKind.TASK_STOPPED);
        assertThat(stop.maker().kind()).isEqualTo(Maker.Kind.PLANNER);
        assertThat(stop.reason().code()).isEqualTo("DEPUTY_SILENT");

        deputies.called(key(0));
        assertThat(held()).as("the replaced one's call is no life").isTrue();
        deputies.called(key(1));
        assertThat(held()).isFalse();
    }

    @Test
    void aDeputyThatNeverCallsIsReplacedAtMostOnceAnIntervalAlsoAfterARestart() {
        // Harm: a deputy that cannot call is started over and over and uses up the plan's keys.
        deputies.look();
        for (int minute = 0; minute < 120; minute++) {
            if (minute % 15 == 0) {
                deputies = planner();
            }
            minutes(1);
        }
        assertThat(sent).as("a planner begun anew counts the silence anew").hasSize(1);

        minutes(120);

        assertThat(sent.size()).as("replaced").isGreaterThan(2);
        final List<PlanDeputy.Ran> ran = kept().ran();
        for (int each = 1; each < ran.size(); each++) {
            assertThat(Duration.between(ran.get(each - 1).since(), ran.get(each).since()))
                    .as("start %s", each)
                    .isGreaterThanOrEqualTo(Duration.ofMinutes(10));
        }
        assertThat(running()).as("never two").isEqualTo(1);
    }

    @Test
    void anEndedDeputyStartsAgainAtMostOnceAnInterval() {
        // Harm: a deputy that ends at once is started again without a pause.
        deputies.look();
        task(0).runs = false;
        minutes(9);
        assertThat(sent).as("within the interval").hasSize(1);
        assertThat(held()).isTrue();
        deputies = planner();
        deputies.look();
        assertThat(sent).as("nor by a planner begun anew").hasSize(1);
        minutes(1);
        assertThat(sent).hasSize(2);
    }

    @Test
    void whileAStopIsNotConfirmedNoSecondDeputyStarts() {
        // Harm: two deputies of one plan answer against each other.
        deputies.look();
        deputies.called(key(0));
        stopUnanswered = true;
        minutes(21);
        assertThat(stops).hasSize(1);
        assertThat(held()).isTrue();
        deputies.called(key(0));
        assertThat(held()).as("a stopped deputy's call is no life").isTrue();
        minutes(9);
        assertThat(stops).as("asked again only after an interval").hasSize(1);
        minutes(1);
        assertThat(stops).hasSize(2);
        assertThat(sent).as("no second one").hasSize(1);
        assertThat(events()).as("no stop is told before it is one").isEmpty();

        stopUnanswered = false;
        minutes(10);
        assertThat(sent).hasSize(2);
        assertThat(events()).hasSize(1);
    }

    @Test
    void aNewDeputyTakesTheOldOnesPlaceBeforeItsCertificateEnds() {
        // Harm: the deputy's calls fail from its certificate's end on, for two intervals.
        deputies.look();
        listed.put(
                key(0),
                new DeputyTasks.Listed(
                        now.plus(Duration.ofMinutes(60)), DeputyTasks.AfterRestart.RUNS));
        for (int each = 0; each < 49; each++) {
            deputies.called(key(0));
            minutes(1);
        }
        assertThat(sent).as("more than an interval before the end").hasSize(1);
        deputies.called(key(0));
        minutes(1);

        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).hasSize(2);
        assertThat(events()).as("no silence is told").isEmpty();
    }

    @Test
    void aPlannerKilledBetweenStartAndRecordFindsTheDeputyAgain() {
        // Harm: a restart of the planner starts a second deputy beside the first.
        startUnanswered = true;
        onStart =
                () ->
                        assertThat(current().key())
                                .as("the key stands in the record before the Start")
                                .isEqualTo(key(sent.size() - 1));
        deputies.look();
        deputies = planner();
        deputies.look();

        assertThat(told).isEmpty();
        assertThat(sent).hasSize(1);
        assertThat(current().task()).isEqualTo("deputy-1");
        deputies.called(key(0));
        assertThat(held()).isFalse();
    }

    @Test
    void aStartWithoutAnAnswerIsNotSentAnewWhilePoreloCannotBeAsked() {
        // Harm: a new deputy starts at each interval beside those whose answers were lost.
        startUnanswered = true;
        lookupUnread = true;
        deputies.look();
        minutes(30);
        assertThat(sent).as("one Start over three intervals").hasSize(1);
        assertThat(held()).isTrue();

        // Porelo has no task of the key: the same Start goes out again, which it takes once.
        lookupUnread = false;
        porelo.clear();
        minutes(1);
        assertThat(sent).hasSize(2);
        assertThat(key(1)).as("under the same key").isEqualTo(key(0));
    }

    @Test
    void theEndOfThePlanStopsItsDeputyAndStartsNoOther() {
        // Harm: a deputy goes on in an ended plan and uses the account's limit.
        deputies.look();
        deputies.called(key(0));
        plans.clear();
        deputies = planner();
        deputies.look();
        minutes(60);

        assertThat(stops).as("one stop, also by a planner begun anew").containsExactly("deputy-1");
        assertThat(sent).hasSize(1);
        assertThat(kept().current()).isNull();
        assertThat(kept().ran()).hasSize(1);
        assertThat(kept().ran().getFirst().until()).as("its time is closed").isNotNull();
    }

    @Test
    void aRoleGoneFromTheRulesStopsTheDeputyAndOneThatCannotBeReadDoesNot() {
        // Harm: a slip in the work rules ends a running plan's deputy.
        deputies.look();
        deputies.called(key(0));
        rules = new Work(Map.of(), List.of("echo marker"), Map.of(), null);
        minutes(1);
        assertThat(stops).isEmpty();
        plans.put(PLAN, PlanDeputies.Standing.UNREAD);
        rules = rules();
        minutes(1);
        assertThat(stops).as("nor does a plan that cannot be read").isEmpty();

        plans.put(PLAN, PlanDeputies.Standing.RUNNING);
        minutes(1);
        assertThat(stops).containsExactly("deputy-1");
        assertThat(held()).isFalse();
    }

    @Test
    void aJumpOfTheClockIsNoSilence() {
        // Harm: a computer waking up stops every deputy, which had no chance to call.
        deputies.look();
        deputies.called(key(0));
        now = now.plus(Duration.ofHours(1));
        deputies.look();
        assertThat(stops).isEmpty();
        assertThat(held()).isFalse();
        observed.seen();
        minutes(20);
        assertThat(stops).as("two intervals seen from the jump on").isEmpty();
        minutes(1);
        assertThat(stops).hasSize(1);
    }

    @Test
    void aSilentDeputyIsLeftWhileNoNewOneCouldStart() {
        // Harm: a deputy at its usage limit is stopped, and nothing takes its place.
        deputies.look();
        deputies.called(key(0));
        holds.usageOnReads(
                new PlanHolds.Usage.Read(
                        List.of(new PlanHolds.Limit("claude", "anthropic", null))));
        minutes(40);
        assertThat(stops).as("at a usage limit").isEmpty();
        assertThat(held()).as("the plan waits all the same").isTrue();

        holds.usageOnReads(PlanHolds.Usage.NONE);
        keys = 0;
        minutes(5);
        assertThat(stops).as("without a key").isEmpty();
        keys = 1;
        holds.script().then(new StartsHolds.Held.NotReadable(), new StartsHolds.Held.NotReadable());
        minutes(2);
        assertThat(stops).as("under a hold").isEmpty();
        minutes(1);
        assertThat(stops).hasSize(1);
        assertThat(sent).hasSize(2);
    }

    @Test
    void aStockWithoutAKeyAsksThePersonAndSendsNothing() {
        // Harm: the planner asks Porelo for a start again and again, and the person learns nothing.
        keys = 0;
        minutes(30);
        assertThat(sent).isEmpty();
        assertThat(words()).contains("certified key");
        keys = 1;
        minutes(1);
        assertThat(sent).as("the last key is the deputy's").hasSize(1);
    }

    @Test
    void keysOfAnotherRepositoryAloneKeepTheDeputyAndTheReasonSaysSo() {
        // Harm: Porelo refuses each start, as a task without a repository is one of the project's
        // own, and the person is told of missing keys though keys are there.
        keys = 1;
        released = List.of(new KeyStocks.Release(java.util.Set.of("other"), false));
        minutes(12);
        assertThat(sent).isEmpty();
        assertThat(words()).contains("released for the project's own repository");
        released = List.of(new KeyStocks.Release(java.util.Set.of("own"), false));
        minutes(1);
        assertThat(sent).hasSize(1);
    }

    @Test
    void operationsTheProjectDoesNotReleaseKeepTheDeputyAndAreNamed() {
        // Harm: a deputy that may not call is started, and its plan waits for ever.
        unreleased = "The project does not release GetPlanWatch.";
        minutes(30);
        assertThat(sent).isEmpty();
        assertThat(words()).contains("deputy", "GetPlanWatch");
    }

    @Test
    void aRefusedStartIsTriedOnceAnIntervalAndAtOnceAfterAHold() {
        // Harm: a start Porelo refuses is sent without a pause, or a lifted hold still costs one.
        refusal = new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/plan-a");
        minutes(10);
        assertThat(sent).hasSize(1);
        assertThat(words()).contains("certified key");
        refusal = new PoreloStarts.Refusal.StartsHeld(List.of());
        minutes(1);
        assertThat(sent).hasSize(2);
        refusal = null;
        minutes(1);
        assertThat(sent).as("as soon as nothing holds it").hasSize(3);
    }

    @Test
    void aDeputyARestartOfTheHostInterruptedIsWaitedForUnlessItCannotComeBack() {
        // Harm: a second deputy starts beside one that comes back, or a lost one is waited for.
        deputies.look();
        deputies.called(key(0));
        task(0).runs = false;
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.WAITS));
        minutes(40);
        assertThat(sent).as("it waits").hasSize(1);
        assertThat(words()).as("and the person has to go on").contains("Start it again in Porelo");

        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.NOT_BACK));
        minutes(1);
        assertThat(sent).as("replaced").hasSize(2);
    }

    @Test
    void itsActsAndTimesAreKeptOverARestartOfTheDeputy() {
        // Harm: what a deputy decided is gone from the plan once a new one took its place.
        deputies.look();
        act(PlanDeputy.Act.answer(now, "AA1", "REWORK"));
        task(0).runs = false;
        minutes(10);
        act(PlanDeputy.Act.report(now, "AA2", "STALLED", "STOPPED"));

        assertThat(kept().ran()).hasSize(2);
        assertThat(kept().acts())
                .extracting(PlanDeputy.Act::issue, PlanDeputy.Act::answer, PlanDeputy.Act::finding)
                .containsExactly(
                        Tuple.tuple("AA1", "REWORK", null), Tuple.tuple("AA2", null, "STALLED"));
    }

    @Test
    void theRecordNeverKeepsMoreThanItsMost() {
        // Harm: a deputy's acts make the project's work record too large to be written at all.
        deputies.look();
        for (int each = 0; each < DeputyRecord.MOST + 50; each++) {
            act(PlanDeputy.Act.answer(now.plusSeconds(each), "AA" + each, "REWORK"));
        }

        assertThat(kept().kept()).isEqualTo(DeputyRecord.MOST);
        assertThat(kept().ran()).as("the time that runs stays").hasSize(1);
        assertThat(kept().acts().getLast().issue()).isEqualTo("AA" + (DeputyRecord.MOST + 49));
    }
}
