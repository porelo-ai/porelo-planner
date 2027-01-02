package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskFollow.Followed;
import org.fuin.porelo.planner.core.TaskFollow.Standing;
import org.fuin.porelo.planner.core.TaskRecord.Call;
import org.fuin.porelo.planner.core.TaskRecord.End;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.junit.jupiter.api.Test;

/** Which change of Porelo's records is which event of a run. */
class TaskFollowTest {

    private static final Instant T0 = Instant.parse("2026-11-10T08:00:00Z");

    private static final String KEY = "11111111-1111-4111-8111-111111111111";

    private static final NextStep.Landing LANDING =
            new NextStep.Landing("porelo/t1", "refs/porelo/landed/t1/b", "origin/landed/t1/b", "a");

    private final Map<String, Standing> saved = new HashMap<>();

    private final List<Followed> told = new ArrayList<>();

    private static final Instant NOW = Instant.parse("2026-11-10T09:30:00Z");

    private final TaskFollow follow =
            new TaskFollow(
                    KEY::equals,
                    saved::get,
                    "this machine",
                    java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));

    private static TaskRecord record(final String key, final End end) {
        return new TaskRecord(
                "t1",
                "t1",
                "example",
                null,
                List.of(),
                T0,
                end == null ? null : T0.plusSeconds(60),
                end,
                List.of(),
                key);
    }

    private static Ended detail(final boolean finished) {
        return new Ended("2026-11-10T08:01:00Z", finished, "", "answer", 0);
    }

    private static TaskRecord running(final String key) {
        return record(key, null);
    }

    private static TaskRecord ended(final End end, final Ended detail) {
        return record(KEY, end).withClosing(new TaskRecord.Closing(detail, List.of()));
    }

    private static TaskRecord landed(final End end) {
        return record(KEY, end).withClosing(new TaskRecord.Closing(detail(true), List.of(LANDING)));
    }

    private void take(final TaskRecord... tasks) {
        follow.take(new TaskFollow.Seen(List.of(tasks)), told::add);
    }

    private List<Event> events() {
        return told.stream().map(f -> f.report().event()).toList();
    }

    // Harm: a run whose first task is running never learns it started, so its next offer waits.
    @Test
    void aRunningRecordOfAnOfferIsItsStart() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(running(KEY));
        assertThat(events()).as("one start").containsExactly(Event.STARTED);
        assertThat(told.getFirst().report().offer()).as("by the key").isEqualTo(KEY);
        assertThat(told.getFirst().report().container()).as("the container").isEqualTo("t1");
    }

    @Test
    void aStartNamesWhenPoreloStartedTheTaskAndAnEndNamesNoStart() {
        // Harm: a task's work is drawn from when the planner noticed it, minutes late after a
        // restart.
        saved.put(KEY, new Standing("OFFERED", false));
        take(ended(End.DONE, detail(true)));
        assertThat(told)
                .as("the start and the end")
                .extracting(followed -> followed.report().since())
                .containsExactly(T0, null);
    }

    // Harm: a record names the task by its container, so its work is looked for on a branch and
    // among the landed work of a name no task has.
    @Test
    void aRecordIsToldUnderTheTasksOwnNameAndItsContainerIsKeptBesideIt() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(
                new TaskRecord(
                        "porelo-ordered_authored",
                        "authored",
                        "example",
                        null,
                        List.of(),
                        T0,
                        null,
                        null,
                        List.of(),
                        KEY));
        assertThat(told.getFirst().task())
                .as("the task the run binds is the task's own name")
                .isEqualTo("authored");
        assertThat(told.getFirst().report().container())
                .as("the container stays the container's name")
                .isEqualTo("porelo-ordered_authored");
    }

    // Harm: a record whose task identity is gone is told under no name, so the run binds an offer
    // to a task nobody can name and its work is taken for another's.
    @Test
    void aRecordWithNoNameOfItsTaskIsFollowedNoFurtherAndItsOfferWaits() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(
                new TaskRecord(
                        "porelo-ordered_old",
                        "",
                        "example",
                        null,
                        List.of(),
                        T0,
                        null,
                        null,
                        List.of(),
                        KEY));
        assertThat(events()).as("no event under no name").isEmpty();
    }

    // Harm: a start told on every look makes a second report each time the list changes.
    @Test
    void aChangeToldTwiceIsTakenOnce() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(running(KEY));
        take(running(KEY));
        assertThat(events()).as("the second look tells nothing new").containsExactly(Event.STARTED);
    }

    // Harm: a planner restarted after the start reports it again, or after the end undoes it.
    @Test
    void whatTheRunsHoldIsNotToldAgainAfterARestart() {
        saved.put(KEY, new Standing("ENDED", true));
        take(landed(End.DONE));
        assertThat(events()).as("start, end and landing already held").isEmpty();
    }

    // Harm: an end that came while the planner was down is lost and the run never goes on.
    @Test
    void anEndThatCameWhileDownIsTakenAfterItsStartOnce() {
        saved.put(KEY, new Standing("OFFERED", false));
        final TaskRecord done = ended(End.DONE, detail(true));
        take(done);
        take(done);
        assertThat(events())
                .as("start first, then the end, once each")
                .containsExactly(Event.STARTED, Event.ENDED);
        final Ended end = told.get(1).report().ended();
        assertThat(end).as("carries the end").isNotNull();
        assertThat(end.finished()).as("a done record is a finished run").isTrue();
        assertThat(end.at()).as("the record's end time").isEqualTo("2026-11-10T08:01:00Z");
    }

    // Harm: a failed run read as finished would pass its work to review.
    @Test
    void aFailedRecordIsAnEndThatDidNotFinish() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.FAILED, detail(true)));
        assertThat(told.getFirst().report().ended().finished())
                .as("the record's end decides, not the listed row")
                .isFalse();
    }

    // Harm: a stopped task taken as an end with an answer judges work nobody finished.
    @Test
    void aStoppedRecordIsAStopNotAnEnd() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.STOPPED, null));
        assertThat(events()).as("a stop").containsExactly(Event.STOPPED);
    }

    // Harm: a removed task never reported ended leaves its run waiting for ever.
    @Test
    void aRemovedRecordIsTheSameStop() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.REMOVED, null));
        assertThat(events()).as("a removed task's end is a stop").containsExactly(Event.STOPPED);
    }

    // Harm: an end made up without what the agent answered judges an answer that is not there.
    @Test
    void anEndWhoseAnswerIsNotListedYetWaits() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.DONE, null));
        assertThat(events()).as("nothing made up").isEmpty();
        take(ended(End.DONE, detail(true)));
        assertThat(events()).as("taken once the answer is listed").containsExactly(Event.ENDED);
    }

    // Harm: a read that failed taken as no task ends the run's work that still goes on.
    @Test
    void aLookThatCouldNotBeReadTellsNothing() {
        saved.put(KEY, new Standing("STARTED", false));
        follow.take(new TaskFollow.Unreadable("porelod does not answer"), told::add);
        assertThat(events()).as("nothing from an unreadable look").isEmpty();
    }

    // Harm: a task missing from a list is read as ended or stopped, which only its record may say.
    @Test
    void aTaskMissingFromAReadLookIsNoEvent() {
        saved.put(KEY, new Standing("STARTED", false));
        take();
        assertThat(events()).as("no record, no end").isEmpty();
    }

    // Harm: a record whose tool calls Porelo could not say reads as a run that made none and
    // never ended.
    @Test
    void anEndedRecordWithNoCallsStillEnds() {
        saved.put(KEY, new Standing("STARTED", false));
        final TaskRecord none =
                new TaskRecord(
                        "t1",
                        "t1",
                        "example",
                        null,
                        List.of(),
                        T0,
                        T0.plusSeconds(60),
                        End.DONE,
                        List.<Call>of(),
                        KEY);
        take(none.withClosing(new TaskRecord.Closing(detail(true), List.of())));
        assertThat(events()).as("the record's end alone").containsExactly(Event.ENDED);
    }

    // Harm: another machine's or the person's own task stopped or ended as the run's.
    @Test
    void aTaskOfNoOfferOfTheirsIsNeverFollowed() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(running("22222222-2222-4222-8222-222222222222"), running("by-hand-key"));
        take(new TaskRecord("t9", "t9", "example", null, List.of(), T0, null, null, List.of()));
        assertThat(events()).as("no key of the planner's, no event").isEmpty();
    }

    // Harm: a key no run holds an offer of starts a run that does not exist.
    @Test
    void aKeyNoRunHoldsIsNotFollowed() {
        take(running(KEY));
        assertThat(events()).as("unknown to the runs").isEmpty();
    }

    // Harm: a landing missed leaves the reader of the work waiting; a landing told twice conflicts.
    @Test
    void aLandingAfterTheEndIsTakenOnce() {
        saved.put(KEY, new Standing("ENDED", false));
        final TaskRecord landed = landed(End.DONE);
        take(landed);
        take(landed);
        assertThat(events()).as("one landing").containsExactly(Event.LANDED);
        assertThat(told.getFirst().report().landed()).as("the landing").containsExactly(LANDING);
    }

    // Harm: a rework in the task that built the issue is read at the commit it was to correct,
    // since
    // Porelo still lists what the task landed before, while its new push waits at the gate.
    @Test
    void aLandingAnEarlierRunOfTheTaskToldIsNotTheReworks() {
        saved.put(KEY, new Standing("ENDED", false, null, java.util.Set.of("a")));

        take(landed(End.DONE));

        assertThat(events()).as("the rework's push still waits").isEmpty();

        final NextStep.Landing newer =
                new NextStep.Landing(
                        "feature/cart", "refs/porelo/landed/t1/c", "origin/landed/t1/c", "b");
        take(
                record(KEY, End.DONE)
                        .withClosing(
                                new TaskRecord.Closing(detail(true), List.of(LANDING, newer))));

        assertThat(told.getFirst().report().landed())
                .as("the rework's own landing alone")
                .containsExactly(newer);
    }

    // Harm: an end that failed is never landed work.
    @Test
    void aFailedEndIsNeverLanded() {
        saved.put(KEY, new Standing("ENDED", false));
        take(landed(End.FAILED));
        assertThat(events()).as("a failed run lands nothing").isEmpty();
    }

    // Harm: an event the run refused is marked told, so it is never tried again.
    @Test
    void anEventTheSinkRefusedIsShownAgainByTheNextLook() {
        saved.put(KEY, new Standing("OFFERED", false));
        final TaskRecord listed = running(KEY);
        assertThatThrownBy(
                        () ->
                                follow.take(
                                        new TaskFollow.Seen(List.of(listed)),
                                        event -> {
                                            throw new IllegalStateException("not saved");
                                        }))
                .as("the refusal reaches the caller")
                .isInstanceOf(IllegalStateException.class);
        take(listed);
        assertThat(events()).as("tried again").containsExactly(Event.STARTED);
    }

    // Harm: a failed run whose record carries no answer waits for ever for one it cannot have.
    @Test
    void aFailedRecordWithNoDetailStillEndsNotFinished() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.FAILED, null));
        assertThat(events()).as("a failed end").containsExactly(Event.ENDED);
        assertThat(told.getFirst().report().ended().finished()).as("not finished").isFalse();
    }

    // Harm: a report naming another machine than the offer's is refused as a contradiction.
    @Test
    void aReportNamesTheMachineTheOfferWasStartedOn() {
        saved.put(KEY, new Standing("OFFERED", false, "laptop"));
        take(running(KEY));
        assertThat(told.getFirst().report().machine())
                .as("the offer's machine")
                .isEqualTo("laptop");
    }

    private static TaskRecord interrupted(final TaskRecord.AfterRestart state, final String why) {
        return running(KEY).withRestart(state, why);
    }

    // Harm: a task the host's restart interrupted read as ended frees its lane and offers rework
    // while Porelo still brings it back.
    @Test
    void aTaskWaitingForGoOnKeepsItsLaneAndIsToldNoEnd() {
        for (final TaskRecord.AfterRestart state :
                List.of(
                        TaskRecord.AfterRestart.HELD,
                        TaskRecord.AfterRestart.WAITING,
                        TaskRecord.AfterRestart.PERSON)) {
            told.clear();
            saved.put(KEY, new Standing("STARTED", false));
            take(interrupted(state, "the vault is locked"));
            take(interrupted(state, "the vault is locked"));
            assertThat(events()).as("%s is no event of the run", state).isEmpty();
        }
    }

    // Harm: a task brought back is started a second time, so its offer's next task never waits
    // for it, or two tasks of one offer exist.
    @Test
    void aTaskBroughtBackIsTheSameTaskWithNoSecondStart() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(interrupted(TaskRecord.AfterRestart.HELD, null));
        saved.put(KEY, new Standing("STARTED", false));
        final TaskRecord back = interrupted(TaskRecord.AfterRestart.BACK, null);
        take(back);
        assertThat(events()).as("the one start, none again").containsExactly(Event.STARTED);
        assertThat(told.getFirst().report().container()).as("its own container").isEqualTo("t1");
        take(ended(End.DONE, detail(true)).withRestart(TaskRecord.AfterRestart.BACK, null));
        assertThat(events())
                .as("its end is taken as any end")
                .containsExactly(Event.STARTED, Event.ENDED);
    }

    // Harm: a task that cannot come back leaves its lane held for ever, or is offered for rework
    // by itself instead of asking the person why.
    @Test
    void aTaskThatCannotComeBackIsOneEndThatDidNotFinishWithPorelosReasonOnce() {
        saved.put(KEY, new Standing("STARTED", false));
        final TaskRecord lost =
                interrupted(TaskRecord.AfterRestart.NOT_BACK, "its certificate has ended");
        take(lost);
        take(lost);
        assertThat(events()).as("one end, read once").containsExactly(Event.ENDED);
        final Ended end = told.getFirst().report().ended();
        assertThat(end).as("carries the end").isNotNull();
        assertThat(end.finished()).as("nothing finished, so no review or rework").isFalse();
        assertThat(end.why())
                .as("Porelo's reason, for the person")
                .isEqualTo("its certificate has ended");
        assertThat(end.at()).as("when it was taken").isEqualTo(NOW.toString());
    }

    // Harm: a task whose start has not been told yet is ended before it started.
    @Test
    void aTaskThatCannotComeBackIsStartedBeforeItEnds() {
        saved.put(KEY, new Standing("OFFERED", false));
        take(interrupted(TaskRecord.AfterRestart.NOT_BACK, "its container is gone"));
        assertThat(events())
                .as("in the order the task lived")
                .containsExactly(Event.STARTED, Event.ENDED);
    }

    // Harm: the person's own stop or removal of such a task is told as a second end.
    @Test
    void aTaskThatCannotComeBackAndWasStoppedIsOnlyStopped() {
        saved.put(KEY, new Standing("STARTED", false));
        take(ended(End.STOPPED, null).withRestart(TaskRecord.AfterRestart.NOT_BACK, "why"));
        assertThat(events()).as("the record's end decides").containsExactly(Event.STOPPED);
    }

    // Harm: a state a later Porelo names read as no restart ends the task, or is decided by the
    // app, so the same word means two things.
    @Test
    void aStateNotKnownIsOneRuleOfCoreAndTakenAsInterruptedNeverAsEnded() {
        assertThat(TaskRecord.AfterRestart.of("SOMEDAY"))
                .as("a word not known")
                .isEqualTo(TaskRecord.AfterRestart.UNKNOWN);
        for (final TaskRecord.AfterRestart state : TaskRecord.AfterRestart.values()) {
            if (state != TaskRecord.AfterRestart.UNKNOWN) {
                assertThat(TaskRecord.AfterRestart.of(state.name()))
                        .as("Porelo's own word")
                        .isEqualTo(state);
            }
        }
        saved.put(KEY, new Standing("STARTED", false));
        take(interrupted(TaskRecord.AfterRestart.UNKNOWN, null));
        assertThat(events()).as("no end, the lane stays").isEmpty();
    }

    // Harm: a reason too long or with control characters is refused at the end, tried again at
    // every pass, and the task's lane stays taken for ever.
    @Test
    void aReasonTooLongOrWithControlCharactersIsCutAndPrintableSoTheEndIsTaken() {
        saved.put(KEY, new Standing("STARTED", false));
        final String why = "echo marker\u0007\u001b[2J\nsecond line " + "a".repeat(5000);

        take(interrupted(TaskRecord.AfterRestart.NOT_BACK, why));

        final String told = this.told.getFirst().report().ended().why();
        assertThat(told.codePointCount(0, told.length()))
                .as("within the most an end may say")
                .isLessThanOrEqualTo(org.fuin.porelo.planner.core.WorkEnds.MOST_TEXT);
        assertThat(told).as("the start is kept, a line break too").contains("echo marker", "\n");
        assertThat(told.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n'))
                .as("no control character but a line break")
                .isFalse();
    }

    // Harm: a reason of control characters alone leaves the person with a blank where Porelo's
    // words should be.
    @Test
    void aReasonOfNothingPrintableIsTakenAsNoneAndSaysSo() {
        saved.put(KEY, new Standing("STARTED", false));
        take(interrupted(TaskRecord.AfterRestart.NOT_BACK, "\u0007 \u0000"));
        assertThat(told.getFirst().report().ended().why())
                .as("the words for no reason")
                .isEqualTo("The task could not be brought back after the restart.");
    }

    // Harm: a planner restarted over a task in any restart state tells an end the task has not.
    @Test
    void aPlannerRestartedOverATaskInEachStateStaysSilentOrTellsItsEndOnce() {
        for (final TaskRecord.AfterRestart state :
                List.of(
                        TaskRecord.AfterRestart.HELD,
                        TaskRecord.AfterRestart.WAITING,
                        TaskRecord.AfterRestart.PERSON,
                        TaskRecord.AfterRestart.BACK,
                        TaskRecord.AfterRestart.UNKNOWN)) {
            told.clear();
            saved.put(KEY, new Standing("STARTED", false));
            restarted().take(new TaskFollow.Seen(List.of(interrupted(state, "why"))), told::add);
            assertThat(events()).as("%s tells nothing to a new follow", state).isEmpty();
        }
        told.clear();
        saved.put(KEY, new Standing("ENDED", false));
        restarted()
                .take(
                        new TaskFollow.Seen(
                                List.of(interrupted(TaskRecord.AfterRestart.NOT_BACK, "why"))),
                        told::add);
        assertThat(events()).as("an end the run holds is not told again").isEmpty();
        saved.put(KEY, new Standing("STARTED", false));
        restarted()
                .take(
                        new TaskFollow.Seen(
                                List.of(interrupted(TaskRecord.AfterRestart.NOT_BACK, "why"))),
                        told::add);
        assertThat(events()).as("an end not yet saved is told once").containsExactly(Event.ENDED);
    }

    // The person may start or resume the task by hand after Porelo gave it up; that run lands and
    // ends like any other.
    @Test
    void aLandingOfATaskThePersonRanOnByHandAfterItCouldNotComeBackIsTaken() {
        saved.put(KEY, new Standing("ENDED", false));
        take(landed(End.DONE).withRestart(TaskRecord.AfterRestart.NOT_BACK, "why"));
        assertThat(events()).as("the person's own run lands").containsExactly(Event.LANDED);
    }

    private TaskFollow restarted() {
        return new TaskFollow(
                KEY::equals,
                saved::get,
                "this machine",
                java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC));
    }
}
