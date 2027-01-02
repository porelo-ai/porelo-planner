package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A task acts on a plan by the offer its key names, never by its name or on another plan. */
class TaskRoleTest {

    private static final String KEY_A = "11111111-1111-4111-8111-111111111111";

    private static final String KEY_B = "22222222-2222-4222-8222-222222222222";

    private static final String TASK_A = "task-AA1";

    private static final String TASK_B = "task-AA2";

    private static final String BY_HAND = "33333333-3333-4333-8333-333333333333";

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private static final Ended ENDED =
            new Ended("2026-01-01T01:00:00Z", true, "", "", 0, List.of());

    @Test
    void aTaskOfThePlanPassesWithItsRoleAndRun() {
        final TaskRole found =
                TaskRole.inPlan(work(null), TASK_A, KEY_A, "plan-a", Role.Right.DECIDE);
        assertThat(found).isEqualTo(new TaskRole(KEY_A, DEPUTY, "run-AA1", "plan-a"));
    }

    // Harm: a plan's own deputy, which stands in no run, may answer nothing, or the one it replaced
    // goes on answering beside it.
    @Test
    void aPlansDeputyIsFoundByItsKeyUntilItIsStopped() {
        final PlanDeputy ordered =
                PlanDeputy.NONE
                        .switched(true, Instant.EPOCH)
                        .ordered(new PlanDeputy.Current(BY_HAND, DEPUTY, Instant.EPOCH));
        final Snapshot runs = work(null).withDeputies(Map.of("plan-a", ordered));
        assertThat(TaskRole.inPlan(runs, "any", BY_HAND, "plan-a", Role.Right.DECIDE))
                .isEqualTo(new TaskRole(BY_HAND, DEPUTY, null, "plan-a"));
        refused("NotThisPlan", () -> TaskRole.inPlan(runs, "any", BY_HAND, "plan-b", null));
        refused("NotThisPlan", () -> TaskRole.inPlan(runs, "any", "older-key", "plan-a", null));

        final Snapshot stopped =
                work(null)
                        .withDeputies(
                                Map.of(
                                        "plan-a",
                                        ordered.stopping(PlanDeputy.Why.SILENT, Instant.EPOCH)));
        refused("NotThisPlan", () -> TaskRole.inPlan(stopped, "any", BY_HAND, "plan-a", null));
    }

    // Harm: the deputy of one plan answers and stops tasks in another.
    @Test
    void aTaskOfAnotherPlanIsRefused() {
        refused("NotThisPlan", () -> TaskRole.inPlan(work(null), TASK_A, KEY_A, "plan-b", null));
        refused("NotThisPlan", () -> TaskRole.inPlan(work(null), TASK_B, KEY_B, "plan-a", null));
    }

    // Harm: a task a person started by hand, or one bearing an ended task's name, takes its rights.
    @Test
    void aTaskWithoutAKeyOrWithAKeyNoOfferOfThePlanHasIsRefused() {
        refused("NotThisPlan", () -> TaskRole.inPlan(work(null), TASK_A, null, "plan-a", null));
        refused(
                "NotThisPlan",
                () -> TaskRole.inPlan(work(null), TASK_A, "planner/press/x", "plan-a", null));
        refused("NotThisPlan", () -> TaskRole.inPlan(work(null), TASK_A, BY_HAND, "plan-a", null));
    }

    // Harm: a deputy that was replaced goes on deciding beside the new one.
    @Test
    void aTaskWhoseOfferEndedIsRefused() {
        refused("NotThisPlan", () -> TaskRole.inPlan(work(ENDED), TASK_A, KEY_A, "plan-a", null));
    }

    // Harm: a deputy the person stopped, or one of a run taken back, goes on deciding, since such
    // an offer keeps no end.
    @Test
    void aTaskWhoseOfferWasStoppedOrTakenBackIsRefused() {
        for (final String status : List.of("STOPPED", "VOID")) {
            final Snapshot over =
                    snapshot(
                            run(
                                    "plan-a",
                                    "AA1",
                                    RunSaves.withStatus(
                                            offer(KEY_A, "AA1", DEPUTY, null), status)));
            refused("NotThisPlan", () -> TaskRole.inPlan(over, TASK_A, KEY_A, "plan-a", null));
        }
    }

    // Harm: a new task that bears an ended one's name decides by the ended one's open offers.
    @Test
    void aTaskWhoseKeyNamesAnotherTasksOfferIsRefused() {
        refused("NotThisPlan", () -> TaskRole.inPlan(work(null), TASK_B, KEY_A, "plan-a", null));
        refused(
                "NotThisPlan",
                () -> TaskRole.inPlan(work(null), TASK_A, "key-new", "plan-a", null));
    }

    // Harm: a rework, whose task keeps the key of its first start, is refused in its own plan or
    // acts in the plan that built the work.
    @Test
    void aTaskThatRunsAgainWorksForItsOpenOfferAlone() {
        final Snapshot again =
                snapshot(
                        run("plan-a", "AA1", offer(KEY_A, "AA1", DEPUTY, ENDED)),
                        run("plan-b", "AA2", named(TASK_A, offer(KEY_B, "AA2", DEPUTY, null))));
        assertThat(TaskRole.inPlan(again, TASK_A, KEY_A, "plan-b", Role.Right.DECIDE).offer())
                .isEqualTo(KEY_B);
        refused("NotThisPlan", () -> TaskRole.inPlan(again, TASK_A, KEY_A, "plan-a", null));
    }

