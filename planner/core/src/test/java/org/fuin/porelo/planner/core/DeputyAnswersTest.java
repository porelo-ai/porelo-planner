package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A plan's deputy answers what an issue of its plan asks, within a bound, and nothing else. */
class DeputyAnswersTest {

    private static final String PLAN = "plan-1";

    private static final String DEPUTY = "66666666-6666-4666-8666-666666666666";

    private static final String BLOCKING = "Findings:\n1. blocking | - | - | Preserve data";

    private static final Role DEPUTY_ROLE =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
    private final FakePlanCodec codec = new FakePlanCodec();
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock =
            new Clock() {
                @Override
                public java.time.ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            };
    private PlannedRecord record = new PlannedRecord(f.record, codec, clock);
    private WorkRun run = opened();

    /** Who calls, as the deputy the plan started unless a test says otherwise. */
    private DeputyAnswers.Caller caller = task("deputy-1", DEPUTY, PLAN);

    /** What the project's last pass decided of the plan. */
    private DeputyAnswers.Hold hold = DeputyAnswers.Hold.GOES_ON;

    private Installation.Fact installation = Installation.Fact.ready();

    @BeforeEach
    void readyBoard() {
        estimated();
        released();
    }

    /** The fixture's board as a plan of it can be released. */
    private void estimated() {
        final Board source = f.store.current;
        final Workflow workflow = source.workflow();
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        workflow.states(),
                                        workflow.phases(),
                                        workflow.closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(workflow.working(), workflow.review()),
                        source.stories(),
                        source.issues().stream().map(i -> with(i, i.worker())).toList(),
                        source.repositories());
    }

    /** Starts over with a plan whose log keeps its last four events alone. */
    private void keepingLittle() {
        startOver(4);
    }

    private void startOver(final int events) {
        f = new WorkRunSupport.Fixture();
        record =
                new PlannedRecord(
                        f.record,
                        codec,
                        clock,
                        new PlanStore.Retention(Duration.ofDays(7), events, 16L * 1024 * 1024));
        run = opened();
        caller = task("deputy-1", DEPUTY, PLAN);
        hold = DeputyAnswers.Hold.GOES_ON;
        now = Instant.parse("2026-01-01T00:00:00Z");
        readyBoard();
    }

    // ---- what each answer does ----

    @Test
    void aRefusedStartIsTriedAgain() {
        // Harm: a plan stands still for the night at a refusal that was over a minute later.
        refusedStart();

        answers(DeputyAnswer.RETRY_START);

        final Offer offer = offer();
        assertThat(offer.startRefusal()).as("no refusal keeps the offer back").isNull();
        assertThat(StartRule.waits(work(), offer, f.store.board(), f.store.work))
                .as("the plan takes the offer again")
                .isTrue();
        asksNobody();
        start(offer, "again");
        assertThat(state()).as("the task started").isEqualTo("Building");
    }

    @Test
    void aRefusalAfterTheDeputysRetryIsTheNextOneUntilAStartSucceeds() {
        // Harm: each retry begins the count anew, so nobody ever sees that a start is refused
        // again and again.
        retries(2);
        refusedStart();
        for (int refusals = 1; refusals <= 2; refusals++) {
            assertThat(f.record.value.refusedStarts())
                    .as("refusals")
                    .isEqualTo(Map.of("AA1", new RefusedStarts(PLAN, refusals)));
            answers(DeputyAnswer.RETRY_START);
            assertThat(f.record.value.refusedStarts())
                    .as("the retry leaves the count")
                    .isEqualTo(Map.of("AA1", new RefusedStarts(PLAN, refusals)));
            if (refusals == 1) {
                refusedStart();
            }
        }

        start(offer(), "again");

        assertThat(f.record.value.refusedStarts()).as("once it started").isEmpty();
    }

    @Test
    void anIssueReturnedToItsWorkIsOfferedOnceAlsoAfterAStopOfThePlanner() {
        // Harm: the planner stops after the deputy's answer, and two tasks build the issue, or
        // none does.
        failedBuild("build");
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        final DeputyAnswers.Given given = give(asked);
        final Offer again = offer();

        run = opened();
        run.opened();
        run.looked(f.store.board());
        assertThat(give(asked)).as("sent again").isEqualTo(given);

        assertThat(offer()).as("the one offer").isEqualTo(again);
        start(again, "again");
        run.looked(f.store.board());
        assertThat(work().offers())
                .extracting(Offer::status)
                .as("the failed task and the one at work")
                .containsExactly("ENDED", "STARTED");
        asksNobody();
    }

    @Test
    void aFailedTasksIssueIsWorkedAgainWhereItStood() {
        // Harm: the issue of a failed task is offered in another state or never starts, since the
        // planner takes its state for another planner's.
        failedBuild("build");

        answers(DeputyAnswer.RETURN_TO_WORKING);

        asksNobody();
        final Offer again = offer();
        assertThat(again.binding().state()).as("where it is worked").isEqualTo("Building");
        assertThat(again.binding().mode()).as("as the failed task ran").isEqualTo("AGENT");
        start(again, "again");
        end(again, "again", WorkRunSupport.ended("Built"));
        assertThat(state()).as("the work goes on to its reading").isEqualTo("Reading");
    }

    @Test
    void aFailedReadingIsReadAgain() {
        // Harm: a reader that crashed leaves its issue unread, or grants a rework of nothing.
        built();
        final Offer reader = offer();
        start(reader, "reading");
        end(reader, "reading", failed());
        assertThat(reason()).as("the failed reading asks").isEqualTo("FAILED");

        answers(DeputyAnswer.RETURN_TO_WORKING);

        asksNobody();
        assertThat(offer().binding().state()).as("read again").isEqualTo("Reading");
    }

    @Test
    void aBlockedReadingGoesToItsRework() {
        // Harm: the rework starts without the findings it has to fix.
        blockedReading();

        answers(DeputyAnswer.OFFER_REWORK);

        asksNobody();
        assertThat(offer().binding().state()).as("what is offered").isEqualTo("Reworking");
        assertThat(offer().arguments().prompt()).as("its findings").contains("Preserve data");
    }

    @Test
    void anIssueLeftToThePersonGoesOnAsking() {
        // Harm: what the deputy could not settle vanishes from what the person sees.
        failedBuild("build");
        final String mark = item().mark();

        answers(DeputyAnswer.LEAVE);

        assertThat(reason()).as("still asks").isEqualTo("FAILED");
        assertThat(progress().needsYou()).as("the person is asked").isTrue();
        assertThat(item().mark()).as("the same item").isEqualTo(mark);
        assertThat(plans().report(null, false, 1000, entry -> 1, "project").page().entries())
                .as("the report still leaves it to the person")
                .anySatisfy(
                        entry ->
                                assertThat(entry.group())
                                        .isEqualTo(
                                                org.fuin.porelo.planner.core.plan.PlanReport.Group
                                                        .LEFT_FOR_PERSON));
        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }

    @Test
    void anIssueThatAsksAnewAfterItWasLeftIsAnsweredAgain() {
        // Harm: one answer left to the person takes the issue from the deputy for ever.
        refusedStart();
        answers(DeputyAnswer.LEAVE);
        put(change(work(), "INVALID_FINDINGS"));
        put(change(work(), WorkRun.START_REFUSED));

        answers(DeputyAnswer.RETRY_START);

        asksNobody();
    }

    // ---- who answers what ----

    @Test
    void whatOnlyThePersonAnswersIsRefusedForEveryAnswer() {
        // Harm: the deputy decides what the person kept for themselves.
        failedBuild("build");
        for (final String reason : DeputyAnswer.reasons()) {
            if (DeputyAnswer.to(reason).isEmpty()) {
                put(change(work(), reason));
                for (final DeputyAnswer answer : DeputyAnswer.values()) {
                    refused("PersonOnly", answer);
                }
            }
        }
        put(change(work(), "A_LATER_REASON"));
        refused("PersonOnly", DeputyAnswer.LEAVE);
    }

    @Test
    void anAnswerOfAnotherReasonIsRefused() {
        // Harm: an issue is worked again whose start was refused, beside the offer that waits.
        failedBuild("build");
        refused("NotTheDeputys", DeputyAnswer.RETRY_START);
        refused("NotTheDeputys", DeputyAnswer.OFFER_REWORK);
        put(change(work(), "INVALID_FINDINGS"));
        refused("NotTheDeputys", DeputyAnswer.RETURN_TO_WORKING);
        put(change(work(), WorkRun.START_REFUSED));
        refused("NotTheDeputys", DeputyAnswer.RETURN_TO_WORKING);
    }

    @Test
    void aRefusedStartThePersonPressesIsThePersonsToTryAgain() {
        // Harm: the answer is taken, but only the person's press starts such a task, so its refusal
        // is gone, nobody is asked and no task starts.
        refusedStart("ProviderUnreachable", "AGENT");

        refused("PersonOnly", DeputyAnswer.RETRY_START);
        assertThat(Objects.requireNonNull(open().needs().get("AA1")).answers())
                .as("the deputy may only leave it to the person")
                .containsExactly(DeputyAnswer.LEAVE);
        answers(DeputyAnswer.LEAVE);
        assertThat(reason()).as("it asks the person still").isEqualTo(WorkRun.START_REFUSED);
    }

    @Test
    void aStartNobodyKnowsTheFateOfIsThePersons() {
        // Harm: a second task works beside one that did start, or the deputy puts aside what
        // only the person can look after.
        for (final String name : List.of(OfferStarts.START_UNKNOWN, OfferStarts.NOT_STARTED)) {
            startOver(64);
            refusedStart(name);

            refused("PersonOnly", DeputyAnswer.RETRY_START);
            refused("PersonOnly", DeputyAnswer.LEAVE);
        }
    }

    @Test
    void aPlanOverItsOwnBoundTakesOnlyThatAnItemIsLeft() {
        // Harm: a retry is used up on a start the plan's bound holds back all the same, or an
        // item nobody can work now cannot be left to the person.
        failedBuild("build");
        hold = DeputyAnswers.Hold.OVER_BOUND;
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        for (final DeputyAnswers.Caller each : List.<DeputyAnswers.Caller>of(caller, w -> null)) {
            caller = each;
            assertThatThrownBy(() -> give(asked))
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal -> {
                                assertThat(refusal.name()).isEqualTo("PlanNotRunning");
                                assertThat(refusal.parameters()).containsEntry("state", "HELD");
                            });
        }
        assertThat(item().count("RETURN_TO_WORKING")).as("nothing is used up").isZero();

        answers(DeputyAnswer.LEAVE);
        assertThat(reason()).as("still asks").isEqualTo("FAILED");
    }

    @Test
    void anIssueAPersonWorksIsThePersons() {
        // Harm: an agent starts on what a person has in hand.
        failedBuild("build");
        f.store.current =
                WorkRunSupport.changed(f.store.current, "AA1", i -> with(i, Worker.MANUAL));

        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
        refused("PersonOnly", DeputyAnswer.LEAVE);
    }

    @Test
    void anIssueSomebodyMovedIsThePersons() {
        // Harm: work somebody took back or handed on starts again.
        failedBuild("build");
        f.store.current = WorkRunSupport.moved(f.store.current, "AA1", "Backlog");

        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }

    @Test
    void anIssueMovedAwayAndBackByAnotherIsThePersons() {
        // Harm: the deputy starts work another planner took meanwhile.
        failedBuild("build");
        final Run run = work();
        final Draft draft = new Draft(run);
        run.offers().forEach(offer -> draft.set(offer.withClaim(null)));
        put(draft.freeze());

        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }

    @Test
    void aStoppedOrHaltedRunIsThePersons() {
        // Harm: what the person stopped goes on by itself.
        failedBuild("build");
        final Draft halted = new Draft(work());
        halted.halted = true;
        put(halted.freeze());
        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
        final Draft stopped = new Draft(work());
        stopped.halted = false;
        stopped.stopped = true;
        put(stopped.freeze());
        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }

    // ---- an issue that left for another story of the plan ----

    @Test
    void aRetryOfAStartWhoseIssueAnotherStorysRunTookUpStartsNoSecondTask() {
        // Harm: two tasks build one issue, in the run of the story it left and in that of the one
        // it joined.
        released("AA2");
        waitingUnattended();
        run.report(
                "build", WorkRunSupport.refused(offer().id(), "ProviderUnreachable", "No answer"));
        assertThat(reason()).isEqualTo(WorkRun.START_REFUSED);
        final Offer left = offer();

        stories(List.of(), List.of("AA2", "AA1"));
        run.looked(f.store.board());
        final Run joined = Objects.requireNonNull(f.record.value.runs().get("ST2@" + PLAN));
        assertThat(joined.offers())
                .as("the plan orders the issue into the story it joined by itself")
                .noneMatch(each -> each.binding().issues().contains("AA1"));

        order(new Start(joined.id(), null), "AA2", "AA1");
        final Offer taken =
                only(
                        Objects.requireNonNull(f.record.value.runs().get("ST2@" + PLAN))
                                .offers()
                                .stream()
                                .filter(each -> each.status().equals("OFFERED"))
                                .filter(each -> each.binding().issues().contains("AA1"))
                                .toList());
        assertThat(run.take(taken.id())).isInstanceOf(OfferTakes.Take.Taken.class);
        start(taken, "second");

        answers(DeputyAnswer.RETRY_START);

        assertThat(run.take(left.id()))
                .as("the start tried again, as the plan's pass asks for it")
                .isInstanceOf(OfferTakes.Take.Lost.class);
        assertThat(f.record.value.runs().values())
                .flatExtracting(Run::offers)
                .filteredOn(each -> each.binding().issues().contains("AA1"))
                .extracting(each -> each.status() + " " + each.binding().story())
                .as("the issue's work")
                .containsExactlyInAnyOrder("STARTED ST2", "VOID ST1");
        asksNobody();
    }

    /** Releases the plan anew with a second story beside the first, each with one issue. */
    private void released(final String second) {
        f = new WorkRunSupport.Fixture();
        record =
                new PlannedRecord(
                        f.record,
                        codec,
                        clock,
                        new PlanStore.Retention(Duration.ofDays(7), 64, 16L * 1024 * 1024));
        run = opened();
        estimated();
        final Board board = f.store.current;
        final List<Issue> issues = new ArrayList<>(board.issues());
        issues.add(
                with(
                        new Issue(
                                second,
                                "alpha",
                                "Second",
                                "Backlog",
                                null,
                                List.of(),
                                null,
                                null,
                                "**What must be true.** Second."),
                        Worker.AGENT));
        f.store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        issues,
                        board.repositories());
        stories(List.of("AA1"), List.of(second));
        final PlanReleases.Draft draft =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA1", "ST1"),
                                                new Scope.Entry(second, "ST2"))),
                                "project");
        run.releases()
                .release(
                        Objects.requireNonNull(run.plans(PLAN)),
                        draft.plan().revision(),
                        new PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
        for (final String id : List.of("AA1", second)) {
            f.store.current =
                    WorkRunSupport.changed(f.store.current, id, i -> i.withPlan("host-1/" + PLAN));
        }
        put(deputyRun(DEPUTY, PLAN, "DD1", DEPUTY_ROLE));
    }

    /** The board with two stories of the issues given. */
    private void stories(final List<String> first, final List<String> second) {
        final Board board = f.store.current;
        f.store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        List.of(
                                new Story("ST1", "First", "Backlog", "High", null, first, "", null),
                                new Story(
                                        "ST2", "Second", "Backlog", "High", null, second, "",
                                        null)),
                        board.issues(),
                        board.repositories());
    }

    private void order(final Start start, final String... issues) {
        run.order(
                "ST2",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(f.store.board()),
                        null,
                        "",
                        null,
                        null,
                        List.of(issues),
                        null),
                start);
    }

    // ---- the bound ----

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void aStartIsTriedAgainAsOftenAsTheRulesSay(final int retries) {
        // Harm: a start that is refused each time is tried without end.
        retries(retries);
        refusedStart();
        for (int at = 0; at < retries; at++) {
            answers(DeputyAnswer.RETRY_START);
            refusedStart();
        }

        limited(DeputyAnswer.RETRY_START, retries);
        run = opened();
        limited(DeputyAnswer.RETRY_START, retries);
        answers(DeputyAnswer.LEAVE);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void aFailedTaskIsWorkedAgainAsOftenAsTheRulesSay(final int retries) {
        // Harm: a task that fails each time is started without end.
        retries(retries);
        failedBuild("build");
        for (int at = 0; at < retries; at++) {
            answers(DeputyAnswer.RETURN_TO_WORKING);
            failedBuild("build-" + at);
        }

        limited(DeputyAnswer.RETURN_TO_WORKING, retries);
        run = opened();
        limited(DeputyAnswer.RETURN_TO_WORKING, retries);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void aReworkIsOfferedAsOftenAsTheRulesSay(final int retries) {
        // Harm: an issue is reworked and read without end past the rounds the person allowed.
        retries(retries);
        blockedReading();
        for (int at = 0; at < retries; at++) {
            answers(DeputyAnswer.OFFER_REWORK);
            final Offer rework = offer();
            start(rework, "rework-" + at);
            end(rework, "rework-" + at, WorkRunSupport.ended("Reworked"));
            blocked("reading-" + at);
        }

        limited(DeputyAnswer.OFFER_REWORK, retries);
        run = opened();
        limited(DeputyAnswer.OFFER_REWORK, retries);
    }

    @Test
    void theBoundHoldsOnceThePlansLogDroppedTheAnswer() {
        // Harm: a long plan forgets how often its deputy tried and tries for ever.
        keepingLittle();
        refusedStart();
        answers(DeputyAnswer.RETRY_START);
        refusedStart();
        for (int at = 0; at < 6; at++) {
            plans().rename(plan().revision(), "Name " + at, "project");
        }
        assertThat(answered()).as("the log dropped the answer").isEmpty();

        limited(DeputyAnswer.RETRY_START, 1);
    }

    @Test
    void aRetryCountsForEveryIssueOfTheOffer() {
        // Harm: two issues of one task are tried again twice as often as the rules say, or one the
        // person kept starts with the other.
        refusedStart();
        put(together(work(), "AA1", "AA2"));
        final Map<String, DeputyItem> used = new LinkedHashMap<>(f.record.value.deputy());
        used.put(
                DeputyItem.key(PLAN, "AA2"),
                new DeputyItem(1, Map.of(DeputyAnswer.RETRY_START.name(), 1), null));
        items(used);
        limited(DeputyAnswer.RETRY_START, 1);

        used.put(
                DeputyItem.key(PLAN, "AA2"),
                DeputyItem.NONE.answered(last(DeputyAnswer.LEAVE.name())));
        items(used);
        refused("PersonOnly", DeputyAnswer.RETRY_START);

        used.remove(DeputyItem.key(PLAN, "AA2"));
        items(used);
        answers(DeputyAnswer.RETRY_START);
        assertThat(item("AA2").count(DeputyAnswer.RETRY_START.name()))
                .as("counted for the other issue of the offer")
                .isEqualTo(1);
        assertThat(work().issues().get("AA2").needsYou()).as("it asks no more").isFalse();
    }

    @Test
    void whatTheDeputyAnswersIsItsActForEachIssueAndNothingElseIs() {
        // Harm: the plan's chart shows the deputy at rest while it decides, or shows the person's
        // decision as the deputy's.
        refusedStart();
        put(together(work(), "AA1", "AA2"));
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETRY_START);
        refused("NotTheDeputys", DeputyAnswer.OFFER_REWORK);
        assertThat(acts()).as("after a refusal").isEmpty();

        give(asked);
        final List<PlanDeputy.Act> once =
                List.of(
                        PlanDeputy.Act.answer(now, "AA1", "RETRY_START"),
                        PlanDeputy.Act.answer(now, "AA2", "RETRY_START"));
        assertThat(acts()).containsExactlyInAnyOrderElementsOf(once);
        give(asked);
        assertThat(acts()).as("sent again").containsExactlyInAnyOrderElementsOf(once);

        startOver(64);
        caller = work -> null;
        refusedStart();
        answers(DeputyAnswer.RETRY_START);
        assertThat(acts()).as("the person's answer").isEmpty();
    }

    private List<PlanDeputy.Act> acts() {
        return DeputyRecord.of(f.record.value, PLAN).acts();
    }

    @Test
    void thePersonsAnswerIsNeitherBoundNorCounted() {
        // Harm: the person's own answer uses up the deputy's, or is refused by its bound.
        retries(0);
        caller = work -> null;
        refusedStart();

        answers(DeputyAnswer.RETRY_START);

        assertThat(item().count(DeputyAnswer.RETRY_START.name())).as("not counted").isZero();
        assertThat(answered())
                .extracting(PlanEvent::maker)
                .as("told as the person's")
                .containsExactly(Maker.PERSON);
    }

    // ---- once, and only on what was seen ----

    @Test
    void theSameAnswerSentAgainCountsOnce() {
        // Harm: a call repeated after a lost reply uses up the bound or starts a second task.
        failedBuild("build");
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        final DeputyAnswers.Given first = give(asked);
        run = opened();
        final Snapshot stood = f.record.value;

        assertThat(give(asked)).as("answers what the first did").isEqualTo(first);
        assertThat(f.record.value).as("nothing is written").isSameAs(stood);
        final PlanEvent event = only(answered());
        assertThat(event.revision()).as("the revision named").isEqualTo(first.revision());
        assertThat(event.maker()).isEqualTo(Maker.task("deputy", DEPUTY));
        assertThat(event.reason().text()).as("why").isEqualTo("It was the network.");
        assertThat(event.change())
                .containsEntry("was", "FAILED")
                .containsEntry("answer", "RETURN_TO_WORKING");
    }

    @Test
    void anAnswerOnWhatMovedSinceIsRefusedAndSaysWho() {
        // Harm: the deputy answers a refusal it never read.
        refusedStart();
        final DeputyAnswers.Asked seen = asked(DeputyAnswer.RETRY_START);
        put(change(work(), "FAILED"));
        put(change(work(), WorkRun.START_REFUSED));
        refused("ItemMoved", seen);
        refused(
                "ItemMoved",
                new DeputyAnswers.Asked(
                        DeputyAnswer.RETRY_START, "Again.", "another", item().mark()));
        assertThatThrownBy(() -> give(seen))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal ->
                                assertThat(refusal.parameters())
                                        .containsEntry("issue", "AA1")
                                        .containsEntry("state", state())
                                        .containsEntry("maker", "PLANNER")
                                        .containsEntry("revision", plan().revision()));
    }

    @Test
    void theAnswerIsKeptUntilTheIssueAsksAnew() {
        // Harm: the person is not told what was decided for them, or reads an old answer beside a
        // new question.
        refusedStart();
        answers(DeputyAnswer.RETRY_START);
        run = opened();
        final DeputyItem.Last last = Objects.requireNonNull(item().last());
        assertThat(last.stands()).as("the answer stands").isTrue();
        assertThat(last.answer()).isEqualTo("RETRY_START");
        assertThat(last.askedFor()).isEqualTo(WorkRun.START_REFUSED);
        assertThat(last.reason()).isEqualTo("It was the network.");
        assertThat(last.at()).isEqualTo("2026-01-01T00:00:00Z");

        failedBuild("build");

        assertThat(Objects.requireNonNull(item().last()).stands())
                .as("the issue asks anew")
                .isFalse();
        assertThat(item().count("RETRY_START")).as("the count stays").isEqualTo(1);
    }

    // ---- who may answer, and when ----

    @Test
    void aCallerThatIsNotThePlansDeputyIsRefused() {
        // Harm: a build task or the deputy of another plan decides here.
        failedBuild("build");
        for (final Role role : List.of(Roles.ANALYST, DEPUTY_ROLE)) {
            final String other =
                    role == DEPUTY_ROLE
                            ? "77777777-7777-4777-8777-777777777777"
                            : "88888888-8888-4888-8888-888888888888";
            put(deputyRun(other, role == DEPUTY_ROLE ? "plan-2" : PLAN, "CC1", role));
            caller = task("deputy-CC1", other, PLAN);
            refused(
                    role == DEPUTY_ROLE ? "NotThisPlan" : "NeedsRight",
                    DeputyAnswer.RETURN_TO_WORKING);
        }
    }

    @Test
    void aDeputyWhoseOfferEndsBeforeTheWriteChangesNothing() {
        // Harm: a deputy that was replaced decides once more beside the new one.
        failedBuild("build");
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        f.record.onLock =
                () -> {
                    final Run deputy =
                            Objects.requireNonNull(f.record.value.runs().get("ST9@" + PLAN));
                    final Map<String, Run> runs = new LinkedHashMap<>(f.record.value.runs());
                    final Draft over = new Draft(deputy);
                    over.set(RunSaves.withStatus(deputy.offers().getFirst(), "STOPPED"));
                    runs.put(RunKeys.of(deputy), over.freeze());
                    f.record.value = f.record.value.withRuns(f.record.value.generation() + 1, runs);
                };
        final int saves = f.store.saves;

        assertThatThrownBy(() -> give(asked))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("NotThisPlan"));
        assertThat(reason()).as("the issue still asks").isEqualTo("FAILED");
        assertThat(f.store.saves).as("the tracker is as it was").isEqualTo(saves);
        assertThat(answered()).as("no event").isEmpty();
    }

    @Test
    void aHeldOrEndedPlanTakesNoAnswer() {
        // Harm: a deputy goes on deciding in a plan the person ended.
        failedBuild("build");
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        hold = DeputyAnswers.Hold.HELD;
        assertThatThrownBy(() -> give(asked))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("PlanNotRunning");
                            assertThat(refusal.parameters()).containsEntry("state", "HELD");
                        });
        hold = DeputyAnswers.Hold.GOES_ON;
        plans().end(plan().revision(), "project");
        assertThatThrownBy(() -> give(asked))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("PlanNotRunning");
                            assertThat(refusal.parameters()).containsEntry("state", "ENDED");
                        });
    }

    @Test
    void beforeThePlansFirstPassOnlyThePersonAnswers() {
        // Harm: right after a restart a deputy decides in a plan that is held.
        failedBuild("build");
        hold = DeputyAnswers.Hold.UNKNOWN;
        final DeputyAnswers.Asked asked = asked(DeputyAnswer.RETURN_TO_WORKING);
        final Snapshot stood = f.record.value;

        assertThatThrownBy(() -> give(asked)).isInstanceOf(StoreException.Busy.class);
        assertThat(f.record.value).as("nothing is written").isSameAs(stood);

        caller = work -> null;
        give(asked);
        asksNobody();
    }

    @ParameterizedTest
    @EnumSource(Installation.Kind.class)
    void anAnswerStandsOnlyWithItsEvent(final Installation.Kind kind) {
        // Harm: the deputy's decision is acted on and the plan's log never tells it, while the
        // caller is told a revision that holds nothing.
        failedBuild("build");
        installation =
                new Installation.Fact(
                        kind, kind == Installation.Kind.UNREADABLE ? "echo marker" : null);

        if (installation.plansGoOn()) {
            answers(DeputyAnswer.RETURN_TO_WORKING);
        } else {
            refused("WorkRecordUnavailable", asked(DeputyAnswer.RETURN_TO_WORKING));
        }
    }

    // ---- what a deputy is told it may answer ----

    /** What an issue asks for, in each state of the plan, the run and the issue. */
    enum Asks {
        REFUSED,
        REFUSED_UNKNOWN,
        REFUSED_NOT_STARTED,
        REFUSED_USED_UP,
        REFUSED_WITH_A_PERSONS,
        REFUSED_WITH_ONE_USED_UP,
        FAILED,
        FAILED_USED_UP,
        BLOCKING,
        BLOCKING_USED_UP,
        UNREADABLE_FINDINGS,
        LEFT,
        HELD,
        OVER_BOUND,
        NO_PASS_YET,
        ENDED,
        PAST_ITS_END,
        STOPPED,
        HALTED,
        SAVE_IN_FLIGHT,
        MANUAL,
        MOVED,
        BLOCKED
    }

    @ParameterizedTest
    @EnumSource(Asks.class)
    void anAnswerIsNamedExactlyWhereItIsTaken(final Asks asks) {
        // Harm: a deputy is told it may answer what is then refused, and tries it again and
        // again; or an answer it could give is never named, and the plan waits for the person.
        for (final DeputyAnswer answer : DeputyAnswer.values()) {
            startOver(64);
            ask(asks);
            final DeputyAnswers.@org.jspecify.annotations.Nullable Need need =
                    open().needs().get("AA1");
            final List<DeputyAnswer> named = need == null ? List.of() : need.answers();
            final DeputyAnswers.Asked asked =
                    need == null
                            ? asked(answer)
                            : new DeputyAnswers.Asked(
                                    answer,
                                    "It was the network.",
                                    need.issueVersion(),
                                    need.itemMark());

            final Snapshot stood = f.record.value;
            final Throwable refused = catchThrowable(() -> give(asked));

            // The same answer sent again is answered and gives nothing.
            assertThat(named.contains(answer))
                    .as("%s is named in %s, and its answer ends as %s", answer, asks, refused)
                    .isEqualTo(f.record.value != stood);
            if (named.contains(answer)) {
                assertThat(refused).as("%s in %s", answer, asks).isNull();
            }
        }
    }

    @Test
    void theStatesAboveHoldAnswersThatAreTakenAndNoneWhereNoneIs() {
        // Harm: the test above compares nothing with nothing.
        final Map<Asks, java.util.Set<DeputyAnswer>> named = new java.util.EnumMap<>(Asks.class);
        for (final Asks asks : Asks.values()) {
            startOver(64);
            ask(asks);
            final DeputyAnswers.@org.jspecify.annotations.Nullable Need need =
                    open().needs().get("AA1");
            if (need != null && !need.answers().isEmpty()) {
                named.put(asks, java.util.Set.copyOf(need.answers()));
            }
        }

        final java.util.Set<DeputyAnswer> left = java.util.Set.of(DeputyAnswer.LEAVE);
        assertThat(named)
                .containsEntry(
                        Asks.REFUSED,
                        java.util.Set.of(DeputyAnswer.RETRY_START, DeputyAnswer.LEAVE))
                .containsEntry(Asks.REFUSED_USED_UP, left)
                .containsEntry(Asks.REFUSED_WITH_A_PERSONS, left)
                .containsEntry(Asks.REFUSED_WITH_ONE_USED_UP, left)
                .containsEntry(
                        Asks.FAILED,
                        java.util.Set.of(DeputyAnswer.RETURN_TO_WORKING, DeputyAnswer.LEAVE))
                .containsEntry(Asks.FAILED_USED_UP, left)
                .containsEntry(
                        Asks.BLOCKING,
                        java.util.Set.of(DeputyAnswer.OFFER_REWORK, DeputyAnswer.LEAVE))
                .containsEntry(Asks.BLOCKING_USED_UP, left)
                .containsEntry(Asks.UNREADABLE_FINDINGS, left)
                .containsEntry(Asks.OVER_BOUND, left)
                // The answer offers the work; its start waits for the blocker as any other does.
                .containsEntry(
                        Asks.BLOCKED,
                        java.util.Set.of(DeputyAnswer.RETURN_TO_WORKING, DeputyAnswer.LEAVE))
                .containsEntry(Asks.MOVED, left)
                .doesNotContainKeys(
                        Asks.REFUSED_UNKNOWN,
                        Asks.REFUSED_NOT_STARTED,
                        Asks.LEFT,
                        Asks.HELD,
                        Asks.NO_PASS_YET,
                        Asks.ENDED,
                        Asks.PAST_ITS_END,
                        Asks.STOPPED,
                        Asks.HALTED,
                        Asks.SAVE_IN_FLIGHT,
                        Asks.MANUAL);
    }

    @Test
    void anEndedPlanTellsOfNoIssueAndReadsNoBoard() {
        // Harm: a plan that ended goes on asking for decisions.
        failedBuild("build");
        final long before = open().revision();
        assertThat(before).as("the plan's revision").isEqualTo(plan().revision());
        plans().end(plan().revision(), "project");

        assertThat(open().needs()).isEmpty();
        assertThat(open().board()).isNull();
        assertThat(open().revision()).as("the plan's revision").isGreaterThan(before);
    }

    @Test
    void anotherPlansCallerIsToldNothingAndAnUnknownPlanIsNone() {
        // Harm: a task learns what stands in a plan that is not its own.
        failedBuild("build");
        caller = task("deputy-1", DEPUTY, "plan-2");
        assertThatThrownBy(this::open)
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("NotThisPlan"));
        caller = work -> null;
        for (final String none : List.of("plan-2", "No plan")) {
            assertThatThrownBy(() -> run.deputy().open("project", none, caller, hold))
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal -> assertThat(refusal.name()).isEqualTo("NoPlan"));
        }
    }

    private void ask(final Asks asks) {
        switch (asks) {
            case REFUSED -> refusedStart();
            case REFUSED_UNKNOWN -> refusedStart(OfferStarts.START_UNKNOWN);
            case REFUSED_NOT_STARTED -> refusedStart(OfferStarts.NOT_STARTED);
            case REFUSED_WITH_A_PERSONS -> {
                refusedStart();
                put(together(work(), "AA1", "AA2"));
                second(Worker.MANUAL);
            }
            case REFUSED_WITH_ONE_USED_UP -> {
                refusedStart();
                put(together(work(), "AA1", "AA2"));
                second(Worker.AGENT);
                final Map<String, DeputyItem> used = new LinkedHashMap<>(f.record.value.deputy());
                used.put(
                        DeputyItem.key(PLAN, "AA2"),
                        new DeputyItem(1, Map.of(DeputyAnswer.RETRY_START.name(), 1), null));
                items(used);
            }
            case REFUSED_USED_UP -> {
                retries(0);
                refusedStart();
            }
            case BLOCKING -> blockedReading();
            case BLOCKING_USED_UP -> {
                retries(0);
                blockedReading();
            }
            default -> {
                failedBuild("build");
                changed(asks);
            }
        }
    }

    /** What changes about a failed task's issue once it asks. */
    private void changed(final Asks asks) {
        switch (asks) {
            case FAILED_USED_UP -> retries(0);
            case UNREADABLE_FINDINGS -> put(change(work(), "INVALID_FINDINGS"));
            case LEFT -> answers(DeputyAnswer.LEAVE);
            case HELD -> hold = DeputyAnswers.Hold.HELD;
            case OVER_BOUND -> hold = DeputyAnswers.Hold.OVER_BOUND;
            case NO_PASS_YET -> hold = DeputyAnswers.Hold.UNKNOWN;
            case ENDED -> plans().end(plan().revision(), "project");
            case PAST_ITS_END -> now = plan().bounds().end();
            case STOPPED, HALTED -> {
                final Draft over = new Draft(work());
                over.stopped = asks == Asks.STOPPED;
                over.halted = asks == Asks.HALTED;
                put(over.freeze());
            }
            case SAVE_IN_FLIGHT -> {
                final Draft saving = new Draft(work());
                saving.pending =
                        new PendingSave("00000000-0000-4000-8000-000000000001", List.of("AA1"));
                put(saving.freeze());
            }
            case MANUAL -> issue(i -> with(i, Worker.MANUAL));
            case MOVED -> f.store.current = WorkRunSupport.moved(f.store.current, "AA1", "Backlog");
            case BLOCKED -> {
                second(Worker.AGENT);
                issue(i -> blockedBy(i, List.of("AA2")));
            }
            default -> assertThat(asks).isEqualTo(Asks.FAILED);
        }
    }

    /** A second issue, not begun, which the fixture's board lacks. */
    private void second(final Worker worker) {
        final Board board = f.store.current;
        final List<Issue> issues = new ArrayList<>(board.issues());
        issues.add(
                with(
                        new Issue(
                                "AA2", "alpha", "Second", "Backlog", null, List.of(), null, null,
                                ""),
                        worker));
        f.store.current =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        issues,
                        board.repositories());
    }

    private void issue(final java.util.function.UnaryOperator<Issue> change) {
        f.store.current = WorkRunSupport.changed(f.store.current, "AA1", change::apply);
    }

    @Test
    void anIssueOfNoPlanOrThatAsksNothingIsNotAnswered() {
        // Harm: a deputy answers work the person ordered beside the plan.
        refused("NoSuchNeed", DeputyAnswer.LEAVE);
        failedBuild("build");
        final Run planned = work();
        final Map<String, Run> runs = new LinkedHashMap<>(f.record.value.runs());
        runs.remove(RunKeys.of(planned));
        final Run alone =
                deputyRun("77777777-7777-4777-8777-777777777777", null, "AA1", Roles.ANALYST);
        final Draft asking = new Draft(alone);
        asking.progress.put("AA1", NextStep.Progress.start(2).attention("FAILED"));
        runs.put(RunKeys.of(alone), asking.freeze());
        f.record.value = f.record.value.withRuns(f.record.value.generation() + 1, runs);
        refused("NoSuchNeed", DeputyAnswer.LEAVE);
    }

    @Test
    void aReasonThatIsNoLineOfWordsIsRefused() {
        // Harm: the plan loses the event of an answer it cannot write, or a deputy's words show
        // the person something else than what stands there.
        failedBuild("build");
        for (final String reason :
                List.of(
                        " ",
                        "one\ntwo",
                        "one\rtwo",
                        "one\ttwo",
                        "one\u001b[2Jtwo",
                        "one\u0085two",
                        "one\u2028two",
                        "one\u2029two",
                        "one\u202etwo",
                        "one\u2066two",
                        "x".repeat(401))) {
            refused(
                    "InvalidSettings",
                    new DeputyAnswers.Asked(DeputyAnswer.LEAVE, reason, version(), item().mark()));
        }
    }

    // ---- the plan and its deputy ----

    /** Releases a plan of AA1 and has its deputy at work. */
    private void released() {
        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        run.releases()
                .release(
                        Objects.requireNonNull(run.plans(PLAN)),
                        draft.plan().revision(),
                        new PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
        put(deputyRun(DEPUTY, PLAN, "DD1", DEPUTY_ROLE));
    }

    private static DeputyAnswers.Caller task(
            final String name, final String key, final String plan) {
        return work -> TaskRole.inPlan(work, name, key, plan, Role.Right.DECIDE);
    }

    private static Run deputyRun(
            final String offer,
            final @org.jspecify.annotations.Nullable String plan,
            final String issue,
            final Role role) {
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
        final String story = Map.of("AA1", "ST1", "CC1", "ST8", "DD1", "ST9").get(issue);
        return new Run(
                "run-" + issue,
                plan,
                story,
                "Analyzing",
                "AGENT",
                "",
                "coordinator",
                3,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(
                        new Offer(
                                offer,
                                new WorkOrder.Task(
                                        "alpha",
                                        List.of(issue),
                                        role,
                                        "agent",
                                        "model",
                                        null,
                                        "AGENT",
                                        "Watch"),
                                new NextStep.Binding(
                                        story,
                                        "alpha",
                                        List.of(issue),
                                        false,
                                        "Analyzing",
                                        "AGENT",
                                        rule),
                                "STARTED",
                                issue.equals("DD1") ? "deputy-1" : "deputy-" + issue,
                                "container",
                                "workstation",
                                "2026-01-01T00:00:00Z",
                                null,
                                "",
                                List.of(),
                                List.of(),
                                null)),
                Map.of(issue, NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    // ---- what an issue asks for ----

    private void refusedStart() {
        refusedStart("ProviderUnreachable");
    }

    private void refusedStart(final String name) {
        refusedStart(name, "UNATTENDED");
    }

    private void refusedStart(final String name, final String mode) {
        if (mode.equals("UNATTENDED")) {
            waitingUnattended();
        }
        run.report(
                "build", WorkRunSupport.refused(offer().id(), name, "The provider did not answer"));
        assertThat(reason()).as("the refused start asks").isEqualTo(WorkRun.START_REFUSED);
    }

    private void failedBuild(final String task) {
        final Offer build = offer();
        start(build, task);
        end(build, task, failed());
        assertThat(reason()).as("the failed task asks").isEqualTo("FAILED");
    }

    private void built() {
        final Offer build = offer();
        start(build, "build");
        end(build, "build", WorkRunSupport.ended("Built"));
    }

    private void blockedReading() {
        built();
        blocked("reading");
    }

    /** Ends the reading offered with a blocking finding while a person had the issue in hand. */
    private void blocked(final String task) {
        final Offer reader = offer();
        start(reader, task);
        f.store.current =
                WorkRunSupport.changed(f.store.current, "AA1", i -> with(i, Worker.MANUAL));
        end(reader, task, WorkRunSupport.ended(BLOCKING));
        f.store.current =
                WorkRunSupport.changed(f.store.current, "AA1", i -> with(i, Worker.AGENT));
        if (reason().equals("ROUND_LIMIT")) {
            // The rounds end before the deputy's bound where the rules give few of them.
            put(change(work(), "BLOCKING_FINDINGS"));
        }
        assertThat(reason()).as("the reading asks").isEqualTo("BLOCKING_FINDINGS");
    }

    private static Ended failed() {
        return new Ended("2026-01-01T00:00:00Z", false, "The agent stopped", "", 0, List.of());
    }

    private void start(final Offer offer, final String task) {
        run.report(task, new Report(offer.id(), Event.STARTED, "box", "workstation", null));
    }

    private void end(final Offer offer, final String task, final Ended ended) {
        run.report(task, new Report(offer.id(), Event.ENDED, "box", "workstation", ended));
    }

    /** The run with AA1 asking for another reason. */
    private static Run change(final Run run, final String reason) {
        final Draft draft = new Draft(run);
        draft.progress.put("AA1", draft.progress("AA1").attention(reason));
        return draft.freeze();
    }

    /** The run with its waiting offer of both issues, each asking for the refused start. */
    private static Run together(final Run run, final String one, final String other) {
        final Draft draft = new Draft(run);
        final Offer offer = run.offers().getLast();
        draft.offers.replaceAll(
                each ->
                        each != offer
                                ? each
                                : new Offer(
                                        offer.id(),
                                        offer.arguments(),
                                        new NextStep.Binding(
                                                offer.binding().story(),
                                                offer.binding().repository(),
                                                List.of(one, other),
                                                offer.binding().lead(),
                                                offer.binding().state(),
                                                offer.binding().mode(),
                                                offer.binding().rule()),
                                        offer.status(),
                                        offer.task(),
                                        offer.containerId(),
                                        offer.machine(),
                                        offer.since(),
                                        offer.ended(),
                                        offer.fingerprint(),
                                        offer.following(),
                                        offer.deferred(),
                                        offer.refusal(),
                                        offer.reviewAnyway(),
                                        offer.reworkComment(),
                                        offer.rework(),
                                        offer.startRefusal(),
                                        offer.claim(),
                                        offer.judged()));
        draft.progress.put(other, draft.progress(one));
        return draft.freeze();
    }

    private static DeputyItem.Last last(final String answer) {
        return new DeputyItem.Last(
                answer,
                "2026-01-01T00:00:00Z",
                "Yours.",
                WorkRun.START_REFUSED,
                "deputy",
                DEPUTY,
                "",
                "1",
                1,
                true);
    }

    /** Writes a run as the planner does, with the events of what changes. */
    private void put(final Run changed) {
        recording()
                .locked(
                        session -> {
                            session.write(RunSaves.replace(session.read(), changed));
                            return null;
                        });
    }

    private void items(final Map<String, DeputyItem> items) {
        f.record.value =
                f.record.value.withDeputy(items).withGeneration(f.record.value.generation() + 1);
    }

    // ---- answers ----

    private String version() {
        return f.store.board().issue("AA1").orElseThrow().version().value();
    }

    private DeputyAnswers.Asked asked(final DeputyAnswer answer) {
        return new DeputyAnswers.Asked(answer, "It was the network.", version(), item().mark());
    }

    private DeputyAnswers.Given give(final DeputyAnswers.Asked asked) {
        return run.deputy().answer("project", PLAN, "AA1", asked, caller, hold);
    }

    private DeputyAnswers.Open open() {
        return run.deputy().open("project", PLAN, caller, hold);
    }

    private void answers(final DeputyAnswer answer) {
        final DeputyAnswers.Given given = give(asked(answer));
        assertThat(given.answer()).isEqualTo(answer);
        assertThat(given.revision())
                .as("the revision of the answer's event")
                .isEqualTo(
                        answered().stream()
                                .filter(event -> event.subject().equals("AA1"))
                                .toList()
                                .getLast()
                                .revision());
    }

    private void refused(final String name, final DeputyAnswer answer) {
        refused(name, asked(answer));
    }

    /** Every refusal leaves the record as it was. */
    private void refused(final String name, final DeputyAnswers.Asked asked) {
        final Snapshot stood = f.record.value;
        assertThatThrownBy(() -> give(asked))
                .as("%s to %s", asked.answer(), stood.runs())
                .isInstanceOfSatisfying(
                        WorkRefusal.class, refusal -> assertThat(refusal.name()).isEqualTo(name));
        assertThat(f.record.value).as("nothing is written").isSameAs(stood);
    }

    private void limited(final DeputyAnswer answer, final int most) {
        final Snapshot stood = f.record.value;
        assertThatThrownBy(() -> give(asked(answer)))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).isEqualTo("DeputyLimit");
                            assertThat(refusal.parameters()).containsEntry("most", most);
                        });
        assertThat(f.record.value).as("nothing is written").isSameAs(stood);
    }

    // ---- what stands ----

    private void retries(final int retries) {
        final Work work = f.store.work;
        f.store.work =
                new Work(
                        work.rules(),
                        work.faults(),
                        work.roles(),
                        work.plan(),
                        work.analysis(),
                        new DeputyRules(retries),
                        work.watch());
    }

    private Run work() {
        return Objects.requireNonNull(f.record.value.runs().get("ST1@" + PLAN));
    }

    private NextStep.Progress progress() {
        return Objects.requireNonNull(work().issues().get("AA1"));
    }

    private String reason() {
        return progress().reason();
    }

    private void asksNobody() {
        assertThat(progress().needsYou()).as("nobody is asked").isFalse();
        assertThat(reason()).as("no reason stands").isEqualTo("NONE");
    }

    private DeputyItem item() {
        return item("AA1");
    }

    private DeputyItem item(final String issue) {
        return f.record.value.deputy().getOrDefault(DeputyItem.key(PLAN, issue), DeputyItem.NONE);
    }

    /** The one task offered now. */
    private Offer offer() {
        final List<Offer> offers =
                work().offers().stream().filter(o -> o.status().equals("OFFERED")).toList();
        return only(offers);
    }

    private static <T> T only(final List<T> all) {
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    private String state() {
        return f.store.board().issue("AA1").orElseThrow().state();
    }

    private Plans plans() {
        return Objects.requireNonNull(run.plans(PLAN));
    }

    private Plan plan() {
        return Objects.requireNonNull(plans().plan());
    }

    private List<PlanEvent> answered() {
        return plans().kept().stream()
                .filter(event -> event.kind() == EventKind.ATTENTION_ANSWERED)
                .toList();
    }

    private PlanSetup setup() {
        return new PlanSetup(
                codec,
                new PlanSchedule(f.store::board, Map::of),
                work -> Maker.PLANNER,
                () -> PlanRules.DEFAULT,
                () -> PLAN,
                f.told::add,
                () -> installation,
                "host-1");
    }

    private PlanRecording recording() {
        return new PlanRecording(
                record,
                setup(),
                clock,
                f.store::board,
                () -> org.fuin.porelo.planner.store.EndedSaves.NONE);
    }

    private WorkRun opened() {
        return new WorkRun(f.store, f.store.rules, record, clock, f.told::add, f.queue, setup());
    }

    private static Issue blockedBy(final Issue issue, final List<String> blockers) {
        return new Issue(
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        issue.size(),
                        blockers,
                        issue.parent(),
                        issue.link(),
                        issue.text(),
                        issue.worker(),
                        issue.risk(),
                        2.0,
                        issue.minutes(),
                        issue.priority(),
                        issue.warnings(),
                        issue.waitsOn(),
                        issue.version(),
                        issue.labels(),
                        issue.stateSince(),
                        issue.created())
                .withPlan(issue.plan());
    }

    private static Issue with(final Issue issue, final Worker worker) {
        return new Issue(
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        issue.size(),
                        issue.blockedBy(),
                        issue.parent(),
                        issue.link(),
                        issue.text(),
                        worker,
                        issue.risk(),
                        2.0,
                        issue.minutes(),
                        issue.priority(),
                        issue.warnings(),
                        issue.waitsOn(),
                        issue.version(),
                        issue.labels(),
                        issue.stateSince(),
                        issue.created())
                .withPlan(issue.plan());
    }

    // ---- a used up round, and work left unpushed ----

    /** Reads the issue until its rounds are used up, as a plan does with nobody asked. */
    private void roundsUsed() {
        built();
        final Offer first = offer();
        start(first, "reading-1");
        end(first, "reading-1", WorkRunSupport.ended(BLOCKING));
        reworkedAndRead("1");
        assertThat(reason()).as("the last reading asks").isEqualTo("ROUND_LIMIT");
    }

    private void reworkedAndRead(final String at) {
        final Offer rework = offer();
        assertThat(rework.binding().state()).isEqualTo("Reworking");
        start(rework, "rework-" + at);
        end(rework, "rework-" + at, WorkRunSupport.ended("Reworked"));
        final Offer reader = offer();
        start(reader, "read-" + at);
        end(reader, "read-" + at, WorkRunSupport.ended(BLOCKING));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void aUsedUpRoundGetsOneReworkAndOneReadingForEachAnswerTheRulesAllow(final int retries) {
        // Harm: a plan stands still for the night at its last reading; or it reads and reworks one
        // issue without end.
        retries(retries);
        roundsUsed();
        for (int at = 0; at < retries; at++) {
            final int rounds = progress().rounds().rounds();
            answers(DeputyAnswer.OFFER_REWORK);
            asksNobody();
            assertThat(progress().rounds())
                    .as("exactly one more reading")
                    .isEqualTo(new ReadingCycle.Rounds(rounds, rounds + 1, false));
            assertThat(offer().arguments().prompt()).contains("Preserve data");
            reworkedAndRead("more-" + at);
            assertThat(reason()).as("and no other").isEqualTo("ROUND_LIMIT");
        }

        limited(DeputyAnswer.OFFER_REWORK, retries);
        run = opened();
        limited(DeputyAnswer.OFFER_REWORK, retries);
        answers(DeputyAnswer.LEAVE);
    }

    @Test
    void aUsedUpRoundIsNoFailedTask() {
        // Harm: the issue is worked again without the findings of its last reading.
        roundsUsed();
        refused("NotTheDeputys", DeputyAnswer.RETURN_TO_WORKING);
    }

    @Test
    void aReturnToWorkingGrantsNoReading() {
        // Harm: a failed task buys the issue a reading past the rounds the person allowed.
        failedBuild("build");
        final Draft draft = new Draft(work());
        draft.progress.put(
                "AA1",
                new NextStep.Progress(
                        new ReadingCycle.Rounds(2, 2, true),
                        List.of(
                                new WorkEnds.Finding(
                                        1, WorkEnds.Severity.BLOCKING, null, null, "Preserve")),
                        true,
                        "FAILED",
                        ""));
        put(draft.freeze());

        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }

    /** Lets every rule run unattended, as the task that goes on has to. */
    private void unattended() {
        for (final Map.Entry<String, WorkRule> each :
                List.copyOf(f.store.work.rules().entrySet())) {
            final WorkRule rule = each.getValue();
            f.store.work =
                    NextStepTest.withRule(
                            f.store.work,
                            each.getKey(),
                            new WorkRule(
                                    rule.from(),
                                    rule.done(),
                                    rule.then(),
                                    rule.blocked(),
                                    rule.per(),
                                    List.of("UNATTENDED"),
                                    rule.order(),
                                    rule.models(),
                                    rule.role()));
        }
    }

    private static Ended unpushed() {
        return new Ended("2026-01-01T00:00:00Z", true, "", "Built", 2, List.of());
    }

    private void unpushedBuild(final String task) {
        final Offer build = offer();
        start(build, task);
        end(build, task, unpushed());
        assertThat(reason()).as("the work left behind asks").isEqualTo("UNPUSHED");
    }

    private void unattendedPlan() {
        startOver(64);
        waitingUnattended();
        unattended();
    }

    /** Has each offer that waits for its start run with nobody. */
    private void waitingUnattended() {
        final Draft draft = new Draft(work());
        draft.offers.replaceAll(
                offer -> !offer.status().equals("OFFERED") ? offer : unattendedOffer(offer));
        put(draft.freeze());
    }

    private static Offer unattendedOffer(final Offer offer) {
        final WorkOrder.Task task = offer.arguments();
        final NextStep.Binding binding = offer.binding();
        return new Offer(
                offer.id(),
                new WorkOrder.Task(
                        task.repository(),
                        task.issues(),
                        task.role(),
                        task.agent(),
                        task.model(),
                        task.effort(),
                        "UNATTENDED",
                        task.prompt(),
                        task.readLanded(),
                        task.basis(),
                        task.used()),
                new NextStep.Binding(
                        binding.story(),
                        binding.repository(),
                        binding.issues(),
                        binding.lead(),
                        binding.state(),
                        "UNATTENDED",
                        binding.rule()),
                offer.status(),
                offer.task(),
                offer.containerId(),
                offer.machine(),
                offer.since(),
                offer.ended(),
                offer.fingerprint(),
                offer.following(),
                offer.deferred(),
                offer.refusal());
    }

    @Test
    void workLeftUnpushedIsKeptAsTheIssuesBuildInTheWriteThatAnswers() {
        // Harm: the next start begins from main, and what the task built is built anew.
        unattendedPlan();
        final Offer build = offer();
        unpushedBuild("build");
        assertThat(f.record.value.builds()).as("no build before").doesNotContainKey("AA1");
        final long before = f.record.value.generation();

        answers(DeputyAnswer.RETURN_TO_WORKING);

        asksNobody();
        assertThat(f.record.value.generation()).as("one write").isEqualTo(before + 1);
        assertThat(f.record.value.builds().get("AA1"))
                .isEqualTo(
                        new IssueBuild(
                                build.id(),
                                "build",
                                build.binding().repository(),
                                List.of(),
                                null,
                                false));
        assertThat(offer().binding().state()).isEqualTo("Building");
    }

    @Test
    void workLeftUnpushedGoesOnAsOftenAsTheRulesSay() {
        // Harm: a task that never pushes is started without end.
        unattendedPlan();
        unpushedBuild("build");
        answers(DeputyAnswer.RETURN_TO_WORKING);
        unpushedBuild("build-again");
        limited(DeputyAnswer.RETURN_TO_WORKING, 1);
        run = opened();
        limited(DeputyAnswer.RETURN_TO_WORKING, 1);
    }

    @Test
    void workLeftUnpushedByATaskAPersonAttendedIsThePersons() {
        // Harm: the answer is taken, yet the start is refused, since a task somebody attends takes
        // no order; the person is asked again and told to begin from main.
        unpushedBuild("build");
        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
        answers(DeputyAnswer.LEAVE);
    }

    private static Ended failedLeaving() {
        return new Ended("2026-01-01T00:00:00Z", false, "The agent stopped", "", 2, List.of());
    }

    @Test
    void aFailedTaskThatLeftCommitsGoesOnOnlyWhereItCanTakeThem() {
        // Harm: a new task begins from main and the commits of the failed one are lost, or the
        // answer is taken for a task a person attended, which takes no order.
        final Offer attended = offer();
        start(attended, "build");
        end(attended, "build", failedLeaving());
        assertThat(reason()).isEqualTo("FAILED");
        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);

        unattendedPlan();
        for (final String task : List.of("build", "build-again")) {
            final Offer build = offer();
            start(build, task);
            end(build, task, failedLeaving());
            if (task.equals("build")) {
                answers(DeputyAnswer.RETURN_TO_WORKING);
                assertThat(Objects.requireNonNull(f.record.value.builds().get("AA1")).task())
                        .as("the task that goes on")
                        .isEqualTo("build");
            }
        }
        limited(DeputyAnswer.RETURN_TO_WORKING, 1);
    }

    @Test
    void aFailedReadingThatLeftACommitInItsCheckoutIsReadAgain() {
        // Harm: a reader's checkout is taken for work, so the reader is sent to build the issue,
        // or the build's own task is forgotten.
        unattendedPlan();
        built();
        final Map<String, IssueBuild> builds = f.record.value.builds();
        final Offer reader = offer();
        start(reader, "reading");
        end(reader, "reading", failedLeaving());
        assertThat(reason()).isEqualTo("FAILED");

        answers(DeputyAnswer.RETURN_TO_WORKING);

        asksNobody();
        assertThat(offer().binding().state()).as("read again").isEqualTo("Reading");
        assertThat(f.record.value.builds()).as("the issue's build").isEqualTo(builds);
    }

    private void crashedReading() {
        built();
        final Offer reader = offer();
        start(reader, "reading");
        end(reader, "reading", failed());
        assertThat(reason()).isEqualTo("FAILED");
        assertThat(progress().rounds().stopped()).as("its reading stopped").isTrue();
    }

    @Test
    void aCrashedReadingReadAgainKeepsItsCounts() {
        // Harm: each crash and its answer buy the issue a reading past those the person allowed.
        crashedReading();
        final ReadingCycle.Rounds before = progress().rounds();

        answers(DeputyAnswer.RETURN_TO_WORKING);

        assertThat(progress().rounds())
                .isEqualTo(new ReadingCycle.Rounds(before.rounds(), before.roundsMost(), false));
    }

    @Test
    void aCrashedReadingWithNoReadingLeftIsThePersons() {
        // Harm: the deputy has an issue read past the readings the person allowed.
        crashedReading();
        final Draft draft = new Draft(work());
        draft.progress.put(
                "AA1",
                new NextStep.Progress(
                        new ReadingCycle.Rounds(2, 2, true), List.of(), true, "FAILED", ""));
        put(draft.freeze());

        refused("PersonOnly", DeputyAnswer.RETURN_TO_WORKING);
    }
}
