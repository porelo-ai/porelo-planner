package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.plan.PlanReport.Group;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A plan's report sorts the plan's own events into what the person looks for after a night. */
class PlanReportTest {

    private static final Instant T0 = Instant.parse("2026-12-17T20:00:00Z");

    /** A plan's log as the tests write it, one minute from event to event. */
    private static final class Log {
        final List<PlanEvent> events = new ArrayList<>();

        Log started() {
            return add(EventKind.PLAN_STARTED, Maker.PERSON, PlanReasons.RELEASED, "p", Map.of());
        }

        Log add(
                final EventKind kind,
                final Maker maker,
                final Reason reason,
                final String subject,
                final Map<String, String> change) {
            final long revision = events.isEmpty() ? 1 : events.getLast().revision() + 1;
            events.add(
                    new PlanEvent(
                            revision,
                            T0.plusSeconds(60 * revision),
                            kind,
                            maker,
                            reason,
                            null,
                            subject,
                            change));
            return this;
        }

        Log asks(final String issue, final String story, final String run) {
            return add(
                    EventKind.ATTENTION_RAISED,
                    Maker.PLANNER,
                    PlanReasons.attention("FAILED"),
                    issue,
                    Map.of("run", run, "story", story));
        }

        Log ends(final String story, final String end, final @Nullable Long movedBy) {
            return add(
                    EventKind.PLACED,
                    Maker.PLANNER,
                    PlanReasons.ENDS_MOVED,
                    story,
                    movedBy == null
                            ? Map.of(PlanFold.END_BY_ESTIMATES, end)
                            : Map.of(
                                    PlanFold.END_BY_ESTIMATES,
                                    end,
                                    "movedBy",
                                    Long.toString(movedBy)));
        }

        Log held(final EventKind kind, final PlanHeld.Code code) {
            return add(
                    kind,
                    Maker.PLANNER,
                    new Reason(code.name(), code.text()),
                    "p",
                    Map.of("held", code.name()));
        }

        PlanReport report() {
            return report(1);
        }

        PlanReport report(final long since) {
            return PlanReport.page(events, T0, since, Integer.MAX_VALUE, entry -> 1);
        }

        /** The groups by the event's revision. */
        List<String> groups() {
            return report().entries().stream()
                    .map(entry -> entry.event().revision() + " " + entry.group())
                    .toList();
        }
    }

    @Test
    void aPushThatMergedAfterItWasForwardedStandsOnceAsLanded() {
        // Harm: the person reads that twice as much work landed as did.
        final Map<String, String> run = Map.of("run", "r1", "story", "ST1");
        final Log log =
                new Log()
                        .started()
                        .add(
                                EventKind.WORK_LANDED,
                                Maker.PLANNER,
                                PlanReasons.WORK_LANDED,
                                "o1",
                                run)
                        .add(
                                EventKind.WORK_LANDED,
                                Maker.PLANNER,
                                PlanReasons.WORK_LANDED,
                                "o1",
                                Map.of("run", "r1", "story", "ST1", PlanFold.MORE, "true"));

        assertThat(log.groups().stream().filter(line -> line.endsWith("LANDED")).toList())
                .as("the landing, by its first event")
                .containsExactly("2 LANDED");
    }