    // Harm: where two open offers name one task, it is given the plan of either.
    @Test
    void aTaskOfTwoOpenOffersIsRefused() {
        final Snapshot two =
                snapshot(
                        run("plan-a", "AA1", offer(KEY_A, "AA1", DEPUTY, null)),
                        run("plan-b", "AA2", named(TASK_A, offer(KEY_B, "AA2", DEPUTY, null))));
        refused("NotThisPlan", () -> TaskRole.inPlan(two, TASK_A, KEY_A, "plan-a", null));
        refused("NotThisPlan", () -> TaskRole.inPlan(two, TASK_A, KEY_A, "plan-b", null));
    }

    @Test
    void aRoleWithoutTheRightNeededIsRefusedAndPassesWhereNoneIsNeeded() {
        refused(
                "NeedsRight",
                () -> TaskRole.inPlan(work(null), TASK_B, KEY_B, "plan-b", Role.Right.DECIDE));
        assertThat(TaskRole.inPlan(work(null), TASK_B, KEY_B, "plan-b", null).role())
                .isEqualTo(Roles.ANALYST);
    }

    private static void refused(final String name, final ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        WorkRefusal.class, refusal -> assertThat(refusal.name()).isEqualTo(name));
    }

    /** Plan A's run with a deputy's offer, plan B's with an analyst's, and a run of no plan. */
    private static Snapshot work(final @Nullable Ended ended) {
        return snapshot(
                run("plan-a", "AA1", offer(KEY_A, "AA1", DEPUTY, ended)),
                run("plan-b", "AA2", offer(KEY_B, "AA2", Roles.ANALYST, null)),
                run(null, "AA3", offer(BY_HAND, "AA3", DEPUTY, null)));
    }

    private static Snapshot snapshot(final Run... given) {
        final Map<String, Run> runs = new HashMap<>();
        for (final Run run : given) {
            runs.put(RunKeys.of(run), run);
        }
        return new Snapshot(1, runs);
    }

    private static Offer named(final String task, final Offer offer) {
        return new Offer(
                offer.id(),
                offer.arguments(),
                offer.binding(),
                offer.status(),
                task,
                offer.containerId(),
                offer.machine(),
                offer.since(),
                offer.ended(),
                offer.fingerprint(),
                offer.following(),
                offer.deferred(),
                offer.refusal());
    }

    private static Offer offer(
            final String key, final String issue, final Role role, final @Nullable Ended ended) {
        final WorkRule rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.STORY,
                        List.of("AGENT"),
                        "Watch",
                        Map.of("agent", "model"),
                        Map.of(),
                        WorkRule.Result.ANALYSIS,
                        role);
        return new Offer(
                key,
                new WorkOrder.Task(
                        "alpha", List.of(issue), role, "agent", "model", null, "AGENT", "Watch"),
                new NextStep.Binding(
                        "ST1", "alpha", List.of(issue), false, "Analyzing", "AGENT", rule),
                "STARTED",
                "task-" + issue,
                "container-" + issue,
                "workstation",
                "2026-01-01T00:00:00Z",
                ended,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Run run(final @Nullable String plan, final String issue, final Offer offer) {
        return new Run(
                "run-" + issue,
                plan,
                issue,
                "Analyzing",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(offer),
                Map.of(issue, NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    // Harm: a plan's assistant, which stands in no run, may do nothing its right is for, or the one
    // it replaced goes on beside it.
    @Test
    void aPlansAssistantIsFoundByItsKeyUntilItIsStopped() {
        final Role assistant =
                new Role(
                        "assistant",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.PLAN));
        final PlanDeputy ordered =
                PlanDeputy.NONE.ordered(new PlanDeputy.Current(BY_HAND, assistant, Instant.EPOCH));
        final Snapshot runs = work(null).withAssistants(Map.of("plan-a", ordered));
        assertThat(TaskRole.inPlan(runs, "any", BY_HAND, "plan-a", Role.Right.PLAN))
                .as("in its plan")
                .isEqualTo(new TaskRole(BY_HAND, assistant, null, "plan-a"));
        refused("NotThisPlan", () -> TaskRole.inPlan(runs, "any", BY_HAND, "plan-b", null));

        final Snapshot stopped =
                work(null)
                        .withAssistants(
                                Map.of(
                                        "plan-a",
                                        ordered.stopping(PlanDeputy.Why.SILENT, Instant.EPOCH)));
        refused("NotThisPlan", () -> TaskRole.inPlan(stopped, "any", BY_HAND, "plan-a", null));
    }

    @Test
    void aDeputySwitchedOffOrNeverSwitchedOnHasNoRoleInThePlan() {
        // Harm: one an older planner left running, or the person just switched off, still decides.
        final PlanDeputy.Current runs = new PlanDeputy.Current(BY_HAND, DEPUTY, Instant.EPOCH);
        final PlanDeputy on = PlanDeputy.NONE.switched(true, Instant.EPOCH).ordered(runs);
        final Snapshot work = new Snapshot(1, Map.of());
        assertThat(
                        TaskRole.inPlan(
                                work.withDeputies(Map.of("plan-1", on)),
                                "any",
                                BY_HAND,
                                "plan-1",
                                Role.Right.DECIDE))
                .as("while it is on")
                .isNotNull();
        for (final PlanDeputy none :
                List.of(PlanDeputy.NONE.ordered(runs), on.switched(false, Instant.EPOCH))) {
            assertThatThrownBy(
                            () ->
                                    TaskRole.inPlan(
                                            work.withDeputies(Map.of("plan-1", none)),
                                            "any",
                                            BY_HAND,
                                            "plan-1",
                                            null))
                    .as("%s", none)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal -> assertThat(refusal.name()).isEqualTo("NotThisPlan"));
        }
    }
}
