package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.deputy.DeputyWrites;
import org.fuin.porelo.planner.core.deputy.LiveDeputy;
import org.fuin.porelo.planner.core.deputy.PlanAssistants;
import org.fuin.porelo.planner.core.deputy.PlanDeputies;
import org.fuin.porelo.planner.core.deputy.PlanTaskUsage;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.porelo.FakeStartsHolds;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.SignInLooks;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.porelo.TaskStops;
import org.fuin.porelo.planner.core.watch.ObservedTime;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The start, the life and the end of each plan's own assistant, over a Porelo in memory. */
class PlanAssistantsTest {

    private static final String PLAN = "plan-a";

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH));

    /** One task Porelo keeps, by the key of its Start. */
    private static final class Kept {
        final String container;
        boolean runs = true;

        Kept(final String container) {
            this.container = container;
        }
    }

    /** The first pause before a start is tried again though nobody signed in. */
    private static final java.time.Duration FIRST_PAUSE = java.time.Duration.ofMinutes(1);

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

    private final Map<String, PlanDeputies.Standing> plans = new TreeMap<>();

    private final WorkRunSupport.Memory record = new WorkRunSupport.Memory();

    private final FakePlanCodec codec = new FakePlanCodec();

    private final DeputyWrites writes = new DeputyWrites(record, codec);

    private final List<String> told = new ArrayList<>();

    private Work rules = rules(ASSISTANT);

    private PlanTaskUsage.Standing usage = PlanTaskUsage.Standing.UNDER;

    private int keys = 5;

    /** Whether the plans were released just now, so their first keys may still come. */
    private boolean keysToCome;

    /** The releases of the keys left, none for keys that fit every start. */
    private List<KeyStocks.Release> released = List.of();

    /** Happens while the assistant is judged, between its last sign of life and its stop. */
    private Runnable meanwhile = () -> {};

    private ReleaseRepositories wanted = ReleaseRepositories.NONE;

    private PoreloStarts.@Nullable Refusal refusal;

    /** What Porelo says of the agents' sign-ins, and how often it was asked. */
    private SignInLooks.Look signIns = new SignInLooks.Look.Answered(Map.of());

    private int looks;

    private ObservedTime observed = new ObservedTime(clock);

    private PlanAssistants assistants = planner();

    PlanAssistantsTest() {
        plans.put(PLAN, PlanDeputies.Standing.RUNNING);
    }

    private static Work rules(final Role role) {
        return new Work(Map.of(), List.of(), Map.of(role.name(), role), null);
    }

    /** The planner, begun anew over the same record and the same Porelo. */
    private PlanAssistants planner() {
        observed = new ObservedTime(clock);
        return new PlanAssistants(
                new PlanDeputies.Project(
                        "p",
                        () -> plans,
                        plan -> "Round 14",
                        () -> rules,
                        () -> "own",
                        () -> false,
                        plan -> keysToCome,
                        writes),
                new PlanDeputies.Porelo(
                        new PoreloStarts() {
                            @Override
                            public Outcome start(final Offer offer) {
                                return PlanAssistantsTest.this.start(offer);
                            }

                            @Override
                            public UsedKey usedKey(
                                    final String project,
                                    final String key,
                                    final Refusal.CallerKeyUsed used) {
                                throw new AssertionError("no key is used twice");
                            }
                        },
                        this::find,
                        new RunStops(this::find, this::stop),
                        new KeyStocks() {
                            @Override
                            public StockLeft left(final String project, final String purpose) {
                                assertThat(purpose).as("the stock").startsWith("planner/plan-");
                                return new StockLeft.Count(keys, released);
                            }

                            @Override
                            public EndStock end(final String project, final String purpose) {
                                throw new AssertionError("an assistant ends no stock");
                            }
                        },
                        new FakeStartsHolds(),
                        (project, key) -> null,
                        (project, role) -> {
                            meanwhile.run();
                            return null;
                        },
                        new SignInAsks(
                                () -> {
                                    looks++;
                                    return signIns;
                                },
                                FIRST_PAUSE,
                                java.time.Duration.ofMinutes(5))),
                new PlanAssistants.Plans() {
                    @Override
                    public PlanTaskUsage.Standing usage(final String plan, final String model) {
                        return usage;
                    }

                    @Override
                    public ReleaseRepositories wanted(final String plan) {
                        return wanted;
                    }
                },
                new LiveDeputy(observed, clock),
                clock,
                told::add);
    }

    private PoreloStarts.Outcome start(final PoreloStarts.Offer offer) {
        sent.add(offer);
        if (refusal != null) {
            return new PoreloStarts.Outcome.Refused(refusal);
        }
        final Kept task = new Kept("assistant-" + sent.size());
        porelo.put(offer.offered().offer(), task);
        return new PoreloStarts.Outcome.Started(task.container);
    }

    private TaskLookup.Found find(final String project, final String key) {
        final Kept task = porelo.get(key);
        return task == null
                ? new TaskLookup.Found.NotFound()
                : new TaskLookup.Found.Task(
                        task.container,
                        task.runs ? TaskLookup.State.RUNNING : TaskLookup.State.ENDED);
    }

    private TaskStops.Outcome stop(final String project, final String container) {
        stops.add(container);
        porelo.values().stream()
                .filter(task -> task.container.equals(container))
                .forEach(task -> task.runs = false);
        return new TaskStops.Outcome.Stopped();
    }

    /** Lets time go by as the planner sees it, looking once a minute. */
    private void minutes(final int count) {
        for (int each = 0; each < count; each++) {
            now = now.plusSeconds(60);
            observed.seen();
            assistants.look();
        }
    }

    private String key(final int start) {
        return sent.get(start).offered().offer();
    }

    private static ReleaseRepositories keysOf(final int own) {
        return new ReleaseRepositories(Map.of("own", own), false, true);
    }

    @Test
    void eachOfTwoPlansHasOneAssistantOfItsOwnAlsoAfterARestart() {
        // Harm: a plan is watched by nobody, or by two that answer the person against each other.
        plans.put("plan-b", PlanDeputies.Standing.RUNNING);
        assistants.look();
        minutes(1);
        assistants = planner();
        for (int each = 0; each < 3; each++) {
            // Past the time in which no second one would start anyway.
            assistants.called(key(0));
            assistants.called(key(1));
            minutes(9);
        }
        assertThat(record.value.assistants().values())
                .as("the assistants found again")
                .allSatisfy(kept -> assertThat(kept.current()).isNotNull());
        assertThat(stops).as("none is stopped").isEmpty();

        assertThat(sent)
                .as("the stocks the assistants drew from")
                .extracting(PoreloStarts.Offer::certifiedAhead)
                .containsExactly("planner/plan-a", "planner/plan-b");
        assertThat(record.value.assistants().keySet())
                .as("the plans with an assistant kept")
                .containsExactlyInAnyOrder(PLAN, "plan-b");
        assertThat(record.value.deputies()).as("none is kept as a deputy").isEmpty();
        assertThat(PlanTaskKeys.ASSISTANT.names(PLAN, key(0)))
                .as("the key names its plan")
                .isTrue();
        assertThat(PlanTaskKeys.ASSISTANT.names("plan", key(0))).as("and no other one").isFalse();
    }

    @Test
    void withoutARoleThatPlansNoAssistantStarts() {
        // Harm: a project that wants no assistant pays for one.
        rules = rules(AUTHOR);
        assistants.look();

        assertThat(sent).as("starts").isEmpty();
        assertThat(told).as("nothing is missing").isEmpty();
    }

    @Test
    void theAssistantsOfTwoPlansWaitForTheSignInOfTheirAgentWithOneLookForBoth() {
        // Harm: each plan's assistant is sent to Start at every look though its agent is not
        // signed in, and Porelo reads the vault once a plan.
        plans.put("plan-b", PlanDeputies.Standing.RUNNING);
        refusal = new PoreloStarts.Refusal.SignInNeeded("claude");
        signIns = new SignInLooks.Look.Answered(Map.of("claude", SignInLooks.State.SIGNED_OUT));
        assistants.look();
        assertThat(sent).as("the first try answers for both").hasSize(1);
        assertThat(looks).as("nobody waited before").isZero();
        minutes(2);

        assertThat(sent).as("no Start while the agent is not signed in").hasSize(1);
        assertThat(looks).as("one look a pass for both").isEqualTo(2);
        assertThat(told)
                .as("the log names the wait of each plan once")
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).contains("claude", "sign-in"));

        refusal = null;
        signIns = new SignInLooks.Look.Answered(Map.of());
        minutes(1);

        assertThat(sent).as("each starts by itself after the sign-in").hasSize(3);
        assertThat(porelo).as("one assistant for each plan").hasSize(2);
    }

    @Test
    void nothingIsToldOfAnAssistantWhoseFirstKeysAreStillCertified() {
        // Harm: the log warns of missing keys after each release, though they are being certified.
        keys = 0;
        keysToCome = true;
        assistants.look();
        assertThat(told).as("while its first keys may still come").isEmpty();
        keysToCome = false;
        assistants.look();
        assertThat(told).as("once none came").singleElement().asString().contains("no certified");
    }

    @Test
    void theLastKeysStayForTheWorkAndTheDeputy() {
        // Harm: an issue of the plan cannot start, as the assistant drew the key kept for it.
        keys = 3;
        wanted = keysOf(3);
        assistants.look();
        minutes(2);
        assertThat(sent).as("no key to spare").isEmpty();
        assertThat(told).as("told once in the log").singleElement().asString().contains(PLAN);

        keys = 4;
        minutes(1);
        assertThat(sent).as("one more than they want").hasSize(1);
    }

    @Test
    void noAssistantStartsWhileWhatTheWorkWantsIsNotKnown() {
        // Harm: without a board the assistant draws a key an issue waits for.
        wanted = ReleaseRepositories.UNKNOWN;
        assistants.look();
        assertThat(sent).as("starts").isEmpty();
    }

    @Test
    void aPlanAtItsBoundStartsNoAssistantAndKeepsTheOneThatRuns() {
        // Harm: a plan whose tokens are spent spends more on being watched, or loses the one task
        // that tells the person so.
        usage = PlanTaskUsage.Standing.REACHED;
        assistants.look();
        assertThat(sent).as("at the bound").isEmpty();
        usage = PlanTaskUsage.Standing.UNMEASURED;
        minutes(1);
        assertThat(sent).as("before the usage was measured").isEmpty();

        usage = PlanTaskUsage.Standing.UNDER;
        minutes(1);
        assertThat(sent).as("under it").hasSize(1);
        usage = PlanTaskUsage.Standing.REACHED;
        assistants.called(key(0));
        minutes(15);
        assertThat(stops).as("the one that runs goes on").isEmpty();
    }

    @Test
    void aSilentAssistantIsReplacedOnceAndThePlansEventsSaySo() {
        // Harm: an assistant that hangs watches nothing for the rest of the plan, unseen.
        assistants.look();
        assistants.called(key(0));
        minutes(19);
        assertThat(stops).as("within two intervals").isEmpty();
        minutes(3);

        assertThat(stops).as("after two").containsExactly("assistant-1");
        assertThat(sent).as("replaced once").hasSize(2);
        assertThat(key(1)).as("under a key of its own").isNotEqualTo(key(0));
        final List<PlanStore.Line> events =
                Objects.requireNonNull(record.value.planEvents().get(PLAN));
        assertThat(events).as("the plan's events").hasSize(1);
        final PlanEvent stop = codec.event(events.getFirst().line());
        assertThat(stop.kind()).as("what happened").isEqualTo(EventKind.TASK_STOPPED);
        assertThat(stop.reason().code()).as("why").isEqualTo("ASSISTANT_SILENT");
    }

    @Test
    void anAssistantThatCallsWhileItIsJudgedSilentGoesOn() {
        // Harm: an assistant that just answered the person is stopped as silent.
        assistants.look();
        assistants.called(key(0));
        minutes(19);
        meanwhile = () -> assistants.called(key(0));
        minutes(3);

        assertThat(stops).as("stops").isEmpty();
        assertThat(sent).as("starts").hasSize(1);
    }

    @Test
    void aKeyThatAloneFitsTheWorkOfAnotherRepositoryIsLeftToIt() {
        // Harm: the assistant draws a key released for two repositories, and an issue of the
        // second one waits for a key.
        final KeyStocks.Release both = new KeyStocks.Release(Set.of("own", "app"), false);
        final KeyStocks.Release own = new KeyStocks.Release(Set.of("own"), false);
        keys = 4;
        released = List.of(both, both, own, own);
        wanted = new ReleaseRepositories(Map.of("app", 2, "own", 1), false, true);
        assistants.look();
        assertThat(sent).as("two keys fit the two tasks of the second repository").isEmpty();

        keys = 5;
        released = List.of(both, both, both, own, own);
        minutes(1);
        assertThat(sent).as("one more than they want").hasSize(1);
    }

    @Test
    void anAssistantJudgedBeforeTheDeputyWasSwitchedOnIsNotOrderedAfterIt() {
        // Harm: the assistant takes the last key, and the deputy the person just asked for never
        // comes.
        meanwhile =
                () -> {
                    if (!DeputyRecord.of(record.value, PLAN).on()) {
                        writes.switched(PLAN, true, now, work -> {});
                    }
                };
        assistants.look();
        assertThat(sent).as("judged without the deputy's keys").isEmpty();

        minutes(1);
        assertThat(sent).as("judged anew").hasSize(1);
    }

    @Test
    void anAssistantThatCallsGoesOn() {
        // Harm: an assistant at work is stopped in the middle of an answer to the person.
        assistants.look();
        for (int each = 0; each < 6; each++) {
            assistants.called(key(0));
            minutes(15);
        }
        assertThat(stops).as("stops").isEmpty();
        assertThat(sent).as("starts").hasSize(1);
    }

    @Test
    void anEndedPlansAssistantIsStoppedAlsoAfterARestart() {
        // Harm: an assistant of a plan long over goes on spending tokens.
        assistants.look();
        final PlanDeputy.Current kept =
                Objects.requireNonNull(
                        Objects.requireNonNull(record.value.assistants().get(PLAN)).current());
        assertThat(kept.role()).as("the role it was started with").isEqualTo(ASSISTANT);
        plans.clear();
        assistants = planner();
        minutes(1);

        assertThat(stops).as("stops").containsExactly("assistant-1");
        assertThat(sent).as("no other one starts").hasSize(1);
    }
}
