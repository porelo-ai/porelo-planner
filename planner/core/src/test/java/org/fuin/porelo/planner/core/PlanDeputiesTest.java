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
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.deputy.DeputyTasks;
import org.fuin.porelo.planner.core.deputy.DeputyWrites;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.deputy.PlanTaskUsage;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.porelo.FakeStartsHolds;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.SignInLooks;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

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

    /** The first pause before a start is tried again though nobody signed in. */
    private static final Duration FIRST_PAUSE = Duration.ofMinutes(1);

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

    /** Whether the plans were released just now, so their first keys may still come. */
    private boolean keysToCome;

    /** Whether Porelo cannot say which keys are left. */
    private boolean unreadableKeys;

    /** The releases of the keys left that carry one. */
    private List<KeyStocks.Release> released = List.of();

    private @Nullable String unreleased;

    /** Whether Porelo loses its answer to a Start, and whether it can be asked for a key. */
    private boolean startUnanswered;

    /**
     * Whether a Start whose answer is lost makes its task only later, as one that builds an image.
     */
    private boolean startSlow;

    /** What a key that Porelo refuses as used stands for. */
    private PoreloStarts.UsedKey usedKey = new PoreloStarts.UsedKey.Unsettled();

    private boolean vaultLocked;

    private PlanTaskUsage.Standing usage = PlanTaskUsage.Standing.UNDER;

    private boolean lookupUnread;

    /** Whether the planner fails on a look at a task or at the stock. */
    private boolean lookupFails;

    private boolean stopUnanswered;

    private PoreloStarts.@Nullable Refusal refusal;

    /** What Porelo says of the agents' sign-ins, and how often it was asked. */
    private SignInLooks.Look signIns = new SignInLooks.Look.Answered(Map.of());

    private int looks;

    /** How often the plans' starts were asked to be judged anew. */
    private int judged;

    /** How often the windows were told that a deputy stands otherwise. */
    private int shown;

    private @Nullable Runnable onStart;

    /** Runs once after a start was judged possible and before its order is written. */
    private @Nullable Runnable onJudged;

    private ObservedTime observed = new ObservedTime(clock);

    private PlanDeputies deputies = planner();

    PlanDeputiesTest() {
        plans.put(PLAN, PlanDeputies.Standing.RUNNING);
        switched(PLAN, true);
    }

    /** The person switches a plan's deputy, as the one write of it does. */
    private void switched(final String plan, final boolean on) {
        writes.switched(plan, on, now, work -> {});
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
                        "p",
                        () -> plans,
                        plan -> "Round 14",
                        () -> rules,
                        () -> "own",
                        () -> vaultLocked,
                        plan -> keysToCome,
                        writes),
                new PlanDeputies.Porelo(
                        new PoreloStarts() {
                            @Override
                            public Outcome start(final Offer offer) {
                                return PlanDeputiesTest.this.start(offer);
                            }

                            @Override
                            public UsedKey usedKey(
                                    final String project,
                                    final String key,
                                    final Refusal.CallerKeyUsed used) {
                                return usedKey;
                            }
                        },
                        this::find,
                        new RunStops(this::find, this::stop),
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                assertThat(purpose).startsWith("planner/plan-");
                                if (lookupFails) {
                                    throw new IllegalStateException("echo marker");
                                }
                                return unreadableKeys
                                        ? new StockLeft.NotReadable()
                                        : new StockLeft.Count(keys, released);
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                throw new AssertionError("a deputy ends no stock");
                            }
                        },
                        holds,
                        (project, key) -> listed.get(key),
                        (project, role) -> unreleased,
                        new SignInAsks(
                                () -> {
                                    looks++;
                                    return signIns;
                                },
                                FIRST_PAUSE,
                                java.time.Duration.ofMinutes(5))),
                (plan, model) -> {
                    final @Nullable Runnable between = onJudged;
                    onJudged = null;
                    if (between != null) {
                        between.run();
                    }
                    return usage;
                },
                new LiveDeputy(observed, clock),
                clock,
                () -> judged++,
                () -> shown++,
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
        if (startSlow) {
            return new PoreloStarts.Outcome.NoAnswer();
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

    /** The task of a slow Start stands at last. */
    private void comesUp(final int start) {
        porelo.put(key(start), new Kept("late-" + (start + 1)));
    }

    /** Work rules with a slip in them, in which no role can be read. */
    private static Work slip() {
        return new Work(Map.of(), List.of("echo marker"), Map.of(), null);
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

    private static final DeputyState STARTING = new DeputyState(DeputyState.Kind.STARTING, null);

    private DeputyState state() {
        return deputies.state(PLAN, true);
    }

    /** Whether the deputy is wanted and does not live. */
    private boolean held() {
        return state().kind() == DeputyState.Kind.STARTING
                || state().kind() == DeputyState.Kind.NOT_RUNNING;
    }

    private String words() {
        return Objects.requireNonNullElse(state().why(), "");
    }

    /** The planner's own events, those of the person's switches left out. */
    private List<String> events() {
        return record.value.planEvents().getOrDefault(PLAN, List.of()).stream()
                .map(PlanStore.Line::line)
                .filter(line -> codec.event(line).maker().kind() == Maker.Kind.PLANNER)
                .toList();
    }

    private void act(final PlanDeputy.Act act) {
        record.value = DeputyRecord.noted(record.value, PLAN, act);
    }

    @Test
    void theDeputyStartsInNoRepositoryAndLivesFromItsFirstCall() {
        // Harm: the deputy takes a place of a group's or a repository, or one that cannot call
        // counts as running.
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

        assertThat(held()).as("its first call").isFalse();
        assertThat(judged).as("and has the plan judged at once").isGreaterThan(before);
        minutes(5);
        assertThat(sent).as("one deputy").hasSize(1);
    }

    @Test
    void aPlanAtItsBoundStartsNoDeputyUntilTheBoundIsRaised() {
        // Harm: deputies replaced one after the other spend on past the bound the person set.
        usage = PlanTaskUsage.Standing.UNMEASURED;
        deputies.look();
        assertThat(sent).as("before the usage was measured").isEmpty();
        assertThat(words()).as("which asks nothing of the person").doesNotContain("bound");
        usage = PlanTaskUsage.Standing.REACHED;
        minutes(1);
        assertThat(sent).as("at the bound").isEmpty();
        assertThat(words()).as("what the person reads").contains("deputy", "usage bound");

        usage = PlanTaskUsage.Standing.UNDER;
        minutes(1);
        assertThat(sent).as("under it").hasSize(1);
        deputies.called(key(0));
        usage = PlanTaskUsage.Standing.REACHED;
        minutes(45);
        assertThat(stops).as("one at work goes on, though it fell silent").isEmpty();
        task(0).runs = false;
        minutes(15);
        assertThat(sent).as("one that ended is not replaced").hasSize(1);

        usage = PlanTaskUsage.Standing.UNDER;
        minutes(1);
        assertThat(sent).as("once the bound is raised").hasSize(2);
        assertThat(PlanTaskKeys.DEPUTY.names(PLAN, key(1))).as("its key names its plan").isTrue();
        assertThat(PlanTaskKeys.ASSISTANT.names(key(1))).as("as no assistant's").isFalse();
    }

    @Test
    void eachPlansDeputyIsJudgedAlone() {
        // Harm: one plan's silent deputy is shown for every other plan of the project.
        plans.put("plan-b", PlanDeputies.Standing.RUNNING);
        switched("plan-b", true);
        deputies.look();
        assertThat(sent).hasSize(2);
        deputies.called(key(1));

        assertThat(state().kind()).as("not called yet").isEqualTo(DeputyState.Kind.STARTING);
        assertThat(deputies.state("plan-b", true).kind())
                .as("the one that called")
                .isEqualTo(DeputyState.Kind.RUNNING);
    }

    @Test
    void aPlanNotSwitchedOnStartsNoDeputy() {
        // Harm: a deputy decides for a person who never asked for one.
        plans.put("plan-b", PlanDeputies.Standing.RUNNING);
        deputies.look();
        minutes(30);

        assertThat(sent)
                .extracting(PoreloStarts.Offer::certifiedAhead)
                .as("only the plan switched on")
                .containsOnly("planner/plan-a");
        assertThat(deputies.state("plan-b", true)).as("off").isEqualTo(DeputyState.OFF);
        assertThat(deputies.keepsKey("plan-b")).as("and keeps no key").isFalse();
        assertThat(deputies.keepsKey(PLAN)).as("the other does").isTrue();
        assertThat(deputies.state(PLAN, false)).as("a plan over").isEqualTo(DeputyState.OFF);
    }

    @Test
    void aDeputySwitchedOffHasNoRightsFromThatWriteAndIsStoppedAtTheNextLook() {
        // Harm: a deputy the person switched off goes on for an interval more, or answers on.
        deputies.look();
        deputies.called(key(0));
        minutes(5);
        stopUnanswered = true;
        switched(PLAN, false);

        assertThat(current().is(key(0))).as("its rights, before any look").isFalse();
        assertThat(state()).as("before any look").isEqualTo(DeputyState.OFF);
        deputies.look();
        assertThat(stops).as("asked at once").containsExactly("deputy-1");
        minutes(9);
        assertThat(stops).as("asked again only after an interval").hasSize(1);
        minutes(1);
        assertThat(stops).hasSize(2);
        deputies = planner();
        deputies.look();
        assertThat(stops).as("once more after a restart").hasSize(3);

        stopUnanswered = false;
        minutes(30);
        assertThat(kept().current()).isNull();
        assertThat(kept().ran().getFirst().until()).as("its time is closed").isNotNull();
        assertThat(sent).as("no other starts").hasSize(1);
        assertThat(kept().switches())
                .extracting(PlanDeputy.Switch::on)
                .as("each switch is kept")
                .containsExactly(true, false);
    }

    @Test
    void oneSwitchedOnAgainStartsOnceTheOldOneIsGoneAndNeverBesideIt() {
        // Harm: two deputies answer against each other, or the person waits for an interval.
        deputies.look();
        deputies.called(key(0));
        stopUnanswered = true;
        switched(PLAN, false);
        deputies.look();
        switched(PLAN, true);
        minutes(3);
        assertThat(sent).as("while the old one still stands").hasSize(1);
        assertThat(state()).isEqualTo(new DeputyState(DeputyState.Kind.STARTING, null));

        task(0).runs = false;
        minutes(1);
        assertThat(sent).as("within the interval of the first start").hasSize(2);
        assertThat(key(1)).isNotEqualTo(key(0));
        assertThat(running()).isEqualTo(1);
    }

    @Test
    void oneSwitchedOffAndOnBeforePoreloNamedItsTaskIsStoppedAndANewOneTakesItsPlace() {
        // Harm: a key the person took the rights from decides again, or two deputies run.
        startSlow = true;
        deputies.look();
        switched(PLAN, false);
        minutes(1);
        switched(PLAN, true);
        assertThat(current().is(key(0))).as("its rights").isFalse();
        minutes(11);
        assertThat(sent).as("none beside a start that may still make its task").hasSize(1);
        assertThat(words()).as("what the person reads").contains("earlier start");
        startSlow = false;
        comesUp(0);
        minutes(1);

        assertThat(stops).as("the late task").containsExactly("late-1");
        assertThat(sent).as("the new one").hasSize(2);
        assertThat(key(1)).as("its key").isNotEqualTo(key(0));
        assertThat(running()).isEqualTo(1);
    }

    @Test
    void aLookThatFailsSaysSoUntilOneWentWell() {
        // Harm: the page shows a start for ever, and nothing says that the planner fails on it.
        lookupFails = true;
        deputies.look();
        minutes(1);
        assertThat(words()).startsWith("The deputy").contains("cannot be looked after");

        lookupFails = false;
        minutes(1);
        assertThat(words()).as("after a good look").isEmpty();
    }

    @Test
    void aPlanStartsNoMoreDeputiesThanAreCounted() {
        // Harm: the keys released for the plan end before the plan does.
        final Duration plan = Duration.ofHours(12);
        final Instant end = now.plus(plan);
        deputies.look();
        int started = 0;
        Instant limit = now;
        // At its end the plan is over, and no look starts anything for it.
        while (now.plus(Duration.ofMinutes(1)).isBefore(end)) {
            if (sent.size() > started) {
                started = sent.size();
                limit = now.plus(Duration.ofHours(4));
                listed.put(
                        key(started - 1),
                        new DeputyTasks.Listed(end, DeputyTasks.AfterRestart.RUNS, "", now));
            }
            if (!now.isBefore(limit)) {
                task(started - 1).runs = false;
            }
            deputies.called(key(started - 1));
            minutes(1);
        }

        assertThat(sent)
                .as("the starts of 12 hours")
                .hasSizeLessThanOrEqualTo(DeputyKeys.starts(plan, Duration.ofMinutes(10)))
                .hasSize(4);
    }

    @Test
    void aSwitchOffBetweenTheJudgmentAndTheOrderSendsNoStart() {
        // Harm: a deputy starts after the person switched it off.
        onJudged = () -> switched(PLAN, false);
        deputies.look();
        assertThat(onJudged).as("the switch came in between").isNull();
        assertThat(sent).as("no Start").isEmpty();

        switched(PLAN, true);
        startSlow = true;
        deputies.look();
        assertThat(sent).as("no answer came").hasSize(1);
        now = now.plus(Duration.ofMinutes(10));
        onJudged = () -> switched(PLAN, false);
        deputies.look();
        assertThat(onJudged).as("again in between").isNull();
        assertThat(sent).as("nor is the same one sent again").hasSize(1);
    }

    @Test
    void aSwitchOffDuringARepeatedStartStaysThoughPoreloTriedNothing() {
        // Harm: putting back what stood before the Start gives a deputy switched off its rights.
        startSlow = true;
        deputies.look();
        refusal = new PoreloStarts.Refusal.StartsHeld(List.of());
        onStart = () -> switched(PLAN, false);
        minutes(10);

        assertThat(sent).hasSize(2);
        assertThat(kept().on()).as("switched off").isFalse();
        assertThat(current().is(key(0))).as("its rights").isFalse();
    }

    @Test
    void aDeputySwitchedOnSaysWhatKeepsItAndTheWindowsAreToldOnceOfEachChange() {
        // Harm: the person waits for a deputy nothing is said of, or every window reads the plan
        // again twice a minute.
        holds.script().then(new StartsHolds.Held.NotReadable());
        deputies.look();
        assertThat(words()).as("under a hold").contains("deputy", "unattended starts are held");
        assertThat(shown).isEqualTo(1);
        vaultLocked = true;
        minutes(3);
        assertThat(words()).as("a locked vault").contains("deputy", "Porelo-Vault is locked");
        assertThat(shown).as("once for three looks").isEqualTo(2);
        vaultLocked = false;
        minutes(1);
        assertThat(state().kind()).isEqualTo(DeputyState.Kind.STARTING);
        assertThat(shown).isEqualTo(3);
        deputies.called(key(0));
        deputies.called(key(0));
        assertThat(state().kind()).isEqualTo(DeputyState.Kind.RUNNING);
        assertThat(shown).as("once for its first call").isEqualTo(4);

        stopUnanswered = true;
        minutes(21);
        assertThat(words()).as("once it fell silent").contains("deputy", "no call");
        assertThat(shown).as("once for its silence").isEqualTo(5);
        assertThat(events()).as("the log tells none of it").isEmpty();
    }

    @Test
    void eachWayADeputyCanStandIsOneStateAndOnlyOneThatDoesNotRunSaysWhy() {
        // Harm: the page shows a deputy that comes up though nothing will start it, or says
        // nothing.
        assertThat(state()).as("before the first look").isEqualTo(STARTING);
        unreadableKeys = true;
        deputies.look();
        assertThat(words()).as("the keys").startsWith("The deputy cannot start").contains("told");
        unreadableKeys = false;
        keys = 0;
        deputies.look();
        assertThat(words())
                .as("no key")
                .isEqualTo(
                        "The deputy cannot start, as no certified key of the plan is left. Certify"
                                + " more keys for the plan in Porelo, and it starts by itself.");
        keys = 5;
        usage = PlanTaskUsage.Standing.UNMEASURED;
        deputies.look();
        assertThat(words()).as("its usage").startsWith("The deputy").contains("not measured");
        usage = PlanTaskUsage.Standing.UNDER;
        refusal = new PoreloStarts.Refusal.VaultLocked();
        deputies.look();
        assertThat(words()).as("refused as locked").contains("Porelo-Vault is locked");
        refusal = null;
        deputies.look();
        assertThat(state()).as("ordered, not called yet").isEqualTo(STARTING);
        deputies.called(key(sent.size() - 1));
        assertThat(state()).as("called").isEqualTo(new DeputyState(DeputyState.Kind.RUNNING, null));
        task(sent.size() - 1).runs = false;
        deputies.look();
        assertThat(words()).as("ended within an interval").startsWith("The deputy ended soon");
        switched(PLAN, false);
        assertThat(state()).as("switched off").isEqualTo(DeputyState.OFF);
    }

    @Test
    void aStopAlreadyDecidedGoesOnWhileTheWorkRulesCannotBeRead() {
        // Harm: a typing error in the work rules keeps a deputy at work that is to end.
        deputies.look();
        deputies.called(key(0));
        switched(PLAN, false);
        switched(PLAN, true);
        rules = slip();
        deputies.look();

        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).as("none starts while the role is not known").hasSize(1);
    }

    @Test
    void withoutADeputyRoleNothingStartsAndNoKeyIsKept() {
        // Harm: a project that wants no deputy keeps back a key no deputy draws.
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
        assertThat(deputies.keepsKey(PLAN)).isFalse();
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
                        new PlanDeputy.Ran(began, stopped, key(0)),
                        new PlanDeputy.Ran(stopped, null, key(1)));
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
                        now.plus(Duration.ofMinutes(60)), DeputyTasks.AfterRestart.RUNS, "", now));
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
        listed.put(
                key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.RUNS, "claude", now));
        limited("claude");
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
    void aDeputyWhoseFirstKeysAreStillCertifiedStartsAndOneWhoseKeysAreUsedUpSaysSoAtOnce() {
        // Harm: the person reads to certify more keys while the keys just released are certified.
        keys = 0;
        keysToCome = true;
        deputies.look();
        assertThat(state()).as("while its first keys may still come").isEqualTo(STARTING);
        assertThat(sent).as("without a key").isEmpty();
        keys = 1;
        deputies.look();
        assertThat(sent).as("at the first look with a key, no interval later").hasSize(1);

        switched(PLAN, false);
        deputies.look();
        keysToCome = false;
        keys = 0;
        switched(PLAN, true);
        deputies.look();
        assertThat(words()).as("its keys used up").contains("no certified key");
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

    private static final String REFUSED =
            "Porelo refused the start of the deputy. The planner tries it again by itself.";

    private static PoreloStarts.Refusal startFailed(final String words) {
        return new PoreloStarts.Refusal.Other(
                "StartFailed", List.of(new PoreloStarts.Parameter("exitCode", "69")), words);
    }

    @Test
    void whyPoreloRefusedAStartIsShownAndLoggedOnceATryInItsOwnWords() {
        // Harm: the plan stands still and neither the window nor the log says what to do.
        final String words = "Several agents are installed,\nso --agent is required";
        refusal = startFailed(words);
        deputies.look();
        deputies.look();
        assertThat(words())
                .as("the person reads no refusal's name")
                .startsWith(REFUSED)
                .endsWith(words)
                .doesNotContain("StartFailed");
        assertThat(told)
                .as("one line for the one try")
                .singleElement()
                .asString()
                .contains(PLAN, "StartFailed")
                .endsWith("Several agents are installed, so --agent is required");
        minutes(10);
        assertThat(sent).hasSize(2);
        assertThat(told).as("and one for the next").hasSize(2);

        refusal = new PoreloStarts.Refusal.ConversationUnreachable("the chat is gone");
        minutes(10);
        assertThat(words()).doesNotContain("ConversationUnreachable").endsWith("the chat is gone");
    }

    @Test
    void aDeputyWhoseAgentIsNotSignedInSaysWhichAgentAndTheLogKeepsTheRefusalsName() {
        // Harm: the plan stands still and the person reads a name of Porelo's in place of what to
        // do: sign that agent in.
        refusal =
                new PoreloStarts.Refusal.Other(
                        "SignInNeeded", List.of(new PoreloStarts.Parameter("agent", "claude")), "");
        deputies.look();
        assertThat(words())
                .contains("deputy", "agent claude is not signed in on this machine", "by itself")
                .doesNotContain("SignInNeeded");
        assertThat(told).singleElement().asString().contains(PLAN, "SignInNeeded");
    }

    @Test
    void aDeputyWhoseAgentIsNotSignedInWaitsWithoutAStartAndStartsAfterTheSignIn() {
        // Harm: a plan stands still for good after the sign-in, or its deputy is sent to Start at
        // every look though nobody signed in.
        refusal = new PoreloStarts.Refusal.SignInNeeded("claude");
        signIns = new SignInLooks.Look.Answered(Map.of("claude", SignInLooks.State.SIGNED_OUT));
        deputies.look();
        assertThat(words()).as("what it waits for").contains("claude", "sign-in");
        assertThat(told).as("no refusal is told").isEmpty();
        assertThat(kept().lastStart()).as("the try is not counted").isNull();

        minutes(20);
        signIns = new SignInLooks.Look.Unanswered();
        minutes(1);
        assertThat(sent).as("no Start while Porelo does not say it is signed in").hasSize(1);
        assertThat(looks).as("one look a pass").isEqualTo(21);
        assertThat(words()).as("it still says why").contains("claude", "sign-in");

        refusal = null;
        signIns = new SignInLooks.Look.Answered(Map.of());
        minutes(1);
        assertThat(sent).as("one Start after the sign-in, with no interval between").hasSize(2);
        assertThat(words()).as("started, it waits for no sign-in").doesNotContain("sign-in");
        minutes(1);
        assertThat(looks).as("nobody waits any more").isEqualTo(22);
        assertThat(running()).as("one deputy").isEqualTo(1);
    }

    @Test
    void aDeputyRefusedThoughItsAgentIsSignedInWithAnotherProviderIsTriedLessAndLess() {
        // Harm: a sign-in for another provider of the agent has the deputy sent to Start at every
        // look, or never again.
        refusal = new PoreloStarts.Refusal.SignInNeeded("claude");
        signIns = new SignInLooks.Look.Answered(Map.of("claude", SignInLooks.State.SIGNED_IN));
        deputies.look();
        minutes(16);

        assertThat(sent).as("tried after 1, 3, 7 and 12 minutes").hasSize(5);
        assertThat(told).as("no refusal is told").isEmpty();
        refusal = null;
        minutes(1);
        assertThat(sent).as("once the pause is over").hasSize(6);
        assertThat(running()).as("one deputy").isEqualTo(1);
    }

    @Test
    void aDeputyWaitingForASignInStartsAtOnceUnderAnotherAgentTheRulesName() {
        // Harm: the person gives the deputy an agent that is signed in, and it waits on for the
        // old one.
        refusal = new PoreloStarts.Refusal.SignInNeeded("claude");
        signIns = new SignInLooks.Look.Answered(Map.of("claude", SignInLooks.State.SIGNED_OUT));
        deputies.look();
        refusal = null;
        rules = naming("codex", "model");
        minutes(1);

        assertThat(sent)
                .extracting(offer -> offer.offered().task().agent())
                .containsExactly("", "codex");
    }

    @Test
    void aDeputyShortOfMemoryUsesUpNoTryAndSaysWhyInPorelosWords() {
        // Harm: a shortage that passes counts as refused tries, and a plan without its deputy
        // starts nothing.
        refusal = new PoreloStarts.Refusal.MemoryShort("2 GB are free.");
        deputies.look();
        assertThat(words()).contains("memory").endsWith("2 GB are free.");
        assertThat(told).as("no refusal is told").isEmpty();
        // Harm: each new figure is an event more in the plan's log, twice a minute.
        refusal = new PoreloStarts.Refusal.MemoryShort("1 GB is free.");
        minutes(1);
        assertThat(words()).as("the first words stand while it waits").endsWith("2 GB are free.");
        refusal = null;
        minutes(1);
        assertThat(sent)
                .as("it goes out again at each look, not after the interval of a refusal")
                .hasSize(3);
        assertThat(words()).as("started, it waits for memory no more").doesNotContain("memory");
        deputies.called(key(2));
        assertThat(held()).as("its first call frees the plan").isFalse();
    }

    @Test
    void longWordsOfARefusedStartKeepTheirEndWithinTheBound() {
        // Harm: a build's whole output fills the plan's page, or the reason at its end is cut off.
        refusal = startFailed("\u001b[31m" + "x".repeat(5000) + " so --agent is required");
        deputies.look();
        assertThat(words())
                .hasSizeLessThanOrEqualTo(
                        REFUSED.length() + " Porelo said: ".length() + StartRefusal.MOST_DETAIL)
                .doesNotContain("\u001b")
                .endsWith(" so --agent is required");
    }

    @Test
    void aRefusedStartWithoutWordsSaysThatPoreloGaveNone() {
        // Harm: the person reads a bare name of Porelo's, or words nobody said.
        refusal = startFailed(" ");
        deputies.look();
        assertThat(words()).isEqualTo(REFUSED + " Porelo gave no reason in words.");
        assertThat(told).singleElement().asString().endsWith("(StartFailed)");
    }

    @Test
    void aDeputyARestartOfTheHostInterruptedIsWaitedForUnlessItCannotComeBack() {
        // Harm: a second deputy starts beside one that comes back, or a lost one is waited for.
        deputies.look();
        deputies.called(key(0));
        task(0).runs = false;
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.WAITS, "", now));
        minutes(40);
        assertThat(sent).as("it waits").hasSize(1);
        assertThat(words()).as("and the person has to go on").contains("Start it again in Porelo");

        listed.put(
                key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.NOT_BACK, "", now));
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
        assertThat(kept().switches()).as("the oldest went first").isEmpty();
        assertThat(kept().on()).as("and it stays switched on").isTrue();
        assertThat(kept().acts().getLast().issue()).isEqualTo("AA" + (DeputyRecord.MOST + 49));
    }

    private static List<PoreloStarts.Refusal> refusals() {
        return List.of(
                new PoreloStarts.Refusal.StartsHeld(List.of()),
                new PoreloStarts.Refusal.VaultLocked(),
                new PoreloStarts.Refusal.NoCertifiedKey("p", "planner/plan-a"),
                new PoreloStarts.Refusal.NotReleased("p", "planner/plan-a", "own"),
                new PoreloStarts.Refusal.Other("Later", List.of(), "words"));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void aRefusedResendKeepsTheKeyOfTheStartThatMayStillMakeItsTask(
            final PoreloStarts.Refusal refused) {
        // Harm: the first Start's task comes up unknown and is never stopped, beside a second one.
        startSlow = true;
        deputies.look();
        refusal = refused;
        minutes(10);
        assertThat(sent).as("sent again after an interval").hasSize(2);
        refusal = null;
        minutes(25);
        comesUp(0);
        startSlow = false;
        minutes(1);

        assertThat(sent.stream().map(each -> each.offered().offer()).distinct())
                .as("the keys the Starts were sent under")
                .hasSize(1);
        assertThat(current().task()).as("the late task is the deputy").isEqualTo("late-1");
        assertThat(running()).isEqualTo(1);
    }

    @Test
    void aResendRefusedUnderAHoldGoesOutAsSoonAsTheHoldIsGone() {
        // Harm: a hold of a minute costs the plan another interval without its deputy.
        startSlow = true;
        deputies.look();
        refusal = new PoreloStarts.Refusal.StartsHeld(List.of());
        minutes(10);
        assertThat(sent).hasSize(2);
        refusal = null;
        minutes(1);
        assertThat(sent).hasSize(3);
        assertThat(key(2)).isEqualTo(key(0));
    }

    @Test
    void theLateTaskOfAStartWithoutAnAnswerIsStoppedThoughItsPlanIsLongOver() {
        // Harm: an image takes longer to build than the interval; its task then runs for ever.
        rules =
                new Work(
                        Map.of(),
                        List.of(),
                        Map.of(DEPUTY.name(), DEPUTY),
                        null,
                        null,
                        new DeputyRules(1, Duration.ofMinutes(1)),
                        rules.watch());
        startSlow = true;
        deputies.look();
        plans.clear();
        minutes(90);
        comesUp(0);
        minutes(1);

        assertThat(stops).containsExactly("late-1");
        assertThat(sent).as("none is started for a plan that is over").hasSize(1);
        assertThat(kept().current()).isNull();
    }

    @Test
    void aStartThatNeverMadeATaskIsLetGoOnceItsPlanIsOver() {
        // Harm: a key nothing stands under keeps the project at work for ever.
        startSlow = true;
        deputies.look();
        plans.clear();
        minutes(24 * 60 + 1);
        assertThat(kept().current()).isNull();
    }

    @Test
    void anEndedPlansDeputyIsStoppedThoughTheWorkRulesHaveASlip() {
        // Harm: a deputy goes on in an ended plan until somebody mends the work rules.
        deputies.look();
        deputies.called(key(0));
        plans.clear();
        rules = slip();
        minutes(1);
        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).hasSize(1);
    }

    @Test
    void aSlipThatHidesTheRoleKeepsTheDeputyAndItsKey() {
        // Harm: a typing error that hides the role gives the deputy's last key away.
        deputies.look();
        rules = slip();
        minutes(1);
        assertThat(held()).as("a deputy that never called").isTrue();
        assertThat(deputies.keepsKey(PLAN)).as("its key is still kept").isTrue();

        rules = rules(DEPUTY);
        deputies.called(key(0));
        rules = slip();
        assertThat(held()).as("one that lives").isFalse();
        minutes(21);
        assertThat(held()).as("one silent for two intervals").isTrue();

        deputies = planner();
        now = now.plus(Duration.ofMinutes(1));
        assertThat(deputies.keepsKey(PLAN)).as("also by a planner begun anew").isTrue();
    }

    @Test
    void aSlipInRulesThatNeverHadADeputyHoldsNothing() {
        // Harm: a typing error keeps back keys of a project that has no deputies.
        switched(PLAN, false);
        rules = slip();
        deputies.look();
        minutes(1);
        assertThat(held()).isFalse();
        assertThat(deputies.keepsKey(PLAN)).isFalse();
    }

    @Test
    void aCallIsNewerEvidenceThanAListReadBeforeIt() {
        // Harm: a deputy at work is told as one that does not run until the list is read again.
        deputies.look();
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.WAITS, "", now));
        seconds(5);
        assertThat(standing()).as("before its first call").isNotEqualTo(DeputyState.Kind.RUNNING);

        final int before = shown;
        now = now.plusSeconds(1);
        deputies.called(key(0));
        assertThat(standing()).as("with its first call").isEqualTo(DeputyState.Kind.RUNNING);
        assertThat(shown).as("and the windows are told").isEqualTo(before + 1);

        now = now.plusSeconds(1);
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.WAITS, "", now));
        assertThat(standing())
                .as("a list read after its last call counts again")
                .isNotEqualTo(DeputyState.Kind.RUNNING);
    }

    private DeputyState.Kind standing() {
        return deputies.state(PLAN, true).kind();
    }

    @Test
    void aDeputyPoreloListsAsWaitingAfterARestartOfTheHostIsNotLive() {
        // Harm: for two intervals groups start with a deputy that does not run.
        deputies.look();
        deputies.called(key(0));
        now = now.plus(Duration.ofHours(8));
        task(0).runs = false;
        deputies = planner();
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.WAITS, "", now));
        assertThat(held()).as("before the first look").isTrue();
        deputies.look();
        assertThat(words()).contains("Start it again in Porelo");

        task(0).runs = true;
        listed.put(key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.RUNS, "", now));
        deputies.called(key(0));
        seconds(1);
        assertThat(held()).as("once it runs again").isFalse();
    }

    /** An agent's usage limit is reached. */
    private void limited(final String agent) {
        holds.usageOnReads(
                new PlanHolds.Usage.Read(List.of(new PlanHolds.Limit(agent, "provider", null))));
    }

    @Test
    void aSilentDeputyIsReplacedThoughAnotherAgentIsAtItsLimit() {
        // Harm: a plan stands still for hours for a limit that has nothing to do with its deputy.
        deputies.look();
        deputies.called(key(0));
        listed.put(
                key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.RUNS, "codex", now));
        limited("claude");
        minutes(22);
        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).hasSize(2);
    }

    @Test
    void theLimitOfTheAgentTheRulesNameDecidesWhetherASilentDeputyIsReplaced() {
        // Harm: the person names another agent as the deputy's own is at its limit, and it waits
        // on.
        deputies.look();
        deputies.called(key(0));
        listed.put(
                key(0), new DeputyTasks.Listed(null, DeputyTasks.AfterRestart.RUNS, "claude", now));
        rules = naming("codex", "gpt-5.6-terra");
        limited("codex");
        minutes(22);
        assertThat(stops).as("the agent named is at its limit").isEmpty();
        limited("claude");
        minutes(1);
        assertThat(stops).as("only the agent before is").containsExactly("deputy-1");
        assertThat(sent.getLast().offered().task().agent()).isEqualTo("codex");
    }

    @Test
    void anAgentNamedLaterHoldsFromTheNextStartAndTheRunningDeputyGoesOn() {
        // Harm: a deputy at work is stopped for a changed word, or a later one never takes it.
        deputies.look();
        deputies.called(key(0));
        assertThat(sent.getFirst().offered().task().agent()).isEmpty();
        rules = naming("claude", "claude-opus-5-5");
        minutes(15);
        assertThat(stops).as("the deputy that runs").isEmpty();
        assertThat(sent).hasSize(1);
        minutes(7);
        assertThat(sent).as("replaced once silent").hasSize(2);
        assertThat(sent.getLast().offered().task().agent()).isEqualTo("claude");
        assertThat(sent.getLast().offered().task().model()).isEqualTo("claude-opus-5-5");
    }

    @Test
    void aStartSentAgainUnderItsKeyNamesTheAgentTheRulesNameNow() {
        // Harm: a Start without an answer is repeated without the agent the person named since.
        startSlow = true;
        deputies.look();
        rules = naming("claude", "claude-opus-5-5");
        minutes(10);
        assertThat(sent).hasSize(2);
        assertThat(key(1)).isEqualTo(key(0));
        assertThat(sent.getLast().offered().task().agent()).isEqualTo("claude");
    }

    /** The rules with the deputy's agent and model named. */
    private Work naming(final String agent, final String model) {
        return new Work(
                Map.of(),
                List.of(),
                Map.of(DEPUTY.name(), DEPUTY),
                null,
                null,
                new DeputyRules(1, Duration.ofMinutes(10), agent, model),
                rules.watch());
    }

    @Test
    void aSilentDeputyWhoseAgentPoreloDoesNotNameIsReplacedUnderALimit() {
        // Harm: a deputy nobody can judge the limit of is waited for without an end.
        deputies.look();
        deputies.called(key(0));
        limited("claude");
        minutes(22);
        assertThat(stops).containsExactly("deputy-1");
    }

    /** A Start without an answer whose key Porelo refuses as used, though no task is found. */
    private void keyUsed(final PoreloStarts.UsedKey stands) {
        usedKey = stands;
        startSlow = true;
        deputies.look();
        refusal =
                new PoreloStarts.Refusal.CallerKeyUsed(
                        "box-1", Instant.parse("2026-01-01T00:00:00Z"), true);
        minutes(10);
        assertThat(sent).as("sent again under its key").hasSize(2);
        assertThat(key(1)).isEqualTo(key(0));
    }

    @Test
    void aKeyThatAStartWithoutATaskUsedUpIsGivenUpForANewOne() {
        // Harm: the same refused Start goes out each interval for ever, and the plan is held
        // without a reason.
        keyUsed(new PoreloStarts.UsedKey.Free());
        assertThat(words()).as("the person learns why").contains("failed and used its key");
        refusal = null;
        startSlow = false;
        minutes(9);
        assertThat(sent).as("not before an interval passed").hasSize(2);
        minutes(1);
        assertThat(sent).hasSize(3);
        assertThat(key(2)).as("under a new key").isNotEqualTo(key(0));
        assertThat(running()).isEqualTo(1);
    }

    @Test
    void whatAFailedStartLeftIsNamedToThePerson() {
        // Harm: a stopped task stands in Porelo and nobody is told of it.
        keyUsed(new PoreloStarts.UsedKey.Kept("the stopped task box-1 was not removed"));
        assertThat(words()).contains("the stopped task box-1 was not removed");
        assertThat(kept().current()).isNull();
    }

    @Test
    void aUsedKeyWhoseTaskRanAndIsGoneEndsThatDeputy() {
        // Harm: a deputy that ran and was removed is asked for again without an end.
        keyUsed(new PoreloStarts.UsedKey.Ran("box-1"));
        assertThat(current().task()).isEqualTo("box-1");
        refusal = null;
        startSlow = false;
        minutes(10);
        assertThat(sent).hasSize(3);
        assertThat(key(2)).isNotEqualTo(key(0));
    }

    @Test
    void aUsedKeyWhoseStartMayStillBeUnderWayIsKept() {
        // Harm: a second deputy starts beside the one that is just coming up.
        keyUsed(new PoreloStarts.UsedKey.Unsettled());
        minutes(20);
        comesUp(0);
        minutes(1);
        assertThat(sent.stream().map(each -> each.offered().offer()).distinct()).hasSize(1);
        assertThat(current().task()).isEqualTo("late-1");
    }

    @Test
    void aDeadDeputyIsReplacedThoughTheClockWasSetBack() {
        // Harm: a clock set back by a day keeps a dead deputy live for that day, and its plan
        // starts groups that nobody answers.
        deputies.look();
        deputies.called(key(0));
        now = now.minus(Duration.ofHours(24));
        observed.seen();
        deputies.look();
        assertThat(stops).as("the step itself is no silence").isEmpty();
        assertThat(held()).isFalse();
        minutes(20);
        assertThat(stops).as("two intervals seen from the step on").isEmpty();
        minutes(1);
        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).hasSize(2);
    }

    @Test
    void aSmallStepBackOfTheClockIsNoSilence() {
        // Harm: a clock corrected by half a minute stops a deputy that has just called.
        deputies.look();
        minutes(60 / 4);
        deputies.called(key(0));
        now = now.minusSeconds(30);
        observed.seen();
        deputies.look();
        minutes(19);
        assertThat(stops).isEmpty();
        assertThat(held()).isFalse();
    }

    @Test
    void aStartIsDueAnIntervalAfterTheClockWasSetBack() {
        // Harm: no deputy starts until the clock caught up with the last Start.
        startSlow = true;
        deputies.look();
        now = now.minus(Duration.ofHours(24));
        observed.seen();
        deputies.look();
        minutes(9);
        assertThat(sent).hasSize(1);
        minutes(1);
        assertThat(sent).hasSize(2);
    }

    @Test
    void aLockedVaultSendsNoStartAndLeavesASilentDeputyStanding() {
        // Harm: a deputy is stopped while no new one can start, or each look sends a Start that
        // Porelo must refuse.
        vaultLocked = true;
        minutes(3);
        assertThat(sent).isEmpty();
        assertThat(held()).isTrue();
        vaultLocked = false;
        minutes(1);
        assertThat(sent).as("at once after the unlock").hasSize(1);

        deputies.called(key(0));
        vaultLocked = true;
        minutes(40);
        assertThat(stops).isEmpty();
        assertThat(held()).isTrue();
        vaultLocked = false;
        minutes(1);
        assertThat(stops).containsExactly("deputy-1");
        assertThat(sent).hasSize(2);
    }
}
