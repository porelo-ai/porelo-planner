package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanReport;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlannerAbsence;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.fuin.porelo.planner.store.PlanStore;
import org.fuin.porelo.planner.store.Revision;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The plan's events are read in pages that skip none, each move with its maker and reason. */
class PlanEventsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** The label of a task the stubbed work record names by its offer. */
    private static final String OFFERED = "task:alpha:offered";

    /** The saves that ended, as the tracker side keeps them. */
    private static final class Saves implements EndedSaves {
        final List<EndedSave> kept = new java.util.ArrayList<>();
        final java.util.Set<String> open = new java.util.HashSet<>();
        final Map<String, String> standing = new java.util.HashMap<>();
        long newest;

        @Override
        public Since since(final long after) {
            return new Since(
                    kept.stream().filter(save -> save.number() > after).toList(),
                    newest,
                    !kept.isEmpty() && after < kept.getFirst().number() - 1,
                    open,
                    standing);
        }

        @Override
        public void past(final long number) {
            newest = Math.max(newest, number);
        }

        /** Keeps a save that ended now, under the next number. */
        void end(
                final String caller,
                final Map<String, String> before,
                final Map<String, String> after) {
            end(caller, before, after, Map.of());
        }

        /** Keeps a save that ended now and made issues in stories, under the next number. */
        void end(
                final String caller,
                final Map<String, String> before,
                final Map<String, String> after,
                final Map<String, String> made) {
            newest++;
            kept.add(
                    new EndedSave(
                            newest,
                            "save-" + newest,
                            caller,
                            T0.plusSeconds(60),
                            before,
                            after,
                            made));
        }

        /** Keeps a save the planner made by the rules given, by the issue each moved. */
        void ruled(
                final String caller,
                final Map<String, String> before,
                final Map<String, String> after,
                final Map<String, String> rules) {
            newest++;
            kept.add(
                    new EndedSave(
                            newest,
                            "save-" + newest,
                            caller,
                            T0.plusSeconds(60),
                            before,
                            after,
                            Map.of(),
                            rules));
        }
    }

    /** A clock that stands still until the test sets it, back too. */
    private static final class MovedClock extends java.time.Clock {
        volatile Instant now = T0;

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(final java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** A run of the fixture's board that writes its plan, its maker and reason set by the test. */
    private static final class Planned {
        final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();
        final MovedClock clock = new MovedClock();
        final FakePlanCodec codec = new FakePlanCodec();
        final AtomicReference<Maker> maker = new AtomicReference<>(Maker.PERSON);
        final AtomicReference<Reason> reason = new AtomicReference<>();

        final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        final PlannedRecord record;
        final PlanSetup setup;
        final PlanRecording recording;
        final WorkRun run;
        final Saves saves = new Saves();

        Planned() {
            this(PlanStore.Retention.DEFAULT);
        }

        Planned(final PlanStore.Retention retention) {
            record = new PlannedRecord(f.record, codec, clock, retention);
            setup =
                    new PlanSetup(
                            codec,
                            new org.fuin.porelo.planner.core.plan.PlanSchedule(f.store::board),
                            new PlanMakers() {
                                @Override
                                public Maker maker(final Snapshot work, final String story) {
                                    return maker(work);
                                }

                                @Override
                                public Maker maker(final Snapshot work) {
                                    final Maker named = maker.get();
                                    if (named == null) {
                                        throw new PlanMakers.Unattributed(
                                                "The stub names no maker.");
                                    }
                                    return named;
                                }

                                @Override
                                public Maker saved(
                                        final Snapshot work,
                                        final String story,
                                        final String caller) {
                                    return caller.equals(OFFERED) && story.equals("ST1")
                                            ? Maker.task("author", "offer-1")
                                            : PlanMakers.super.saved(work, story, caller);
                                }

                                @Override
                                public Reason reason(final Snapshot work) {
                                    return reason.get();
                                }
                            },
                            () -> PlanRules.DEFAULT,
                            () -> "plan-1",
                            told::add,
                            "host-1");
            // Wired as the work service wires it, the recording kept so a test writes through it.
            recording = new PlanRecording(record, setup, clock, f.store::board, () -> saves);
            run = new WorkRun(f.store, f.store.rules, recording, clock, told::add, f.queue, null);
        }

        Plans plans() {
            return recording.plans("plan-1");
        }

        /** Moves an issue on the tracker's board, as a save or a hand on the tracker does. */
        Board move(final String issue, final String state) {
            f.store.current = moved(f.store.current, issue, state);
            return f.store.current;
        }

        /** The record with the run of ST1's mark ended. */
        static Snapshot unmarked(final Snapshot snapshot) {
            final org.fuin.porelo.planner.core.work.Run run =
                    Objects.requireNonNull(
                            org.fuin.porelo.planner.core.work.RunKeys.ofStory(snapshot, "ST1")
                                    .stream()
                                    .findFirst()
                                    .orElse(null),
                            "run");
            return WorkRunSupport.withRun(
                    snapshot,
                    new org.fuin.porelo.planner.core.work.Run(
                            run.id(),
                            run.plan(),
                            run.story(),
                            run.to(),
                            run.mode(),
                            run.comment(),
                            run.coordinator(),
                            run.readingRounds(),
                            run.issueReadingRounds(),
                            run.repositories(),
                            run.since(),
                            run.offers(),
                            run.issues(),
                            run.stopped(),
                            run.halted(),
                            null,
                            java.util.Map.of(),
                            java.util.List.of(),
                            java.util.List.of()));
        }

        /** Orders ST1's work into plan-1, as the release of plan-1's draft does. */
        void order() {
            f.store.mark("ST1", "host-1/plan-1");
            run.order(
                    "ST1",
                    "Building",
                    new WorkOrder.Decision("AGENT", Basis.of(f.store.board()), null, "", 1, null),
                    Start.into("plan-1"));
        }

        /** Orders a story's work into a plan, as the release of that plan's draft does. */
        void order(final String story, final String plan) {
            f.store.mark(story, "host-1/" + plan);
            run.order(
                    story,
                    "Building",
                    new WorkOrder.Decision("AGENT", Basis.of(f.store.board()), null, "", 1, null),
                    Start.into(plan));
        }

        /** The plan's recording as a new start of the planner opens it on the same record. */
        record Restarted(PlanRecording recording) {
            Plans plans() {
                return recording.plans("plan-1");
            }
        }

        Restarted restarted() {
            return new Restarted(
                    new PlanRecording(record, setup, clock, f.store::board, () -> saves));
        }

        /** A save of one issue that ended: the board shows its move, the saves name it. */
        Board save(final String issue, final String state, final String caller) {
            final String was = f.store.current.issue(issue).orElseThrow().state();
            final Board after = move(issue, state);
            saves.end(caller, Map.of(issue, was), Map.of(issue, state));
            return after;
        }

        List<PlanEvent> moves() {
            return plans().kept().stream()
                    .filter(event -> event.kind() == EventKind.ISSUE_MOVED)
                    .toList();
        }

        void commit(final int count) {
            for (int at = 0; at < count; at++) {
                record.commitPlan(
                        "plan-1",
                        revision ->
                                codec.line(
                                        new PlanEvent(
                                                revision,
                                                T0,
                                                EventKind.ISSUE_MOVED,
                                                Maker.PERSON,
                                                PlanReasons.MOVED,
                                                null,
                                                "AA1",
                                                Map.of())));
            }
        }
    }

    private static Board moved(final Board board, final String issue, final String state) {
        return new Board(
                new Revision(board.revision().value() + "+"),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(each -> each.id().equals(issue) ? each.withState(state) : each)
                        .toList(),
                board.repositories());
    }

    @Test
    void aSaveIsItsCallersMoveAReadTheTrackersAndARunsOwnSaveItsRunsAlone() {
        // Harm: a move is told as someone else's, a read tells a save of the planner as the
        // tracker's own, or one move is told twice.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();

        p.save("AA1", "Reading", "");
        p.plans().saved();
        p.save("AA1", "Building", OFFERED);
        p.plans().saved();
        final Board hand = p.move("AA1", "Reworking");
        p.plans().polled(hand);
        p.plans().polled(hand);
        p.maker.set(Maker.PLANNER);
        final WorkRun.Mark mark = mark(p);
        p.move("AA1", "Backlog");
        p.recording.saved(mark, Planned::unmarked);
        p.plans().polled(p.f.store.current);

        final List<PlanEvent> moves = p.moves();
        assertThat(moves.stream().map(PlanEvent::maker).toList())
                .as("the makers, one event a move")
                .containsExactly(
                        Maker.PERSON,
                        Maker.task("author", "offer-1"),
                        Maker.OUTSIDE,
                        Maker.PLANNER);
        assertThat(moves.stream().map(event -> event.reason().code()).toList())
                .as("the reasons")
                .containsExactly("MOVED", "MOVED", "MOVED_OUTSIDE", "SAVED");
        assertThat(moves.stream().limit(3).map(event -> event.change().get("to")).toList())
                .as("where each move went")
                .containsExactly("Reading", "Building", "Reworking");
        assertThat(moves.getFirst().subject()).as("the issue").isEqualTo("AA1");
        assertThat(p.told).as("nothing failed").isEmpty();
    }

    @Test
    void aSaveOfATaskNoOfferNamesIsToldUnderItsLabelAndNeverTakenForTheTrackers() {
        // Harm: a save of a task the record holds no offer of is told as a change made outside, or
        // is missing from the plan's log.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final Board moved = p.save("AA1", "Reading", "task:alpha:gone");

        p.plans().saved();
        p.plans().polled(moved);

        assertThat(p.moves())
                .as("the move, once")
                .singleElement()
                .satisfies(
                        event ->
                                assertThat(event.maker())
                                        .as("its maker")
                                        .isEqualTo(Maker.label("task:alpha:gone")));
    }

    @Test
    void aSaveIsMadeByTheMakerNamedWithinTheRunOfTheStoryItMoved() {
        // Harm: a task that holds offers in two runs moves an issue of its story and the plan
        // names another maker, as its maker is looked for among all runs.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();

        p.save("AA1", "Reading", OFFERED);
        p.plans().saved();

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the move's maker")
                .containsExactly(Maker.task("author", "offer-1"));
    }

    @Test
    void theFirstMoveAfterThePlanStartsIsTold() {
        // Harm: the first save after a start only notes the board, so its move leaves no event.
        final Planned p = new Planned();
        p.order();

        p.save("AA1", "Reading", "");
        p.plans().saved();

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the first move's maker")
                .containsExactly(Maker.PERSON);
    }

    @Test
    void aReadThatFindsASaveBeforeTheSaveIsNotedLeavesItToTheSavesMaker() {
        // Harm: a background read that took the board a call just saved tells the call's move as
        // the tracker's own, and the call's own note then tells nothing.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final Runnable written = p.plans().writing();

        final String was = p.f.store.current.issue("AA1").orElseThrow().state();
        final Board saved = p.move("AA1", "Reading");
        p.plans().polled(saved);
        p.saves.end("", Map.of("AA1", was), Map.of("AA1", "Reading"));
        p.plans().saved();
        written.run();
        p.plans().polled(p.f.store.current);

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the move's makers")
                .containsExactly(Maker.PERSON);
    }

    @Test
    void aReadOfABoardASaveReplacedSinceTellsNoMoveBackAndForth() {
        // Harm: a read that took the board before a save and ends after it tells the save's moves
        // reversed as the tracker's own, and the next read tells them forward once more.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final Board read = p.f.store.current;

        p.save("AA1", "Reading", "");
        p.plans().saved();
        p.plans().polled(read);
        p.plans().polled(p.f.store.current);

        final List<PlanEvent> moves = p.moves();
        assertThat(moves.stream().map(PlanEvent::maker).toList())
                .as("the makers")
                .containsExactly(Maker.PERSON);
        assertThat(moves.stream().map(event -> event.change().get("to")).toList())
                .as("where the move went")
                .containsExactly("Reading");
    }

    @Test
    void whileNoPlanRunsASaveOrAReadReadsNeitherThePlanNorTheBoard() {
        // Harm: every save and every read of a project without a running plan reads and parses
        // the plan's file for nothing.
        final Planned p = new Planned();
        p.plans().saved();
        p.record.planReads.set(0);
        final int boards = p.f.store.boardReads;

        p.plans().saved();
        p.plans().polled(moved(p.f.store.current, "AA1", "Reading"));

        assertThat(p.record.planReads).as("the plan's reads without a plan").hasValue(0);
        assertThat(p.f.store.boardReads).as("the board's reads without a plan").isEqualTo(boards);

        p.order();
        final Plans plans = p.plans();
        plans.end(Objects.requireNonNull(plans.plan(), "plan").revision(), "project");
        p.record.planReads.set(0);
        final int ended = p.f.store.boardReads;

        p.plans().saved();
        p.plans().polled(p.move("AA1", "Building"));

        assertThat(p.record.planReads).as("the plan's reads once it ended").hasValue(0);
        assertThat(p.f.store.boardReads).as("the board's reads once it ended").isEqualTo(ended);
    }

    @Test
    void aRunsSaveIsToldByItsRunAloneAndNeverByARead() {
        // Harm: a read that takes the board a run's save wrote before the run recorded it tells
        // the run's move once more, as the tracker's own.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final WorkRun.Mark mark = mark(p);

        final Board saved = p.move("AA1", "Reading");
        p.plans().polled(saved);
        p.recording.saved(mark, Planned::unmarked);
        p.plans().polled(p.f.store.current);

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the moves told by a read")
                .doesNotContain(Maker.OUTSIDE);
    }

    @Test
    void aWriteThatEndsARunsMarkWithoutASaveLeavesAnOutsideMoveToTheNextRead() {
        // Harm: a mark ended by a failed save notes the board as the run's own, so a move made on
        // the tracker meanwhile is never told.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final WorkRun.Mark mark = mark(p);

        p.move("AA1", "Reading");
        p.recording.outcome(mark, Planned::unmarked);
        p.plans().polled(p.f.store.current);

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the hand's move")
                .containsExactly(Maker.OUTSIDE);
    }

    @Test
    void aSaveThatEndedBeforeAStopIsTheFirstTheRestartedPlanReadsAndIsToldOnce() {
        // Harm: a stop between a window's save and its plan event loses the move from the plan's
        // log, as the first read after the restart only looks at the board.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final String was = p.f.store.current.issue("AA1").orElseThrow().state();

        p.save("AA1", "Reading", "");
        final Planned.Restarted after = p.restarted();
        p.move("AA1", "Reworking");
        after.recording().opened();
        after.plans().polled(p.f.store.current);
        p.move("AA1", "Building");
        after.plans().polled(p.f.store.current);

        final List<PlanEvent> moves = p.moves();
        assertThat(moves.stream().filter(e -> "save-1".equals(e.change().get("save"))).toList())
                .as("the save's move, once, with its maker and reason")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON);
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.MOVED);
                            assertThat(event.change())
                                    .as("its move")
                                    .containsEntry("from", was)
                                    .containsEntry("to", "Reading")
                                    .containsEntry("number", "1");
                        });
        assertThat(
                        moves.stream()
                                .filter(e -> e.maker().equals(Maker.OUTSIDE))
                                .map(e -> e.change().get("to"))
                                .toList())
                .as("the moves from outside: none for the save, the one after the first read")
                .containsExactly("Building");
    }

    @Test
    void aSaveReadTwiceAlsoAfterARestartIsWrittenOnce() {
        // Harm: a save stands twice in the plan's log, once read live and once at the next start,
        // or is told a second time by a read of the tracker as a move from outside.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final Runnable written = p.plans().writing();
        p.save("AA1", "Reading", "");

        p.plans().saved();
        p.plans().polled(p.f.store.current);
        p.plans().saved();
        written.run();
        p.plans().polled(p.f.store.current);
        final Planned.Restarted after = p.restarted();
        after.recording().opened();
        after.plans().saved();

        assertThat(p.moves().stream().map(e -> e.change().get("save")).toList())
                .as("one event, the save's")
                .containsExactly("save-1");
    }

    @Test
    void aStopBetweenTwoMovesOfOneSaveLeavesTheOtherToTheNextStart() {
        // Harm: a save that moved a story and its issue stands half in the plan's log for ever, or
        // its first move is written twice.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        // The log as a stop after the first of the save's two moves leaves it.
        p.save("AA1", "Reading", "");
        p.plans().saved();
        p.saves.kept.set(
                0,
                new EndedSave(
                        1,
                        "save-1",
                        "",
                        T0.plusSeconds(60),
                        Map.of("AA1", "Building", "ST1", "Building"),
                        Map.of("AA1", "Reading", "ST1", "Reading")));

        p.restarted().recording().opened();
        p.restarted().recording().opened();

        assertThat(p.moves().stream().map(PlanEvent::subject).toList())
                .as("each move of the save, once")
                .containsExactly("AA1", "ST1");
    }

    @Test
    void aSaveThatEndedBeforeThePlanStartedIsNotItsAndOneThatEndedAfterIs() {
        // Harm: a plan tells moves made before it began, or loses the one whose save was still
        // running as it started.
        final Planned p = new Planned();
        final String was = p.f.store.current.issue("AA1").orElseThrow().state();
        p.saves.end("", Map.of("AA1", "Reading"), Map.of("AA1", was));
        p.order();
        p.save("AA1", "Building", OFFERED);

        p.plans().saved();

        assertThat(p.moves().stream().map(e -> e.change().get("save")).toList())
                .as("the saves told")
                .containsExactly("save-2");
    }

    @Test
    void aReadLeavesAMoveToTheSaveThatStillRunsAndToTheOneHeldInThatVeryState() {
        // Harm: a save whose write the tracker shows before it ended is told as made outside, or
        // a hand's move of an issue a held save moved is never told.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final String was = p.f.store.current.issue("AA1").orElseThrow().state();
        p.saves.open.add("AA1");
        p.plans().polled(p.move("AA1", "Reading"));
        assertThat(p.moves()).as("left to the running save").isEmpty();

        p.saves.open.clear();
        p.saves.standing.put("AA1", "Reading");
        p.plans().polled(p.f.store.current);
        assertThat(p.moves()).as("left to the held save").isEmpty();

        p.saves.standing.clear();
        p.saves.end(OFFERED, Map.of("AA1", was), Map.of("AA1", "Reading"));
        p.plans().saved();
        p.saves.standing.put("AA1", "Reading");
        p.plans().polled(p.move("AA1", "Reworking"));

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the save's, then the hand's in another state")
                .containsExactly(Maker.task("author", "offer-1"), Maker.OUTSIDE);
    }

    @Test
    void aSaveTheHeldBoardDoesNotShowYetIsNoMoveBackButOneAReadOfTheTrackerFindsIs() {
        // Harm: a save that stands while its answer could not be laid on the board is followed by
        // a move back and a move forth nobody made; or a hand that moves the issue back is hidden.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final String was = p.f.store.current.issue("AA1").orElseThrow().state();
        p.saves.end("", Map.of("AA1", was), Map.of("AA1", "Reading"));

        p.plans().saved();
        p.plans().saved();
        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the save's alone")
                .containsExactly(Maker.PERSON);

        p.plans().polled(p.move("AA1", "Reading"));
        assertThat(p.moves()).as("the board caught up").hasSize(1);

        p.plans().polled(p.move("AA1", was));
        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("then the hand's")
                .containsExactly(Maker.PERSON, Maker.OUTSIDE);
    }

    @Test
    void savesKeptNoMoreAreSaidAndTheirMovesAreTakenAsMadeOutside() {
        // Harm: a plan whose place lies before the oldest save kept misses moves without a word.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.move("AA1", "Reading");
        p.saves.newest = 4;
        p.saves.end("", Map.of("ZZ9", "Backlog"), Map.of("ZZ9", "Building"));

        p.plans().saved();
        p.plans().saved();

        assertThat(p.told.stream().filter(line -> line.contains("kept no more")).toList())
                .as("said once")
                .hasSize(1);
        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the move whose save is gone")
                .containsExactly(Maker.OUTSIDE);
    }

    @Test
    void aCountThatWasLostGoesOnAboveWhatThePlanRead() {
        // Harm: the first saves after the outbox was lost carry numbers the plan takes for read,
        // so their moves are never told.
        final Planned p = new Planned();
        p.order();
        p.save("AA1", "Reading", "");
        p.save("AA1", "Building", "");
        p.plans().saved();
        p.saves.kept.clear();
        p.saves.newest = 0;
        final Planned.Restarted after = p.restarted();
        after.recording().opened();

        p.save("AA1", "Reworking", OFFERED);
        after.plans().saved();

        assertThat(p.moves().stream().map(e -> e.change().get("number")).toList())
                .as("the numbers told")
                .containsExactly("1", "2", "3");
    }

    @Test
    void whileNoPlanRunsNoSaveIsReadAndAnItemOutsideItsScopeIsNotTold() {
        // Harm: a save writes an event into a plan that ended, or every start reads the board for
        // a project without a running plan; or a plan tells moves of issues it does not hold.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.saves.end("", Map.of("ZZ9", "Backlog"), Map.of("ZZ9", "Building"));
        p.plans().saved();
        assertThat(p.moves()).as("an item outside its scope").isEmpty();
        p.save("AA1", "Reading", "");
        final Plans plans = p.plans();
        plans.end(Objects.requireNonNull(plans.plan(), "plan").revision(), "project");
        final int boards = p.f.store.boardReads;

        p.restarted().recording().opened();

        assertThat(p.moves()).as("no event").isEmpty();
        assertThat(p.f.store.boardReads).as("the board's reads").isEqualTo(boards);
    }

    /** Marks a save of the run of ST1 in flight, as a run's save does before it writes. */
    /**
     * The fake record behind the lock the durable record keeps: a write of the record and a read of
     * its plans' ids each take it, and a read of the ids tells first that it asks for it.
     */
    private static final class Locking implements WorkRun.Record {
        private final WorkRun.Record record;
        private final java.util.concurrent.locks.ReentrantLock mutex;
        private final java.util.concurrent.CountDownLatch asked;

        Locking(
                final WorkRun.Record record,
                final java.util.concurrent.locks.ReentrantLock mutex,
                final java.util.concurrent.CountDownLatch asked) {
            this.record = record;
            this.mutex = mutex;
            this.asked = asked;
        }

        @Override
        public Snapshot latest() {
            return record.latest();
        }

        @Override
        public Snapshot standing() {
            return record.standing();
        }

        @Override
        public <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
            mutex.lock();
            try {
                return record.locked(action);
            } finally {
                mutex.unlock();
            }
        }

        @Override
        public WorkRun.Mark mark(
                final String id, final java.util.function.UnaryOperator<Snapshot> change) {
            mutex.lock();
            try {
                return record.mark(id, change);
            } finally {
                mutex.unlock();
            }
        }

        @Override
        public Snapshot outcome(
                final WorkRun.Mark mark, final java.util.function.UnaryOperator<Snapshot> change) {
            mutex.lock();
            try {
                return record.outcome(mark, change);
            } finally {
                mutex.unlock();
            }
        }

        @Override
        public void abandon(final WorkRun.Mark mark) {
            record.abandon(mark);
        }

        @Override
        public boolean awaitEnded(final String id) {
            return record.awaitEnded(id);
        }

        @Override
        public org.fuin.porelo.planner.core.plan.PlanJournal plan(final String id) {
            return record.plan(id);
        }

        @Override
        public java.util.Set<String> planIds() {
            asked.countDown();
            mutex.lock();
            try {
                return record.planIds();
            } finally {
                mutex.unlock();
            }
        }

        @Override
        public PlanStore.Line commitPlan(
                final String id, final java.util.function.LongFunction<String> line) {
            mutex.lock();
            try {
                return record.commitPlan(id, line);
            } finally {
                mutex.unlock();
            }
        }
    }

    @Test
    void aWriteOpenAcrossThePlansAndAWriteOfTheRecordNeverWaitForEachOther() throws Exception {
        // Harm: a call that opens a write across the plans holds the plans' lock while it asks
        // for the record's, as a write of the record holds the record's lock while it asks for
        // the plans': both wait for ever and the project answers nothing any more.
        final Planned p = new Planned();
        p.order();
        final java.util.concurrent.locks.ReentrantLock mutex =
                new java.util.concurrent.locks.ReentrantLock();
        final java.util.concurrent.CountDownLatch writerHolds =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch openerAsks =
                new java.util.concurrent.CountDownLatch(1);
        final PlanRecording recording =
                new PlanRecording(
                        new Locking(p.record, mutex, openerAsks),
                        p.setup,
                        p.clock,
                        p.f.store::board,
                        () -> p.saves);
        final org.fuin.porelo.planner.core.work.PendingSave pending = WorkRunSupport.pendingMark();
        final Thread writer =
                new Thread(
                        () -> {
                            mutex.lock();
                            try {
                                writerHolds.countDown();
                                // The opener asks for the record's lock before this write
                                // asks for the plans'.
                                if (!openerAsks.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("the opener never asked");
                                }
                                recording.mark(
                                        pending.id(),
                                        snapshot ->
                                                WorkRunSupport.withRun(
                                                        snapshot,
                                                        WorkRunSupport.marked(
                                                                Objects.requireNonNull(
                                                                        org
                                                                                .fuin
                                                                                .porelo
                                                                                .planner
                                                                                .core
                                                                                .work
                                                                                .RunKeys
                                                                                .ofStory(
                                                                                        snapshot,
                                                                                        "ST1")
                                                                                .stream()
                                                                                .findFirst()
                                                                                .orElse(null),
                                                                        "run"),
                                                                pending)));
                            } catch (final InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            } finally {
                                mutex.unlock();
                            }
                        });
        final Thread opener = new Thread(() -> recording.writing().run());
        writer.setDaemon(true);
        opener.setDaemon(true);

        writer.start();
        assertThat(writerHolds.await(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the writer holds the record's lock")
                .isTrue();
        opener.start();
        writer.join(10_000);
        opener.join(10_000);

        assertThat(writer.isAlive()).as("the write of the record ended").isFalse();
        assertThat(opener.isAlive())
                .as("the write across the plans was opened and closed")
                .isFalse();
        assertThat(
                        Objects.requireNonNull(
                                        org.fuin.porelo.planner.core.work.RunKeys.ofStory(
                                                        recording.latest(), "ST1")
                                                .stream()
                                                .findFirst()
                                                .orElse(null),
                                        "run")
                                .pending())
                .as("the record's write stands")
                .isNotNull();
    }

    @Test
    void aWriteAcrossThePlansOpensWhileAnotherHoldsTheRecord() throws Exception {
        // Harm: the person's save waits for a write of the runs, or it is sent before its write
        // is open, so a read tells the person's own move as made outside.
        final Planned p = new Planned();
        p.order();
        final java.util.concurrent.locks.ReentrantLock mutex =
                new java.util.concurrent.locks.ReentrantLock();
        final PlanRecording recording =
                new PlanRecording(
                        new Locking(p.record, mutex, new java.util.concurrent.CountDownLatch(1)),
                        p.setup,
                        p.clock,
                        p.f.store::board,
                        () -> p.saves);
        mutex.lock();
        try {
            assertThat(
                            java.util.concurrent.CompletableFuture.supplyAsync(
                                    () -> recording.writing() != null))
                    .succeedsWithin(java.time.Duration.ofSeconds(2));
        } finally {
            mutex.unlock();
        }
    }

    @Test
    void aWriteAcrossThePlansClosedFirstNeverLeavesTheOtherOpenOnAPlanMadeMeanwhile() {
        // Harm: two writes opened while the project has no plan close each other's entry, so the
        // later one stays open on a plan made meanwhile and every read of the tracker waits for
        // ever, never telling a move made outside.
        final Planned p = new Planned();
        final Runnable first = p.recording.writing();
        final Runnable second = p.recording.writing();
        second.run();
        p.order();
        first.run();
        p.plans().saved();

        p.move("AA1", "Reading");
        p.plans().polled(p.f.store.current);

        assertThat(p.moves().stream().map(PlanEvent::maker).toList())
                .as("the hand's move, told by the read")
                .containsExactly(Maker.OUTSIDE);
    }

    @Test
    void aRunsSaveNotesTheBoardForItsOwnPlanAloneAndLeavesAnotherPlansMoveToItsRead() {
        // Harm: the save of one plan's run notes the board as every plan's own, so a move of
        // another plan's issue the board shows meanwhile is never told.
        final Planned p = new Planned();
        p.order();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2", "plan-2");
        final Plans other = p.recording.plans("plan-2");
        p.plans().saved();
        other.saved();
        final WorkRun.Mark mark = mark(p);

        p.move("AA1", "Reading");
        p.move("AA3", "Building");
        p.recording.saved(mark, Planned::unmarked);
        other.polled(p.f.store.current);

        assertThat(
                        other.kept().stream()
                                .filter(event -> event.kind() == EventKind.ISSUE_MOVED)
                                .toList())
                .as("the other plan's move, told by the read")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.OUTSIDE);
                            assertThat(event.subject()).as("its issue").isEqualTo("AA3");
                        });
    }

    @Test
    void anItemTakenIntoWorkNamesTheWorkRuleThatTookIt() {
        // Harm: the person reads that a run moved items and cannot tell by which of the project's
        // rules; or a save no rule is known for names one all the same.
        final Planned p = new Planned();
        p.order();
        final String offer =
                Objects.requireNonNull(p.run.work("ST1"), "run").offers().getFirst().id();
        final WorkRun.Mark take =
                mark(p, WorkRunSupport.pendingMark().taking(offer, Map.of("AA1", "Backlog")));
        p.recording.saved(take, Planned::unmarked);
        final WorkRun.Mark other = mark(p);
        p.recording.saved(other, Planned::unmarked);

        assertThat(p.moves().stream().map(PlanEvent::rule).toList())
                .as("the rule of the take, none of the other save")
                .containsExactly("Building", null);
    }

    private static WorkRun.Mark mark(final Planned p) {
        return mark(p, WorkRunSupport.pendingMark());
    }

    private static WorkRun.Mark mark(
            final Planned p, final org.fuin.porelo.planner.core.work.PendingSave pending) {
        return p.recording.mark(
                pending.id(),
                snapshot ->
                        WorkRunSupport.withRun(
                                snapshot,
                                WorkRunSupport.marked(
                                        Objects.requireNonNull(
                                                org.fuin.porelo.planner.core.work.RunKeys.ofStory(
                                                                snapshot, "ST1")
                                                        .stream()
                                                        .findFirst()
                                                        .orElse(null),
                                                "run"),
                                        pending)));
    }

    @Test
    void aDeputysOrAnAssistantsWriteWithoutAReasonIsRefusedBeforeItStands() {
        // Harm: a deputy or an assistant changes the plan's work without saying why.
        for (final Maker.Kind kind : List.of(Maker.Kind.DEPUTY, Maker.Kind.ASSISTANT)) {
            final Planned p = new Planned();
            p.maker.set(new Maker(kind, null, null));

            final WorkRefusal refused = catchThrowableOfType(WorkRefusal.class, p::order);

            assertThat(refused).as("the refusal of %s", kind).isNotNull();
            assertThat(refused.name()).as("its name").isEqualTo("ReasonMissing");
            assertThat(p.run.work("ST1")).as("no run of %s stands", kind).isNull();

            p.reason.set(new Reason("PERSON_ASKED", "The person asked for the work."));
            p.order();
            assertThat(p.run.work("ST1")).as("the run of %s with its reason", kind).isNotNull();
            final PlanEvent started = of(p.plans(), EventKind.PLAN_STARTED).getFirst();
            assertThat(started.rule()).as("the work rule of the order").isEqualTo("Building");
        }
    }

    @Test
    void pagesFollowOneAnotherWithoutSkippingAndARevisionNoLongerKeptIsGone() {
        // Harm: a reader that follows next misses events, or gets an empty page for a revision
        // the log no longer keeps.
        final Planned p =
                new Planned(new PlanStore.Retention(Duration.ofDays(7), 10, 16L * 1024 * 1024));
        p.order();
        p.commit(30);
        final long last = p.record.plan("plan-1").last();

        final PlanStore.Gone below =
                catchThrowableOfType(
                        PlanStore.Gone.class, () -> p.plans().page(1, 100, event -> 1));
        assertThat(below).as("a revision below the oldest").isNotNull();
        assertThat(below.oldest()).as("the oldest kept").isEqualTo(last - 9);

        final List<Long> read = new java.util.ArrayList<>();
        Long since = last - 9;
        int pages = 0;
        while (since != null) {
            final Plans.EventPage page = p.plans().page(since, 3, event -> 1);
            page.events().forEach(event -> read.add(event.revision()));
            assertThat(page.events()).as("a page of two, by its measure").hasSizeLessThan(3);
            since = page.next();
            pages++;
        }
        assertThat(pages).as("the pages").isEqualTo(5);
        assertThat(read)
                .as("every revision kept, once, in order")
                .isEqualTo(LongStream.rangeClosed(last - 9, last).boxed().toList());
        assertThat(p.plans().kept().stream().map(PlanEvent::revision).toList())
                .as("every event kept")
                .isEqualTo(read);
    }

    @Test
    void aLaterPageWhoseStartWasDroppedSinceTheOneBeforeIsGone() {
        // Harm: segments dropped between two pages are skipped as if the reader read them.
        final Planned p =
                new Planned(new PlanStore.Retention(Duration.ofDays(7), 10, 16L * 1024 * 1024));
        p.order();
        p.commit(30);
        final long last = p.record.plan("plan-1").last();
        final Plans.EventPage first = p.plans().page(last - 9, 3, event -> 1);
        final long next = Objects.requireNonNull(first.next(), "next");

        p.commit(5);
        final PlanStore.Gone gone =
                catchThrowableOfType(
                        PlanStore.Gone.class, () -> p.plans().page(next, 3, event -> 1));

        assertThat(gone).as("the later page").isNotNull();
        assertThat(gone.oldest()).as("the oldest kept now").isEqualTo(last - 4);
    }

    @Test
    void anEventAboveTheMostStillMakesAPageOfOne() {
        // Harm: one large event can never be read, as no page can hold it.
        final Planned p = new Planned();
        p.order();

        final Plans.EventPage page = p.plans().page(1, 5, event -> 100);

        assertThat(page.events()).as("the page").hasSize(1);
        assertThat(page.next()).as("the next").isEqualTo(2L);
    }

    @Test
    void aPlansOwnUsageBoundReachedIsOneEventThatHoldsThePlanUntilItIsRaised() {
        // Harm: the log does not tell that a plan stopped at its bound, or tells it at each pass.
        final Planned p = new Planned();
        p.order();
        final List<org.fuin.porelo.planner.core.plan.PlanHeld> reached =
                List.of(
                        new org.fuin.porelo.planner.core.plan.PlanHeld(
                                org.fuin.porelo.planner.core.plan.PlanHeld.Code
                                        .PLAN_USAGE_REACHED));

        p.plans().held(reached);
        p.plans().held(reached);
        final List<Reason> heldThen = Objects.requireNonNull(p.plans().plan(), "plan").held();
        p.plans().held(List.of());

        assertThat(heldThen).extracting(Reason::code).containsExactly("PLAN_USAGE_REACHED");
        assertThat(Objects.requireNonNull(p.plans().plan(), "plan").held()).isEmpty();
        assertThat(p.plans().kept().stream().map(PlanEvent::kind).toList())
                .containsOnlyOnce(EventKind.USAGE_REACHED)
                .endsWith(EventKind.USAGE_REACHED, EventKind.PLAN_RESUMED);
    }

    @Test
    void aWaitForMemoryIsOneEventThoughItsFiguresChangeAtEachPass() {
        // Harm: the plan's log fills with one event a pass for as long as memory is short.
        final Planned p = new Planned();
        p.order();
        for (final String words : List.of("2 GB are free.", "1 GB is free.", "3 GB are free.")) {
            p.plans()
                    .held(
                            List.of(
                                    new org.fuin.porelo.planner.core.plan.PlanHeld(
                                            org.fuin.porelo.planner.core.plan.PlanHeld.Code
                                                    .MEMORY_SHORT,
                                            words,
                                            List.of())));
        }
        p.plans().held(List.of());

        assertThat(
                        p.plans().kept().stream()
                                .map(PlanEvent::kind)
                                .filter(
                                        kind ->
                                                kind == EventKind.PLAN_HELD
                                                        || kind == EventKind.PLAN_RESUMED)
                                .toList())
                .as("held once and resumed once")
                .containsExactly(EventKind.PLAN_HELD, EventKind.PLAN_RESUMED);
    }

    @Test
    void whyThePlanStartsNothingIsThePlannersHeldAndResumedEventEachOnce() {
        // Harm: a hold is never in the plan's log, written at every pass, or kept after it ended.
        final Planned p = new Planned();
        p.order();
        final List<org.fuin.porelo.planner.core.plan.PlanHeld> locked =
                List.of(
                        new org.fuin.porelo.planner.core.plan.PlanHeld(
                                org.fuin.porelo.planner.core.plan.PlanHeld.Code.VAULT_LOCKED));

        p.plans().held(locked);
        p.plans().held(locked);
        final List<Reason> heldThen = Objects.requireNonNull(p.plans().plan(), "plan").held();
        p.plans().held(List.of());

        final List<PlanEvent> holds =
                p.plans().kept().stream()
                        .filter(
                                event ->
                                        event.kind() == EventKind.PLAN_HELD
                                                || event.kind() == EventKind.PLAN_RESUMED)
                        .toList();
        assertThat(holds.stream().map(PlanEvent::kind).toList())
                .as("held once and resumed once")
                .containsExactly(EventKind.PLAN_HELD, EventKind.PLAN_RESUMED);
        assertThat(holds.stream().map(PlanEvent::maker).toList())
                .as("both the planner's")
                .containsOnly(Maker.PLANNER);
        assertThat(holds.stream().map(event -> event.reason().code()).toList())
                .as("both naming the locked vault")
                .containsOnly("VAULT_LOCKED");
        assertThat(heldThen.stream().map(Reason::code).toList())
                .as("the plan said it was held")
                .containsExactly("VAULT_LOCKED");
        assertThat(Objects.requireNonNull(p.plans().plan(), "plan").held())
                .as("and is no longer held")
                .isEmpty();
    }

    /** The start of ST1's task reported, as the planner writes it; answers the offer. */
    private static String start(final Planned p) {
        final String offer =
                Objects.requireNonNull(p.run.work("ST1"), "run").offers().getFirst().id();
        p.run.report(
                "build-1",
                new org.fuin.porelo.planner.core.work.Report(
                        offer,
                        org.fuin.porelo.planner.core.work.Event.STARTED,
                        "box",
                        "workstation",
                        null));
        return offer;
    }

    private static Instant end(final Planned p) {
        return Objects.requireNonNull(p.plans().plan(), "plan").bounds().end();
    }

    @Test
    void noWriteTakesAPlanWhoseEndTimePassedAsRunning() {
        // Harm: the person sets a later end on a plan whose keys and marks are gone already, and
        // the plan runs again without them.
        final Planned p = new Planned();
        p.order();
        final long seen = Objects.requireNonNull(p.plans().plan(), "plan").revision();
        final Instant end = end(p);
        p.clock.now = end.plusSeconds(60);

        final org.fuin.porelo.planner.core.plan.InputsChange later =
                new org.fuin.porelo.planner.core.plan.InputsChange(
                        null, null, null, end.plusSeconds(3_600), null, null, null);
        for (final org.assertj.core.api.ThrowableAssert.ThrowingCallable write :
                List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        () -> p.plans().setInputs(seen, later, "project"),
                        () -> p.plans().end(seen, "project"),
                        () -> p.plans().rename(seen, "Night", "project"))) {
            final WorkRefusal refused = catchThrowableOfType(WorkRefusal.class, write);
            assertThat(refused).as("the write is refused").isNotNull();
            assertThat(refused.name()).isEqualTo("NoPlan");
        }

        assertThat(runs(p)).as("the plan stays ended").isFalse();
    }

    @Test
    void aPlanSeenPastItsEndNeverRunsAgainWhenTheClockStepsBack() {
        // Harm: a corrected clock starts a plan again whose keys and marks are gone already.
        final Planned p = new Planned();
        p.order();
        final Instant end = end(p);
        p.clock.now = end.plusSeconds(60);
        assertThat(runs(p)).as("ended by its time").isFalse();

        p.clock.now = end.minusSeconds(600);

        assertThat(runs(p)).as("still ended").isFalse();
        start(p);
        assertThat(ends(p))
                .as("the next write ends it in its log")
                .singleElement()
                .satisfies(event -> assertThat(event.reason().code()).isEqualTo("ENDED_TIME"));
    }

    @Test
    void aClockEarlierThanThePlansLastEventIsNotTakenAsNowAfterARestartToo() {
        // Harm: a plan whose log already passed its end runs on, as the clock was set back.
        final Planned p = new Planned();
        p.order();
        final Instant end = end(p);
        p.record.commitPlan(
                "plan-1",
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        end.plusSeconds(5),
                                        EventKind.ISSUE_MOVED,
                                        Maker.PERSON,
                                        PlanReasons.MOVED,
                                        null,
                                        "AA1",
                                        Map.of())));
        p.clock.now = end.minusSeconds(600);

        assertThat(Objects.requireNonNull(p.restarted().plans().plan(), "plan").running())
                .as("its end passed by its own log")
                .isFalse();
    }

    private static List<PlanEvent> of(final Plans plans, final EventKind kind) {
        return plans.kept().stream().filter(event -> event.kind() == kind).toList();
    }

    private static Plans.Report unread(final Plans plans) {
        return plans.report(null, true, Integer.MAX_VALUE, entry -> 1, "project");
    }

    @Test
    void eachPlansReportHoldsItsOwnEventsAndReadingOneLeavesTheOtherUnread() {
        // Harm: one plan's night is told under another, or marking one plan as read hides what
        // happened under the other.
        final Planned p = new Planned();
        p.order("ST1", "plan-1");
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2", "plan-2");
        final Plans first = p.recording.plans("plan-1");
        final Plans second = p.recording.plans("plan-2");
        first.orderRefused("only-first", "NoRule");
        second.orderRefused("only-second", "NoRule");

        final PlanReport one = unread(first).page();
        final PlanReport two = unread(second).page();
        assertThat(one.entries().stream().map(entry -> entry.event().subject()).toList())
                .as("the first plan's")
                .contains("only-first")
                .doesNotContain("only-second");
        assertThat(two.entries().stream().map(entry -> entry.event().subject()).toList())
                .as("the second plan's")
                .contains("only-second")
                .doesNotContain("only-first");

        final long revision = Objects.requireNonNull(first.plan(), "plan").revision();
        assertThat(first.markRead(one.revision(), "project")).as("the mark").isEqualTo(revision);
        assertThat(unread(first).page().entries()).as("nothing new").isEmpty();
        assertThat(unread(second))
                .as("the other is as it was")
                .isEqualTo(new Plans.Report(two, null));
        assertThat(Objects.requireNonNull(first.plan(), "plan").revision())
                .as("the mark is no event")
                .isEqualTo(revision);
        assertThat(
                        first.report(null, false, Integer.MAX_VALUE, entry -> 1, "project")
                                .page()
                                .entries())
                .as("a task's report starts at the plan's start all the same")
                .isEqualTo(one.entries());
    }

    @Test
    void aReadMarkMovesOnlyForwardAndNeverPastThePlanAlsoOnceItEnded() {
        // Harm: a window with an older page makes read events unread again, or a mark ahead of
        // the plan hides events that are still to come.
        final Planned p = new Planned();
        p.order();
        final long last = p.record.plan("plan-1").last();
        p.plans().markRead(last, "project");

        assertThat(p.plans().markRead(1, "project")).as("an older page's mark").isEqualTo(last);
        for (final long wrong : List.of(last + 1, 0L)) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class, () -> p.plans().markRead(wrong, "project"));
            assertThat(refused).as("the mark %s is refused", wrong).isNotNull();
            assertThat(refused.name()).isEqualTo("InvalidInput");
        }

        p.plans().end(Objects.requireNonNull(p.plans().plan(), "plan").revision(), "project");
        final Plans.Report ended = unread(p.restarted().plans());
        assertThat(ended.readTo()).as("the mark after the end and a restart").isEqualTo(last);
        assertThat(ended.page().entries().stream().map(entry -> entry.event().kind()).toList())
                .as("the end is new")
                .containsExactly(EventKind.PLAN_ENDED);
        assertThat(p.plans().markRead(last + 1, "project")).as("marked").isEqualTo(last + 1);
    }

    @Test
    void anIssueASaveMadeInAStoryOfThePlanIsToldOnceWithItsMaker() {
        // Harm: a task's new issue is missing from the report, stands there twice after a
        // restart, or one of another story is told as the plan's.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.saves.end(OFFERED, Map.of(), Map.of(), Map.of("AA9", "ST1", "AA8", "ST2"));

        p.plans().saved();
        p.plans().saved();
        p.restarted().recording().opened();

        assertThat(of(p.plans(), EventKind.ISSUE_CREATED))
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.subject()).as("the issue").isEqualTo("AA9");
                            assertThat(event.maker())
                                    .as("who made it")
                                    .isEqualTo(Maker.task("author", "offer-1"));
                            assertThat(event.change())
                                    .as("its story and save")
                                    .containsEntry("story", "ST1")
                                    .containsEntry("save", "save-1");
                        });
        assertThat(p.told).as("nothing failed").isEmpty();
    }

    @Test
    void aMoveOfAWorkRuleIsThePlannersInWhoseverCallItWasMadeAndIsToldOnce() {
        // Harm: a task's own call ends its stage, and the report tells the planner's move as the
        // task's, without the rule, or a second time after a restart.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.move("AA1", "Reading");
        p.saves.ruled(
                OFFERED,
                Map.of("AA1", "Building", "ST1", "Building"),
                Map.of("AA1", "Reading", "ST1", "Reading"),
                Map.of("AA1", "Building"));

        p.plans().saved();
        p.restarted().recording().opened();

        assertThat(p.moves())
                .as("the issue's move alone, the story's own left out")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("who").isEqualTo(Maker.PLANNER);
                            assertThat(event.rule()).as("by which rule").isEqualTo("Building");
                            assertThat(event.subject()).isEqualTo("AA1");
                            assertThat(event.change())
                                    .as("from and to")
                                    .containsEntry("from", "Building")
                                    .containsEntry("to", "Reading");
                        });
    }

    @Test
    void afterAPlansEndOnlyWhatItsOwnTaskLeftIsTakenIntoItsLog() {
        // Harm: a task that runs on past its plan's end moves its issue and no log says so, or the
        // ended plan's log tells what a person or another rule moved long after.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final org.fuin.porelo.planner.core.work.Run run =
                Objects.requireNonNull(p.run.work("ST1"), "run");
        p.run.report(
                "author",
                new org.fuin.porelo.planner.core.work.Report(
                        run.offers().getFirst().id(),
                        org.fuin.porelo.planner.core.work.Event.STARTED,
                        "box",
                        "workstation",
                        null));
        final Plans plans = p.plans();
        plans.end(Objects.requireNonNull(plans.plan(), "plan").revision(), "project");
        final int before = named(p).size();
        final Map<String, String> from = Map.of("AA1", "Building");
        final Map<String, String> to = Map.of("AA1", "Reading");

        p.saves.end("", from, to);
        p.saves.ruled("", from, to, Map.of("AA1", "Elsewhere"));
        plans.saved();
        assertThat(named(p)).as("what was not its task's").hasSize(before);
        p.saves.ruled("", from, to, Map.of("AA1", "Building"));
        plans.saved();
        p.restarted().recording().opened();

        assertThat(named(p)).as("its task's move, once").hasSize(before + 1);
        assertThat(named(p).getLast().rule()).isEqualTo("Building");
        assertThat(Objects.requireNonNull(plans.plan(), "plan").running())
                .as("the plan stays ended")
                .isFalse();
    }

    /** The moves the plan's log tells by the save that made them. */
    private static List<PlanEvent> named(final Planned p) {
        return p.moves().stream().filter(event -> event.change().containsKey("save")).toList();
    }

    @Test
    void anIssueMadeBesideAMoveOfTheSameSaveIsWrittenOnceAfterAStopBetweenTheTwo() {
        // Harm: a stop between the events of one save loses the new issue, or tells it twice.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        final String was = p.f.store.current.issue("AA1").orElseThrow().state();
        p.save("AA1", "Reading", "");
        p.plans().saved();
        // The log as a stop after the first of the save's two events leaves it.
        p.saves.kept.set(
                0,
                new EndedSave(
                        1,
                        "save-1",
                        "",
                        T0.plusSeconds(60),
                        Map.of("AA1", was),
                        Map.of("AA1", "Reading"),
                        Map.of("AA9", "ST1")));

        p.restarted().recording().opened();
        p.restarted().recording().opened();

        assertThat(p.moves()).as("the move").hasSize(1);
        assertThat(of(p.plans(), EventKind.ISSUE_CREATED)).as("the new issue").hasSize(1);
    }

    @Test
    void theTimeThePlannerWasAwayIsToldOnceToEachPlanThatRanThen() {
        // Harm: the person never learns why nothing went on at night, or reads it twice, or under
        // a plan that did not run then.
        final Planned p = new Planned();
        p.order();
        final Instant from = T0.plusSeconds(60);
        final Instant to = T0.plusSeconds(3_600);
        p.clock.now = to.plusSeconds(5);
        final PlannerAbsence absence = new PlannerAbsence(from, to);

        p.restarted().recording().away(absence);
        p.restarted().recording().away(absence);
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        p.order("ST2", "plan-2");
        p.restarted().recording().away(absence);

        assertThat(of(p.plans(), EventKind.PLANNER_AWAY))
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.change())
                                    .as("the time")
                                    .isEqualTo(
                                            Map.of("from", from.toString(), "to", to.toString()));
                            assertThat(event.at()).as("when told").isEqualTo(p.clock.now);
                        });
        assertThat(of(p.recording.plans("plan-2"), EventKind.PLANNER_AWAY))
                .as("a plan that started after it")
                .isEmpty();
    }

    @Test
    void aPlanWhoseEndPassedWhileThePlannerWasAwayIsToldBeforeItsEndAndAnEndedOneIsNot() {
        // Harm: the plan that lost its last hours to the absence does not say so, or one that
        // was over long before does.
        final Planned p = new Planned();
        p.order();
        final Instant end = end(p);
        p.clock.now = end.plusSeconds(60);

        p.restarted()
                .recording()
                .away(new PlannerAbsence(end.plusSeconds(10), end.plusSeconds(50)));
        assertThat(of(p.plans(), EventKind.PLANNER_AWAY)).as("over before it").isEmpty();
        p.restarted()
                .recording()
                .away(new PlannerAbsence(end.minusSeconds(600), end.plusSeconds(50)));
        start(p);

        assertThat(
                        p.plans().kept().stream()
                                .map(PlanEvent::kind)
                                .filter(
                                        kind ->
                                                kind == EventKind.PLANNER_AWAY
                                                        || kind == EventKind.PLAN_ENDED)
                                .toList())
                .as("the absence, then the end")
                .containsExactly(EventKind.PLANNER_AWAY, EventKind.PLAN_ENDED);
        p.restarted()
                .recording()
                .away(new PlannerAbsence(end.minusSeconds(600), end.plusSeconds(55)));
        assertThat(of(p.plans(), EventKind.PLANNER_AWAY)).as("not after its end").hasSize(1);
    }

    @Test
    void anAbsenceToldAfterAClockWasSetBackStandsNoEarlierThanTheLastEvent() {
        // Harm: a corrected clock puts the absence before what the plan already told.
        final Planned p = new Planned();
        p.order();
        p.commit(1);
        p.clock.now = T0.minusSeconds(600);

        p.restarted().recording().away(new PlannerAbsence(T0.minusSeconds(60), T0.plusSeconds(60)));

        assertThat(of(p.plans(), EventKind.PLANNER_AWAY))
                .singleElement()
                .satisfies(event -> assertThat(event.at()).isEqualTo(T0));
    }

    @Test
    void theStartedOffersAreNotKnownOnceTheLogDroppedThePlansBeginning() {
        // Harm: the tasks of a run ordered anew are no longer summed after a restart, and the plan
        // spends its bound a second time.
        final Planned p =
                new Planned(new PlanStore.Retention(Duration.ofDays(7), 10, 16L * 1024 * 1024));
        p.order();
        final String offer = start(p);
        assertThat(p.plans().startedOffers()).containsExactly(offer);
        for (int at = 0; at < 6; at++) {
            p.commit(5);
            assertThat(p.plans().startedOffers())
                    .as("read before the log dropped them")
                    .containsExactly(offer);
        }

        assertThat(p.restarted().plans().startedOffers()).as("not known, never fewer").isNull();
    }

    @Test
    void aPlanWhoseLogDroppedOnlyItsTimeAsADraftKnowsItsStartedOffers() {
        // Harm: a draft kept for long is released and then starts nothing, as the log dropped
        // changes of the draft that hold no start.
        final Planned p =
                new Planned(new PlanStore.Retention(Duration.ofDays(7), 10, 16L * 1024 * 1024));
        final org.fuin.porelo.planner.core.plan.Scope scope =
                new org.fuin.porelo.planner.core.plan.Scope(
                        List.of(new org.fuin.porelo.planner.core.plan.Scope.Entry("AA1", "ST1")));
        org.fuin.porelo.planner.core.plan.Plan draft = p.plans().setDraft(null, scope, "project");
        for (int at = 0; at < 20; at++) {
            draft = p.plans().setDraft(draft.revision(), scope, "project");
        }
        final org.fuin.porelo.planner.core.plan.Plan drafted = draft;
        p.record.commitPlan(
                "plan-1",
                revision ->
                        p.codec.line(
                                org.fuin.porelo.planner.core.plan.PlanDrafts.start(
                                                drafted,
                                                PlanRules.DEFAULT,
                                                org.fuin.porelo.planner.core.plan.PlanDrafts.Given
                                                        .of(PlanRules.DEFAULT, T0),
                                                Maker.PERSON,
                                                null,
                                                T0)
                                        .withRevision(revision)));

        assertThat(p.restarted().plans().startedOffers()).as("known, and none").isEmpty();
    }

    @Test
    void aStartStillWaitingToBeWrittenIntoTheLogCounts() {
        // Harm: a task whose start the log has not taken yet is missing from the plan's sum once
        // its run is replaced.
        final Planned p = new Planned();
        p.order();
        p.record.logsFail = true;

        final String offer = start(p);

        assertThat(p.plans().startedOffers()).as("carried by the work record").contains(offer);
    }

    /** The record with the offers of ST1's run at work in the task given. */
    private static Snapshot inTask(final Snapshot snapshot, final String task) {
        final org.fuin.porelo.planner.core.work.Run run =
                Objects.requireNonNull(
                        org.fuin.porelo.planner.core.work.RunKeys.ofStory(snapshot, "ST1").stream()
                                .findFirst()
                                .orElse(null),
                        "run");
        final Draft draft = new Draft(run);
        draft.offers.replaceAll(
                offer ->
                        new org.fuin.porelo.planner.core.work.Offer(
                                offer.id(),
                                offer.arguments(),
                                offer.binding(),
                                "STARTED",
                                task,
                                "box",
                                "workstation",
                                T0.toString(),
                                null,
                                offer.fingerprint(),
                                offer.following(),
                                offer.deferred(),
                                offer.refusal()));
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs =
                new java.util.LinkedHashMap<>(snapshot.runs());
        {
            final var frozen = draft.freeze();
            runs.put(org.fuin.porelo.planner.core.work.RunKeys.of(frozen), frozen);
        }
        return snapshot.withRuns(snapshot.generation() + 1, runs);
    }

    private static void writes(
            final Planned p, final java.util.function.UnaryOperator<Snapshot> change) {
        p.recording.locked(
                session -> {
                    session.write(change.apply(session.read()));
                    return true;
                });
    }

    /** The record with a run of another story, of no plan, whose ended offer made build-0. */
    private static Snapshot withARunInBuild0(final Snapshot snapshot) {
        final org.fuin.porelo.planner.core.work.Run run =
                Objects.requireNonNull(
                        org.fuin.porelo.planner.core.work.RunKeys.ofStory(snapshot, "ST1").stream()
                                .findFirst()
                                .orElse(null),
                        "run");
        final org.fuin.porelo.planner.core.work.Offer like = run.offers().getFirst();
        final Draft draft = new Draft(WorkRunSupport.otherStory(run, "ST2", null));
        draft.offers.add(
                new org.fuin.porelo.planner.core.work.Offer(
                        "11111111-2222-4333-8444-555555555555",
                        like.arguments(),
                        like.binding(),
                        "ENDED",
                        "build-0",
                        "box",
                        "workstation",
                        T0.toString(),
                        WorkRunSupport.ended("Built"),
                        "",
                        List.of(),
                        List.of(),
                        null));
        final Map<String, org.fuin.porelo.planner.core.work.Run> runs =
                new java.util.LinkedHashMap<>(snapshot.runs());
        runs.put("ST2", draft.freeze());
        return snapshot.withRuns(snapshot.generation() + 1, runs);
    }

    /** The last build of AA1, made in the task given by an offer no run holds any more. */
    private static Snapshot builtIn(final Snapshot snapshot, final String task) {
        return snapshot.withBuilds(
                Map.of(
                        "AA1",
                        new org.fuin.porelo.planner.core.work.IssueBuild(
                                "11111111-2222-4333-8444-555555555555",
                                task,
                                "alpha",
                                List.of(),
                                null,
                                false)));
    }

    @Test
    void aStartInTheTaskOfAnEarlierRunIsNamedByThatTaskThatHoldsItsRecord() {
        // Harm: the plan starts nothing more once its run is replaced, as Porelo keeps no record
        // by the key of a start that went on in a task an earlier plan made.
        final Planned kept = new Planned();
        kept.order();
        writes(kept, snapshot -> builtIn(snapshot, "build-0"));
        writes(kept, snapshot -> inTask(snapshot, "build-0"));

        assertThat(kept.plans().startedOffers())
                .as("the earlier run is gone, its build kept")
                .containsExactly("build-0");

        final Planned beside = new Planned();
        beside.order();
        writes(beside, PlanEventsTest::withARunInBuild0);
        writes(beside, snapshot -> inTask(snapshot, "build-0"));

        assertThat(beside.plans().startedOffers())
                .as("the task's first offer stands in another run")
                .containsExactly("build-0");
    }

    @Test
    void aStartThatMadeANewTaskCountsByItsOwnRecordThoughItsIssueWasBuiltBefore() {
        // Harm: the tokens of the new task are left out of the plan's sum once its run is replaced.
        final Planned p = new Planned();
        p.order();
        final String offer =
                Objects.requireNonNull(p.run.work("ST1"), "run").offers().getFirst().id();
        writes(p, snapshot -> builtIn(snapshot, "build-0"));

        writes(p, snapshot -> inTask(snapshot, "build-1"));

        assertThat(p.plans().startedOffers()).containsExactly(offer);
    }

    /** The ends the plan's log keeps. */
    private static List<PlanEvent> ends(final Planned p) {
        return p.plans().kept().stream()
                .filter(event -> event.kind() == EventKind.PLAN_ENDED)
                .toList();
    }

    private static boolean runs(final Planned p) {
        return Objects.requireNonNull(p.plans().plan(), "plan").running();
    }

    /** The record with every offer of ST1's run ended finished, its issues left as they stand. */
    private static Snapshot finished(final Snapshot snapshot) {
        final org.fuin.porelo.planner.core.work.Run run =
                Objects.requireNonNull(
                        org.fuin.porelo.planner.core.work.RunKeys.ofStory(snapshot, "ST1").stream()
                                .findFirst()
                                .orElse(null),
                        "run");
        return WorkRunSupport.withRun(
                snapshot,
                new org.fuin.porelo.planner.core.work.Run(
                        run.id(),
                        run.plan(),
                        run.story(),
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        run.offers().stream()
                                .map(
                                        offer ->
                                                new org.fuin.porelo.planner.core.work.Offer(
                                                        offer.id(),
                                                        offer.arguments(),
                                                        offer.binding(),
                                                        "ENDED",
                                                        "task",
                                                        "box",
                                                        "workstation",
                                                        T0.toString(),
                                                        WorkRunSupport.ended("Built"),
                                                        offer.fingerprint(),
                                                        offer.following(),
                                                        offer.deferred(),
                                                        offer.refusal()))
                                .toList(),
                        run.issues(),
                        run.stopped(),
                        run.halted(),
                        run.pending(),
                        run.places(),
                        run.placeOffers(),
                        run.heldBack()));
    }

    // Harm: a task finishing is counted before review, or rework changes the first reached end.
    @Test
    void theFirstReviewTimeIsKeptOnceAndReadingDoesNotReachIt() {
        final Planned p = new Planned();
        // A second open issue, of no story, keeps the plan running past ST1's first review, so
        // the rework and the second review still reach the plan's own look.
        final Board second = WorkRunSupport.withSecondIssue(p.f.store.current, "Backlog");
        p.f.store.current =
                new Board(
                        second.revision(),
                        second.workflow(),
                        p.f.store.current.stories(),
                        second.issues(),
                        second.repositories());
        final Map<String, String> change = new java.util.HashMap<>();
        change.put("end", T0.plus(Duration.ofHours(12)).toString());
        change.put("tokens", "1000");
        change.put(
                org.fuin.porelo.planner.core.plan.PlanFold.SCOPE,
                org.fuin.porelo.planner.core.plan.PlanFold.scope(
                        new org.fuin.porelo.planner.core.plan.Scope(
                                List.of(
                                        new org.fuin.porelo.planner.core.plan.Scope.Entry(
                                                "AA1", "ST1"),
                                        new org.fuin.porelo.planner.core.plan.Scope.Entry(
                                                "BB1", null)))));
        p.record.commitPlan(
                "plan-1",
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        T0,
                                        EventKind.PLAN_STARTED,
                                        Maker.PERSON,
                                        PlanReasons.RELEASED,
                                        null,
                                        "plan-1",
                                        change)));
        p.plans().started();
        p.clock.now = T0.plusSeconds(300);
        p.plans().polled(p.move("AA1", "Reading"));
        assertThat(Objects.requireNonNull(p.plans().plan()).forecasts().get("ST1").reached())
                .as("reading has not reached review")
                .isNull();
        p.clock.now = T0.plusSeconds(600);
        p.plans().polled(p.move("AA1", "Review"));
        p.clock.now = T0.plusSeconds(900);
        p.plans().polled(p.move("AA1", "Reading"));
        p.plans().polled(p.move("AA1", "Review"));
        assertThat(runs(p)).as("the plan runs on while BB1 is open").isTrue();
        assertThat(Objects.requireNonNull(p.plans().plan()).forecasts().get("ST1").reached())
                .as("the first review time survives rework and a second review")
                .isEqualTo(T0.plusSeconds(600));
        assertThat(
                        p.plans().kept().stream()
                                .filter(event -> event.kind() == EventKind.REVIEW_REACHED)
                                .toList())
                .as("one first review event is committed")
                .hasSize(1);
    }

    // Harm: an issue of no story supplies no reached end to calibration.
    @Test
    void anIssueOfNoStoryKeepsItsOwnFirstReviewTime() {
        final Planned p = new Planned();
        started(p, "AA1", "AA1", true);
        p.clock.now = T0.plusSeconds(600);
        p.plans().polled(p.move("AA1", "Review"));
        assertThat(
                        java.util.Objects.requireNonNull(p.plans().plan())
                                .forecasts()
                                .get("AA1")
                                .reached())
                .as("the issue owns its reached end")
                .isEqualTo(T0.plusSeconds(600));
    }

    @Test
    void aPlanWhoseTasksAllEndedRunsOnUntilItsIssueStandsInReviewAndThenEndsOnce() {
        // Harm: a plan ends under an issue that still waits for its reading or rework, so neither
        // ever starts; or its end is written twice and its keys are ended twice.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.recording.locked(
                session -> {
                    session.write(finished(session.read()));
                    return true;
                });
        p.plans().polled(p.move("AA1", "Reading"));

        assertThat(runs(p)).as("runs while its issue is read").isTrue();

        p.plans().polled(p.move("AA1", "Review"));
        p.plans().polled(p.f.store.current);
        p.plans().saved();

        assertThat(ends(p))
                .as("one end, the planner's")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.ENDED_REVIEWED);
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PLANNER);
                        });
        assertThat(p.moves().getLast().change().get("to"))
                .as("the move that ended it stands in its log")
                .isEqualTo("Review");
    }

    @Test
    void aPlanWhoseLastIssueCameToReviewWhileThePlannerWasOffEndsAtTheFirstRead() {
        // Harm: a move made on the tracker while the planner was off leaves the plan running with
        // its keys until its end time.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.move("AA1", "Review");

        final Planned.Restarted after = p.restarted();
        after.recording().opened();
        after.plans().polled(p.f.store.current);

        assertThat(ends(p).stream().map(PlanEvent::reason).toList())
                .as("its end")
                .containsExactly(PlanReasons.ENDED_REVIEWED);
    }

    @Test
    void anEndedPlanStaysEndedWhenAnIssueLeavesReviewAgain() {
        // Harm: an issue moved back reopens a plan whose keys are gone.
        final Planned p = new Planned();
        p.order();
        p.plans().saved();
        p.plans().polled(p.move("AA1", "Review"));

        p.plans().polled(p.move("AA1", "Reworking"));
        p.plans().polled(p.move("AA1", "Review"));

        assertThat(runs(p)).as("runs again").isFalse();
        assertThat(ends(p)).as("its ends").hasSize(1);
    }

    @Test
    void aRejectedIssueKeepsNoPlanRunningAndAnOpenOneBesideItDoes() {
        // Harm: an issue nobody can bring to review any more keeps the plan and its keys until the
        // end time; or a plan ends over the open issue beside it.
        final Planned p = new Planned();
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        final Board before = p.f.store.current;
        final org.fuin.porelo.planner.store.Workflow flow = before.workflow();
        final List<String> states = new java.util.ArrayList<>(flow.states());
        states.add("Dropped");
        p.f.store.current =
                new Board(
                        before.revision(),
                        new org.fuin.porelo.planner.store.Workflow(
                                        states,
                                        flow.phases(),
                                        List.of("Finished", "Dropped"),
                                        List.of("Building", "Reading", "Review"))
                                .marked(flow.working(), flow.review()),
                        before.stories(),
                        before.issues(),
                        before.repositories());
        started(p, "ST1", "AA1,AA2", false);

        p.plans().polled(p.move("AA1", "Dropped"));
        assertThat(runs(p)).as("runs while AA2 is open").isTrue();
        p.plans().polled(p.move("AA2", "Finished"));

        assertThat(ends(p).stream().map(PlanEvent::reason).toList())
                .as("its end")
                .containsExactly(PlanReasons.ENDED_REVIEWED);
    }

    @Test
    void aPlanOfAnIssueOfNoStoryEndsByItsReviewAndNotWhileTheBoardLacksIt() {
        // Harm: an issue of no story never ends its plan; or a board read that lacks an issue ends
        // a plan for good whose work is not done.
        final Planned p = new Planned();
        final Board whole = p.f.store.current;
        started(p, "AA1", "AA1", true);
        p.f.store.current =
                new Board(
                        new Revision("lacking"),
                        whole.workflow(),
                        whole.stories(),
                        List.of(),
                        whole.repositories());
        p.plans().polled(p.f.store.current);
        assertThat(runs(p)).as("runs while the board lacks its issue").isTrue();

        p.f.store.current = whole;
        p.plans().polled(p.move("AA1", "Review"));

        assertThat(ends(p).stream().map(PlanEvent::reason).toList())
                .as("its end")
                .containsExactly(PlanReasons.ENDED_REVIEWED);
    }

    /** Writes the start of plan-1 with the issues given, as a release does before its orders. */
    private static void started(
            final Planned p, final String story, final String issues, final boolean alone) {
        final Map<String, String> change = new java.util.HashMap<>();
        change.put("end", T0.plus(Duration.ofHours(12)).toString());
        change.put("tokens", "1000");
        change.put("story", story);
        change.put("issues", issues);
        change.put("run", "run-1");
        if (alone) {
            change.put(org.fuin.porelo.planner.core.plan.PlanFold.ALONE, "true");
        }
        p.record.commitPlan(
                "plan-1",
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        T0,
                                        EventKind.PLAN_STARTED,
                                        Maker.PERSON,
                                        PlanReasons.STARTED_WORK,
                                        null,
                                        "plan-1",
                                        change)));
        p.plans().started();
    }
}