    @Test
    void theEventsOfANightStandEachInItsGroup() {
        // Harm: after a night the person misses what waits for them, takes work as stopped that
        // was not, or reads the planner's own bookkeeping as decisions.
        final Maker task = Maker.task("author", "o1");
        final Map<String, String> run = Map.of("run", "r1", "story", "ST1");
        final Log log =
                new Log()
                        .started() // 1
                        .add(EventKind.RUN_ORDERED, Maker.PLANNER, PlanReasons.ORDERED, "ST1", run)
                        .add(
                                EventKind.RUN_ORDERED,
                                Maker.PLANNER,
                                PlanReasons.ORDER_REFUSED,
                                "ST2",
                                Map.of("refused", "NoRule"))
                        .add(
                                EventKind.TASK_STARTED,
                                Maker.PLANNER,
                                PlanReasons.TASK_STARTED,
                                "o1",
                                run)
                        .add(EventKind.ISSUE_MOVED, task, PlanReasons.MOVED, "AA1", Map.of()) // 5
                        .add(
                                EventKind.ISSUE_MOVED,
                                Maker.OUTSIDE,
                                PlanReasons.MOVED_OUTSIDE,
                                "AA2",
                                Map.of())
                        .add(EventKind.ISSUE_MOVED, Maker.PLANNER, PlanReasons.SAVED, "s", Map.of())
                        .add(
                                EventKind.ISSUE_CREATED,
                                task,
                                PlanReasons.ISSUE_CREATED,
                                "AA9",
                                Map.of())
                        .add(
                                EventKind.TASK_ENDED,
                                task,
                                PlanReasons.TASK_ENDED,
                                "o1",
                                Map.of("run", "r1", "finished", "true"))
                        .add(
                                EventKind.WORK_AT_GATE,
                                task,
                                PlanReasons.WORK_AT_GATE,
                                "AA1",
                                run) // 10
                        .add(EventKind.WORK_LANDED, task, PlanReasons.WORK_LANDED, "o1", run)
                        .add(
                                EventKind.TASK_ENDED,
                                task,
                                PlanReasons.TASK_ENDED,
                                "o2",
                                Map.of("run", "r1", "finished", "false"))
                        .asks("AA2", "ST1", "r1")
                        .held(EventKind.USAGE_REACHED, PlanHeld.Code.PLAN_USAGE_REACHED)
                        .held(EventKind.PLAN_RESUMED, PlanHeld.Code.PLAN_USAGE_REACHED) // 15
                        .held(EventKind.PLAN_HELD, PlanHeld.Code.USAGE_REACHED)
                        .held(EventKind.PLAN_HELD, PlanHeld.Code.RECORDS_UNREAD)
                        .held(EventKind.PLAN_HELD, PlanHeld.Code.VAULT_LOCKED)
                        .held(EventKind.PLAN_HELD, PlanHeld.Code.STARTS_HELD)
                        .held(EventKind.PLAN_RESUMED, PlanHeld.Code.STARTS_HELD) // 20
                        .add(
                                EventKind.PLANNER_AWAY,
                                Maker.PLANNER,
                                PlanReasons.PLANNER_AWAY,
                                "p",
                                Map.of())
                        .add(
                                EventKind.REVIEW_REACHED,
                                Maker.PLANNER,
                                PlanReasons.REVIEW_REACHED,
                                "ST1",
                                Map.of())
                        .add(
                                EventKind.PLAN_ENDED,
                                Maker.PLANNER,
                                PlanReasons.ENDED_REVIEWED,
                                "p",
                                Map.of());

        assertThat(log.groups())
                .as("each event by its revision, those of no group left out")
                .containsExactly(
                        "1 DECISION",
                        "2 DECISION",
                        "3 LEFT_FOR_PERSON",
                        "5 DECISION",
                        "6 DECISION",
                        "8 ISSUE_CREATED",
                        "10 AT_GATE",
                        "11 LANDED",
                        "12 TASK_STOPPED",
                        "13 LEFT_FOR_PERSON",
                        "14 USAGE",
                        "15 USAGE",
                        "16 USAGE",
                        "18 DECISION",
                        "19 DECISION",
                        "21 PLANNER_AWAY",
                        "22 DECISION",
                        "23 DECISION");
        assertThat(log.report().entries().get(8).cause())
                .as("why the task of o2 stopped")
                .isEqualTo(log.events.get(12));
        assertThat(log.report().revision()).as("what the page covers").isEqualTo(23);
        assertThat(log.report().next()).as("the last page").isNull();
    }

    @Test
    void anIssueThePlannerMovedOnByARuleIsADecisionAndItsOwnBookkeepingIsNot() {
        // Harm: the person never reads which issues the planner moved on, or reads each take into
        // work and each save's count beside them.
        final Map<String, String> states = Map.of("story", "ST1", "from", "Building", "to", "Done");
        final Log log = new Log().started();
        int revision = 2;
        for (final @Nullable String rule : new String[] {"Building", null}) {
            log.events.add(
                    new PlanEvent(
                            revision++,
                            T0,
                            EventKind.ISSUE_MOVED,
                            Maker.PLANNER,
                            PlanReasons.MOVED,
                            rule,
                            "AA1",
                            states));
        }
        log.events.add(
                new PlanEvent(
                        revision,
                        T0,
                        EventKind.ISSUE_MOVED,
                        Maker.PLANNER,
                        PlanReasons.SAVED,
                        "Building",
                        "ST1",
                        Map.of("items", "2")));

        assertThat(log.groups().stream().filter(each -> !each.startsWith("1 ")).toList())
                .containsExactly("2 DECISION");
    }

