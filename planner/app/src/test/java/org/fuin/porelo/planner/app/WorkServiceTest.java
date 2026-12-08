package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReportTaking;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Work use cases over the endpoint fixtures' store behavior, without HTTP. */
class WorkServiceTest {
    private Store store;
    private Projects projects;
    private ChangesRegistry changes;
    private WorkService service;
    private final CountDownLatch releasePolls = new CountDownLatch(1);
    private final AtomicInteger reports = new AtomicInteger();

    @BeforeEach
    void serve() {
        store = new Store();
        projects = new Projects((project, repository, branch) -> store);
        projects.put("project", "https://example.org/store.git", null);
        final var scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        releasePolls.await();
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects, Duration.ofHours(1), scheduler);
        changes.addFollower(
                new ChangesRegistry.Follower() {
                    @Override
                    public void followed(final String project) {}

                    @Override
                    public void left(final String project) {}

                    @Override
                    public void reported(final String project) {
                        reports.incrementAndGet();
                    }
                });
        service = new WorkService(projects, changes);
    }

    @AfterEach
    void close() {
        releasePolls.countDown();
        changes.close();
        projects.forgetAll();
    }

    private Supplier<WorkService.StartBody> start(final Basis seen) {
        return start("Building", seen, null);
    }

    private static Supplier<WorkService.StartBody> start(
            final String to,
            final Basis seen,
            final @Nullable List<WorkService.RepositoryChoice> repositories) {
        return () ->
                new WorkService.StartBody(
                        new WorkRequests.Request(
                                "project", "ST1", to, "AGENT", seen, null, null, 1, null, null,
                                null, null),
                        repositories);
    }

    private String offer() {
        service.orderStoryWork("project", "ST1", start(Basis.of(store.board())));
        return projects.work("project").snapshot().runs().get("ST1").offers().getFirst().id();
    }

    private Report started(final String offer) {
        return new Report(offer, Event.STARTED, "box-" + offer, "workstation", null);
    }

    private Report ended(final String offer, final String answer, final boolean landed) {
        return new Report(
                offer,
                Event.ENDED,
                "box-" + offer,
                "workstation",
                new Ended(
                        Instant.EPOCH.toString(),
                        true,
                        "",
                        answer,
                        0,
                        landed
                                ? List.of(
                                        new NextStep.Landing(
                                                "porelo/build",
                                                "refs/landed/build/porelo/build",
                                                "origin/landed/build/porelo/build",
                                                "0123456789abcdef0123456789abcdef01234567"))
                                : List.of()));
    }

    private static Changes.Frame announced(final Changes.Subscription window) throws Exception {
        final var frame = window.nextFrame(Duration.ZERO);
        assertThat(frame)
                .as("the use case announces its saved board or run generation")
                .isPresent();
        return frame.orElseThrow();
    }

    @Test
    void aStartRecordsItsOffersAndAnnouncesWithoutWritingTheBoard() throws Exception {
        // Harm: the window starts an offer that is absent from the record or other windows.
        try (var window = changes.subscribe("project")) {
            final String offer = offer();
            assertThat(projects.work("project").snapshot().runs().get("ST1").offers())
                    .as("the offered task is kept before it can start")
                    .extracting(Offer::id)
                    .containsExactly(offer);
            assertThat(store.saves).as("an offer changes no planning state").isEqualTo(1);
            assertThat(announced(window).work().runs())
                    .as("the offered run reaches the window")
                    .containsKey("ST1");
        }
    }

    @Test
    void aStaleStartIsRefusedBeforeAnyOfferCanLeave() {
        // Harm: work based on an older story would replace someone else's plan.
        final Basis old = new Basis(Map.of("ST1", Version.of("earlier", "ST1")));
        assertThat(catchThrowable(() -> service.orderStoryWork("project", "ST1", start(old))))
                .as("the story changed since it was seen")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(projects.work("project").snapshot().runs()).as("no offer recorded").isEmpty();
        assertThat(store.saves).as("no state written").isEqualTo(1);
    }

    @Test
    void coresRuleRefusesAnUnavailableTargetWithoutRecordingWork() {
        // Harm: a task would run outside the workflow's working states.
        final var request =
                new WorkRequests.Request(
                        "project",
                        "ST1",
                        "Review",
                        "AGENT",
                        Basis.of(store.board()),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.orderStoryWork(
                                                "project",
                                                "ST1",
                                                () -> new WorkService.StartBody(request, null)));
        assertThat(refusal.name())
                .as("core refuses a target that offers no work")
                .isEqualTo("WorkNotAllowed");
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartForAMissingStoryIsToldBeforeItsBodyIsRead() {
        // Harm: a start for a story the board no longer holds would be answered as a bad body,
        // so the window would not learn the story is gone.
        final AtomicInteger read = new AtomicInteger();
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST9",
                                        () -> {
                                            read.incrementAndGet();
                                            throw WorkRefusal.invalidSettings();
                                        }));
        assertThat(refused)
                .as("the story is not on the board")
                .isInstanceOf(StoreException.NoSuchStory.class);
        assertThat(read.get()).as("the body is not read for a missing story").isZero();
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartTowardAStateTheWorkflowLacksIsRefusedAsInvalidSettingsBeforeItsVersions() {
        // Harm: a start toward a state no board column shows would be told to look at the board
        // again, as if a newer board would take it.
        final Basis old = new Basis(Map.of("ST1", Version.of("earlier", "ST1")));
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project", "ST1", start("Nowhere", old, null)));
        assertThat(refused)
                .as("the target is no state of the workflow, whatever the versions seen")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("InvalidSettings"));
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void aStartNamingARoleTheWorkRulesLackIsRefusedAsInvalidSettings() {
        // Harm: a caller could hand a main rights its role does not define.
        final var choice =
                new WorkService.RepositoryChoice(
                        "alpha",
                        List.of("AA1"),
                        "main",
                        "no-such-role",
                        "codex",
                        "model",
                        "Build it.",
                        null,
                        List.of());
        final Throwable refused =
                catchThrowable(
                        () ->
                                service.orderStoryWork(
                                        "project",
                                        "ST1",
                                        start(
                                                "Building",
                                                Basis.of(store.board()),
                                                List.of(choice))));
        assertThat(refused)
                .as("the role is not the work rules'")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("InvalidSettings"));
        assertThat(projects.work("project").snapshot().runs()).as("nothing offered").isEmpty();
    }

    @Test
    void anEventWritesTheStoreAndAnnouncesBothTheBoardAndTheReport() throws Exception {
        // Harm: planning and task watches would retain the state from before a task started.
        final String offer = offer();
        try (var window = changes.subscribe("project")) {
            service.taskEvent("project", "build", started(offer));
            assertThat(store.board().issue("AA1").orElseThrow().state())
                    .as("the start reached the store")
                    .isEqualTo("Building");
            assertThat(store.saves).as("the start wrote once").isEqualTo(2);
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the saved state reaches the window")
                    .isEqualTo("Building");
            assertThat(reports.get()).as("the task watch reads again").isEqualTo(1);
        }
    }

    @Test
    void anEventAsksASoonReadOfTheProjectsReports() throws Exception {
        // Harm: a report a task wrote beside its event would wait for the next tick to be taken.
        final CountDownLatch asked = new CountDownLatch(1);
        try (var reading =
                new ReportReading(
                        project -> {
                            asked.countDown();
                            return new ReportTaking.Outcome(
                                    List.of(), List.of(), List.of(), List.of());
                        },
                        java.util.Set::of,
                        project -> {},
                        Executors.newVirtualThreadPerTaskExecutor(),
                        null)) {
            service = new WorkService(projects, changes, reading, new TaskHelds());
            service.taskEvent("project", "build", started(offer()));
            assertThat(asked.await(2, TimeUnit.SECONDS))
                    .as("the project's reports are read after the event")
                    .isTrue();
        }
    }

    @Test
    void anUnknownEventIsRefusedAndStillTellsTheTaskWatch() {
        // Harm: a foreign offer could move an issue, or a failed report could leave task watches
        // stale.
        final String unknown = java.util.UUID.randomUUID().toString();
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () -> service.taskEvent("project", "build", started(unknown)));
        assertThat(refusal.name())
                .as("the offer is not this project's")
                .isEqualTo("TaskNotAnswered");
        assertThat(store.saves).as("no state written").isEqualTo(1);
        assertThat(reports.get()).as("a refused event still wakes the task watch").isEqualTo(1);
    }

    @Test
    void aStopRejectsAnotherRunAndAnnouncesTheExactRunItStops() throws Exception {
        // Harm: an old stop would cancel a replacement run, or another window would offer
        // follow-ups.
        offer();
        final Run run = projects.work("project").snapshot().runs().get("ST1");
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.stopStoryWork(
                                                "project",
                                                "ST1",
                                                java.util.UUID.randomUUID().toString()));
        assertThat(refusal.name()).as("the window saw another run").isEqualTo("RunChanged");
        assertThat(projects.work("project").snapshot().runs().get("ST1").stopped())
                .as("a stale stop changed nothing")
                .isFalse();
        try (var window = changes.subscribe("project")) {
            service.stopStoryWork("project", "ST1", run.id());
            assertThat(announced(window).work().runs().get("ST1").stopped())
                    .as("the stop reaches other windows even at the same board revision")
                    .isTrue();
        }
        assertThat(store.saves).as("a stop only changes the run record").isEqualTo(1);
    }

    @Test
    void aStopStopsTheStartedTaskByItsOffersKey() {
        // Harm: stopping the run leaves the task it started running, spending the person's agent.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script().then(new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.Stopped());
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        new org.fuin.porelo.planner.core.RunStops(lookup, stops));

        stopping.stopStoryWork("project", "ST1", null);

        assertThat(lookup.script().calls())
                .as("the task is found by its offer's key")
                .containsExactly(List.of("project", offer));
        assertThat(stops.script().calls())
                .as("its container is stopped")
                .containsExactly(List.of("project", "box-" + offer));
    }

    @Test
    void aStopEndsTheRunsKeyStockOnceAndAgainAtTheNextPassWhereItFailed() {
        // Harm: a stopped plan's certified keys stay valid, so its stock is drawn from for ever.
        final String offer = offer();
        final String run = projects.work("project").snapshot().runs().get("ST1").id();
        final var stocks = new org.fuin.porelo.planner.core.porelo.FakeKeyStocks();
        stocks.ends()
                .then(new org.fuin.porelo.planner.core.porelo.KeyStocks.EndStock.Failed("down"));
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        org.fuin.porelo.planner.core.RunStops.unavailable(),
                        stocks);

        stopping.stopStoryWork("project", "ST1", null);
        stopping.stopStoryWork("project", "ST1", null);
        assertThat(stocks.ends().calls())
                .as("a second stop of the same run asks nothing while the first is waiting")
                .containsExactly(List.of("project", "planner/" + run));
        stopping.endStocksAgain();
        stopping.endStocksAgain();

        assertThat(stocks.ends().calls())
                .as("the failed end is tried again, once, and no more once it is done")
                .containsExactly(
                        List.of("project", "planner/" + run), List.of("project", "planner/" + run));
        assertThat(offer).as("the run had its offer").isNotBlank();
    }

    @Test
    void aTaskThatHoldsWorkStaysAndItsIssueAsksThePersonWithPorelosWords() {
        // Harm: a held task shown as stopped, so its unpushed work is forgotten.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final var lookup = new org.fuin.porelo.planner.core.porelo.FakeTaskLookup();
        final var stops = new org.fuin.porelo.planner.core.porelo.FakeTaskStops();
        lookup.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskLookup.Found.Task(
                                "box-" + offer,
                                org.fuin.porelo.planner.core.porelo.TaskLookup.State.RUNNING));
        stops.script()
                .then(
                        new org.fuin.porelo.planner.core.porelo.TaskStops.Outcome.HoldsWork(
                                "2 commits never reached the gate"));
        final WorkService stopping =
                new WorkService(
                        projects,
                        changes,
                        ReportReading.idle(),
                        new TaskHelds(),
                        new org.fuin.porelo.planner.core.RunStops(lookup, stops));

        final var reply = stopping.stopStoryWork("project", "ST1", null);

        final var issue = reply.work().issues().getFirst();
        assertThat(String.valueOf(issue.reason())).as("the person is asked").isEqualTo("STOP_HELD");
        assertThat(issue.startRefusal().detail())
                .as("Porelo's words reach the person")
                .isEqualTo("2 commits never reached the gate");
        assertThat(
                        projects.work("project")
                                .snapshot()
                                .runs()
                                .get("ST1")
                                .offers()
                                .getFirst()
                                .status())
                .as("the task's offer stays started")
                .isEqualTo("STARTED");
    }

    @Test
    void theFollowTakesAnEndThatCameFromTheRecordsAloneOnce() throws Exception {
        // Harm: with no window connected a task's end is never taken, so the run's next offer
        // never starts; or an end seen twice is saved twice.
        final String offer = offer();
        final Instant began = Instant.parse("2026-11-10T08:00:00Z");
        final java.util.concurrent.atomic.AtomicReference<
                        List<org.fuin.porelo.planner.core.TaskRecord>>
                records = new java.util.concurrent.atomic.AtomicReference<>(List.of());
        final TaskFollower follower =
                new TaskFollower(
                        projects,
                        service,
                        new org.fuin.porelo.planner.app.porelo.PoreloTaskLook(
                                (project, since) -> records.get()),
                        new org.fuin.porelo.planner.core.ResultTaking(
                                new org.fuin.porelo.planner.core.porelo.FakeTaskResults(),
                                WorkRequests::resultFromBytes,
                                service::takeStageResult));
        records.set(
                List.of(
                        new org.fuin.porelo.planner.core.TaskRecord(
                                        "box-" + offer,
                                        "project",
                                        null,
                                        List.of(),
                                        began,
                                        began.plusSeconds(60),
                                        org.fuin.porelo.planner.core.TaskRecord.End.DONE,
                                        List.of(),
                                        offer)
                                .withClosing(
                                        new org.fuin.porelo.planner.core.TaskRecord.Closing(
                                                new Ended(
                                                        began.plusSeconds(60).toString(),
                                                        true,
                                                        "",
                                                        "Built",
                                                        0),
                                                List.of()))));

        follower.changed("project");
        follower.changed("project");

        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!"ENDED"
                        .equals(
                                projects.work("project")
                                        .snapshot()
                                        .runs()
                                        .get("ST1")
                                        .offers()
                                        .getFirst()
                                        .status())
                && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        follower.close();
        final Offer taken =
                projects.work("project").snapshot().runs().get("ST1").offers().getFirst();
        assertThat(taken.status()).as("the record's end ended the offer").isEqualTo("ENDED");
        assertThat(taken.containerId()).as("bound by the record's task").isEqualTo("box-" + offer);
    }

    @Test
    void aDiscussionRecordsOnlyItsOfferAndTheCoreRefusesAnEmptyIdea() throws Exception {
        // Harm: reports would be lost if their discussion offer was not followed.
        try (var window = changes.subscribe("project")) {
            service.discussIdea("project", "Keep the data.", false);
            assertThat(projects.work("project").snapshot().followed())
                    .as("discussion reports will be read")
                    .hasSize(1);
            assertThat(window.nextFrame(Duration.ZERO))
                    .as("a discussion announces no board change")
                    .isEmpty();
        }
        assertThat(catchThrowable(() -> service.discussIdea("project", "", false)))
                .as("core rejects an empty discussion")
                .isInstanceOf(WorkRefusal.class);
        assertThat(store.saves).as("a discussion writes no planning state").isEqualTo(1);
    }

    @Test
    void aProposalUsesTheCoreRulesAndRecordsNothing() {
        // Harm: merely inspecting work must never cause tasks to be offered.
        assertThat(
                        service.proposeStoryWork(
                                "project", "ST1", new WorkRequests.Proposal("Building", null)))
                .as("a valid proposal")
                .isNotNull();
        assertThat(
                        catchThrowable(
                                () ->
                                        service.proposeStoryWork(
                                                "project",
                                                "ST1",
                                                new WorkRequests.Proposal("Review", null))))
                .as("the core rejects unavailable work")
                .isInstanceOf(WorkRefusal.class);
        assertThat(projects.work("project").snapshot().runs())
                .as("no run recorded by a proposal")
                .isEmpty();
    }

    @Test
    void aForeignStageResultIsTakenForNoOfferAndWritesNothing() {
        // Harm: a result of another project's task would write this project's issues.
        final var taken =
                service.takeStageResult(
                        "project",
                        "build",
                        java.util.UUID.randomUUID().toString(),
                        new HandedResults.HandIn(null, "No result.", List.of()));
        assertThat(taken)
                .as("the offer is foreign, so there is no outcome to take")
                .isEqualTo(org.fuin.porelo.planner.core.ResultTaking.Taken.TAKEN);
        assertThat(store.saves).as("no planning write").isEqualTo(1);
    }

    private String stoppedReading() {
        final String build = offer();
        service.taskEvent("project", "build", started(build));
        service.taskEvent("project", "build", ended(build, "Built", true));
        final String reader =
                projects.work("project").snapshot().runs().get("ST1").offers().getLast().id();
        service.taskEvent("project", "read", started(reader));
        service.taskEvent(
                "project",
                "read",
                ended(reader, "Findings:\n1. blocking | - | - | Preserve data", false));
        return reader;
    }

    private WorkRequests.ReadingRequest choice(final int round, final Basis seen) {
        return new WorkRequests.ReadingRequest(
                "ST1", round, "REVIEW_ANYWAY", "", seen, null, null, null);
    }

    @Test
    void aReadingChoiceRejectsStaleRoundsAndVersionsThenWritesAndAnnounces() throws Exception {
        // Harm: a choice made for older findings or an older issue would discard current work.
        final Basis before = Basis.of(store.board());
        stoppedReading();
        final int saved = store.saves;
        final WorkRefusal wrongRound =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.chooseReading(
                                                "project",
                                                "AA1",
                                                choice(2, Basis.of(store.board()))));
        assertThat(wrongRound.name())
                .as("the completed reading changed")
                .isEqualTo("ReadingRoundChanged");
        assertThat(catchThrowable(() -> service.chooseReading("project", "AA1", choice(1, before))))
                .as("the issue changed since it was seen")
                .isInstanceOf(StoreException.Changed.class);
        assertThat(store.saves).as("refused choices wrote nothing").isEqualTo(saved);
        try (var window = changes.subscribe("project")) {
            service.chooseReading("project", "AA1", choice(1, Basis.of(store.board())));
            assertThat(store.board().issue("AA1").orElseThrow().state())
                    .as("the choice reached the store")
                    .isEqualTo("Review");
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the saved choice reaches other windows")
                    .isEqualTo("Review");
        }
    }

    @Test
    void coreRefusesAReadingChoiceBeforeTheReadingStops() {
        // Harm: a choice could discard findings that have not arrived yet.
        offer();
        final WorkRefusal refusal =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.chooseReading(
                                                "project",
                                                "AA1",
                                                choice(1, Basis.of(store.board()))));
        assertThat(refusal.name())
                .as("there is no completed stopped reading")
                .isEqualTo("ReadingNotStopped");
        assertThat(store.saves).as("no planning state changed").isEqualTo(1);
    }

    @Test
    void everyWorkWriterWaitsForTheProjectsExistingWriter() throws Exception {
        // Harm: two writers could replace each other's offers or record generations.
        final String offer = offer();
        final List<Runnable> writers =
                List.of(
                        () ->
                                service.orderStoryWork(
                                        "project", "ST1", start(Basis.of(store.board()))),
                        () -> service.taskEvent("project", "build", started(offer)),
                        () -> service.stopStoryWork("project", "ST1", null),
                        () -> service.discussIdea("project", "Keep the data.", false),
                        () ->
                                service.chooseReading(
                                        "project", "AA1", choice(1, Basis.of(store.board()))),
                        () ->
                                service.takeStageResult(
                                        "project",
                                        "build",
                                        offer,
                                        new HandedResults.HandIn(null, "No result.", List.of())));
        for (final Runnable writer : writers) {
            final CountDownLatch held = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch entered = new CountDownLatch(1);
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                final var owner =
                        threads.submit(
                                () ->
                                        projects.work("project")
                                                .gate()
                                                .alone(
                                                        () -> {
                                                            held.countDown();
                                                            try {
                                                                release.await();
                                                            } catch (
                                                                    final InterruptedException
                                                                            interrupted) {
                                                                Thread.currentThread().interrupt();
                                                            }
                                                            return true;
                                                        }));
                try {
                    assertThat(held.await(2, TimeUnit.SECONDS))
                            .as("the competing writer holds the lock")
                            .isTrue();
                    final var waiting =
                            threads.submit(
                                    () -> {
                                        entered.countDown();
                                        return catchThrowable(writer::run);
                                    });
                    assertThat(entered.await(2, TimeUnit.SECONDS))
                            .as("the use case is trying to write")
                            .isTrue();
                    assertThat(catchThrowable(() -> waiting.get(100, TimeUnit.MILLISECONDS)))
                            .as("the use case cannot finish while another writer holds the project")
                            .isInstanceOf(TimeoutException.class);
                    release.countDown();
                    waiting.get(2, TimeUnit.SECONDS);
                    owner.get(2, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
            }
        }
    }

    private AnalysisStore analysis() {
        changes.close();
        projects.forgetAll();
        final AnalysisStore stages = new AnalysisStore();
        projects = new Projects((project, repository, branch) -> stages);
        projects.put("project", "https://example.org/store.git", null);
        final var scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.execute(
                () -> {
                    try {
                        releasePolls.await();
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
        changes = new ChangesRegistry(projects, Duration.ofHours(1), scheduler);
        service = new WorkService(projects, changes);
        return stages;
    }

    private String stageOffer(final AnalysisStore stages) {
        final var request =
                new WorkRequests.Request(
                        "project",
                        "ST1",
                        "In analysis",
                        "AGENT",
                        Basis.of(stages.board()),
                        null,
                        null,
                        1,
                        null,
                        null,
                        null,
                        null);
        return service.orderStoryWork(
                        "project", "ST1", () -> new WorkService.StartBody(request, null))
                .tasks()
                .getFirst()
                .offer();
    }

    private HandedResults.HandIn result(final String size) {
        return new HandedResults.HandIn(
                new HandedResults.File(
                        "porelo-stage-result-1",
                        "ANALYSIS",
                        List.of(
                                new HandedResults.Entry(
                                        "AA1",
                                        "Read it.\nChange it.",
                                        size,
                                        "One module.",
                                        null,
                                        List.of("The bound."),
                                        null,
                                        null,
                                        null,
                                        null))),
                null,
                List.of());
    }

    @Test
    void aStageResultReachesTheStoreOnceAndAnnouncesItsSavedIssues() throws Exception {
        // Harm: the board could show an analyzed issue without a plan, or save the same result
        // twice.
        final AnalysisStore stages = analysis();
        final String offer = stageOffer(stages);
        service.taskEvent("project", "analyze", started(offer));
        try (var window = changes.subscribe("project")) {
            final var saved = service.takeStageResult("project", "analyze", offer, result("M"));
            final var again = service.takeStageResult("project", "analyze", offer, result("XL"));
            assertThat(stages.results).as("one result was saved").hasSize(1);
            assertThat(stages.results.getFirst().issues().getFirst().plan())
                    .as("the plan reached the store")
                    .isEqualTo("Read it.\nChange it.");
            assertThat(stages.results.getFirst().issues().getFirst().size())
                    .as("the first result stands")
                    .isEqualTo("M");
            assertThat(List.of(saved, again))
                    .as("each is taken, the second answered from the first outcome")
                    .containsOnly(org.fuin.porelo.planner.core.ResultTaking.Taken.TAKEN);
            assertThat(announced(window).board().issue("AA1").orElseThrow().state())
                    .as("the stage's saved state reaches the window")
                    .isEqualTo("Analyzed");
        }
    }

    @Test
    void aStageResultBeforeStartOrWithInvalidFieldsSavesNothing() {
        // Harm: an unstarted task or a malformed result would count an issue analyzed.
        final AnalysisStore stages = analysis();
        final String offer = stageOffer(stages);
        service.takeStageResult("project", "analyze", offer, result("M"));
        assertThat(projects.work("project").snapshot().results())
                .as("a task that has not started leaves no outcome")
                .isEmpty();
        service.taskEvent("project", "analyze", started(offer));
        service.takeStageResult("project", "analyze", offer, result("XXL"));
        assertThat(projects.work("project").snapshot().results().get(offer).status())
                .as("the size is outside the accepted sizes, recorded as the offer's outcome")
                .isEqualTo(HandedResults.REFUSED);
        assertThat(stages.results).as("no result saved after either refusal").isEmpty();
    }

    @Test
    void anEventOfAStartedOfferRefusesAnotherTaskOrContainer() {
        // Harm: a report could rebind an offer to a different running task.
        final String offer = offer();
        service.taskEvent("project", "build", started(offer));
        final int saved = store.saves;
        final WorkRefusal conflict =
                (WorkRefusal)
                        catchThrowable(
                                () ->
                                        service.taskEvent(
                                                "project",
                                                "other",
                                                new Report(
                                                        offer,
                                                        Event.STARTED,
                                                        "another-box",
                                                        "workstation",
                                                        null)));
        assertThat(conflict.name())
                .as("an offer is bound to exactly one task and container")
                .isEqualTo("TaskEventConflict");
        assertThat(store.saves)
                .as("a conflicting event changes no planning state")
                .isEqualTo(saved);
    }

    @Test
    void everyRefusedWriteStillAnnouncesTheBoardTheStoreNowHolds() throws Exception {
        // Harm: a write refused after a concurrent board change could leave other windows stale.
        final String offer = offer();
        final List<Runnable> refused =
                List.of(
                        () ->
                                service.orderStoryWork(
                                        "project", "ST1", start(Basis.of(store.board()))),
                        () ->
                                service.taskEvent(
                                        "project",
                                        "foreign",
                                        started(java.util.UUID.randomUUID().toString())),
                        () ->
                                service.stopStoryWork(
                                        "project", "ST1", java.util.UUID.randomUUID().toString()),
                        () ->
                                service.chooseReading(
                                        "project", "AA1", choice(1, Basis.of(store.board()))));
        int revision = 10;
        for (final Runnable write : refused) {
            try (var window = changes.subscribe("project")) {
                final Board before = store.current;
                store.current =
                        new Board(
                                new Revision("r" + revision++),
                                before.workflow(),
                                before.stories(),
                                before.issues(),
                                before.work(),
                                before.repositories());
                assertThat(catchThrowable(write::run))
                        .as("the core refused the write")
                        .isInstanceOf(WorkRefusal.class);
                assertThat(announced(window).board().revision())
                        .as("the refusal's finally still tells the window the current board")
                        .isEqualTo(store.current.revision());
            }
        }
    }

    private static final class AnalysisStore implements PlanningStore {
        private Board current;
        private final Map<String, String> states = new java.util.LinkedHashMap<>();
        private final List<StageResult> results = new ArrayList<>();
        private int saves;

        /** One issue AA1 in Backlog and an analysis from it. */
        AnalysisStore() {
            this(
                    "In analysis",
                    new WorkRule(
                            List.of("Backlog"),
                            "Analyzed",
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Analyze {story}: {issues}; {tasks}",
                            Map.of("codex", "model"),
                            Map.of(),
                            WorkRule.Result.ANALYSIS,
                            Roles.forRule(null, WorkRule.Result.ANALYSIS)),
                    List.of("Backlog", "In analysis", "Analyzed", "Finished"),
                    "Backlog",
                    List.of("AA1"));
        }

        AnalysisStore(
                final String working,
                final WorkRule rule,
                final List<String> workflow,
                final String from,
                final List<String> ids) {
            ids.forEach(id -> states.put(id, from));
            current =
                    new Board(
                            new Revision("r1"),
                            new Workflow(workflow, List.of(), List.of("Finished")),
                            List.of(new Story("ST1", "Story", from, "High", null, ids, "", null)),
                            issues(),
                            new Work(Map.of(working, rule), List.of()),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        private List<Issue> issues() {
            return states.entrySet().stream()
                    .map(
                            entry ->
                                    new Issue(
                                            entry.getKey(),
                                            "alpha",
                                            "Issue",
                                            entry.getValue(),
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "**What must be true.** It works.",
                                            Worker.AGENT,
                                            Risk.ORDINARY))
                    .toList();
        }

        private void moved(final Map<String, String> to) {
            saves++;
            states.putAll(to);
            current =
                    new Board(
                            new Revision("r" + (saves + 1)),
                            current.workflow(),
                            current.stories(),
                            issues(),
                            current.work(),
                            current.repositories());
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
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            writes.issues().forEach((id, state) -> to.put(id, state));
            moved(to);
            return current;
        }

        @Override
        public Board saveResult(final StageResult result) {
            results.add(result);
            final Map<String, String> to = new java.util.LinkedHashMap<>();
            result.issues().forEach(issue -> to.put(issue.id(), issue.to()));
            result.verdicts().forEach(verdict -> to.put(verdict.id(), verdict.to()));
            moved(to);
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }

    private static final class Store implements PlanningStore {
        private Board current;
        private int saves = 1;

        private Store() {
            final WorkRule build =
                    new WorkRule(
                            List.of("Backlog"),
                            "Review",
                            "Reading",
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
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
                            List.of("AGENT"),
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
                            List.of("AGENT"),
                            "Rework {issues}",
                            Map.of("codex", "model"),
                            Roles.forRule(null, null));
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
                                    List.of()),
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
                            new Work(
                                    Map.of("Building", build, "Reading", read, "Reworking", rework),
                                    List.of()),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        /** Supplies the same snapshot to every read. */
        @Override
        public Board board() {
            return current;
        }

        /** Keeps refresh local to the fake. */
        @Override
        public Board refresh() {
            return current;
        }

        /** Makes the actual planning effect observable through HTTP. */
        @Override
        public Board save(final Revision revision, final Writes writes) {
            final Issue old = current.issues().getFirst();
            final String state = writes.issues().getOrDefault(old.id(), old.state());
            current =
                    new Board(
                            new Revision("r" + ++saves),
                            current.workflow(),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            state,
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            old.id(),
                                            old.repository(),
                                            old.title(),
                                            state,
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "",
                                            writes.workers().getOrDefault(old.id(), old.worker()),
                                            Risk.ORDINARY)),
                            current.work(),
                            current.repositories());
            return current;
        }

        /** The fixture has one participating issue. */
        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }
    }
}
