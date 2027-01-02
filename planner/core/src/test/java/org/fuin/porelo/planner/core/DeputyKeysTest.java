package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.deputy.DeputyKeys;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The keys a release has to hold for a plan's deputy. */
class DeputyKeysTest {

    private static final Work RULES =
            new Work(
                    Map.of(),
                    List.of(),
                    Map.of(
                            "deputy",
                            new Role(
                                    "deputy",
                                    Role.End.HANDS_BACK_RESULT,
                                    Role.Workspace.NONE,
                                    false,
                                    true,
                                    List.of(Role.Right.REPORT, Role.Right.DECIDE))),
                    null);

    // Harm: a plan of a night runs out of keys for its deputy and stands still until the morning.
    @Test
    void aDeputyTakesAKeyForEachOfItsRunsUntilThePlanEnds() {
        final Duration interval = Duration.ofMinutes(10);
        assertThat(DeputyKeys.starts(Duration.ZERO, interval)).isEqualTo(1);
        assertThat(DeputyKeys.starts(interval, interval)).isEqualTo(1);
        assertThat(DeputyKeys.starts(Duration.ofHours(4), interval))
                .as("one more right before the certificate's end")
                .isEqualTo(2);
        assertThat(DeputyKeys.starts(Duration.ofHours(4).plusSeconds(1), interval)).isEqualTo(2);
        assertThat(DeputyKeys.starts(Duration.ofHours(12), interval)).isEqualTo(4);
    }

    // Harm: the keys are released for the plan's repositories alone, and Porelo refuses the deputy.
    @Test
    void aDraftNamesThemInTheProjectsOwnRepository() {
        final PlanReleases.DraftRelease alone =
                new PlanReleases.DraftRelease(
                        2,
                        1,
                        4,
                        0,
                        0,
                        new ReleaseRepositories(Map.of("other", 3), false, true),
                        List.of(),
                        List.of());

        final PlanReleases.DraftRelease both = DeputyKeys.added(alone, RULES, "own");

        assertThat(both.deputyStarts()).as("its starts in 12 hours").isEqualTo(4);
        assertThat(both.assistantStarts()).as("no assistant is named").isZero();
        assertThat(List.of(both.firstTasks(), both.heldBack(), both.laterTasks()))
                .as("the issues' own tasks")
                .containsExactly(2, 1, 4);
        assertThat(both.repositories().wanted()).isEqualTo(Map.of("other", 3, "own", 4));
        assertThat(DeputyKeys.added(alone, RULES, null).repositories().known()).isFalse();
        assertThat(DeputyKeys.added(alone, new Work(Map.of(), List.of(), Map.of(), null), "own"))
                .as("no deputy role")
                .isEqualTo(alone);
    }

    // Harm: the stock is topped up without the deputy, and the plan stands still at its next start.
    @Test
    void aRunningPlanStillNeedsAKeyForEachRunLeftAndOneIsAlwaysKept() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final Plan plan = plan(now);
        final PlanDeputy runs =
                PlanDeputy.NONE
                        .switched(true, Instant.EPOCH)
                        .ordered(new PlanDeputy.Current("key", RULES.roles().get("deputy"), now))
                        .running("task", now);

