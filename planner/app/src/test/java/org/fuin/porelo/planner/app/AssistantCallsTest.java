package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.fuin.porelo.contracts.daemon.common.ToolAccess;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.junit.jupiter.api.Test;

/** What a plan's assistant may call, over the operations the planner describes. */
class AssistantCallsTest {

    private static final TaskPrincipal CALLER = new TaskPrincipal("one", "helper");

    private static final String KEY = PlanTaskKeys.ASSISTANT.next("plan-a");

    private static final AgentOperation MOVE = new AgentOperation("saveMoves", ToolAccess.WRITE);

    private static final AgentOperation EVENTS =
            new AgentOperation("getPlanEvents", ToolAccess.READ);

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.PLAN));

    /** A plan whose assistant runs. */
    private static final Snapshot RUNS =
            new Snapshot(1, Map.of())
                    .withAssistants(
                            Map.of(
                                    "plan-a",
                                    PlanDeputy.NONE.ordered(
                                            new PlanDeputy.Current(
                                                    KEY, ASSISTANT, Instant.EPOCH))));

    private Snapshot record = RUNS;

    /** The keys Porelo lists, by the task's name; blank for a task started without one. */
    private final Map<String, String> listed = new HashMap<>(Map.of("helper", KEY));

    private final List<String> called = new ArrayList<>();

    private int asked;

    private boolean unread;

    private final AssistantCalls calls =
            new AssistantCalls(
                    project -> record,
                    (project, task) -> {
                        asked++;
                        if (unread) {
                            throw new TaskRecords.Unanswered("echo marker");
                        }
                        return Optional.ofNullable(listed.get(task));
                    },
                    (project, task) -> listed.get(task),
                    (project, key) -> called.add(project + " " + key));

    /** The name a call is refused with. */
    private String refused(final String method, final String path) {
        final AgentOperation operation =
                Objects.requireNonNull(AgentOperations.described().named(method, path), path);
        final Refusal refusal = refusal(operation, path);
        assertThat(refusal.parameters())
                .as("what the refusal of %s names", path)
                .isEqualTo(Map.of("operation", String.valueOf(operation.name())));
        assertThat(refusal.status().value()).as("the status").isEqualTo(403);
        return refusal.name();
    }

    private Refusal refusal(final AgentOperation operation, final String path) {
        final Refusal refusal =
                catchThrowableOfType(Refusal.class, () -> calls.judge(CALLER, operation, path));
        assertThat(refusal).as("the refusal of %s", operation.name()).isNotNull();
        return refusal;
    }

    @Test
    void aBoardMoveANewIssueAndAFieldsWriteAreRefusedAlsoOnceItIsStoppedOrReplaced() {
        // Harm: an assistant that may read alone changes the board, or one the planner just stopped
        // does so in its last minute.
        final PlanDeputy kept = Objects.requireNonNull(RUNS.assistants().get("plan-a"));
        final List<Snapshot> states =
                List.of(
                        RUNS,
                        RUNS.withAssistants(
                                Map.of(
                                        "plan-a",
                                        kept.stopping(PlanDeputy.Why.SILENT, Instant.EPOCH))),
                        RUNS.withAssistants(
                                Map.of(
                                        "plan-a",
                                        kept.ended(Instant.EPOCH)
                                                .ordered(
                                                        new PlanDeputy.Current(
                                                                PlanTaskKeys.ASSISTANT.next(
                                                                        "plan-a"),
                                                                ASSISTANT,
                                                                Instant.EPOCH)))),
                        RUNS.withAssistants(Map.of("plan-a", kept.ended(Instant.EPOCH))));
        for (final Snapshot state : states) {
            record = state;
            assertThat(
                            List.of(
                                    refused("POST", "/projects/one/states"),
                                    refused("POST", "/projects/one/issues"),
                                    refused("PUT", "/projects/one/issues/a%231/fields")))
                    .as("the refusals while the record says %s", state.assistants())
                    .containsOnly("OperationNotGranted");
        }
    }

    @Test
    void whileTheListCannotBeReadNoWritePasses() {
        // Harm: the assistant writes whenever Porelo is slow to answer.
        unread = true;
        final Refusal refusal = refusal(MOVE, "/projects/one/states");
        assertThat(refusal.name()).as("the refusal").isEqualTo("TasksUnreadable");
        assertThat(refusal.status().value()).as("the status").isEqualTo(503);
    }

    @Test
    void aTaskTheListDoesNotNameIsRefusedToo() {
        // Harm: an assistant that just left the list writes under its certificate, which holds on.
        listed.clear();
        assertThat(refusal(MOVE, "/projects/one/states").name())
                .as("the refusal")
                .isEqualTo("OperationNotGranted");
    }

    @Test
    void anotherTasksWriteStillPasses() {
        // Harm: a plan's assistant closes the board to every agent that works.
        for (final String key : List.of("11111111-2222-4333-8444-555555555555", "")) {
            listed.put("helper", key);
            assertThatCode(() -> calls.judge(CALLER, MOVE, "/projects/one/states"))
                    .as("the write of a task with the key '%s'", key)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void aProjectThatNeverHadAnAssistantAsksPoreloNothing() {
        // Harm: every write of every task waits for one more answer of Porelo, and fails with it.
        record = new Snapshot(1, Map.of());
        unread = true;
        calls.judge(CALLER, MOVE, "/projects/one/states");
        assertThat(asked).as("questions to Porelo").isZero();
    }

    @Test
    void aWriteIsRefusedWhileTheWorkRecordCannotBeRead() {
        // Harm: an assistant writes as nobody can tell that the project has one.
        final AssistantCalls blind =
                new AssistantCalls(
                        project -> {
                            throw WorkRefusal.recordUnavailable("one", "echo marker");
                        },
                        (project, task) -> Optional.empty(),
                        (project, task) -> null,
                        (project, key) -> {});
        final Refusal refusal =
                catchThrowableOfType(
                        Refusal.class, () -> blind.judge(CALLER, MOVE, "/projects/one/states"));
        assertThat(refusal.status().value()).as("the status").isEqualTo(503);
    }

    @Test
    void theWritesOfItsPlanPassAndNoOtherWriteOfTheDescriptionDoes() {
        // Harm: a write added to the description is open to the assistant, or its own is closed.
        final List<AgentOperation> writes =
                AgentOperations.described().open().stream()
                        .filter(operation -> operation.access() == ToolAccess.WRITE)
                        .toList();
        final List<String> passed = new ArrayList<>();
        for (final AgentOperation write : writes) {
            try {
                calls.judge(CALLER, write, "/projects/one/plans/plan-a");
                passed.add(String.valueOf(write.name()));
            } catch (final Refusal refusal) {
                assertThat(refusal.name())
                        .as("the refusal of %s", write.name())
                        .isEqualTo("OperationNotGranted");
            }
        }
        assertThat(passed)
                .as("the writes that pass")
                .containsExactlyInAnyOrder("changePlanInputs", "splitStory");
    }

    @Test
    void eachOfItsCallsBelowItsPlanIsASignOfLife() {
        // Harm: an assistant that reads its plan's events every ten minutes is stopped as silent.
        final Map<String, String> reads =
                Map.of(
                        "GET", "/projects/one/plans/plan-a",
                        "GET ", "/projects/one/plans/plan-a/events",
                        "GET  ", "/projects/one/plans/plan-a/report",
                        "GET   ", "/projects/one/plans/plan-a/variants",
                        "POST", "/projects/one/plans/plan-a/preview");
        reads.forEach(
                (method, path) -> {
                    called.clear();
                    calls.judge(
                            CALLER,
                            Objects.requireNonNull(
                                    AgentOperations.described().named(method.strip(), path), path),
                            path);
                    assertThat(called).as("life by %s", path).containsExactly("one " + KEY);
                });
        assertThat(asked).as("questions to Porelo").isZero();
    }

    @Test
    void anotherPlansReadAndAnotherTasksAreNoLife() {
        // Harm: an assistant that hangs counts as alive for what another task reads.
        calls.judge(CALLER, EVENTS, "/projects/one/plans/plan-ab/events");
        calls.judge(CALLER, EVENTS, "/projects/one/outline");
        listed.put("helper", "11111111-2222-4333-8444-555555555555");
        calls.judge(CALLER, EVENTS, "/projects/one/plans/plan-a/events");
        assertThat(called).as("signs of life").isEmpty();
    }

    @Test
    void aReadPassesThoughItsSignOfLifeCannotBeKept() {
        // Harm: a full disk takes the plan's events from the task that tells the person of it.
        final AssistantCalls failing =
                new AssistantCalls(
                        project -> record,
                        (project, task) -> Optional.empty(),
                        (project, task) -> KEY,
                        (project, key) -> {
                            throw new IllegalStateException("echo marker");
                        });
        assertThatCode(() -> failing.judge(CALLER, EVENTS, "/projects/one/plans/plan-a/events"))
                .as("the read")
                .doesNotThrowAnyException();
    }

    @Test
    void thePersonsAssistantIsToldFromAnotherTaskForAMoveAlone() {
        // Harm: the person's assistant is refused what it was started for, or every task may it.
        final AgentOperation move = new AgentOperation("moveIssues", ToolAccess.WRITE);
        record =
                new Snapshot(1, Map.of())
                        .withBoardAssistants(
                                2,
                                Map.of(
                                        KEY,
                                        new org.fuin.porelo.planner.core.work.BoardStart(
                                                Instant.EPOCH, null)));

        assertThat(calls.judge(CALLER, move, "/projects/one/states"))
                .as("under the key recorded")
                .extracting(Caller::assistant)
                .isEqualTo(Caller.Assistant.YES);
        assertThat(calls.judge(CALLER, EVENTS, "/projects/one/outline"))
                .as("a call that names no state")
                .extracting(Caller::assistant)
                .isEqualTo(Caller.Assistant.NO);
        listed.clear();
        assertThat(calls.judge(CALLER, move, "/projects/one/states"))
                .as("once it ended")
                .extracting(Caller::assistant)
                .isEqualTo(Caller.Assistant.NO);
        unread = true;
        assertThat(calls.judge(CALLER, move, "/projects/one/states"))
                .as("while the list is not read")
                .extracting(Caller::assistant)
                .isEqualTo(Caller.Assistant.UNREAD);
    }

    @Test
    void aNewIssueOfAPreAnalysissAssistantIsToldWithItsStoryAndNoMoreRights() {
        // Harm: its second issue is made in New and takes the accepted story back there.
        final AgentOperation create = new AgentOperation("createIssue", ToolAccess.WRITE);
        record =
                new Snapshot(1, Map.of())
                        .withBoardAssistants(
                                2,
                                Map.of(
                                        KEY,
                                        new org.fuin.porelo.planner.core.work.BoardStart(
                                                Instant.EPOCH, "example-project#4")));

        assertThat(calls.judge(CALLER, create, "/projects/one/issues"))
                .as("the task recorded for the story")
                .isEqualTo(
                        new Caller(
                                CALLER.name(),
                                Caller.Assistant.YES_WITHOUT_RIGHTS,
                                "example-project#4"));
        listed.clear();
        assertThat(calls.judge(CALLER, create, "/projects/one/issues").preAnalyzed())
                .as("another task")
                .isNull();
        unread = true;
        assertThat(calls.judge(CALLER, create, "/projects/one/issues").assistant())
                .as("while the list is not read")
                .isEqualTo(Caller.Assistant.UNREAD);
    }

    @Test
    void aDeputySwitchedOffWritesNothingElseFromThenOnUntilItsTaskIsGone() {
        // Harm: a deputy the person just switched off still moves an issue or writes a comment.
        final String key = PlanTaskKeys.DEPUTY.next("plan-a");
        final PlanDeputy on =
                PlanDeputy.NONE
                        .switched(true, Instant.EPOCH)
                        .ordered(new PlanDeputy.Current(key, ASSISTANT, Instant.EPOCH))
                        .running("box", Instant.EPOCH);
        final PlanDeputy off = on.switched(false, Instant.EPOCH);
        listed.put("helper", key);
        for (final PlanDeputy free :
                List.of(on, on.stopping(PlanDeputy.Why.SILENT, Instant.EPOCH))) {
            record = new Snapshot(1, Map.of()).withDeputies(Map.of("plan-a", free));
            assertThatCode(() -> calls.judge(CALLER, MOVE, "/projects/one/states"))
                    .as("judged as today: %s", free)
                    .doesNotThrowAnyException();
        }
        // An ended task may be started again in Porelo under the key it had.
        for (final PlanDeputy none :
                List.of(
                        off,
                        off.switched(true, Instant.EPOCH),
                        off.ended(Instant.EPOCH),
                        on.ended(Instant.EPOCH))) {
            record = new Snapshot(1, Map.of()).withDeputies(Map.of("plan-a", none));
            assertThat(
                            List.of(
                                    refused("POST", "/projects/one/states"),
                                    refused("POST", "/projects/one/issues"),
                                    refused("PUT", "/projects/one/issues/a%231/fields")))
                    .as("the writes of %s", none)
                    .containsOnly("OperationNotGranted");
            assertThatCode(
                            () -> {
                                calls.judge(CALLER, EVENTS, "/projects/one/plans/plan-a/events");
                                calls.judge(
                                        CALLER,
                                        new AgentOperation("answerNeedsYou", ToolAccess.WRITE),
                                        "/projects/one/plans/plan-a/issues/AA1/needs-you");
                            })
                    .as("a read, and the write that judges its rights itself")
                    .doesNotThrowAnyException();
        }
        listed.put("helper", "00000000-0000-4000-8000-000000000001");
        assertThatCode(() -> calls.judge(CALLER, MOVE, "/projects/one/states"))
                .as("another task")
                .doesNotThrowAnyException();
    }
}
