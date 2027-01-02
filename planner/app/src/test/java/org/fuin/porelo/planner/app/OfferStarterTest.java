package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.contracts.planner.StartedTask;
import org.fuin.porelo.contracts.planner.StoryWorkOrder;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.FakeTaskLookup;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StandingTaskRule;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.StockPurposes;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The loop that starts the planner's offers through Porelo, and the answer of its first pass. */
@org.junit.jupiter.api.Timeout(60)
class OfferStarterTest {

    private static final Duration SHORT = Duration.ofMillis(300);
    private static final Duration PAUSE = Duration.ofMillis(20);
    private static final Duration KEY_WAIT = Duration.ofMillis(100);

    private Projects projects;
    private ChangesRegistry changes;
    private WorkService service;
    private OfferStarter starter;
    private final Asked starts = new Asked();
    private final FakeTaskLookup lookup = new FakeTaskLookup();

    /** Answers Start as scripted, or waits for a gate first, and remembers every call. */
    private static final class Asked implements PoreloStarts {
        final List<PoreloStarts.Offer> calls = new ArrayList<>();
        final List<Outcome> scripted = new ArrayList<>();
        volatile CountDownLatch gate = new CountDownLatch(0);

        /** Held by a test that reads the answer of the first Start before a second one runs. */
        volatile CountDownLatch afterFirst = new CountDownLatch(0);

        synchronized void then(final Outcome... answers) {
            scripted.addAll(List.of(answers));
        }

        @Override
        public Outcome start(final PoreloStarts.Offer offer) {
            try {
                if (!gate.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("gate was not counted down within 30 s");
                }
            } catch (final InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            final boolean later;
            synchronized (this) {
                later = !calls.isEmpty();
            }
            if (later) {
                try {
                    if (!afterFirst.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "afterFirst was not counted down within 30 s");
                    }
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (this) {
                calls.add(offer);
                return StandingTaskRule.answer(
                        offer,
                        scripted.isEmpty() ? new Outcome.NoAnswer() : scripted.removeFirst());
            }
        }

        synchronized List<PoreloStarts.Offer> asked() {
            return List.copyOf(calls);
        }
    }

    private Store store;

    @BeforeEach
    void serve() {
        store = new Store();
        projects = TestProjects.of(Openers.ruled(() -> store, () -> store.work));
        projects.put("project", "https://example.org/store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service = new WorkService(projects, changes);
        starter =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        lookup,
                        service.stockEnds(),
                        StartsHolds.Held.None::new,
                        KEY_WAIT,
                        SHORT,
                        PAUSE);
        service.handingOver(starter);
    }

    @AfterEach
    void close() {
        starts.gate.countDown();
        starts.afterFirst.countDown();
        starter.close();
        changes.close();
        projects.forgetAll();
    }

    private StoryWorkOrder order(final WorkService through, final String mode) {
        return through.orderStoryWork(
                "project",
                "ST1",
                () ->
                        new WorkService.StartBody(
                                new PlanRequests.Request(
                                        "project",
                                        "ST1",
                                        "Building",
                                        mode,
                                        Basis.of(projects.store("project").board()),
                                        null,
                                        1,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null),
                                null),
                WorkService.FindingsWrite.NONE);
    }

    private StartedTask only(final StoryWorkOrder order) {
        assertThat(order.starts())
                .as("one entry for each offer, in the offers' order")
                .hasSameSizeAs(order.tasks());
        return order.starts().getFirst();
    }

    private static void eventually(final BooleanSupplier condition) throws Exception {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("the condition did not hold within 10 seconds");
            }
            Thread.sleep(10);
        }
    }

    @Test
    void anOrdersUnattendedOfferIsStartedAtOnceByItsIdAndTheAnswerHoldsItsTask() {
        // Harm: the offers wait for the next change, so the person's order starts nothing.
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        final StartedTask answer = only(order(service, "UNATTENDED"));

        assertThat(starts.asked())
                .as("one Start, named by the offer's id, drawing from the run's stock")
                .singleElement()
                .satisfies(
                        call -> {
                            assertThat(call.callerKey()).as("the key").isEqualTo(answer.offer());
                            assertThat(call.certifiedAhead())
                                    .as("a plan's stock, not a press's")
                                    .startsWith("planner/")
                                    .doesNotContain("press");
                        });
        assertThat(answer.key()).as("the key Start was given").isEqualTo(answer.offer());
        assertThat(answer.state()).as("started").isEqualTo(StartedTask.StateWords.STARTED);
        assertThat(answer.container()).as("its task").isEqualTo("box-1");
        assertThat(answer.machine()).as("on a machine").isNotBlank();
    }

    @Test
    void eachPassIsATraceOfItsOwnWhoeverAskedForIt() throws Exception {
        // Harm: every later pass is taken into the trace of the one call that woke the loop.
        try (CollectorStandIn collector = CollectorStandIn.serve();
                TelemetryRig rig = TelemetryRig.sendingTo(collector.address())) {
            final io.opentelemetry.api.trace.Span call =
                    rig.tracer().spanBuilder("the call").startSpan();
            try (io.opentelemetry.context.Scope under = call.makeCurrent()) {
                order(service, "UNATTENDED");
                starter.changed("project");
            } finally {
                call.end();
            }
            eventually(
                    () -> {
                        rig.flush();
                        return collector.spans("planner.offers").size() > 1;
                    });

            final var traces =
                    collector.spans("planner.offers").stream()
                            .map(pass -> pass.getTraceId())
                            .toList();
            assertThat(traces).as("the passes").doesNotHaveDuplicates();
            assertThat(traces).doesNotContain(collector.spans("the call").getFirst().getTraceId());
        }
    }