    @Test
    void whatWasAnsweredLeftRaisedAgainOrOrderedAgainWaitsForThePersonNoMore() {
        // Harm: the person is sent to a question that is settled, or never sees the open one.
        final Log log =
                new Log()
                        .started()
                        .asks("AA1", "ST1", "r1") // 2, answered
                        .asks("AA2", "ST1", "r1") // 3, left
                        .asks("AA3", "ST1", "r1") // 4, raised again
                        .asks("AA4", "ST2", "r2") // 5, its story ordered again
                        .asks("AA5", "ST3", "r3") // 6, open
                        .add(
                                EventKind.ATTENTION_ANSWERED,
                                Maker.PERSON,
                                PlanReasons.ANSWERED,
                                "AA1",
                                Map.of("run", "r9"))
                        .add(
                                EventKind.ATTENTION_LEFT,
                                Maker.PLANNER,
                                PlanReasons.LEFT,
                                "AA2",
                                Map.of("run", "r1"))
                        .asks("AA3", "ST1", "r9") // 9, open
                        .add(
                                EventKind.RUN_ORDERED,
                                Maker.PERSON,
                                PlanReasons.ORDERED,
                                "ST2",
                                Map.of("run", "r9", "story", "ST2"));

        assertThat(log.groups())
                .as("what is left, and the answer and the order as decisions")
                .containsExactly(
                        "1 DECISION",
                        "6 LEFT_FOR_PERSON",
                        "7 DECISION",
                        "9 LEFT_FOR_PERSON",
                        "10 DECISION");
        final PlanReport first = PlanReport.page(log.events, T0, 2, 1, entry -> 1);
        assertThat(first.entries().getFirst().event().subject())
                .as("a page that ends before the answer knows of it")
                .isEqualTo("AA5");
    }

    @Test
    void aHoldWaitsForThePersonUntilThePlanEndsAndAnAttentionAlsoAfterIt() {
        // Harm: an ended plan asks the person for good to lift a hold that holds nothing.
        final Log log =
                new Log()
                        .started()
                        .held(EventKind.PLAN_HELD, PlanHeld.Code.VAULT_LOCKED)
                        .asks("AA1", "ST1", "r1");
        assertThat(log.groups())
                .as("while the plan runs")
                .containsExactly("1 DECISION", "2 LEFT_FOR_PERSON", "3 LEFT_FOR_PERSON");

        log.add(EventKind.PLAN_ENDED, Maker.PERSON, PlanReasons.ENDED_REVIEWED, "p", Map.of());
        assertThat(log.groups())
                .as("once it ended")
                .containsExactly("1 DECISION", "2 DECISION", "3 LEFT_FOR_PERSON", "4 DECISION");
    }

    @Test
    void aRefusedOrderWaitsForThePersonUntilItsStoryIsOrdered() {
        // Harm: the person is sent to a story whose work was ordered long since, or never learns
        // of the one that still is not.
        final Map<String, String> refused = Map.of("refused", "NoRule");
        final Log log =
                new Log()
                        .started()
                        .add(
                                EventKind.RUN_ORDERED,
                                Maker.PLANNER,
                                PlanReasons.ORDER_REFUSED,
                                "ST1",
                                refused)
                        .add(
                                EventKind.RUN_ORDERED,
                                Maker.PLANNER,
                                PlanReasons.ORDER_REFUSED,
                                "ST2",
                                refused)
                        .add(
                                EventKind.RUN_ORDERED,
                                Maker.PERSON,
                                PlanReasons.ORDERED,
                                "ST1",
                                Map.of("run", "r1", "story", "ST1"));

        assertThat(log.groups())
                .as("the refused order of ST1 settled, that of ST2 open")
                .containsExactly("1 DECISION", "2 DECISION", "3 LEFT_FOR_PERSON", "4 DECISION");
    }

