package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.SoftAssertions;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

/** An answer to what a plan's issue asks, from the caller to the work record. */
class NeedsYouAnswersTest {

    private static final Caller TASK = new Caller("task:" + WritePathRig.PROJECT + ":deputy");

    private static final PlacedOffers.Decision HELD =
            new PlacedOffers.Decision(
                    List.of(),
                    List.of(),
                    List.of(),
                    new PlanHolds.Reasons(List.of(), true),
                    null,
                    false,
                    Set.of(),
                    Map.of(),
                    Set.of());

    @TempDir Path state;

    @Test
    void anAnswerIsKeptOnceAndEveryRefusalLeavesTheRecordAsItWas() throws Exception {
        // Harm: a task no deputy started, or one Porelo cannot name now, decides for the person;
        // or a plan that is held goes on by an answer.
        try (WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()))) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            final String issue = rig.issuesOf(WritePaths.storyOf(1)).getFirst();
            final DeputyAnswers.Asked asked = WritePaths.retry(rig, plan, issue);
            final Snapshot stood = rig.work().snapshot();
            final PlanCallers unread =
                    new PlanCallers(
                            (project, task) -> {
                                throw new TaskRecords.Unanswered("echo marker");
                            });
            final PlanCallers unknown = new PlanCallers((project, task) -> null);

            refused(
                    "TasksUnreadable",
                    HttpStatus.SERVICE_UNAVAILABLE,
                    () -> answer(rig, unread, null, plan, issue, asked, TASK));
            refused(
                    "NotThisPlan",
                    HttpStatus.NOT_FOUND,
                    () -> answer(rig, unknown, null, plan, issue, asked, TASK));
            refused(
                    "PlanNotRunning",
                    HttpStatus.CONFLICT,
                    () -> answer(rig, unknown, HELD, plan, issue, asked, Caller.WINDOW));
            refused(
                    "NoPlan",
                    HttpStatus.NOT_FOUND,
                    () -> answer(rig, unknown, null, "plan-x", issue, asked, Caller.WINDOW));
            assertThat(rig.work().snapshot()).as("nothing is written").isEqualTo(stood);

            final DeputyAnswers.Given given =
                    answer(rig, unknown, null, plan, issue, asked, Caller.WINDOW);

            assertThat(given.revision()).as("the plan's revision of the answer").isPositive();
            assertThat(WritePaths.asks(rig, plan, issue)).as("asks no more").isFalse();
            assertThat(answer(rig, unknown, null, plan, issue, asked, Caller.WINDOW))
                    .as("sent again")
                    .isEqualTo(given);
        }
    }

    @Test
    void anAnswerWhileTheBoardLoadsIsToldSoAndHoldsNoOtherWriteUp() throws Exception {
        // Harm: after a restart a deputy is told that the planner is busy, never that the board
        // loads; or every write of the project's work waits until the first read ends.
        final CountDownLatch waits = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()));
                ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            final String issue = rig.issuesOf(WritePaths.storyOf(1)).getFirst();
            final DeputyAnswers.Asked asked = WritePaths.retry(rig, plan, issue);
            final WorkRun.Record record =
                    rig.records.open(WritePathRig.PROJECT, StandInBoard.CLONE, "another");
            // As a store that holds no board yet: a read is told so, a write waits for its end.
            rig.atCall =
                    method -> {
                        if (!method.equals("board") || !PlanningStore.BOARD_WAIT.isBound()) {
                            return;
                        }
                        if (PlanningStore.BOARD_WAIT.get() == PlanningStore.BoardWait.READ) {
                            throw new StoreException.Loading(
                                    "example-project",
                                    new ReadProgress(Instant.EPOCH, 3, 9, null, "GitHub"));
                        }
                        waits.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        throw new StoreException.Busy("example-project");
                    };
            final Future<Throwable> answer =
                    calls.submit(
                            () -> {
                                try {
                                    return catchThrowable(
                                            () ->
                                                    ScopedValue.where(
                                                                    PlanningStore.BOARD_WAIT,
                                                                    PlanningStore.BoardWait.WRITE)
                                                            .call(
                                                                    () ->
                                                                            answer(
                                                                                    rig,
                                                                                    new PlanCallers(
                                                                                            (project,
                                                                                                    task) ->
                                                                                                    null),
                                                                                    null,
                                                                                    plan,
                                                                                    issue,
                                                                                    asked,
                                                                                    Caller
                                                                                            .WINDOW)));
                                } finally {
                                    waits.countDown();
                                }
                            });
            assertThat(waits.await(20, TimeUnit.SECONDS)).as("the board was asked for").isTrue();

            final Future<Boolean> other = calls.submit(() -> record.locked(session -> true));
            boolean written;
            try {
                written = other.get(5, TimeUnit.SECONDS);
            } catch (final TimeoutException e) {
                written = false;
            } finally {
                release.countDown();
            }
            final Throwable told = answer.get(20, TimeUnit.SECONDS);

            final SoftAssertions both = new SoftAssertions();
            both.assertThat(written)
                    .as("another holder of the record goes on while the board loads")
                    .isTrue();
            both.assertThat(told)
                    .as("what the caller is told")
                    .isInstanceOf(StoreException.Loading.class);
            both.assertAll();
        }
    }

    @Test
    void whoMayNotAnswerIsToldSoAlsoWhileTheBoardLoads() throws Exception {
        // Harm: a task of another plan is told to wait for the board and tries again and again.
        try (WritePathRig rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()))) {
            final String plan = WritePaths.refusedPlan(rig, 1);
            final String issue = rig.issuesOf(WritePaths.storyOf(1)).getFirst();
            final DeputyAnswers.Asked asked = WritePaths.retry(rig, plan, issue);
            rig.atCall =
                    method -> {
                        if (method.equals("board")) {
                            throw new StoreException.Loading(
                                    "example-project",
                                    new ReadProgress(Instant.EPOCH, 3, 9, null, "GitHub"));
                        }
                    };

            refused(
                    "NotThisPlan",
                    HttpStatus.NOT_FOUND,
                    () ->
                            answer(
                                    rig,
                                    new PlanCallers((project, task) -> null),
                                    null,
                                    plan,
                                    issue,
                                    asked,
                                    TASK));
        }
    }

    @Test
    void eachRefusalOfAnAnswerHasTheStatusItsContractNames() {
        // Harm: a deputy reads a limit as a fault of its request and sends it again.
        for (final Map.Entry<WorkRefusal, HttpStatus> each :
                Map.of(
                                WorkRefusal.personOnly("AA1", "STOPPED"),
                                HttpStatus.FORBIDDEN,
                                WorkRefusal.notTheDeputys("AA1", "FAILED", "RETRY_START"),
                                HttpStatus.FORBIDDEN,
                                WorkRefusal.noSuchNeed("AA1"),
                                HttpStatus.NOT_FOUND,
                                WorkRefusal.planNotRunning("plan-a", "HELD"),
                                HttpStatus.CONFLICT,
                                WorkRefusal.itemMoved("AA1", "Building", "PLANNER", 3),
                                HttpStatus.CONFLICT,
                                WorkRefusal.deputyLimit("AA1", "RETRY_START", 1),
                                HttpStatus.CONFLICT)
                        .entrySet()) {
            assertThat(Refusal.work(each.getKey()).status())
                    .as(each.getKey().name())
                    .isEqualTo(each.getValue());
        }
    }

    @Test
    void everyReasonTheContractNamesSaysWhoAnswersIt() throws Exception {
        // Harm: a new reason is refused to everybody's surprise, or answered without anybody
        // having decided whose it is.
        final Set<String> named = new TreeSet<>();
        try (InputStream in =
                Objects.requireNonNull(
                        DescriptionController.class.getResourceAsStream(
                                "/" + DescriptionController.RESOURCE))) {
            WritePathRig.JSON
                    .readTree(in)
                    .path("components")
                    .path("schemas")
                    .path("ProjectWorkNeed")
                    .path("properties")
                    .path("reason")
                    .path("x-porelo-words")
                    .forEach(word -> named.add(word.asString()));
        }
        assertThat(named).as("the reasons read").contains("FAILED", "ROUND_LIMIT");
        assertThat(DeputyAnswer.reasons()).as("each has its entry").containsAll(named);
    }

    private static DeputyAnswers.Given answer(
            final WritePathRig rig,
            final PlanCallers callers,
            final PlacedOffers.@Nullable Decision placed,
            final String plan,
            final String issue,
            final DeputyAnswers.Asked asked,
            final Caller caller) {
        return rig.needsYou(callers, project -> placed)
                .answer(WritePathRig.PROJECT, plan, issue, asked, caller);
    }

    private static void refused(
            final String name,
            final HttpStatus status,
            final org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo(name);
                            assertThat(Refusal.work(refusal).status()).isEqualTo(status);
                        });
    }
}
