package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.contracts.planner.HeldCommand;
import org.fuin.porelo.contracts.planner.HeldSave;
import org.fuin.porelo.contracts.planner.HeldStanding;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.GroupWritten;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Judgment;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A held window save whose write the tracker did not tell is judged on a board read after its try
 * and the tracker's lag: settled when written, sent again once when not, and left to the person
 * with words when the board cannot tell.
 */
class UnknownOutcomesTest {

    private static final String SAVE = "11111111-1111-4111-8111-111111111111";

    private static final String REPOSITORY = "porelo-store";

    private static final CommandOutbox.Source OWN = new CommandOutbox.Source(REPOSITORY, "");

    private static final Instant TRIED = Instant.parse("2026-05-06T07:00:00Z");

    private static final Workflow FLOW =
            new Workflow(
                            List.of("Ready", "Implementing", "Review", "Done"),
                            List.of(),
                            List.of("Done"))
                    .marked(List.of("Implementing"), "Review");

    private static final String TITLE = "A new thing";

    /** The reason the outbox keeps for a write the tracker left untold, or told in part. */
    private static final String PARTLY = "PartlySaved";

    /** The words of a create of the title found more than once since its try began. */
    private static final String TWICE =
            "The save may have been written twice to porelo-store; check it there before you"
                    + " resend or drop it.";

    @TempDir Path directory;

    /** A clock a test moves. */
    private static final class Moved extends Clock {

        private Instant now;

        Moved(final Instant now) {
            this.now = now;
        }

        void set(final Instant at) {
            now = at;
        }

        @Override
        public ZoneOffset getZone() {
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
    }

    /** Held saves over a list, recording every resend and every group kept written. */
    private static class Kept implements HeldSaves {

        final List<CommandOutbox.Group> groups = new ArrayList<>();

        final List<String> resent = new ArrayList<>();

        /** The commands the judgment named as standing. */
        final List<String> found = new ArrayList<>();

        final List<String> landed = new ArrayList<>();

        @Override
        public List<CommandOutbox.Group> groups() {
            return List.copyOf(groups);
        }

        @Override
        public CommandOutcome resend(final String group) {
            throw new AssertionError("a person's resend is no part of this");
        }

        @Override
        public CommandOutcome resendUntold(
                final String group, final Instant tried, final UnknownOutcomes.Judgment judged) {
            resent.add(group);
            found.addAll(judged.found());
            // Written whole: the group leaves the outbox.
            groups.removeIf(each -> each.id().equals(group));
            return new CommandOutcome.Done(null, Map.of());
        }

        @Override
        public void landed(
                final String group,
                final String revision,
                final List<String> items,
                final List<CommandOutbox.Try> tries) {
            landed.add(group + " " + String.join(",", items));
            groups.removeIf(each -> each.id().equals(group));
        }

        @Override
        public void drop(final String group) {
            throw new AssertionError("nothing is dropped unseen here");
        }
    }

    private static Issue issue(final String id, final String state) {
        return new Issue(
                id,
                REPOSITORY,
                "Title of " + id,
                state,
                "M",
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                30.0,
                null,
                "High",
                List.of(),
                List.of());
    }

    private static Issue titled(final String id, final String title, final Instant created) {
        return new Issue(
                        id,
                        REPOSITORY,
                        title,
                        "Ready",
                        "M",
                        List.of(),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        30.0,
                        null,
                        "High",
                        List.of(),
                        List.of())
                .withCreated(created);
    }

    private static Board board(final List<Issue> issues, final List<UnlistedIssue> unlisted) {
        return new Board(
                new Revision("r2"),
                FLOW,
                List.of(),
                issues.stream()
                        .map(
                                i ->
                                        i.withNames(
                                                new org.fuin.porelo.planner.store.ItemNames(
                                                        i.id(), i.id(), "porelo-ai/" + i.id())))
                        .toList(),
                List.of(new ProjectRepository(REPOSITORY, "project.name")),
                List.of(),
                true,
                unlisted);
    }

    private static Board board(final Issue... issues) {
        return board(List.of(issues), List.of());
    }

    /** A try the tracker left untold, its write begun ten seconds before it ended. */
    private static CommandOutbox.Try untold(final Instant at) {
        return untold(at, at.minusSeconds(10));
    }

    private static CommandOutbox.Try untold(final Instant at, final Instant begun) {
        return new CommandOutbox.Try(
                at,
                CommandOutbox.State.HELD,
                new CommandOutbox.Why(PARTLY, REPOSITORY, ""),
                CommandOutbox.Answer.NONE,
                begun,
                true);
    }

    private static CommandOutbox.Changes changes(
            final Map<String, String> states, final List<CommandOutbox.IssueData> issues) {
        return new CommandOutbox.Changes(
                states, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                List.of(), List.of(), false, List.of(), List.of(), "", issues);
    }

    private static CommandOutbox.Group held(
            final String kind,
            final String target,
            final CommandOutbox.Changes changes,
            final List<CommandOutbox.Try> tries) {
        return new CommandOutbox.Group(
                OWN,
                SAVE,
                List.of(
                        new CommandOutbox.Told(
                                SAVE + "/0",
                                kind,
                                target,
                                CommandOutbox.State.HELD,
                                new SaveFailure(PARTLY, REPOSITORY, List.of()),
                                List.of(),
                                changes)),
                false,
                false,
                tries);
    }

    private static CommandOutbox.Group move(final List<CommandOutbox.Try> tries) {
        return held(
                "write",
                "porelo-store#1",
                changes(Map.of("porelo-store#1", "Implementing"), List.of()),
                tries);
    }

    private static CommandOutbox.Group create(final List<CommandOutbox.Try> tries) {
        return create(tries, TITLE);
    }

