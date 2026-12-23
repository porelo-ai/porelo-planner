package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** A task's call below a plan is judged by its key; the person's is not. */
class PlanCallersTest {

    private static final Snapshot EMPTY = new Snapshot(1, Map.of());

    private static final Caller TASK = new Caller("task:shop:cart");

    // Harm: the person's own call needs Porelo, or a right no person has.
    @Test
    void thePersonsCallPassesWithoutAskingPorelo() {
        final PlanCallers callers =
                new PlanCallers(
                        (project, task) -> {
                            throw new AssertionError("Porelo was asked");
                        });
        assertThat(callers.read("shop", Caller.WINDOW).judge(EMPTY, "plan-a", Role.Right.DECIDE))
                .isNull();
    }

    // Harm: while Porelo does not answer, any task's call is judged by nothing.
    @Test
    void aTasksCallWithAnUnreadListIsUnavailable() {
        final PlanCallers callers =
                new PlanCallers(
                        (project, task) -> {
                            throw new TaskRecords.Unanswered("echo marker");
                        });
        assertThatThrownBy(() -> callers.read("shop", TASK))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("TasksUnreadable");
                            assertThat(Refusal.work(refusal).status())
                                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        });
    }

    // Harm: a deputy that reads the watch all the time is taken for silent and stopped.
    @Test
    void eachTasksCallIsToldWithItsKeyAndThePersonsIsNot() {
        final java.util.List<String> told = new java.util.ArrayList<>();
        final PlanCallers callers =
                new PlanCallers(
                        (project, task) -> task.equals("cart") ? "echo-marker" : null,
                        (project, key) -> told.add(project + " " + key));
        callers.read("shop", TASK);
        callers.read("shop", new Caller("task:shop:other"));
        callers.read("docs", TASK);
        callers.read("shop", Caller.WINDOW);
        assertThat(told).containsExactly("shop echo-marker");
    }

    @Test
    void aTaskWithoutAnOfferOfThePlanIsRefusedByName() {
        final PlanCallers callers = new PlanCallers((project, task) -> "echo-marker");
        for (final String project : new String[] {"shop", "docs"}) {
            assertThatThrownBy(() -> callers.read(project, TASK).judge(EMPTY, "plan-a", null))
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal -> {
                                assertThat(refusal.name()).isEqualTo("NotThisPlan");
                                assertThat(Refusal.work(refusal).status())
                                        .isEqualTo(HttpStatus.NOT_FOUND);
                            });
        }
        assertThat(Refusal.work(WorkRefusal.needsRight(Role.Right.DECIDE.word())).status())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }
}