        assertThat(DeputyKeys.wanted(plan, PlanDeputy.NONE, RULES, "own", now).wanted())
                .isEqualTo(Map.of("own", 4));
        assertThat(DeputyKeys.wanted(plan, runs, RULES, "own", now).wanted())
                .as("the one that runs drew its key")
                .isEqualTo(Map.of("own", 3));
        assertThat(
                        DeputyKeys.wanted(plan, runs, RULES, "own", now.plus(Duration.ofHours(8)))
                                .wanted())
                .isEqualTo(Map.of("own", 1));
    }

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    private static final Snapshot NEW = new Snapshot(0, Map.of());

    /** The rules with both roles. */
    private static final Work BOTH =
            new Work(
                    Map.of(),
                    List.of(),
                    Map.of("assistant", ASSISTANT, "deputy", RULES.roles().get("deputy")),
                    null);

    private static final Work ASSISTANT_ALONE =
            new Work(Map.of(), List.of(), Map.of("assistant", ASSISTANT), null);

    // Harm: a plan is released without the keys of its assistant, which then never starts, or takes
    // the keys of an issue.
    @Test
    void aDraftNamesTheAssistantsKeysTooAlsoWhereNoDeputyIsNamed() {
        final PlanReleases.DraftRelease alone =
                new PlanReleases.DraftRelease(
                        2, 1, 4, 0, 0, ReleaseRepositories.NONE, List.of(), List.of());

        final PlanReleases.DraftRelease both = DeputyKeys.added(alone, BOTH, "own");
        assertThat(both.deputyStarts()).as("the deputy's").isEqualTo(4);
        assertThat(both.assistantStarts()).as("the assistant's").isEqualTo(4);
        assertThat(both.repositories().wanted()).as("the keys").isEqualTo(Map.of("own", 8));

        final PlanReleases.DraftRelease one = DeputyKeys.added(alone, ASSISTANT_ALONE, "own");
        assertThat(one.deputyStarts()).as("without a deputy").isZero();
        assertThat(one.assistantStarts()).as("its starts").isEqualTo(4);
        assertThat(one.repositories().wanted()).as("its keys").isEqualTo(Map.of("own", 4));
    }

    // Harm: a running plan is topped up without its assistant's keys, so its last ones go to it.
    @Test
    void aRunningPlansStockWantsTheAssistantsKeysToo() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final PlanDeputy runs =
                PlanDeputy.NONE
                        .switched(true, Instant.EPOCH)
                        .ordered(new PlanDeputy.Current("key", ASSISTANT, now))
                        .running("task", now);
        final Snapshot started = NEW.withAssistants(Map.of("plan-1", runs));

        assertThat(DeputyKeys.wanted(plan(now), NEW, BOTH, "own", now).wanted())
                .as("three runs of each in nine hours, and the last one's place")
                .isEqualTo(Map.of("own", 8));
        assertThat(DeputyKeys.wanted(plan(now), started, BOTH, "own", now).wanted())
                .as("the assistant that runs drew its key")
                .isEqualTo(Map.of("own", 7));
        assertThat(DeputyKeys.wanted(plan(now), started, ASSISTANT_ALONE, "own", now).wanted())
                .as("without a deputy")
                .isEqualTo(Map.of("own", 3));
    }

    // Harm: the assistant draws the key an issue of the plan or the plan's deputy waits for.
    @Test
    void theOpenWorkAndTheDeputyComeBeforeTheAssistant() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        f.order();
        final Run run = Objects.requireNonNull(f.record.value.runs().get("ST1"));
        final Work work = f.store.rules.current();
        final Map<String, Role> roles = new HashMap<>(work.roles());
        roles.putAll(BOTH.roles());
        final Work both = new Work(work.rules(), List.of(), roles, null);
        final int waiting =
                ReleaseRepositories.of(of(run, "plan-1"), f.store.board(), both)
                        .wanted()
                        .values()
                        .stream()
                        .mapToInt(Integer::intValue)
                        .sum();
        assertThat(waiting).as("the run's tasks that wait for a key").isPositive();

        final Snapshot record =
                new Snapshot(1, Map.of("ST1", of(run, "plan-1"), "ST2", of(run, "plan-2")))
                        .withDeputies(
                                Map.of("plan-1", PlanDeputy.NONE.switched(true, Instant.EPOCH)));
        assertThat(
                        DeputyKeys.beforeAssistant(plan(now), record, f.store.board(), both, now)
                                .wanted()
                                .values()
                                .stream()
                                .mapToInt(Integer::intValue)
                                .sum())
                .as("the plan's own waiting tasks and four deputies")
                .isEqualTo(waiting + 4);
        assertThat(
                        DeputyKeys.beforeAssistant(
                                        plan(now),
                                        record.withDeputies(Map.of()),
                                        f.store.board(),
                                        both,
                                        now)
                                .wanted()
                                .values()
                                .stream()
                                .mapToInt(Integer::intValue)
                                .sum())
                .as("no key is kept for a deputy that is switched off")
                .isEqualTo(waiting);
    }

    // Harm: a plan nobody certifies keys for is said to start for ever, or one just released to
    // have used its keys up.
    @Test
    void firstKeysMayComeForAPollingPeriodAfterTheReleaseUntilATaskDrewOne() {
        final Instant now = Instant.parse("2026-12-20T20:00:00Z");
        final Duration wait = Duration.ofMinutes(3);
        final Plan plan = plan(now);
        assertThat(DeputyKeys.firstToCome(plan, NEW, wait, now)).as("just released").isTrue();
        assertThat(DeputyKeys.firstToCome(plan, NEW, wait, now.plus(wait)))
                .as("a polling period later")
                .isFalse();

        final PlanDeputy ordered =
                PlanDeputy.NONE
                        .switched(true, now)
                        .ordered(
                                new PlanDeputy.Current(
                                        "key",
                                        Objects.requireNonNull(BOTH.roles().get("deputy")),
                                        now));
        assertThat(
                        DeputyKeys.firstToCome(
                                plan, NEW.withDeputies(Map.of("plan-1", ordered)), wait, now))
                .as("ordered, without a task")
                .isTrue();
        assertThat(
                        DeputyKeys.firstToCome(
                                plan,
                                NEW.withDeputies(Map.of("plan-1", ordered.running("box", now))),
                                wait,
                                now))
                .as("the deputy drew one")
                .isFalse();

        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        f.order();
        final Run run = Objects.requireNonNull(f.record.value.runs().get("ST1"));
        assertThat(
                        DeputyKeys.firstToCome(
                                plan, new Snapshot(1, Map.of("ST1", of(run, "plan-1"))), wait, now))
                .as("no offer started")
                .isTrue();
        final Run started = of(run, "plan-1", "box");
        assertThat(DeputyKeys.firstToCome(plan, new Snapshot(1, Map.of("ST1", started)), wait, now))
                .as("an offer's task drew one")
                .isFalse();
    }

    /** The run as a run of the plan given, its tasks started by the planner without a press. */
    private static Run of(final Run r, final String plan) {
        return of(r, plan, null);
    }

    private static Run of(final Run r, final String plan, final @Nullable String started) {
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
                r.offers().stream().map(offer -> unattended(offer, started)).toList(),
                r.issues(),
                r.stopped(),
                r.halted(),
                r.pending(),
                r.places(),
                r.placeOffers(),
                r.heldBack());
    }

    private static Offer unattended(final Offer o, final @Nullable String started) {
        final WorkOrder.Task task = o.arguments();
        return new Offer(
                o.id(),
                new WorkOrder.Task(
                        task.repository(),
                        task.issues(),
                        task.role(),
                        task.agent(),
                        task.model(),
                        task.effort(),
                        "UNATTENDED",
                        task.prompt()),
                o.binding(),
                started == null ? o.status() : "STARTED",
                started == null ? o.task() : started,
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework(),
                o.startRefusal(),
                o.claim(),
                o.judged());
    }

    private static Plan plan(final Instant now) {
        return new Plan(
                "plan-1",
                PlanState.RUNNING,
                1,
                now,
                new Scope(List.of()),
                new Bounds(now.plus(Duration.ofHours(9)), 600_000_000L, Map.of(), Map.of()),
                Inputs.EMPTY,
                List.of(),
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }
}