    @Test
    void aStorysEndMovesOnlyAgainstTheEndItHadAndNamesWhatMovedIt() {
        // Harm: every placement is told as a move of the forecast, or a move with no cause.
        final Log log =
                new Log()
                        .started()
                        .ends("ST1", "2026-12-18T01:00:00Z", 1L) // 2, its first end
                        .ends("ST2", "2026-12-18T02:00:00Z", 1L)
                        .ends("ST1", "2026-12-18T01:00:40Z", 1L) // 4, by less than a minute
                        .add(
                                EventKind.TASK_ENDED,
                                Maker.PLANNER,
                                PlanReasons.TASK_ENDED,
                                "o1",
                                Map.of("run", "r1", "finished", "true"))
                        .ends("ST1", "2026-12-18T03:00:00Z", 5L)
                        .ends("ST2", "2026-12-18T04:00:00Z", null)
                        .add(
                                EventKind.PLACED,
                                Maker.PLANNER,
                                PlanReasons.LANE_FREE,
                                "group",
                                Map.of("lane", "a"));

        final List<PlanReport.Entry> moved =
                log.report(2).entries().stream()
                        .filter(entry -> entry.group() == Group.FORECAST_MOVED)
                        .toList();

        assertThat(moved.stream().map(entry -> entry.event().revision()).toList())
                .as("the moves")
                .containsExactly(6L, 7L);
        assertThat(moved.getFirst().cause()).as("its cause").isEqualTo(log.events.get(4));
        assertThat(moved.getLast().cause()).as("a move that names none").isNull();
    }

    @Test
    void pagesHoldWholeEntriesAndNoneIsSkippedAlsoAcrossEventsOfNoGroup() {
        // Harm: a decision between two pages is never seen, yet marked as read with them.
        final Log log = new Log().started();
        for (int at = 0; at < 3; at++) {
            log.add(EventKind.ISSUE_MOVED, Maker.PLANNER, PlanReasons.SAVED, "s", Map.of())
                    .add(
                            EventKind.ISSUE_MOVED,
                            Maker.OUTSIDE,
                            PlanReasons.MOVED_OUTSIDE,
                            "A",
                            Map.of());
        }
        final List<Long> read = new ArrayList<>();
        long covered = 0;
        @Nullable Long since = 1L;
        while (since != null) {
            final PlanReport page = PlanReport.page(log.events, T0, since, 25, entry -> 10);
            assertThat(page.entries()).as("two of ten and a separator").hasSizeBetween(1, 2);
            page.entries().forEach(entry -> read.add(entry.event().revision()));
            assertThat(page.since()).as("where the page starts").isEqualTo(covered + 1);
            covered = page.revision();
            since = page.next();
        }

        assertThat(read).as("every entry once").containsExactly(1L, 3L, 5L, 7L);
        assertThat(covered).as("what was covered").isEqualTo(7);
        assertThat(PlanReport.page(log.events, T0, 1, 5, entry -> 10).entries())
                .as("an entry above the most still makes a page")
                .hasSize(1);
        final PlanReport none = log.report(8);
        assertThat(none.entries()).as("nothing new").isEmpty();
        assertThat(none.revision()).as("covers nothing more").isEqualTo(7);
    }

    @Test
    void aReportStartsAtThePlansStartAfterItsDraftAndSaysWhatIsKeptNoMore() {
        // Harm: the draft's changes are told as what happened under the plan, or a report whose
        // beginning was dropped reads as whole.
        final Log log = new Log();
        log.add(EventKind.DRAFT_CHANGED, Maker.PERSON, PlanReasons.DRAFTED, "p", Map.of())
                .started()
                .add(EventKind.WORK_LANDED, Maker.PLANNER, PlanReasons.WORK_LANDED, "o", Map.of())
                .add(EventKind.WORK_LANDED, Maker.PLANNER, PlanReasons.WORK_LANDED, "o", Map.of());

        assertThat(PlanReport.start(log.events)).as("the start").isEqualTo(2);
        assertThat(log.report(2).sinceAt()).as("since the start").isEqualTo(T0);
        assertThat(log.report(4).sinceAt())
                .as("since the event before")
                .isEqualTo(log.events.get(2).at());

        final List<PlanEvent> left = log.events.subList(2, 4);
        for (final org.assertj.core.api.ThrowableAssert.ThrowingCallable gone :
                List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        () -> PlanReport.start(left),
                        () -> PlanReport.page(left, T0, 2, 9, entry -> 1))) {
            assertThat(
                            Objects.requireNonNull(
                                            catchThrowableOfType(PlanStore.Gone.class, gone),
                                            "refused")
                                    .oldest())
                    .as("the oldest kept")
                    .isEqualTo(3);
        }
        assertThat(PlanReport.page(left, T0, 3, 9, entry -> 1).sinceAt())
                .as("the time of an event kept no more")
                .isNull();
    }
}