    private static CommandOutbox.Group create(
            final List<CommandOutbox.Try> tries, final String title) {
        return held(
                "createIssue",
                REPOSITORY,
                changes(
                        Map.of(),
                        List.of(
                                new CommandOutbox.IssueData(
                                        REPOSITORY, title, "", "AGENT", List.of(), Map.of()))),
                tries);
    }

    /** One judgment of a board read at the time given, as a read's settling makes it. */
    private static void judged(
            final Kept saves, final Board board, final Instant readAt, final Clock clock) {
        HeldSettling.settle("alpha", saves, board, Optional.of(readAt), clock);
        HeldSettling.resend(
                "alpha",
                saves,
                board,
                Optional.of(readAt),
                clock,
                (group, tried, judged) -> saves.resendUntold(group.id(), tried, judged));
    }

    private static List<HeldSave> told(final Kept saves, final Board board, final Instant readAt) {
        return HeldSaveLines.answers("alpha", saves, board, Optional.of(readAt));
    }

    @Test
    void aMoveTheTrackerDidNotTellIsSentAgainOnceOnABoardReadPastTheLag() {
        // Harm: a move whose write GitHub never confirmed stays under Needs you for good, and the
        // person has to find it and resend it by hand.
        final Kept saves = new Kept();
        saves.groups.add(move(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        final Board ready = board(issue("porelo-store#1", "Ready"));

        judged(saves, ready, read, new Moved(read));
        judged(saves, ready, read.plusSeconds(60), new Moved(read.plusSeconds(60)));

        assertThat(saves.resent).as("sent again once, then written").containsExactly(SAVE);
        assertThat(saves.groups).as("written whole, it left").isEmpty();
    }

    @Test
    void aBoardReadBeforeTheLagPassedChangesNothing() {
        // Harm: a write GitHub made but does not show yet is sent a second time, or one read too
        // early is taken as never written.
        final Kept saves = new Kept();
        saves.groups.add(move(List.of(untold(TRIED))));
        final Board ready = board(issue("porelo-store#1", "Ready"));
        final Instant early = TRIED.plus(UnknownOutcomes.WAIT).minusSeconds(1);

        judged(saves, ready, early, new Moved(early));
        // A board stamped late, judged while the clock has not passed the lag yet.
        final Instant late = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        judged(saves, ready, late, new Moved(early));

        assertThat(saves.resent).as("nothing sent").isEmpty();
        assertThat(saves.landed).as("nothing settled").isEmpty();
        assertThat(saves.groups).hasSize(1);
    }

    @Test
    void aCreateFoundOnceIsKeptWrittenWithWhatItMade() {
        // Harm: a new issue GitHub made stays held; a resend of it makes the issue twice.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board = board(titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).as("no second create").isEmpty();
        assertThat(saves.landed).containsExactly(SAVE + " porelo-store#7");
    }

    @Test
    void aCreateFoundNowhereIsSentAgainOnce() {
        // Harm: a new issue GitHub never made stays held for good.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        // An issue of another title made since is no part of it.
        final Board board = board(titled("porelo-store#3", "Another thing", TRIED.plusSeconds(5)));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).containsExactly(SAVE);
        assertThat(saves.landed).isEmpty();
    }

    @Test
    void aCreateWhoseTitleTheTrackerDatesBeforeTheTryStaysHeld() {
        // Harm: the tracker's clock lies behind the planner's, the issue the try made is dated
        // before it and taken for an older one, and a resend makes it a second time.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board = board(titled("porelo-store#3", TITLE, TRIED.minus(Duration.ofDays(2))));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).as("no create sent again").isEmpty();
        assertThat(saves.landed).as("none taken as made").isEmpty();
        assertThat(saves.groups).hasSize(1);
        assertThat(told(saves, board, read))
                .extracting(HeldSave::reason)
                .as("the person is told why it waits")
                .containsExactly(
                        "An item of the save's title in porelo-store was made before the save was"
                                + " sent, and none since; check there whether the save made it"
                                + " before you resend or drop it.");
    }

    @Test
    void aCreateFoundTwiceStaysHeldWithWordsForThePerson() {
        // Harm: one of two issues of the save settled unseen, or a third made, while the person is
        // never told that the tracker may hold the save twice.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board =
                board(
                        titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)),
                        titled("porelo-store#8", TITLE, TRIED.plusSeconds(30)));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).isEmpty();
        assertThat(saves.landed).isEmpty();
        assertThat(told(saves, board, read)).extracting(HeldSave::reason).containsExactly(TWICE);
        assertThat(told(saves, board, read).getFirst().matches())
                .as("both named, so the person need not search")
                .containsExactly("porelo-store#7", "porelo-store#8");
    }

    @Test
    void aCreateWhoseFindsTellNoTimeStaysHeld() {
        // Harm: an issue of the same title whose making the tracker did not date is taken as the
        // save's, or a resend makes it a second time.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board titledUndated =
                board(
                        List.of(
                                new Issue(
                                        "porelo-store#7",
                                        REPOSITORY,
                                        TITLE,
                                        "Ready",
                                        "M",
                                        List.of(),
                                        null,
                                        null,
                                        "",
                                        Worker.AGENT,
                                        Risk.ORDINARY,
                                        30.0,
                                        null,
                                        "High",
                                        List.of(),
                                        List.of())),
                        List.of());

        judged(saves, titledUndated, read, new Moved(read));

        assertThat(saves.resent).as("no create sent again").isEmpty();
        assertThat(saves.landed).as("none taken as made").isEmpty();
        assertThat(saves.groups).hasSize(1);
        assertThat(told(saves, titledUndated, read))
                .extracting(HeldSave::reason)
                .as("the person is told why it waits")
                .containsExactly(
                        "The tracker did not say when the items of the save's title in"
                                + " porelo-store were made, so the planner cannot tell whether the"
                                + " save made them; check it there.");
    }

    @Test
    void aCreateFoundOnlyAmongTheIssuesOutsideTheProjectCountsAsFound() {
        // Harm: an issue GitHub made but did not add to the project goes unseen, and a resend
        // makes it a second time.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board =
                board(
                        List.of(),
                        List.of(
                                new UnlistedIssue(
                                                "porelo-store#9",
                                                REPOSITORY,
                                                TITLE,
                                                UnlistedIssue.Kind.ISSUE,
                                                URI.create(
                                                        "https://github.com/porelo-ai/porelo-store/issues/9")) // not-a-citation
                                        .withCreated(TRIED.minusSeconds(1))));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).isEmpty();
        assertThat(saves.landed).containsExactly(SAVE + " porelo-store#9");
    }

    @Test
    void aSecondUntoldOutcomeStaysHeldAndIsNeverSentAThirdTime() {
        // Harm: a save GitHub twice leaves untold is sent again and again, each perhaps written.
        final Kept saves = new Kept();
        saves.groups.add(move(List.of(untold(TRIED), untold(TRIED.plusSeconds(400)))));
        final Instant read = TRIED.plus(Duration.ofHours(1));
        final Board ready = board(issue("porelo-store#1", "Ready"));

        judged(saves, ready, read, new Moved(read));

        assertThat(saves.resent).as("no third send").isEmpty();
        assertThat(told(saves, ready, read))
                .extracting(HeldSave::reason)
                .containsExactly(
                        "The tracker did not say twice whether the save to porelo-store#1 was"
                                + " written; check it there.");
    }

    /** A store that judges each command by the versions it carries against the board it holds. */
    private static final class Judging implements PlanningStore {

        volatile Board board;

        final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        /** Whether a write stands, told so; untold otherwise. */
        volatile boolean writes;

        Judging(final Board board) {
            this.board = board;
        }

        @Override
        public Board board() {
            return board;
        }

        @Override
        public Board refresh() {
            return board;
        }

        @Override
        public void judge(final CommandGroup group) {
            for (final Command command : group.commands()) {
                final String target = ((Command.Write) command).target();
                final Version carried = command.basis().of(target);
                calls.add("judge " + target + " " + (carried == null ? "none" : "carried"));
                if (carried == null || !carried.equals(Basis.of(board).of(target))) {
                    throw new StoreException.Changed(List.of(target));
                }
            }
        }

        @Override
        public GroupWritten write(final Judgment judged, final List<Command> commands) {
            calls.add("write");
            final List<CommandWritten> answers = new ArrayList<>();
            commands.forEach(
                    command ->
                            answers.add(
                                    writes
                                            ? new CommandWritten.Done(command.id(), null)
                                            : new CommandWritten.Unknown(
                                                    command.id(),
                                                    new StoreException.PartlySaved(
                                                            REPOSITORY,
                                                            List.of(),
                                                            "the tracker did not say"))));
            return new GroupWritten(answers, null);
        }
    }

    /** An outbox, its runner and its held saves over the store given, timed by the clock. */
    private record Rig(CommandOutbox outbox, CommandRunner runner, OutboxHeldSaves saves) {}

    private Rig rig(final Judging store, final Board before, final Clock clock) throws Exception {
        final Path own = directory.resolve("outbox");
        Files.createDirectory(own);
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", own.toString()),
                        own,
                        "alpha",
                        REPOSITORY,
                        null,
                        new DurableFile(PrivateFiles.ofSystem()),
                        clock);
        outbox.open(ids -> before);
        final CommandRunner runner = new CommandRunner(outbox, store);
        return new Rig(outbox, runner, new OutboxHeldSaves(outbox, runner));
    }

    /** Submits the move of issue 1 to Implementing judged on the board given; it ends untold. */
    private static void moved(final Rig rig, final Board before) {
        submitted(rig, before);
        assertThat(rig.saves().groups().getFirst().tries())
                .as("held with its outcome untold")
                .extracting(CommandOutbox.Try::untold)
                .containsExactly(true);
    }

    /** Submits the move of issue 1 to Implementing judged on the board given. */
    private static void submitted(final Rig rig, final Board before) {
        rig.runner()
                .submit(
                        new CommandGroup(
                                SAVE,
                                List.of(
                                        new Command.Write(
                                                SAVE + "/0",
                                                "porelo-store#1",
                                                new Writes(
                                                        Map.of("porelo-store#1", "Implementing"),
                                                        Map.of()),
                                                Basis.of(before),
                                                Recheck.none()))));
    }

    @Test
    void aResendAfterAPersonsChangeIsRefusedAsChangedAndStaysHeld() throws Exception {
        // Harm: the planner's own resend writes an old move over the one the person made since.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        final Rig rig = rig(store, before, clock);
        moved(rig, before);

        // The person renames the issue right after the read the judgment uses: the board judged
        // still holds the version the move was judged on, the store no longer does.
        store.board = board(titled("porelo-store#1", "Renamed by the person", TRIED));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        clock.set(read);
        final HeldSettling.Resend resend =
                (group, tried, judged) -> rig.saves().resendUntold(group.id(), tried, judged);
        final int sent =
                HeldSettling.resend("alpha", rig.saves(), before, Optional.of(read), clock, resend);
        clock.set(read.plusSeconds(60));
        HeldSettling.resend(
                "alpha", rig.saves(), before, Optional.of(read.plusSeconds(60)), clock, resend);

        assertThat(sent).as("sent again once").isEqualTo(1);
        assertThat(store.calls)
                .as("the resend carried the version judged, was refused, and wrote nothing")
                .containsExactly(
                        "judge porelo-store#1 carried", "write", "judge porelo-store#1 carried");
        final CommandOutbox.Group group = rig.saves().groups().getFirst();
        assertThat(HeldSaveLines.stopped(group)).as("still held").isTrue();
        assertThat(group.tries().getLast().why().name()).isEqualTo("Changed");
        rig.outbox().close();
    }

    @Test
    void anItemChangedSinceTheSaveWasJudgedIsNeverSentAgain() throws Exception {
        // Harm: part of the untold write, or a person, changed the item at a part the save does not
        // write, such as a new issue's link to its story; the store checks only the parts a write
        // touches, so a resend is written over that change unseen, the story raised or the issue
        // made a second time.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        final Rig rig = rig(store, before, clock);
        moved(rig, before);

        final Board changed = board(titled("porelo-store#1", "Renamed by the person", TRIED));
        store.board = changed;
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        clock.set(read);
        final int sent =
                HeldSettling.resend(
                        "alpha",
                        rig.saves(),
                        changed,
                        Optional.of(read),
                        clock,
                        (group, tried, judged) ->
                                rig.saves().resendUntold(group.id(), tried, judged));

        assertThat(sent).as("not sent again").isZero();
        assertThat(store.calls).as("the store asked nothing more").hasSize(2);
        assertThat(HeldSaveLines.stopped(rig.saves().groups().getFirst()))
                .as("held for the person")
                .isTrue();
        rig.outbox().close();
    }

    @Test
    void theRunnerSendsNothingBeforeTheLagByTheClockItsTriesAreTimedBy() throws Exception {
        // Harm: a caller whose clock or board read lies ahead of the outbox's takes a write the
        // tracker has not shown yet for one never written, and sends it again a second after its
        // try: a second issue, or a move written twice.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        final Rig rig = rig(store, before, clock);
        moved(rig, before);
        clock.set(TRIED.plusSeconds(1));
        final Instant ahead = TRIED.plus(Duration.ofHours(1));

        final int sent =
                HeldSettling.resend(
                        "alpha",
                        rig.saves(),
                        before,
                        Optional.of(ahead),
                        new Moved(ahead),
                        (group, tried, judged) ->
                                rig.saves().resendUntold(group.id(), tried, judged));
        HeldSettling.settle("alpha", rig.saves(), before, Optional.of(ahead));

        assertThat(sent).as("the runner refuses it").isZero();
        assertThat(store.calls).as("one judgment and one write, the try's own").hasSize(2);
        assertThat(rig.saves().groups()).as("still held").hasSize(1);
        rig.outbox().close();
    }

    private static String reason(final Kept saves, final Board board, final Instant readAt) {
        final List<HeldSave> told = told(saves, board, readAt);
        assertThat(told).as("the save is told held").hasSize(1);
        return told.getFirst().reason();
    }

    @Test
    void aPartTheTrackerToldWrittenIsNeverJudgedAsUntold() {
        // Harm: the tracker told that it wrote part of a save, under the same reason a write it
        // did not tell is kept with; the planner takes it for untold and sends it again on its own
        // over the part written.
        final Kept saves = new Kept();
        saves.groups.add(
                move(
                        List.of(
                                new CommandOutbox.Try(
                                        TRIED,
                                        CommandOutbox.State.HELD,
                                        new CommandOutbox.Why(PARTLY, REPOSITORY, ""),
                                        CommandOutbox.Answer.NONE,
                                        TRIED.minusSeconds(10),
                                        false))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        final Board ready = board(issue("porelo-store#1", "Ready"));

        judged(saves, ready, read, new Moved(read));

        assertThat(saves.resent).as("left to the person").isEmpty();
        assertThat(saves.landed).isEmpty();
        assertThat(saves.groups).hasSize(1);
    }

    @Test
    void anIssueOfTheTitleMadeBeforeTheTryBeganIsNotTakenAsItsOwn() {
        // Harm: an earlier save made an issue of the same title a minute before this try began;
        // the look searched from five minutes before the try's end, took that issue for this
        // try's, and settled the save as written though it made nothing.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED, TRIED.minusSeconds(10)))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board = board(titled("porelo-store#5", TITLE, TRIED.minusSeconds(60)));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.landed).as("not taken as made by this try").isEmpty();
        assertThat(saves.resent).as("nor made a second time").isEmpty();
        assertThat(reason(saves, board, read)).startsWith("An item of the save's title");
    }

    @Test
    void aCreateWhoseTryHasNoKnownBeginStaysHeldWithWords() {
        // Harm: a create whose try's begin was lost, as at an open after a stop or in a file kept
        // before begins were kept, is judged from no start: an issue it made is taken for older,
        // or none found sends it again, and the person sees no cause.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED, CommandOutbox.NOW))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board = board();

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).as("never sent again").isEmpty();
        assertThat(saves.landed).isEmpty();
        assertThat(reason(saves, board, read))
                .isEqualTo(
                        "When the save to porelo-store was sent is not known, so the planner"
                                + " cannot tell what it made; check it there before you resend or"
                                + " drop it.");
    }

    @Test
    void aCreateNoLookCoversIsNotToldAsWrittenTwice() {
        // Harm: the issues outside the project were not all read, so nothing says the save was
        // written at all, and yet the person is told it may stand twice and drops a save that was
        // never written.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board cutShort =
                new Board(
                        new Revision("r2"),
                        FLOW,
                        List.of(),
                        List.of(),
                        List.of(new ProjectRepository(REPOSITORY, "project.name")),
                        List.of(Board.UNLISTED_CUT_SHORT),
                        true,
                        List.of());

        judged(saves, cutShort, read, new Moved(read));

        assertThat(saves.resent).isEmpty();
        assertThat(reason(saves, cutShort, read))
                .isEqualTo(
                        "The planner cannot see on its board whether the save to porelo-store was"
                                + " written; check it there before you resend or drop it.");
    }

    private static UnknownOutcomes.Judgment lookedUp(
            final java.util.Set<String> alike, final Instant made) {
        final CommandOutbox.Group save =
                held(
                        "createIssue",
                        REPOSITORY,
                        changes(
                                Map.of(),
                                List.of(
                                        new CommandOutbox.IssueData(
                                                REPOSITORY,
                                                TITLE,
                                                "",
                                                "AGENT",
                                                List.of(),
                                                Map.of()))),
                        List.of(untold(TRIED)));
        return UnknownOutcomes.judge(
                save,
                board(titled("porelo-store#7", TITLE, made)),
                TRIED.plus(UnknownOutcomes.WAIT),
                untold(TRIED),
                Map.of(
                        save.commands().getFirst().id(),
                        new org.fuin.porelo.planner.store.Sought(false, false, List.of(), alike)));
    }

    @Test
    void anItemOfTheTitleWhoseTextAPersonEditedHoldsTheCreate() {
        // Harm: a person edits the new item's text before the look, and the planner makes the item
        // a second time.
        final UnknownOutcomes.Judgment judged = lookedUp(java.util.Set.of(), TRIED.minusSeconds(2));

        assertThat(judged.verdict()).isEqualTo(UnknownOutcomes.Verdict.HELD);
        assertThat(judged.cause()).isEqualTo(UnknownOutcomes.Cause.ALIKE);
        assertThat(judged.matches()).containsExactly("porelo-store#7");
    }

    @Test
    void anOlderItemOfTheTitleWithAnotherTextHoldsNoCreate() {
        // Harm: a save waits for a person for good because of an item made long before it.
        assertThat(lookedUp(java.util.Set.of(), TRIED.minus(Duration.ofDays(1))).verdict())
                .isEqualTo(UnknownOutcomes.Verdict.NOT_WRITTEN);
    }

    /** A command of a lost save on the item, judged on the version the item stood at then. */
    private static CommandOutbox.Told onItem(
            final int at, final String kind, final CommandOutbox.Changes changes) {
        return new CommandOutbox.Told(
                SAVE + "/" + at,
                kind,
                "porelo-store#1",
                CommandOutbox.State.HELD,
                new SaveFailure(PARTLY, REPOSITORY, List.of()),
                List.of(),
                changes,
                Map.of("porelo-store#1", "the version judged"));
    }

    private static CommandOutbox.Changes setting(
            final Map<String, String> states,
            final Map<String, String> priorities,
            final Map<String, Writes.Reason> reasons,
            final Map<String, String> values) {
        return new CommandOutbox.Changes(
                states,
                Map.of(),
                Map.of(),
                priorities,
                reasons,
                Map.of(),
                values,
                Map.of(),
                List.of(),
                List.of(),
                false,
                List.of(),
                List.of(),
                "",
                List.of());
    }

    private static UnknownOutcomes.Judgment looked(
            final List<CommandOutbox.Told> commands,
            final Map<String, org.fuin.porelo.planner.store.Sought> looks) {
        return UnknownOutcomes.judge(
                new CommandOutbox.Group(OWN, SAVE, commands, false, false, List.of(untold(TRIED))),
                board(issue("porelo-store#1", "Implementing")),
                TRIED.plus(UnknownOutcomes.WAIT),
                untold(TRIED),
                looks);
    }

    private static org.fuin.porelo.planner.store.Sought shown(
            final boolean stands, final boolean unfinished) {
        return new org.fuin.porelo.planner.store.Sought(
                stands, unfinished, List.of(), java.util.Set.of());
    }

    @Test
    void aRunsFiguresWhoseAnswerWasLostAreSentAgain() {
        // Harm: a lost answer leaves an issue's sums short for good and asks the person to settle a
        // save they never made, though the issue itself keeps what was added.
        final CommandOutbox.Told figures =
                new CommandOutbox.Told(
                        SAVE + "/0",
                        "figures",
                        "porelo-store#1",
                        CommandOutbox.State.HELD,
                        new SaveFailure(PARTLY, REPOSITORY, List.of()),
                        List.of(),
                        setting(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of("task", "t:1", "run", "1", "from", "0.0", "to", "1.0")),
                        Map.of());

        assertThat(looked(List.of(figures), Map.of()).verdict())
                .isEqualTo(UnknownOutcomes.Verdict.NOT_WRITTEN);
    }

    @Test
    void aMissingChangeOfAnItemTheSaveItselfMovedIsHeldForThePerson() {
        // Harm: the save's own move hides that a person changed the title since, and the planner's
        // resend writes over it.
        final UnknownOutcomes.Judgment judged =
                looked(
                        List.of(
                                onItem(
                                        0,
                                        "write",
                                        changes(
                                                Map.of("porelo-store#1", "Implementing"),
                                                List.of())),
                                onItem(
                                        1,
                                        "text",
                                        setting(
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of("kind", "ISSUE", "title", "New")))),
                        Map.of(SAVE + "/0", shown(true, false), SAVE + "/1", shown(false, false)));

        assertThat(judged.verdict()).isEqualTo(UnknownOutcomes.Verdict.HELD);
        assertThat(judged.cause()).isEqualTo(UnknownOutcomes.Cause.CHANGED);
    }

    @Test
    void aWriteThatStandsInPartIsHeldWhereItsRestWouldWriteOverAValue() {
        // Harm: one write that stands in part is finished over the priority a person set since.
        final UnknownOutcomes.Judgment judged =
                looked(
                        List.of(
                                onItem(
                                        0,
                                        "write",
                                        setting(
                                                Map.of("porelo-store#1", "Implementing"),
                                                Map.of("porelo-store#1", "High"),
                                                Map.of(),
                                                Map.of()))),
                        Map.of(SAVE + "/0", shown(false, true)));

        assertThat(judged.cause()).isEqualTo(UnknownOutcomes.Cause.CHANGED);
    }

    @Test
    void aMoveThatLacksItsReasonAloneIsFinishedWithoutThePerson() {
        // Harm: a save whose rest writes over nothing waits for a person for good.
        final UnknownOutcomes.Judgment judged =
                looked(
                        List.of(
                                onItem(
                                        0,
                                        "write",
                                        setting(
                                                Map.of("porelo-store#1", "Implementing"),
                                                Map.of(),
                                                Map.of(
                                                        "porelo-store#1",
                                                        new Writes.Reason(
                                                                "Implementing", "Because.")),
                                                Map.of()))),
                        Map.of(SAVE + "/0", shown(false, true)));

        assertThat(judged.verdict()).isEqualTo(UnknownOutcomes.Verdict.NOT_WRITTEN);
    }

    @Test
    void ofACreateFoundBesideAWriteNotMadeOnlyTheWriteIsSentAgain() {
        // Harm: a save made its issue and not its move; it waits for the person for good, or is
        // sent again whole and makes the issue a second time.
        final Kept saves = new Kept();
        saves.groups.add(
                new CommandOutbox.Group(
                        OWN,
                        SAVE,
                        List.of(
                                new CommandOutbox.Told(
                                        SAVE + "/0",
                                        "createIssue",
                                        REPOSITORY,
                                        CommandOutbox.State.HELD,
                                        new SaveFailure(PARTLY, REPOSITORY, List.of()),
                                        List.of(),
                                        changes(
                                                Map.of(),
                                                List.of(
                                                        new CommandOutbox.IssueData(
                                                                REPOSITORY,
                                                                TITLE,
                                                                "",
                                                                "AGENT",
                                                                List.of(),
                                                                Map.of())))),
                                new CommandOutbox.Told(
                                        SAVE + "/1",
                                        "write",
                                        "porelo-store#1",
                                        CommandOutbox.State.HELD,
                                        new SaveFailure(PARTLY, REPOSITORY, List.of()),
                                        List.of(),
                                        changes(
                                                Map.of("porelo-store#1", "Implementing"),
                                                List.of()))),
                        false,
                        false,
                        List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board board =
                board(
                        issue("porelo-store#1", "Ready"),
                        titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)));

        judged(saves, board, read, new Moved(read));

        assertThat(saves.resent).containsExactly(SAVE);
        assertThat(saves.found).as("what stands is not sent").containsExactly(SAVE + "/0");
        assertThat(saves.landed).isEmpty();
    }

    @Test
    void aMoveWhoseItemChangedSinceItWasJudgedStaysHeldWithWords() {
        // Harm: the item changed since the save was judged, so the planner never sends it again,
        // and the person is told only that the tracker said nothing, waiting for a resend that
        // never comes.
        final Kept saves = new Kept();
        saves.groups.add(
                new CommandOutbox.Group(
                        OWN,
                        SAVE,
                        List.of(
                                new CommandOutbox.Told(
                                        SAVE + "/0",
                                        "write",
                                        "porelo-store#1",
                                        CommandOutbox.State.HELD,
                                        new SaveFailure(PARTLY, REPOSITORY, List.of()),
                                        List.of(),
                                        changes(
                                                Map.of("porelo-store#1", "Implementing"),
                                                List.of()),
                                        Map.of("porelo-store#1", "a version since replaced"))),
                        false,
                        false,
                        List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Board ready = board(issue("porelo-store#1", "Ready"));

        judged(saves, ready, read, new Moved(read));

        assertThat(saves.resent).as("not sent over the change").isEmpty();
        assertThat(reason(saves, ready, read))
                .isEqualTo(
                        "An item of the save to porelo-store#1 changed since the save was judged;"
                                + " check it there before you resend or drop it.");
    }

    @Test
    void theWordsWaitForTheLagByTheClockTheTriesAreTimedBy() {
        // Harm: a board stamped past the lag while the outbox's clock has not passed it is judged
        // for the person's words, so the person is told the save may stand twice while the
        // tracker may still show its write once.
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT);
        final Kept saves =
                new Kept() {
                    @Override
                    public Clock clock() {
                        return new Moved(TRIED.plusSeconds(1));
                    }
                };
        saves.groups.add(create(List.of(untold(TRIED))));
        final Board board =
                board(
                        titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)),
                        titled("porelo-store#8", TITLE, TRIED.plusSeconds(30)));

        assertThat(reason(saves, board, read)).isNotEqualTo(TWICE);
    }

    @Test
    void aGroupTriedAgainSinceItWasJudgedIsNeverKeptWritten() throws Exception {
        // Harm: the judgment found the save written, a resend began and ended before the group was
        // kept written, and the planner takes it out of the held saves on the old judgment.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        final Rig rig = rig(store, before, clock);
        moved(rig, before);
        final List<CommandOutbox.Try> judged = List.of();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> rig.saves().landed(SAVE, "r2", List.of("porelo-store#1"), judged))
                .isInstanceOf(IllegalStateException.class);
        assertThat(rig.saves().groups()).as("still held").hasSize(1);
        assertThat(rig.outbox().saved(SAVE)).as("not kept written").isEmpty();
        rig.outbox().close();
    }

    @Test
    void aSaveTheBoardShowsWrittenIsKeptSavedWithANoteThatThePlannerFoundIt() throws Exception {
        // Harm: a save whose write the tracker did not tell leaves the held saves on its own, and
        // the person, who saw it held, never learns that the planner found it written.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Rig rig = rig(new Judging(before), before, clock);
        moved(rig, before);
        final Instant read = TRIED.plusSeconds(30);
        clock.set(read);

        HeldSettling.settle(
                "alpha",
                rig.saves(),
                board(issue("porelo-store#1", "Implementing")),
                Optional.of(read),
                clock);

        assertThat(rig.saves().groups()).as("no longer held").isEmpty();
        assertThat(rig.outbox().saved(SAVE))
                .as("kept saved, noted as found")
                .hasValueSatisfying(
                        saved -> assertThat(saved.note()).isEqualTo(CommandOutbox.Note.FOUND));
        rig.outbox().close();
    }

    @Test
    void aSaveSentAgainOnItsOwnIsKeptSavedWithANoteThatThePlannerSentIt() throws Exception {
        // Harm: the planner sends a held save again by itself and it is written, and the person,
        // who saw it held, is never told that the planner wrote it without being asked.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        final Rig rig = rig(store, before, clock);
        moved(rig, before);
        store.writes = true;
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);
        clock.set(read);

        final int sent =
                HeldSettling.resend(
                        "alpha",
                        rig.saves(),
                        before,
                        Optional.of(read),
                        clock,
                        (group, tried, judged) ->
                                rig.saves().resendUntold(group.id(), tried, judged));

        assertThat(sent).isEqualTo(1);
        assertThat(rig.outbox().saved(SAVE))
                .as("kept saved, noted as sent again on its own")
                .hasValueSatisfying(
                        saved -> assertThat(saved.note()).isEqualTo(CommandOutbox.Note.RESENT));
        rig.outbox().close();
    }

    @Test
    void aSaveWrittenAsItWasSentIsKeptSavedWithNoNote() throws Exception {
        // Harm: every save written at once is told to the person as one the planner had to find
        // or send again, so the note means nothing.
        final Moved clock = new Moved(TRIED);
        final Board before = board(issue("porelo-store#1", "Ready"));
        final Judging store = new Judging(before);
        store.writes = true;
        final Rig rig = rig(store, before, clock);

        submitted(rig, before);

        assertThat(rig.outbox().saved(SAVE))
                .hasValueSatisfying(
                        saved -> assertThat(saved.note()).isEqualTo(CommandOutbox.Note.NONE));
        rig.outbox().close();
    }

    /** The words for a create's one untold try, before any board judged it. */
    private static final String UNTOLD_CREATE =
            "The new item may have been made in porelo-store; the tracker did not say, and the"
                    + " planner is reading the board again to tell. Sending it again now may make a"
                    + " second one.";

    private static HeldCommand only(final Kept saves, final Board board, final Instant readAt) {
        final List<HeldSave> told = told(saves, board, readAt);
        assertThat(told).as("the save is told held").hasSize(1);
        assertThat(told.getFirst().commands()).hasSize(1);
        return told.getFirst().commands().getFirst();
    }

    private static CommandOutbox.Changes story(
            final String title, final List<CommandOutbox.IssueData> issues) {
        return new CommandOutbox.Changes(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of("title", title, "gain", "g", "test", "t", "priority", "High"),
                Map.of(),
                List.of(),
                List.of(),
                false,
                List.of(),
                List.of(),
                "",
                issues);
    }

    @Test
    void aHeldCreateNamesWhatItMakesThatItsOutcomeIsUnknownAndTheItemStandingUnderItsTitle() {
        // Harm: the person reads 'It changes no field the board names' for a new issue whose write
        // GitHub did not confirm, resends it, and the issue stands twice.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        // Read before the lag passed, so no board has judged the try yet.
        final Instant read = TRIED.plusSeconds(30);
        final Board board =
                board(
                        titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)),
                        titled("porelo-store#3", "Another thing", TRIED.plusSeconds(5)));

        final HeldCommand command = only(saves, board, read);

        assertThat(command.kind()).isEqualTo(HeldCommand.KindWords.CREATE_ISSUE);
        assertThat(command.target()).isEqualTo(REPOSITORY);
        assertThat(command.creates()).isNotNull();
        assertThat(command.creates().title()).isEqualTo(TITLE);
        assertThat(command.creates().issues()).as("only an idea names issues").isNull();
        assertThat(command.creates().outcomeKnown()).isFalse();
        assertThat(command.creates().standing())
                .isEqualTo(new HeldStanding("porelo-store#7", TITLE, null));
        assertThat(reason(saves, board, read)).isEqualTo(UNTOLD_CREATE);
    }

    @Test
    void aHeldCreateWithALongTitleStillSaysThatItsOutcomeIsUnknown() {
        // Harm: a title the tracker takes hides what the save makes, so it is resent blindly and
        // the item stands twice.
        final String longTitle = "A long title ".repeat(25).strip();
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED)), longTitle));

        final HeldCommand command = only(saves, board(), TRIED.plusSeconds(30));

        assertThat(command.creates()).as("what the save makes").isNotNull();
        assertThat(command.creates().title()).isEqualTo(longTitle);
        assertThat(command.creates().outcomeKnown()).isFalse();
    }

    @Test
    void aHeldCreateNamesNoStandingItemWhenTheBoardHoldsNoneOrMoreThanOne() {
        // Harm: the person is pointed at an item as the one the save made when there is none, or
        // at one of two while the other is the save's.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plusSeconds(30);

        final HeldCommand none = only(saves, board(), read);
        final HeldCommand two =
                only(
                        saves,
                        board(
                                titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)),
                                titled("porelo-store#8", TITLE, TRIED.plusSeconds(3))),
                        read);

        assertThat(none.creates()).isNotNull();
        assertThat(none.creates().standing()).isNull();
        assertThat(two.creates()).isNotNull();
        assertThat(two.creates().standing()).isNull();
        assertThat(reason(saves, board(), read)).isEqualTo(UNTOLD_CREATE);
    }

    @Test
    void aCreateTheStoreRefusedBeforeItWroteHasAKnownOutcomeAndNoStandingItem() {
        // Harm: a create refused before it wrote anything is told as perhaps written, and the
        // person drops a save that never stood.
        final Kept saves = new Kept();
        final CommandOutbox.Group held = create(List.of());
        saves.groups.add(
                new CommandOutbox.Group(
                        held.source(),
                        held.id(),
                        List.of(
                                new CommandOutbox.Told(
                                        SAVE + "/0",
                                        "createIssue",
                                        REPOSITORY,
                                        CommandOutbox.State.REFUSED,
                                        new SaveFailure("Unreachable", "", List.of()),
                                        List.of(),
                                        held.commands().getFirst().changes())),
                        false,
                        false,
                        List.of()));
        final Board board = board(titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)));

        final HeldCommand command = only(saves, board, TRIED);

        assertThat(command.creates()).isNotNull();
        assertThat(command.creates().outcomeKnown()).isTrue();
        assertThat(command.creates().standing()).isNull();
        assertThat(reason(saves, board, TRIED)).isNotEqualTo(UNTOLD_CREATE);
    }

    @Test
    void anIdeaAndAStoryAreToldWithWhatTheyMakeAndNeverLeftOut() {
        // Harm: a held new story is left out of the held-save list as a command 'that cannot be
        // told as the board describes', so the person never sees it.
        final Kept saves = new Kept();
        saves.groups.add(
                held(
                        "createIdea",
                        "https://example.test/porelo-ai/porelo-store.git",
                        story(
                                "An idea",
                                List.of(
                                        new CommandOutbox.IssueData(
                                                REPOSITORY,
                                                "First part",
                                                "",
                                                "AGENT",
                                                List.of(),
                                                Map.of()),
                                        new CommandOutbox.IssueData(
                                                REPOSITORY,
                                                "Second part",
                                                "",
                                                "AGENT",
                                                List.of(),
                                                Map.of()))),
                        List.of(untold(TRIED))));
        final Kept stories = new Kept();
        stories.groups.add(
                held(
                        "createStory",
                        "https://example.test/porelo-ai/porelo-store.git",
                        story("A story", List.of()),
                        List.of(untold(TRIED))));
        final Instant read = TRIED.plusSeconds(30);

        final HeldCommand idea = only(saves, board(), read);
        final HeldCommand made = only(stories, board(), read);

        assertThat(idea.kind()).isEqualTo(HeldCommand.KindWords.CREATE_IDEA);
        assertThat(idea.target()).isEqualTo(REPOSITORY);
        assertThat(idea.creates()).isNotNull();
        assertThat(idea.creates().title()).isEqualTo("An idea");
        assertThat(idea.creates().issues()).containsExactly("First part", "Second part");
        assertThat(idea.creates().outcomeKnown()).isFalse();
        assertThat(made.kind()).isEqualTo(HeldCommand.KindWords.CREATE_STORY);
        assertThat(made.creates()).isNotNull();
        assertThat(made.creates().title()).isEqualTo("A story");
        assertThat(made.creates().issues()).isNull();
        assertThat(HeldSaveLines.count("alpha", saves)).isEqualTo(1);
        assertThat(HeldSaveLines.count("alpha", stories)).isEqualTo(1);
    }

    @Test
    void aCreateWhoseTitleIsNotCleanIsToldWithoutWhatItMakes() {
        // Harm: a title with a control or format character, or longer than its bound, reaches the
        // window, which shows words the person never wrote or a text cut where it should not be.
        final Kept saves = new Kept();
        saves.groups.add(
                held(
                        "createIssue",
                        REPOSITORY,
                        changes(
                                Map.of(),
                                List.of(
                                        new CommandOutbox.IssueData(
                                                REPOSITORY,
                                                "Bell\u0007here\u202e",
                                                "",
                                                "AGENT",
                                                List.of(),
                                                Map.of()))),
                        List.of(untold(TRIED))));
        final Kept longer = new Kept();
        longer.groups.add(
                held(
                        "createIssue",
                        REPOSITORY,
                        changes(
                                Map.of(),
                                List.of(
                                        new CommandOutbox.IssueData(
                                                REPOSITORY,
                                                "x".repeat(1_001),
                                                "",
                                                "AGENT",
                                                List.of(),
                                                Map.of()))),
                        List.of(untold(TRIED))));
        final Instant read = TRIED.plusSeconds(30);

        assertThat(only(saves, board(), read).creates()).isNull();
        assertThat(only(longer, board(), read).creates()).isNull();
    }

    @Test
    void aCreateHeldBehindAHeldCommandWasNeverSentSoItsOutcomeIsKnown() {
        // Harm: a new issue that never left the planner is told as perhaps made, the person is
        // asked before each resend and drops a save whose issue never stood.
        final Kept saves = new Kept();
        final CommandOutbox.Group move = move(List.of(untold(TRIED)));
        saves.groups.add(
                new CommandOutbox.Group(
                        move.source(),
                        move.id(),
                        List.of(
                                move.commands().getFirst(),
                                new CommandOutbox.Told(
                                        SAVE + "/1",
                                        "createIssue",
                                        REPOSITORY,
                                        CommandOutbox.State.HELD,
                                        new SaveFailure(PARTLY, REPOSITORY, List.of()),
                                        List.of(),
                                        create(List.of()).commands().getFirst().changes())),
                        false,
                        false,
                        move.tries()));
        final Instant read = TRIED.plusSeconds(30);
        final Board board =
                board(
                        issue("porelo-store#1", "Ready"),
                        titled("porelo-store#7", TITLE, TRIED.minusSeconds(2)));

        final List<HeldSave> told = told(saves, board, read);

        assertThat(told).hasSize(1);
        final HeldCommand create = told.getFirst().commands().get(1);
        assertThat(create.creates()).isNotNull();
        assertThat(create.creates().outcomeKnown()).isTrue();
        assertThat(create.creates().standing()).isNull();
        assertThat(told.getFirst().reason()).isNotEqualTo(UNTOLD_CREATE);
    }

    @Test
    void aCreateABoardPastTheLagFoundNowhereIsNotToldAsPerhapsMade() {
        // Harm: the board showed the issue was never made, yet the person is told a resend may
        // make it twice.
        final Kept saves = new Kept();
        saves.groups.add(create(List.of(untold(TRIED))));
        final Instant read = TRIED.plus(UnknownOutcomes.WAIT).plusSeconds(1);

        assertThat(reason(saves, board(), read)).isNotEqualTo(UNTOLD_CREATE);
    }
}