    @Test
    void anOrderWithThePersonIsAPressedStartDrawingFromItsOwnStock() {
        // Harm: a With you order is never started, as pressed was false everywhere.
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        final StartedTask answer = only(order(service, "AGENT"));

        assertThat(starts.asked())
                .as("the person ordered it, so it is started, from the press's stock")
                .singleElement()
                .satisfies(
                        call ->
                                assertThat(call.certifiedAhead())
                                        .isEqualTo("planner/press/" + answer.offer()));
    }

    @Test
    void aPlannerStartedAnewStartsNoOfferTheWithYouOrderLeftOffered() throws Exception {
        // Harm: a restart starts, without the person there, a task ordered hours before.
        order(new WorkService(projects, changes), "AGENT");
        final OfferStarter anew =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        lookup,
                        service.stockEnds(),
                        StartsHolds.Held.None::new,
                        KEY_WAIT,
                        SHORT,
                        PAUSE);

        anew.changed("project");
        eventually(anew::idle);

        assertThat(starts.asked()).as("a press is not remembered over a restart").isEmpty();
        anew.close();
    }

    @Test
    void aHeldStartIsToldWaitingAndAskedAgainByThePlannerUntilItStarts() throws Exception {
        // Harm: a hold reads as a failure, or is never asked again once the person lifts it.
        starts.then(
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of())),
                new PoreloStarts.Outcome.Started("box-1"));
        starts.afterFirst = new CountDownLatch(1);

        final StartedTask answer = only(order(service, "UNATTENDED"));

        assertThat(answer.state())
                .as("a hold the planner waits out")
                .isEqualTo(StartedTask.StateWords.WAITING);
        assertThat(answer.waitsOn())
                .as("on the hold")
                .isEqualTo(StartedTask.WaitsOnWords.STARTS_HELD);
        starts.afterFirst.countDown();
        eventually(() -> starts.asked().size() == 2);
        assertThat(starts.asked())
                .as("the same key again, by the planner alone")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly(answer.offer(), answer.offer());
    }

    @Test
    void aStartThatWaitsForAFunctionNamesEachInItsAnswer() {
        // Harm: a machine that lost a function between the order and its start answers a wait the
        // window refuses to read, or one that does not say what is missing.
        final java.util.concurrent.atomic.AtomicBoolean ordered =
                new java.util.concurrent.atomic.AtomicBoolean();
        projects.work("project")
                .functions(
                        () ->
                                ordered.getAndSet(true)
                                        ? java.util.Set.of(
                                                "TaskControl",
                                                "TaskReports",
                                                "TaskHistory",
                                                "TaskCertificates",
                                                "Projects")
                                        : null);

        final StartedTask answer = only(order(service, "UNATTENDED"));

        assertThat(answer.state()).as("it waits").isEqualTo(StartedTask.StateWords.WAITING);
        assertThat(answer.waitsOn())
                .as("for a function")
                .isEqualTo(StartedTask.WaitsOnWords.FUNCTION_NOT_OFFERED);
        assertThat(answer.functions()).as("each named").containsExactly("Gate", "Machine");
        assertThat(starts.asked()).as("no Start was sent").isEmpty();
    }

    @Test
    void aLockedVaultAndAMissingKeyAreWaitingAndAskedAgainToo() throws Exception {
        // Harm: a locked vault is a refusal for good, or a spent stock is asked in a tight loop.
        // A key wait longer than the test, so the offer's take is not owed back meanwhile.
        starter.close();
        starter =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        lookup,
                        service.stockEnds(),
                        StartsHolds.Held.None::new,
                        Duration.ofMinutes(1),
                        SHORT,
                        PAUSE);
        service.handingOver(starter);
        starts.then(
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked()),
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NoCertifiedKey("project", "planner/r")),
                new PoreloStarts.Outcome.Started("box-1"));
        starts.afterFirst = new CountDownLatch(1);

        final StartedTask answer = only(order(service, "UNATTENDED"));

        assertThat(answer.state()).as("waiting").isEqualTo(StartedTask.StateWords.WAITING);
        assertThat(answer.waitsOn())
                .as("on the vault first")
                .isEqualTo(StartedTask.WaitsOnWords.VAULT_LOCKED);
        starts.afterFirst.countDown();
        eventually(() -> starts.asked().size() == 3);
        service.taskEvent(
                "project",
                "box-1",
                new org.fuin.porelo.planner.core.work.Report(
                        answer.offer(),
                        org.fuin.porelo.planner.core.work.Event.STARTED,
                        "box-1",
                        "box",
                        null));
        eventually(starter::idle);
        assertThat(starts.asked()).as("asked until it started").hasSize(3);
    }

    @Test
    void anOfferWithoutAKeyAsksThePersonAfterThePeriodStaysOfferedAndOwesItsTakeBack()
            throws Exception {
        // Harm: a start without a certified key waits for ever, the person is never told to
        // certify more, and its issues stay taken in their working state meanwhile.
        final List<PoreloStarts.Outcome> missing = new ArrayList<>();
        for (int at = 0; at < 60; at++) {
            missing.add(
                    new PoreloStarts.Outcome.Refused(
                            new PoreloStarts.Refusal.NoCertifiedKey("project", "planner/r")));
        }
        starts.then(missing.toArray(new PoreloStarts.Outcome[0]));
        final StartedTask answer = only(order(service, "UNATTENDED"));

        eventually(
                () ->
                        projects
                                .work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .issues()
                                .values()
                                .stream()
                                .anyMatch(p -> p.reason().equals(WorkRun.NO_CERTIFIED_KEY)));

        eventually(
                () -> {
                    final var claim =
                            projects.work("project")
                                    .snapshot()
                                    .runs()
                                    .get("ST1")
                                    .offers()
                                    .getFirst()
                                    .claim();
                    return claim != null && claim.owedBack();
                });
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .status())
                .as("the offer is still offered")
                .isEqualTo("OFFERED");
        assertThat(answer.state())
                .as("it waited for a key")
                .isEqualTo(StartedTask.StateWords.WAITING);
    }

    @Test
    void aRefusedStartIsToldRefusedKeptOnTheOfferAndNeverAskedAgain() throws Exception {
        // Harm: a refusal asked again for ever, or lost so the person is never told.
        starts.then(
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other(
                                "AgentRefused",
                                List.of(new PoreloStarts.Parameter("agent", "codex")),
                                "codex cannot run here.")));

        final StartedTask answer = only(order(service, "UNATTENDED"));
        starter.changed("project");
        eventually(starter::idle);

        assertThat(answer.state()).as("refused").isEqualTo(StartedTask.StateWords.REFUSED);
        assertThat(answer.refusal())
                .as("Porelo's name, parameters and words")
                .satisfies(
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("AgentRefused");
                            assertThat(refusal.parameters()).containsEntry("agent", "codex");
                            assertThat(refusal.detail()).isEqualTo("codex cannot run here.");
                        });
        assertThat(starts.asked()).as("asked once").hasSize(1);
        assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                .as("the refusal stands on the offer, for the person")
                .singleElement()
                .satisfies(kept -> assertThat(kept.startRefusal()).isNotNull());
    }

    @Test
    void aStartThatDoesNotAnswerBeforeTheBoundIsToldStartingAndFollowedOn() throws Exception {
        // Harm: the order's call hangs with Porelo, or the late start is lost to the person.
        starts.gate = new CountDownLatch(1);
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        final long begun = System.nanoTime();
        final StartedTask answer = only(order(service, "UNATTENDED"));
        final Duration waited = Duration.ofNanos(System.nanoTime() - begun);

        assertThat(answer.state())
                .as("nothing answered within the bound")
                .isEqualTo(StartedTask.StateWords.STARTING);
        assertThat(waited)
                .as("the call waited for the bound and then answered")
                .isBetween(SHORT.minusMillis(50), SHORT.plus(Duration.ofSeconds(5)));
        starts.gate.countDown();
        eventually(() -> starts.asked().size() == 1);
        eventually(starter::idle);
        assertThat(starts.asked()).as("the late answer ended the one Start").hasSize(1);
    }

    @Test
    void theAssistantIsStartedByThePlannerWithNoRepositoryAndTheAnswerHoldsItsTask() {
        // Harm: an assistant handed to nobody, the window no longer starting it.
        projects.tools(TestProjects.RELEASED);
        starts.then(new PoreloStarts.Outcome.Started("talk-1"));

        final var answer =
                service.startAssistant("project", "Keep the data.", false, null, null, null);

        assertThat(answer.start().state()).as("started").isEqualTo(StartedTask.StateWords.STARTED);
        assertThat(answer.start().container()).as("its task").isEqualTo("talk-1");
        assertThat(answer.start().offer()).as("the offer").isEqualTo(answer.task().offer());
        assertThat(starts.asked())
                .as("from the press's own stock, by the offer's id, over no repository")
                .singleElement()
                .satisfies(
                        call -> {
                            assertThat(call.callerKey()).isEqualTo(answer.task().offer());
                            assertThat(call.certifiedAhead())
                                    .isEqualTo("planner/press/" + answer.task().offer());
                            assertThat(call.order().repository()).isEmpty();
                            assertThat(call.display()).isEqualTo("Assistant");
                            assertThat(call.agent()).isEqualTo(answer.task().agent());
                        });
    }

    @Test
    void anAssistantRefusedForItsKeyIsToldStartingWhileTheNextStartRuns() throws Exception {
        // Harm: the person certified the key, Porelo works for a minute, and the board says to the
        // end that the key is missing.
        projects.tools(TestProjects.RELEASED);
        starts.afterFirst = new CountDownLatch(1);
        starts.then(
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.NoCertifiedKey("project", "planner/r")),
                new PoreloStarts.Outcome.Started("box-1"));

        final var first = service.startAssistant("project", "Tidy.", false, null, null, null);
        final String offer = first.task().offer();

        assertThat(first.start().waitsOn())
                .as("the first try names the key, so the window certifies it")
                .isEqualTo(StartedTask.WaitsOnWords.NO_CERTIFIED_KEY);
        eventually(() -> starter.assistantStart("project", offer) instanceof StartResult.Starting);
        assertThat(starts.asked()).as("the second Start has not answered yet").hasSize(1);

        starts.afterFirst.countDown();

        eventually(() -> starter.assistantStart("project", offer) instanceof StartResult.Started);
        assertThat(starts.asked())
                .as("both tries go under the assistant's one key")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly(offer, offer);
    }

    /** The stock of a press, which holds a key once the test's person certified one. */
    private static final class PressStock implements KeyStocks {
        final java.util.concurrent.atomic.AtomicInteger looks =
                new java.util.concurrent.atomic.AtomicInteger();

        /** The keys of the start's own stock; every other stock holds one. */
        volatile int keys;

        /** The offer whose stock is the start's own, known once it is ordered. */
        volatile @Nullable String offer;

        /** Holds up the next look alone until it is counted down, as a slow Porelo does. */
        final java.util.concurrent.atomic.AtomicReference<@Nullable CountDownLatch> slow =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public StockLeft left(final String project, final String purpose) {
            looks.incrementAndGet();
            final @Nullable CountDownLatch held = slow.getAndSet(null);
            if (held != null) {
                try {
                    held.await();
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
            final @Nullable String own = offer;
            final boolean asked =
                    project.equals("project")
                            && (own == null || purpose.equals(StockPurposes.press(own)));
            return new StockLeft.Count(asked ? keys : 1);
        }

        @Override
        public EndStock end(final String project, final String purpose) {
            return new EndStock.Done();
        }
    }

    /** A starter whose pause between two passes is far longer than any test. */
    private void pausingLong(final PressStock stock, final Duration looks) {
        starter.close();
        starter =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        lookup,
                        new StockEnds(stock),
                        StartsHolds.Held.None::new,
                        Duration.ofHours(1),
                        SHORT,
                        Duration.ofHours(1));
        starter.keyLooks(PAUSE, looks);
        service.handingOver(starter);
        projects.tools(TestProjects.RELEASED);
    }

    private static PoreloStarts.Outcome noKey() {
        return new PoreloStarts.Outcome.Refused(
                new PoreloStarts.Refusal.NoCertifiedKey("project", "planner/r"));
    }

    @Test
    void aPressedStartGoesOnAsSoonAsItsKeyIsCertifiedAndNotBefore() throws Exception {
        // Harm: the person certified the key, and the start stands still for the rest of the pause.
        final PressStock stock = new PressStock();
        pausingLong(stock, Duration.ofHours(1));
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        stock.offer =
                service.startAssistant("project", "Tidy.", false, null, null, null).task().offer();
        final int before = stock.looks.get();
        eventually(() -> stock.looks.get() > before + 2);
        assertThat(starts.asked()).as("no Start without a key").isEmpty();
        stock.keys = 1;

        eventually(() -> starts.asked().size() == 1);
    }

    @Test
    void aSlowLookForAKeyHoldsUpNoPass() throws Exception {
        // Harm: Porelo answers one start's look slowly, and what the person does next stands still
        // for a minute.
        final PressStock stock = new PressStock();
        pausingLong(stock, Duration.ofHours(1));
        starts.then(noKey());
        service.startAssistant("project", "Tidy.", false, null, null, null);
        final CountDownLatch slow = new CountDownLatch(1);
        try {
            stock.slow.set(slow);
            eventually(() -> stock.slow.get() == null);
            final int before = stock.looks.get();

            starter.changed("project");

            // A pass reads the stock of each start that waits for its key.
            eventually(() -> stock.looks.get() > before);
        } finally {
            slow.countDown();
        }
    }

    @Test
    void aKeyTheStartDoesNotTakeIsNoReasonForAStartAtEachLook() throws Exception {
        // Harm: Porelo is asked for the same start twice a second for a minute.
        final PressStock stock = new PressStock();
        stock.keys = 1;
        pausingLong(stock, Duration.ofHours(1));
        starts.then(noKey(), noKey(), noKey(), noKey());

        service.startAssistant("project", "Tidy.", false, null, null, null);
        eventually(() -> starts.asked().size() == 2);

        Thread.sleep(PAUSE.toMillis() * 10);
        assertThat(starts.asked()).as("the one try the key gave").hasSize(2);
    }

    @Test
    void theStockIsLookedAtForAWhileOnly() throws Exception {
        // Harm: a start nobody certifies a key for asks Porelo twice a second for good.
        final PressStock stock = new PressStock();
        pausingLong(stock, SHORT);
        starts.then(noKey());

        service.startAssistant("project", "Tidy.", false, null, null, null);
        Thread.sleep(SHORT.toMillis() * 2);
        final int over = stock.looks.get();

        Thread.sleep(PAUSE.toMillis() * 10);
        assertThat(stock.looks.get()).as("no look after the while").isEqualTo(over);
    }

    @Test
    void anotherWaitLooksForNoKey() throws Exception {
        // Harm: a locked vault has Porelo asked for a stock twice a second.
        final PressStock stock = new PressStock();
        stock.keys = 1;
        pausingLong(stock, Duration.ofHours(1));
        starts.then(new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked()));

        service.startAssistant("project", "Tidy.", false, null, null, null);
        eventually(starter::idle);
        final int before = stock.looks.get();

        Thread.sleep(PAUSE.toMillis() * 10);
        assertThat(stock.looks.get()).as("no look between two passes").isEqualTo(before);
    }

    /** A porelod whose first Start says one step and breaks off, as one the person stops does. */
    private static final class StoppedStart extends ScriptedPorelo {
        final CountDownLatch stop = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger sent =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public java.util.Map<String, Object> call(
                final String method,
                final java.util.Map<String, Object> parameters,
                final Duration limit) {
            return "List".equals(method)
                    ? java.util.Map.of("tasks", List.of(), "starts", List.of())
                    : java.util.Map.of("agents", List.of());
        }

        @Override
        public void follow(
                final String method,
                final java.util.Map<String, Object> parameters,
                final java.util.function.Predicate<java.util.Map<String, Object>> reply) {
            if (sent.incrementAndGet() > 1) {
                reply.test(
                        java.util.Map.of(
                                "step",
                                java.util.Map.of(
                                        "step",
                                        "AGENT",
                                        "state",
                                        "STARTED",
                                        "container",
                                        "talk-1")));
                return;
            }
            reply.test(
                    java.util.Map.of(
                            "step", java.util.Map.of("step", "CONVERSATION", "state", "RUNNING")));
            try {
                if (!stop.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the start was not stopped within 30 s");
                }
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                    "porelod does not answer Start");
        }
    }

    @Test
    void anAssistantStoppedWhileItsStartHasNoAnswerYetIsNotStartedAgain() throws Exception {
        // Harm: the person stops the start, and minutes later the board says that it is ready.
        projects.tools(TestProjects.RELEASED);
        final StoppedStart porelo = new StoppedStart();
        final OfferStarter over =
                new OfferStarter(
                        projects,
                        service,
                        new org.fuin.porelo.planner.app.porelo.StartsOverCalls(
                                porelo,
                                (project, key) -> new TaskLookup.Found.NotFound(),
                                Duration.ofMillis(5),
                                (project, since) -> List.of(),
                                project -> org.fuin.porelo.planner.core.porelo.RepositoryKeys.SAME),
                        lookup,
                        service.stockEnds(),
                        StartsHolds.Held.None::new,
                        KEY_WAIT,
                        SHORT,
                        PAUSE);
        service.handingOver(over);
        try {
            final String offer =
                    service.startAssistant("project", "Tidy.", false, null, null, null)
                            .task()
                            .offer();
            eventually(() -> porelo.sent.get() == 1);

            porelo.stop.countDown();

            eventually(
                    () -> !(over.assistantStart("project", offer) instanceof StartResult.Starting));
            assertThat(over.assistantStart("project", offer))
                    .as("the start the person stopped")
                    .isInstanceOfSatisfying(
                            StartResult.Refused.class,
                            stopped ->
                                    assertThat(stopped.refusal().parameters())
                                            .containsEntry("reason", "start_stopped"));
            assertThat(porelo.sent).as("the Starts sent").hasValue(1);
        } finally {
            porelo.stop.countDown();
            over.close();
        }
    }

    @Test
    void anAssistantAPlannerStartedAnewKnowsNothingOfIsToldByItsTaskOrAsNotStarted() {
        // Harm: the start is lost with the planner's restart, and the board says for good that it
        // is starting.
        final OfferStarter anew = another(() -> new StartsHolds.Held.None(), SHORT, PAUSE);
        lookup.script().then(new TaskLookup.Found.NotReadable());
        lookup.script().then(new TaskLookup.Found.Task("talk-1", TaskLookup.State.RUNNING));
        lookup.script().then(new TaskLookup.Found.NotFound());

        assertThat(anew.assistantStart("project", "o1"))
                .as("Porelo does not say")
                .isInstanceOf(StartResult.Starting.class);
        assertThat(anew.assistantStart("project", "o1"))
                .as("its task stands")
                .isInstanceOfSatisfying(
                        StartResult.Started.class,
                        task -> assertThat(task.container()).isEqualTo("talk-1"));
        assertThat(anew.assistantStart("project", "o1"))
                .as("no task stands and nobody starts one")
                .isInstanceOfSatisfying(
                        StartResult.Refused.class,
                        none ->
                                assertThat(none.refusal().detail())
                                        .contains("Start the assistant again"));
        anew.close();
    }

    @Test
    void aStartPoreloStillWorksOnAfterAPlannersRestartIsToldAsUnderWay() {
        // Harm: the page says the start was given up, and who presses again gets a second
        // assistant.
        final Map<String, Object> listed = new java.util.concurrent.ConcurrentHashMap<>();
        final PoreloCalls calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        return "List".equals(method) ? Map.copyOf(listed) : Map.of();
                    }
                };
        final var beans =
                new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        final OfferStarter anew =
                new PoreloConfiguration()
                        .offerStarter(
                                calls,
                                projects,
                                service,
                                changes,
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                (project, since) -> List.of());
        try {
            listed.put("tasks", List.of());
            listed.put(
                    "starts",
                    List.of(Map.of("project", "project", "callerKey", "o1", "state", "STARTING")));
            assertThat(anew.assistantStart("project", "o1"))
                    .as("Porelo makes its task")
                    .isInstanceOf(StartResult.Starting.class);

            final Map<String, Object> row =
                    Map.of(
                            "name",
                            "talk-1",
                            "project",
                            "project",
                            "callerKey",
                            "o1",
                            "running",
                            true);
            listed.put("tasks", List.of(row));
            assertThat(anew.assistantStart("project", "o1"))
                    .as("its container is listed, its start not over")
                    .isInstanceOf(StartResult.Starting.class);

            listed.put("starts", List.of());
            assertThat(anew.assistantStart("project", "o1"))
                    .as("its task stands")
                    .isInstanceOfSatisfying(
                            StartResult.Started.class,
                            task -> assertThat(task.container()).isEqualTo("talk-1"));

            listed.put("tasks", List.of());
            assertThat(anew.assistantStart("project", "o1"))
                    .as("Porelo knows nothing of it")
                    .isInstanceOf(StartResult.Refused.class);
        } finally {
            anew.close();
        }
    }

    @Test
    void aStartWhoseAnswerWasLostIsFoundByItsKeyAndTheAnswerTellsItsTask() {
        // Harm: a lost answer reads as not started, and the task is started a second time.
        lookup.script().then(new TaskLookup.Found.Task("box-9", TaskLookup.State.RUNNING));

        final StartedTask answer = only(order(service, "UNATTENDED"));

        assertThat(answer.state()).as("found by the key").isEqualTo(StartedTask.StateWords.STARTED);
        assertThat(answer.container()).as("its task").isEqualTo("box-9");
    }

    private OfferStarter another(
            final StartsHolds read, final Duration firstPass, final Duration retry) {
        return new OfferStarter(
                projects,
                service,
                starts,
                lookup,
                service.stockEnds(),
                read,
                KEY_WAIT,
                firstPass,
                retry);
    }

    @Test
    void aSavedProjectWithNoWindowToldAfterTheOrderStartsItsOffer() throws Exception {
        // Harm: offers recorded by anything but the order wait for an unrelated change.
        projects.onReacted(starter::changed);
        service.handingOver(OfferHandover.NONE);
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        order(service, "UNATTENDED");

        eventually(() -> starts.asked().size() == 1);
    }

    @Test
    void aTaskEventToldAfterItIsRecordedTellsTheStarter() {
        // Harm: the next stage's offers, recorded by a task's event, are never started.
        service.handingOver(OfferHandover.NONE);
        final StoryWorkOrder ordered = order(service, "UNATTENDED");
        final List<String> told = new ArrayList<>();
        projects.onReacted(told::add);

        service.taskEvent(
                "project",
                "task",
                org.fuin.porelo.planner.core.work.Report.refused(
                        ordered.tasks().getFirst().offer(),
                        "box",
                        new org.fuin.porelo.planner.core.work.StartRefusal(
                                "Nope", Map.of(), "no")));

        assertThat(told).as("the starter is told of the project").contains("project");
    }

    @Test
    void aProjectOpenedWithoutAWindowIsToldToTheStarter() {
        // Harm: after a restart an order recorded before it is never started with no window open.
        final List<String> told = new ArrayList<>();
        projects.onReacted(told::add);
        projects.put("project", "https://example.org/other.git", null);

        changes.keep("project");

        assertThat(told).as("a pass is asked for the project opened").contains("project");
    }

    @Test
    void theNewRunIsToldToTheWindowsBeforeTheOrdersAnswerWaitsForTheFirstPass() {
        // Harm: other windows see the run up to a minute late.
        final boolean[] toldBefore = {false};
        projects.onReacted(project -> toldBefore[0] = true);
        final boolean[] seen = {false};
        service.handingOver(
                new OfferHandover() {
                    @Override
                    public Map<String, org.fuin.porelo.planner.core.porelo.StartResult> order(
                            final String project,
                            final List<org.fuin.porelo.planner.core.work.Offered> offers) {
                        seen[0] = toldBefore[0];
                        return OfferHandover.NONE.order(project, offers);
                    }

                    @Override
                    public org.fuin.porelo.planner.core.porelo.StartResult assistant(
                            final String project,
                            final org.fuin.porelo.planner.core.work.Offered offer) {
                        return OfferHandover.NONE.assistant(project, offer);
                    }

                    @Override
                    public void changed(final String project) {}
                });

        order(service, "UNATTENDED");

        assertThat(seen[0]).as("announced before the handover waited").isTrue();
    }

    @Test
    void aReadOfTheHoldsThatThrowsIsAskedAgainAfterThePauseNotTakenAsDone() throws Exception {
        // Harm: one failing read leaves the offer unstarted until an unrelated change.
        final int[] reads = {0};
        final OfferStarter failing =
                another(
                        () -> {
                            if (reads[0]++ == 0) {
                                throw new IllegalStateException("echo marker");
                            }
                            return new StartsHolds.Held.None();
                        },
                        SHORT,
                        PAUSE);
        service.handingOver(failing);
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        order(service, "UNATTENDED");

        eventually(() -> starts.asked().size() == 1);
        failing.close();
    }

    @Test
    void aPlannerWhoseOfferWaitsLongIsIdleBetweenItsPassesSoARestartCanGo() throws Exception {
        // Harm: a held offer keeps the update restart away for as long as the hold lasts.
        final OfferStarter waiting =
                another(StartsHolds.Held.None::new, SHORT, Duration.ofHours(1));
        service.handingOver(waiting);
        starts.then(
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of())));

        order(service, "UNATTENDED");

        eventually(waiting::idle);
        waiting.close();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNATTENDED", "AGENT"})
    void aHoldThatStandsKeepsAnOfferUnstartedAskedAgainAndStartsItOnceTheHoldIsGone(
            final String mode) throws Exception {
        // Harm: a hold ends the retries, so an offer ordered under it waits for an unrelated
        // change after Go on; or a pressed offer is started while Porelo holds the starts.
        final java.util.concurrent.atomic.AtomicBoolean standing =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        final OfferStarter held =
                another(
                        () -> {
                            reads.incrementAndGet();
                            return standing.get()
                                    ? new StartsHolds.Held.Standing(
                                            List.of(
                                                    new StartsHolds.Hold(
                                                            "restart", "h1", null, null)))
                                    : new StartsHolds.Held.None();
                        },
                        SHORT,
                        PAUSE);
        service.handingOver(held);
        starts.then(new PoreloStarts.Outcome.Started("box-1"));

        order(service, mode);

        eventually(() -> reads.get() >= 4);
        assertThat(starts.asked()).as("nothing is started while the hold stands").isEmpty();
        standing.set(false);
        eventually(() -> starts.asked().size() == 1);
        eventually(held::idle);
        assertThat(starts.asked()).as("started once, by the retry alone").hasSize(1);
        held.close();
    }

    @Test
    void theStarterAsTheConfigurationBuildsItReadsPorelosListForTheHoldsBeforeAnyStart()
            throws Exception {
        // Harm: the bean is built with a read that finds no hold, so a hold Porelo names keeps
        // nothing back.
        final List<String> methods = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicBoolean standing =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final PoreloCalls calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        methods.add(method);
                        // The watch asks for Porelo's limits before it follows the tasks.
                        if (method.equals("Limits")) {
                            return Map.of();
                        }
                        if (method.equals("List")) {
                            return Map.of(
                                    "tasks",
                                    List.of(),
                                    "startsHeld",
                                    standing.get()
                                            ? List.of(
                                                    Map.of(
                                                            "kind",
                                                            "restart",
                                                            "id",
                                                            "h1",
                                                            "since",
                                                            "2026-12-01T00:00:00Z"))
                                            : List.of(),
                                    "usageReached",
                                    List.of(),
                                    "deputy",
                                    Map.of("state", "NONE"));
                        }
                        throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                "echo marker");
                    }

                    @Override
                    public void follow(
                            final String method,
                            final Map<String, Object> parameters,
                            final java.util.function.Predicate<Map<String, Object>> reply) {
                        methods.add(method);
                        // One answer, so the planner has read the account's task records.
                        reply.test(
                                Map.of(
                                        "tasks",
                                        List.of(),
                                        "startsHeld",
                                        List.of(),
                                        "usageReached",
                                        List.of(),
                                        "deputy",
                                        Map.of("state", "NONE")));
                        throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                "echo marker");
                    }
                };
        final org.springframework.beans.factory.support.DefaultListableBeanFactory beans =
                new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        final TaskWatch watch =
                new TaskWatch(
                        calls,
                        (project, since) -> List.of(),
                        Set::of,
                        project -> true,
                        project -> {},
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        beans.registerSingleton("taskWatch", watch);
        watch.start();
        eventually(watch::answeredOnce);
        final OfferStarter wired =
                new PoreloConfiguration()
                        .offerStarter(
                                calls,
                                projects,
                                service,
                                changes,
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                (project, since) -> List.of());
        try {
            order(service, "UNATTENDED");
            eventually(() -> methods.contains("List"));
            assertThat(methods)
                    .as("the hold is read and Start is never asked")
                    .doesNotContain("Start");

            standing.set(false);
            wired.changed("project");
            eventually(() -> methods.contains("Start"));
        } finally {
            wired.close();
            watch.close();
        }
    }

    @Test
    void theWiredStarterSendsNoStartWithToolsToAPoreloThatWouldDropThem() throws Exception {
        // Harm: the bean is built without the guard, so an older Porelo gives the task all the
        // project releases.
        final List<String> methods = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Map<String, Object> none =
                Map.of(
                        "startsHeld",
                        List.of(),
                        "usageReached",
                        List.of(),
                        "deputy",
                        Map.of("state", "NONE"));
        final PoreloCalls calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        methods.add(method);
                        return switch (method) {
                            case "Info" ->
                                    Map.of(
                                            "contracts",
                                            List.of(
                                                    Map.of(
                                                            "contract",
                                                            "TaskControl",
                                                            "version",
                                                            "1.2")));
                            case "List" -> none;
                            case "Limits" -> Map.of();
                            default ->
                                    throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                            "echo marker");
                        };
                    }

                    @Override
                    public void follow(
                            final String method,
                            final Map<String, Object> parameters,
                            final java.util.function.Predicate<Map<String, Object>> reply) {
                        methods.add(method);
                        reply.test(method.equals("Start") ? Map.of("container", "box-1") : none);
                        throw new org.fuin.porelo.planner.core.TaskRecords.Unanswered(
                                "echo marker");
                    }
                };
        store.work = Roles.withTools(store.work, "Building", "planner");
        projects.tools(
                new org.fuin.porelo.planner.core.ToolCheck(
                        (project, tools) ->
                                new org.fuin.porelo.planner.core.porelo.ToolReleases.Answer
                                        .Released()));
        final org.springframework.beans.factory.support.DefaultListableBeanFactory beans =
                new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        final TaskWatch watch =
                new TaskWatch(
                        calls,
                        (project, since) -> List.of(),
                        Set::of,
                        project -> true,
                        project -> {},
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        beans.registerSingleton("taskWatch", watch);
        watch.start();
        eventually(watch::answeredOnce);
        final OfferStarter wired =
                new PoreloConfiguration()
                        .offerStarter(
                                calls,
                                projects,
                                service,
                                changes,
                                Duration.ofMinutes(3),
                                beans.getBeanProvider(org.fuin.porelo.wire.LimitFactors.class),
                                beans.getBeanProvider(TaskWatch.class),
                                beans.getBeanProvider(
                                        org.fuin.porelo.planner.app.mock.MockMode.class),
                                (project, since) -> List.of());
        try {
            order(service, "UNATTENDED");
            eventually(() -> methods.contains("Info") || methods.contains("Start"));

            assertThat(methods).contains("Info").doesNotContain("Start");
        } finally {
            wired.close();
            watch.close();
        }
    }

    @Test
    void aStarterIsClosedInTheSameStepAsTheIdleCheckSoNoLaterChangeStartsAPass() throws Exception {
        // Harm: a change between the check and the end starts a pass that calls Start while the
        // planner's context closes.
        final OfferStarter closing =
                another(StartsHolds.Held.None::new, SHORT, Duration.ofHours(1));
        service.handingOver(closing);
        starts.then(
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of())),
                new PoreloStarts.Outcome.Started("box-1"));
        order(service, "UNATTENDED");
        eventually(closing::idle);
        assertThat(starts.asked()).as("one Start so far, held").hasSize(1);

        assertThat(closing.closeIfIdle()).as("idle between its passes: closed").isTrue();
        closing.changed("project");
        Thread.sleep(300);

        assertThat(starts.asked()).as("a closed starter begins no pass").hasSize(1);
    }

    @Test
    void aStarterClosedBetweenItsPassesRunsNoFurtherPass() throws Exception {
        // Harm: the close wakes the waiting starter into one more pass, which writes a hold into
        // the plan whose reason is gone by the next start.
        final var reads = new java.util.concurrent.atomic.AtomicInteger();
        final var passes = new java.util.concurrent.CompletableFuture<Thread>();
        // With a pause of an hour, only the close can wake the waiting starter.
        final OfferStarter closing =
                another(
                        () -> {
                            passes.complete(Thread.currentThread());
                            reads.incrementAndGet();
                            return new StartsHolds.Held.None();
                        },
                        SHORT,
                        Duration.ofHours(1));
        service.handingOver(closing);
        starts.then(
                new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of())));
        order(service, "UNATTENDED");
        final Thread pass = passes.get(10, TimeUnit.SECONDS);
        eventually(() -> closing.idle() && pass.getState() == Thread.State.TIMED_WAITING);
        final int before = reads.get();

        assertThat(closing.closeIfIdle()).as("idle between its passes: closed").isTrue();

        assertThat(pass.join(Duration.ofSeconds(10))).as("its thread ended").isTrue();
        assertThat(reads.get()).as("the holds read, once per pass").isEqualTo(before);
    }

    @Test
    void aStarterWhosePassIsUnderWayIsNotClosedByTheIdleCheck() throws Exception {
        // Harm: the planner ends in the middle of a pass that calls Start.
        final OfferStarter busy =
                another(StartsHolds.Held.None::new, Duration.ofSeconds(60), PAUSE);
        service.handingOver(busy);
        starts.gate = new CountDownLatch(1);
        final var ordering =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> order(service, "UNATTENDED"));
        eventually(() -> !busy.idle());

        assertThat(busy.closeIfIdle()).as("a pass is under way: not closed").isFalse();

        starts.gate.countDown();
        ordering.get(10, TimeUnit.SECONDS);
        eventually(busy::idle);
        assertThat(busy.closeIfIdle()).as("between its passes: closed").isTrue();
    }

    @Test
    void aStarterIsNotClosedUntilTheRecordNamesTheTaskItJustStarted() throws Exception {
        // Harm: the planner starts itself anew while its record still offers a started task, and
        // starts that task a second time.
        final OfferStarter closing =
                new OfferStarter(
                        projects,
                        service,
                        starts,
                        lookup,
                        service.stockEnds(),
                        StartsHolds.Held.None::new,
                        Duration.ofMinutes(1),
                        SHORT,
                        PAUSE);
        service.handingOver(closing);
        starts.then(new PoreloStarts.Outcome.Started("box-1"));
        final StartedTask answer = only(order(service, "UNATTENDED"));
        assertThat(answer.state()).as("started").isEqualTo(StartedTask.StateWords.STARTED);
        // Longer than several passes, between which the starter is idle but for the record.
        for (int at = 0; at < 20; at++) {
            assertThat(closing.closeIfIdle()).as("the record still offers the task").isFalse();
            Thread.sleep(PAUSE.toMillis() / 4 + 1);
        }

        service.taskEvent(
                "project",
                "box-1",
                new org.fuin.porelo.planner.core.work.Report(
                        answer.offer(),
                        org.fuin.porelo.planner.core.work.Event.STARTED,
                        "box-1",
                        "box",
                        null));

        eventually(closing::closeIfIdle);
        assertThat(starts.asked()).as("started once").hasSize(1);
    }

    @Test
    void closingTheStarterAnswersAnOrderThatWaitsForItsFirstPassAtOnce() throws Exception {
        // Harm: shutdown hangs the order's call for the whole first-pass bound.
        final OfferStarter slow =
                another(StartsHolds.Held.None::new, Duration.ofSeconds(60), PAUSE);
        service.handingOver(slow);
        starts.gate = new CountDownLatch(1);
        final var ordering =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> order(service, "UNATTENDED"));
        eventually(() -> !slow.idle());

        slow.close();

        try {
            ordering.get(5, TimeUnit.SECONDS);
        } catch (final java.util.concurrent.TimeoutException late) {
            throw new AssertionError("the order still waited after the starter closed", late);
        }
    }

    // Harm: a plan replaced by a new order keeps its certified keys valid, and no run draws them.
    @Test
    void aRunReplacedByANewOrderHasItsKeyStockEnded() throws Exception {
        final var stocks = new org.fuin.porelo.planner.core.porelo.FakeKeyStocks();
        final WorkService keeping =
                new WorkService(
                        projects,
                        changes,
                        new TaskHelds(),
                        org.fuin.porelo.planner.core.RunStops.unavailable(),
                        stocks);
        final OfferStarter keeper =
                new OfferStarter(
                        projects,
                        keeping,
                        starts,
                        lookup,
                        keeping.stockEnds(),
                        StartsHolds.Held.None::new,
                        KEY_WAIT,
                        SHORT,
                        PAUSE);
        keeping.handingOver(keeper);
        try {
            order(keeping, "UNATTENDED");
            final String first = projects.work("project").snapshot().runs().get("ST1").id();
            keeper.pass("project");

            keeping.orderStoryWork(
                    "project",
                    "ST1",
                    () ->
                            new WorkService.StartBody(
                                    new PlanRequests.Request(
                                            "project",
                                            "ST1",
                                            "Building",
                                            "UNATTENDED",
                                            Basis.of(projects.store("project").board()),
                                            null,
                                            1,
                                            null,
                                            null,
                                            first,
                                            null,
                                            null),
                                    null),
                    WorkService.FindingsWrite.NONE);
            keeper.pass("project");

            final String second = projects.work("project").snapshot().runs().get("ST1").id();
            assertThat(second).as("the order made a new run").isNotEqualTo(first);
            eventually(
                    () -> stocks.ends().calls().contains(List.of("project", "planner/" + first)));
            assertThat(stocks.ends().calls())
                    .as("the old run's stock is ended, never the new run's")
                    .doesNotContain(List.of("project", "planner/" + second));
        } finally {
            keeper.close();
        }
    }

    private static final class Store implements PlanningStore {
        private final Board current;

        private volatile Work work;

        Store() {
            final WorkRule build =
                    new WorkRule(
                            List.of("Backlog"),
                            "Review",
                            "Reading",
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT", "UNATTENDED"),
                            "Build {story} {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
            final WorkRule read =
                    new WorkRule(
                            List.of("Building", "Reworking"),
                            "Review",
                            null,
                            "Reworking",
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT", "UNATTENDED"),
                            "Read {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule("Reworking", null));
            final WorkRule rework =
                    new WorkRule(
                            List.of("Reading"),
                            "Review",
                            "Reading",
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT", "UNATTENDED"),
                            "Rework {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
            work =
                    new Work(
                            Map.of("Building", build, "Reading", read, "Reworking", rework),
                            List.of());
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(
                                            List.of(
                                                    "Backlog",
                                                    "Building",
                                                    "Reading",
                                                    "Reworking",
                                                    "Review"),
                                            List.of(),
                                            List.of())
                                    .marked(List.of("Building", "Reading", "Reworking"), "Review"),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            "AA1", "alpha", "Issue", "Backlog", null, List.of(),
                                            null, null, "")),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        @Override
        public Board board() {
            return current;
        }

        @Override
        public Board refresh() {
            return current;
        }

        @Override
        public Board save(final Revision revision, final Writes writes) {
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
