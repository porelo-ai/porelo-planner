package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.app.CommandOutbox.State;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandFate;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A project's commands kept on disk before each call to the store, and settled at open after the
 * planner stopped before, during or after a command's write.
 */
class CommandOutboxTest {

    @TempDir Path directory;

    private Map<String, String> environment() {
        return Map.of("XDG_STATE_HOME", directory.toString());
    }

    private CommandOutbox outbox(final String branch) {
        return new CommandOutbox(
                environment(),
                directory,
                "planning",
                "porelo-lib",
                branch,
                PrivateFiles.ofSystem());
    }

    private CommandOutbox outbox() {
        return outbox("main");
    }

    private static final Instant START = Instant.parse("2026-03-04T05:06:07Z");

    /** A clock a second later at each reading, so each try has its own time. */
    private static final class Ticking extends Clock {

        private final AtomicInteger seconds = new AtomicInteger();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return START.plusSeconds(seconds.getAndIncrement());
        }
    }

    private CommandOutbox timed(final Clock clock) {
        final PrivateFiles files = PrivateFiles.ofSystem();
        return new CommandOutbox(
                environment(),
                directory,
                "planning",
                "porelo-lib",
                "main",
                new DurableFile(files),
                clock);
    }

    private static Issue issue(final String id, final String state, final List<String> blockedBy) {
        return new Issue(
                id,
                "porelo-lib",
                "Title of " + id,
                state,
                null,
                blockedBy,
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of());
    }

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Ready", "Building", "Review", "Done"), List.of(), List.of())
                        .marked(List.of("Building"), "Review"),
                List.of(),
                List.of(issues));
    }

    private static final Board BEFORE =
            board(
                    issue("AA1", "Ready", List.of("AB2")),
                    issue("AB2", "Ready", List.of()),
                    issue("AC3", "Ready", List.of()));

    private static Command.Write move(final String id, final String issue, final String state) {
        return new Command.Write(
                id,
                issue,
                new Writes(Map.of(issue, state), Map.of()),
                Basis.of(BEFORE),
                Recheck.none());
    }

    private static Command.Write close(final String id, final String issue) {
        return new Command.Write(
                id,
                issue,
                new Writes(
                        Map.of(issue, "Done"),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(issue, new Writes.Reason("Done", "It is built.")),
                        Map.of()),
                Basis.of(BEFORE),
                Recheck.none());
    }

    private static Board with(final Board board, final Issue changed) {
        final List<Issue> issues = new ArrayList<>(board.issues());
        issues.replaceAll(each -> each.id().equals(changed.id()) ? changed : each);
        return board(issues.toArray(Issue[]::new));
    }

    private static State state(final CommandOutbox outbox, final String id) {
        return outbox.pending().stream()
                .flatMap(group -> group.commands().stream())
                .filter(told -> told.id().equals(id))
                .findFirst()
                .orElseThrow()
                .state();
    }

    /** Leaves a group with its first command begun, as a planner stopped during its call. */
    private void begunAndStopped(final CommandGroup group) {
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(group);
        first.begin(group.commands().getFirst().id());
        first.close();
    }

    /** A Labels correction held since before each such command had an id of its own. */
    private static final String HELD_LABELS_OF_OLD =
            "{\"format\":8,\"project\":\"porelo\",\"source\":{\"repository\":\"git@github.com:porelo-ai/porelo-project.git\",\"branch\":\"\"},\"entries\":[{\"group\":\"0c69b05b-80ff-48cc-a9e4-b2423df6a543\",\"id\":\"labels\",\"kind\":\"labels\",\"target\":\"porelo-project\",\"judged\":{},\"changes\":{\"issueStates\":{},\"storyStates\":{},\"workers\":{},\"priorities\":{},\"issueReasons\":{},\"storyReasons\":{},\"values\":{},\"parts\":{},\"removed\":[],\"labels\":[],\"labelsSet\":false,\"ids\":[],\"calls\":[{\"action\":\"CREATE\",\"label\":\"windows\",\"set\":{\"color\":\"bfdadc\",\"description\":\"Runs on or concerns Windows\"}},{\"action\":\"CREATE\",\"label\":\"macos\",\"set\":{\"color\":\"bfdadc\",\"description\":\"Runs on or concerns macOS\"}}],\"text\":\"\",\"issues\":[],\"landings\":{}},\"state\":\"HELD\",\"why\":{\"name\":\"Unreachable\",\"subject\":\"porelo-project\",\"right\":\"\",\"places\":[]},\"resumed\":false,\"story\":\"\",\"caller\":\"\",\"tries\":[{\"at\":\"2026-12-11T21:22:41.874164074Z\",\"result\":\"HELD\",\"why\":{\"name\":\"Unreachable\",\"subject\":\"porelo-project\",\"right\":\"\",\"places\":[]},\"answer\":{\"status\":0,\"text\":\"\",\"requestId\":\"\"}}],\"notBefore\":\"1970-01-01T00:00:00Z\",\"plan\":{\"plan\":\"\",\"since\":0,\"moves\":[]},\"window\":\"\",\"behind\":[]}],\"earlier\":[],\"recordsDue\":[],\"written\":[]}";

    @Test
    void aLabelsCorrectionHeldUnderTheOldFixedIdIsNamedAsItsGroupsAndCanBeDropped()
            throws IOException {
        // Harm: a Labels correction held under the id `labels` is never told in the held-save
        // list, so the person can neither see nor drop it, and the planner warns of it on every
        // board change, as an installed planner's outbox holds one today.
        final String group = "0c69b05b-80ff-48cc-a9e4-b2423df6a543";
        Files.createDirectories(file().getParent());
        Files.writeString(file(), HELD_LABELS_OF_OLD, java.nio.charset.StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(
                file(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        directory,
                        "porelo",
                        "git@github.com:porelo-ai/porelo-project.git",
                        "",
                        PrivateFiles.ofSystem());

        outbox.open(ids -> BEFORE);

        assertThat(outbox.pending())
                .as("the held correction, its command named as its group's first")
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.id()).isEqualTo(group);
                            assertThat(held.commands())
                                    .extracting(CommandOutbox.Told::id)
                                    .containsExactly(group + "/0");
                        });
        assertThat(Files.readString(file()))
                .as("the file keeps the new name")
                .contains("\"id\":\"" + group + "/0\"")
                .doesNotContain("\"id\":\"labels\"");
        outbox.drop(group);
        assertThat(outbox.pending()).as("dropped by the person").isEmpty();
    }

    /** A move of an issue GitHub names, begun by the planner before and never told an end. */
    private static final String BEGUN_MOVE_OF_OLD =
            "{\"format\":8,\"project\":\"porelo\",\"source\":{\"repository\":\"git@github.com:porelo-ai/porelo-project.git\",\"branch\":\"\"},\"entries\":[{\"group\":\"0c69b05b-80ff-48cc-a9e4-b2423df6a543\",\"id\":\"0c69b05b-80ff-48cc-a9e4-b2423df6a543/0\",\"kind\":\"write\",\"target\":\"example-app#1\",\"judged\":{\"example-app#1\":\"read-before\"},\"changes\":{\"issueStates\":{\"example-app#1\":\"Building\"},\"storyStates\":{},\"workers\":{},\"priorities\":{},\"issueReasons\":{},\"storyReasons\":{},\"values\":{},\"parts\":{},\"removed\":[],\"labels\":[],\"labelsSet\":false,\"ids\":[],\"calls\":[],\"text\":\"\",\"issues\":[],\"landings\":{}},\"state\":\"IN_FLIGHT\",\"why\":{\"name\":\"\",\"subject\":\"\",\"right\":\"\",\"places\":[]},\"resumed\":false,\"story\":\"\",\"caller\":\"\",\"tries\":[],\"notBefore\":\"1970-01-01T00:00:00Z\",\"plan\":{\"plan\":\"\",\"since\":0,\"moves\":[]},\"window\":\"\",\"behind\":[]}],\"earlier\":[],\"recordsDue\":[],\"written\":[]}";

    @Test
    void aMoveBegunBeforeAnUpgradeIsShownHeldWhenItsIssueStandsAtAnotherVersion()
            throws IOException {
        // Harm: a save held by the planner before is lost with the upgrade, or written over what
        // a person changed at the tracker meanwhile.
        writeOld(BEGUN_MOVE_OF_OLD);
        final CommandOutbox outbox = oldOutbox(OLD_SOURCE);

        outbox.open(ids -> board(issue("example-app#1", "Review", List.of())));

        assertThat(outbox.pending())
                .as("the save, shown to the person")
                .singleElement()
                .satisfies(
                        group -> {
                            final CommandOutbox.Told told = group.commands().getFirst();
                            assertThat(told.state()).isEqualTo(State.HELD);
                            assertThat(told.why().name()).isEqualTo("Changed");
                            assertThat(told.why().subject()).isEqualTo("example-app#1");
                        });
        assertThat(Files.readString(file())).as("kept on the disk").contains("example-app#1");
    }

    private static final String OLD_GROUP = "0c69b05b-80ff-48cc-a9e4-b2423df6a543";

    private static final String OLD_SOURCE = "git@github.com:porelo-ai/porelo-project.git";

    private static CommandOutbox.Entry labelsEntry(final String group, final String id) {
        return OutboxStates.entry(
                        group,
                        new Command.CorrectLabels(id, "porelo-project", List.of()),
                        OLD_SOURCE,
                        false,
                        "")
                .to(State.HELD, CommandOutbox.Why.NONE);
    }

    private void writeOld(final String text) throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), text, java.nio.charset.StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(
                file(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }

    private CommandOutbox oldOutbox(final String repository) {
        return new CommandOutbox(
                Map.of("XDG_STATE_HOME", directory.toString()),
                directory,
                "porelo",
                repository,
                "",
                PrivateFiles.ofSystem());
    }

    @Test
    void twoLabelsCorrectionsHeldUnderTheOldFixedIdAreEachNamedAsTheirGroups() {
        // Harm: with two corrections held under `labels`, the second keeps the fixed id or both
        // take one name, so one of them stays untold or the two cannot be told apart.
        final List<CommandOutbox.Entry> named =
                CommandOutbox.ownIds(
                        List.of(labelsEntry("ga", "labels"), labelsEntry("gb", "labels")));

        assertThat(named).extracting(CommandOutbox.Entry::id).containsExactly("ga/0", "gb/0");
    }

    @Test
    void aLabelsCorrectionOfTheOldFixedIdTakesTheNextFreeNameBesideOneNamedSoAlready() {
        // Harm: a correction named anew takes the id another command of its group already has,
        // so dropping or settling one reaches the other.
        final List<CommandOutbox.Entry> named =
                CommandOutbox.ownIds(
                        List.of(labelsEntry("ga", "labels"), labelsEntry("ga", "ga/0")));

        assertThat(named).extracting(CommandOutbox.Entry::id).containsExactly("ga/1", "ga/0");
    }

    @Test
    void aWriteOfAnIssuesPlanIsKeptAndSentAsItWas() {
        // Harm: a release's claim held in the outbox comes back without its Plan field, so the
        // owner account sends nothing and the plan runs on an unclaimed issue.
        final Command.Write mark =
                new Command.Write(
                        "mark",
                        "AA1",
                        Writes.plans(Map.of("AA1", "host-1/plan-2")),
                        Basis.of(BEFORE),
                        Recheck.none());

        final Command kept =
                OutboxStates.command(OutboxStates.entry("gm", mark, OLD_SOURCE, false, ""));

        assertThat(((Command.Write) kept).writes().plans())
                .as("the plan's text, by its issue")
                .isEqualTo(Map.of("AA1", "host-1/plan-2"));
    }

    @Test
    void onlyALabelsCorrectionOfTheOldFixedIdIsNamedAnew() {
        // Harm: a command of another kind whose id is `labels` is renamed, so a held save's
        // command changes its name under the person.
        final CommandOutbox.Entry move =
                OutboxStates.entry("ga", move("labels", "AA1", "Building"), OLD_SOURCE, false, "");
        final List<CommandOutbox.Entry> entries = List.of(move);

        assertThat(CommandOutbox.ownIds(entries)).as("left as it is").isSameAs(entries);
    }

    @Test
    void aLabelsCorrectionNamedAnewKeepsItsNameAtTheNextOpen() throws IOException {
        // Harm: a second open names the correction again, so its id moves between starts and a
        // drop asked by the old one misses it.
        writeOld(HELD_LABELS_OF_OLD);
        final CommandOutbox first = oldOutbox(OLD_SOURCE);
        first.open(ids -> BEFORE);
        first.close();
        final String written = Files.readString(file());

        final CommandOutbox second = oldOutbox(OLD_SOURCE);
        second.open(ids -> BEFORE);

        assertThat(second.pending())
                .singleElement()
                .satisfies(
                        held ->
                                assertThat(held.commands())
                                        .extracting(CommandOutbox.Told::id)
                                        .containsExactly(OLD_GROUP + "/0"));
        assertThat(Files.readString(file()))
                .as("the file as the first open left it")
                .isEqualTo(written);
    }

    @Test
    void aLabelsCorrectionOfTheOldFixedIdKeptAsideForAnotherSourceIsNamedAsItsGroups()
            throws IOException {
        // Harm: a correction held under `labels` in a file of another repository is kept aside
        // with the fixed id, so it is never told and the person can never see or drop it.
        writeOld(HELD_LABELS_OF_OLD);
        final CommandOutbox outbox = oldOutbox("git@github.com:porelo-ai/porelo.git");

        outbox.open(ids -> BEFORE);

        assertThat(outbox.pending())
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.earlier()).as("kept aside").isTrue();
                            assertThat(held.commands())
                                    .extracting(CommandOutbox.Told::id)
                                    .containsExactly(OLD_GROUP + "/0");
                        });
        assertThat(Files.readString(file())).doesNotContain("\"id\":\"labels\"");
    }

    @Test
    void aLabelsCorrectionOfTheOldFixedIdAlreadyKeptAsideIsNamedAsItsGroups() throws IOException {
        // Harm: a correction kept aside under `labels` before this planner read the file stays
        // untold for good, since nothing reads it as a command of this source again.
        final tools.jackson.databind.node.ObjectNode document =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(HELD_LABELS_OF_OLD);
        final tools.jackson.databind.node.ObjectNode earlier = WorkRecord.JSON.createObjectNode();
        earlier.set("source", document.get("source").deepCopy());
        earlier.set("entries", document.get("entries").deepCopy());
        document.putArray("entries");
        document.putArray("earlier").add(earlier);
        final tools.jackson.databind.node.ObjectNode source =
                (tools.jackson.databind.node.ObjectNode) document.get("source");
        source.put("repository", "git@github.com:porelo-ai/porelo.git");
        writeOld(WorkRecord.JSON.writeValueAsString(document));
        final CommandOutbox outbox = oldOutbox("git@github.com:porelo-ai/porelo.git");

        outbox.open(ids -> BEFORE);

        assertThat(outbox.pending())
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.earlier()).as("kept aside").isTrue();
                            assertThat(held.source().repository()).isEqualTo(OLD_SOURCE);
                            assertThat(held.commands())
                                    .extracting(CommandOutbox.Told::id)
                                    .containsExactly(OLD_GROUP + "/0");
                        });
        assertThat(Files.readString(file())).doesNotContain("\"id\":\"labels\"");
    }

    private Path file() {
        return directory.resolve(CommandOutbox.FILE);
    }

    private void edit(final String old, final String now) throws IOException {
        final String text = Files.readString(file());
        assertThat(text).as("the text to forge").contains(old);
        Files.writeString(file(), text.replace(old, now));
    }

    @Test
    void aGroupQueuedBeforeAStopIsQueuedAgainWithItsChanges() {
        // Harm: a save lost by a restart before its first call.
        final Command.Write first = move("c1", "AA1", "Building");
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(first, move("c2", "AB2", "Building"))));
        outbox.close();

        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> BEFORE)).as("nothing was begun").isEmpty();

        assertThat(state(again, "c1")).isEqualTo(State.QUEUED);
        assertThat(state(again, "c2")).isEqualTo(State.QUEUED);
        final Command read = again.command("c1");
        assertThat(read)
                .as("the changes and the versions judged, read back")
                .isInstanceOfSatisfying(
                        Command.Write.class,
                        write -> {
                            assertThat(write.writes()).isEqualTo(first.writes());
                            assertThat(write.basis()).isEqualTo(first.basis());
                        });
    }

    @Test
    void aStopAtTheMoveKeepsTheFileBeforeAndTheCommandWaiting() throws IOException {
        // Harm: a command told begun in memory or on disk when its write never reached the file,
        // or a half-written file left in place of the one before.
        final AtomicInteger moves = new AtomicInteger();
        final PrivateFiles files = PrivateFiles.ofSystem();
        final DurableFile failing =
                new DurableFile(
                        files,
                        (written, target) -> {
                            if (moves.incrementAndGet() == 2) {
                                throw new IOException("stopped at the move");
                            }
                            Files.move(
                                    written,
                                    target,
                                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        });
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment(), directory, "planning", "porelo-lib", "main", failing);
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        final String before = Files.readString(file());

        assertThatThrownBy(() -> outbox.begin("c1"))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("SavesUnavailable");
                            assertThat(refused.parameters())
                                    .as("told unsaved only where nothing will be written")
                                    .containsEntry("nothingSaved", false);
                        });

        assertThat(state(outbox, "c1")).as("memory follows the file only").isEqualTo(State.QUEUED);
        assertThat(Files.readString(file())).as("the file before").isEqualTo(before);
        Files.writeString(
                Files.createFile(
                        directory.resolve("outbox-left.tmp"),
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString(
                                        "rw-------"))),
                "{\"torn");
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(state(again, "c1")).isEqualTo(State.QUEUED);
        assertThat(directory.resolve("outbox-left.tmp"))
                .as("a sibling left is removed")
                .doesNotExist();
    }

    @Test
    void aCommandBegunWhoseTargetStandsAtItsVersionIsQueuedAgain() {
        // Harm: a save lost when the planner stopped before its call reached the store.
        begunAndStopped(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));

        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> BEFORE)).containsEntry("c1", State.QUEUED);
        assertThat(state(again, "c1")).isEqualTo(State.QUEUED);
    }

    @Test
    void aCommandBegunThatTheBoardShowsIsDoneAndItsGroupGoesOn() {
        // Harm: a command written twice when the planner stopped after its call.
        begunAndStopped(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        final Board after = with(BEFORE, issue("AA1", "Building", List.of("AB2")));

        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> after)).containsEntry("c1", State.DONE);
        assertThat(state(again, "c1")).isEqualTo(State.DONE);
        assertThat(state(again, "c2")).as("the next one waits").isEqualTo(State.QUEUED);
    }

    @Test
    void aCommandBegunWhoseTargetMovedOtherwiseIsHeldWithItsGroup() {
        // Harm: another's change overwritten by a command sent again on a version that moved.
        begunAndStopped(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        final Board moved = with(BEFORE, issue("AA1", "Review", List.of("AB2")));

        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> moved))
                .containsEntry("c1", State.HELD)
                .containsEntry("c2", State.HELD);
        final CommandOutbox.Told held = again.pending().getFirst().commands().getFirst();
        assertThat(held.why()).isNotNull();
        assertThat(held.why().name()).isEqualTo("Changed");
        assertThat(held.why().subject()).isEqualTo("AA1");
    }

    @Test
    void aCloseStoppedBeforeItsReasonIsHeldNotDone() {
        // Harm: a close told done whose reason comment was never written.
        begunAndStopped(new CommandGroup("g1", List.of(close("c1", "AA1"))));
        final Board closed = with(BEFORE, issue("AA1", "Done", List.of("AB2")));

        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> closed)).containsEntry("c1", State.HELD);
    }

    @Test
    void aCreateOrACommentBegunIsHeldNeverSentAgain() {
        // Harm: an issue or a comment made twice by a restart.
        begunAndStopped(
                new CommandGroup(
                        "g1",
                        List.of(
                                new Command.CreateIssue(
                                        "c1",
                                        new NewIssue("porelo-lib", "New", "It works.", null),
                                        Basis.none(),
                                        Recheck.none()))));
        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> BEFORE)).containsEntry("c1", State.HELD);
        again.close();

        final CommandOutbox other = outbox("other");
        other.open(ids -> BEFORE);
        other.enqueue(new CommandGroup("g2", List.of(new Command.Comment("c2", "AA1", "Seen."))));
        other.begin("c2");
        other.close();
        final CommandOutbox last = outbox("other");
        assertThat(last.open(ids -> BEFORE)).containsEntry("c2", State.HELD);
    }

    @Test
    void aCommandReadBackIsCheckedAgainstEveryItemItReadFreshNotOnlyItsTarget() {
        // Harm: a command read back after a restart written over a blocker that moved since it was
        // judged, as no rule of it survives the restart.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        final Command read = again.command("c1");
        assertThat(read.recheck().from())
                .as("every item judged is read afresh")
                .containsExactlyInAnyOrder("AA1", "AB2", "AC3");
        assertThat(read.recheck().needs()).as("a need makes the store read them").isNotEmpty();
        final Board blockerMoved = with(BEFORE, issue("AB2", "Building", List.of()));
        final List<String> saves = new ArrayList<>();
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return blockerMoved;
                    }

                    @Override
                    public Board refresh() {
                        return blockerMoved;
                    }

                    @Override
                    public Board save(final Revision revision, final Writes writes) {
                        saves.add("save");
                        return blockerMoved;
                    }
                };

        final CommandOutcome outcome =
                new DirectQueue(store).submit(new CommandGroup("g1", List.of(read)));

        assertThat(outcome)
                .isInstanceOfSatisfying(
                        CommandOutcome.Refused.class,
                        refused ->
                                assertThat(refused.cause())
                                        .isInstanceOfSatisfying(
                                                StoreException.Changed.class,
                                                changed ->
                                                        assertThat(changed.ids())
                                                                .containsExactly("AB2")));
        assertThat(saves).as("nothing written").isEmpty();
    }

    @Test
    void aFileOfAnotherBranchIsNeverRunAndItsCommandsAreKeptHeld() throws IOException {
        // Harm: commands judged on one branch written to another.
        final CommandOutbox outbox = outbox("main");
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.close();

        final CommandOutbox other = outbox("feature");
        other.open(ids -> BEFORE);
        final List<CommandOutbox.Group> pending = other.pending();
        assertThat(pending).hasSize(1);
        assertThat(pending.getFirst().earlier()).as("kept aside").isTrue();
        assertThat(pending.getFirst().source().branch()).isEqualTo("main");
        assertThat(pending.getFirst().commands().getFirst().state()).isEqualTo(State.HELD);
        assertThatThrownBy(() -> other.begin("c1"))
                .as("never run")
                .isInstanceOf(IllegalStateException.class);
        other.close();

        edit("\"format\":17", "\"format\":18");
        assertThatThrownBy(() -> outbox("feature").open(ids -> BEFORE))
                .as("a newer form")
                .isInstanceOf(WorkRefusal.class);
        edit("\"format\":18", "\"format\":17");
        edit("\"project\":\"planning\"", "\"project\":\"another\"");
        assertThatThrownBy(() -> outbox("feature").open(ids -> BEFORE))
                .as("another project's")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aGroupLeavingNoReserveIsRefusedWholeAndNothingOfItQueued() throws IOException {
        // Harm: a save queued so near the cap that holding or ending its commands cannot be
        // written.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        final String before = Files.readString(file());
        final String large = "x".repeat(CommandOutbox.MOST - CommandOutbox.RESERVE / 2);

        assertThatThrownBy(
                        () ->
                                outbox.enqueue(
                                        new CommandGroup(
                                                "g2",
                                                List.of(new Command.Comment("c2", "AA1", large)))))
                .isInstanceOf(WorkRefusal.class);

        assertThat(Files.readString(file())).as("nothing of it queued").isEqualTo(before);
        assertThat(outbox.pending()).hasSize(1);
    }

    @Test
    void onlyTheOutboxsOwnStepsAreTakenAndAFileOutOfOrderIsRefused() throws IOException {
        // Harm: a command sent before the one it follows, or a file whose order the outbox never
        // makes read as a queue to run.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        assertThatThrownBy(() -> outbox.begin("c2"))
                .as("before the one it follows")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.done("c1"))
                .as("done before begun")
                .isInstanceOf(IllegalStateException.class);
        outbox.begin("c1");
        assertThatThrownBy(() -> outbox.begin("c1"))
                .as("begun twice")
                .isInstanceOf(IllegalStateException.class);
        outbox.done("c1");
        assertThatThrownBy(() -> outbox.done("c1"))
                .as("done twice")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aTornOrForgedFileIsRefusedLoud() throws IOException {
        // Harm: a forged or broken queue run against the store.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.close();
        final String good = Files.readString(file());
        final int second = good.lastIndexOf("\"state\":\"QUEUED\"");

        final List<String> forged =
                List.of(
                        good.substring(0, good.length() / 2),
                        good.replace("\"format\":17", "\"format\":17,\"extra\":1"),
                        good.replace("\"format\":17", "\"format\":17,\"format\":17"),
                        good.replace("\"tries\":[]", "\"tries\":null"),
                        good.replace("\"format\":17", "\"format\":1"),
                        good.replace("\"text\":\"\"", "\"text\":null"),
                        good.replace("\"AA1\":\"Building\"", "\"AA1\":null"),
                        good.replace("\"kind\":\"write\"", "\"kind\":\"comment\""),
                        good.replace("\"why\":{\"name\":\"\"", "\"why\":{\"name\":\"Whatever\""),
                        good.replaceFirst("\"state\":\"QUEUED\"", "\"state\":\"REFUSED\""),
                        good.replace("\"id\":\"c2\"", "\"id\":\"c1\""),
                        good.substring(0, second)
                                + "\"state\":\"DONE\""
                                + good.substring(second + "\"state\":\"QUEUED\"".length()),
                        // Commands begun together are begun in order: none after one waiting.
                        good.substring(0, second)
                                + "\"state\":\"IN_FLIGHT\""
                                + good.substring(second + "\"state\":\"QUEUED\"".length()));
        for (final String text : forged) {
            assertThat(text).as("forged").isNotEqualTo(good);
            Files.writeString(file(), text);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(text)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aClosedOutboxWritesNothing() {
        // Harm: a runner left from before writing beside the outbox of the project opened again.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.close();

        assertThatThrownBy(
                        () ->
                                outbox.enqueue(
                                        new CommandGroup(
                                                "g2", List.of(move("c2", "AB2", "Building")))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.begin("c1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.done("c1")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aRefusalIsKeptAsTheStoresKindNeverAsAnExceptionsWords() {
        // Harm: free words of an exception, which may quote local paths or secrets, kept on disk.
        final CommandOutbox.Why other =
                CommandOutbox.Why.of(new IllegalStateException("/home/someone/secret"));
        assertThat(other)
                .as("the failure's class and none of its words")
                .isEqualTo(
                        new CommandOutbox.Why(
                                "NotOffered", "", "", List.of(), "IllegalStateException"));
        assertThat(
                        CommandOutbox.Why.of(
                                new StoreException.Fault(
                                        "porelo-lib", new IllegalStateException("A rule broke."))))
                .as("a fault of the planner's own, a kind the window is not told")
                .isEqualTo(
                        new CommandOutbox.Why(
                                "NotOffered", "", "", List.of(), "IllegalStateException"));
        final CommandOutbox.Why changed =
                CommandOutbox.Why.of(new StoreException.Changed(List.of("AA1")));
        assertThat(changed).isEqualTo(new CommandOutbox.Why("Changed", "AA1", ""));
        assertThat(new CommandOutbox.Why("Changed", "AA1\u0007", "").sound()).isFalse();
        assertThat(new CommandOutbox.Why("Whatever", "AA1", "").sound()).as("no kind").isFalse();
        assertThat(new CommandOutbox.Why("Changed", "A".repeat(257), "").sound())
                .as("unbounded")
                .isFalse();
    }

    @Test
    void aRefusedCallSettlesByWhetherItMayHaveWrittenAndHoldsTheRestOfItsGroup() {
        // Harm: a command that may stand in part sent again, or one refused before writing held
        // for the owner account; a group's later commands sent after one before them failed.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.enqueue(
                new CommandGroup(
                        "g2", List.of(move("c3", "AC3", "Building"), move("c4", "AB2", "Review"))));
        outbox.enqueue(new CommandGroup("g3", List.of(move("c5", "AC3", "Review"))));

        outbox.begin("c1");
        assertThat(
                        outbox.refused(
                                "c1",
                                new StoreException.PartlySaved("porelo-lib", List.of(), "failed"),
                                true,
                                with(BEFORE, issue("AA1", "Building", List.of("AB2")))))
                .as("the board shows it")
                .isEqualTo(State.DONE);
        outbox.begin("c2");
        assertThat(outbox.refused("c2", new StackOverflowError(), true, null))
                .isEqualTo(State.HELD);
        outbox.begin("c3");
        assertThat(outbox.refused("c3", new StoreException.Changed(List.of("AC3")), false, BEFORE))
                .isEqualTo(State.REFUSED);
        assertThat(state(outbox, "c4")).as("held behind it").isEqualTo(State.HELD);
        outbox.begin("c5");
        outbox.done("c5");

        final List<CommandOutbox.Group> pending = outbox.pending();
        assertThat(pending).extracting(CommandOutbox.Group::id).containsExactly("g1", "g2");
        assertThat(pending.getFirst().commands())
                .as("the whole group, the done one named with its target")
                .extracting(
                        CommandOutbox.Told::id,
                        CommandOutbox.Told::target,
                        CommandOutbox.Told::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("c1", "AA1", State.DONE),
                        org.assertj.core.groups.Tuple.tuple("c2", "AB2", State.HELD));
    }

    @Test
    void whatBecameOfEachCommandOfAGroupIsToldByItsIdAlsoAfterARestart() {
        // Harm: a write that stands is sent again, or one nobody can tell of is taken as unwritten.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building")))
                        .needing(Map.of("c1", List.of(), "c2", List.of(), "c3", List.of())));
        outbox.begin("c1");
        outbox.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AD4", List.of())));
        outbox.begin("c2");
        outbox.refused("c2", new StoreException.Changed(List.of("AB2")), false, BEFORE);

        final List<String> asked = List.of("c1", "c2", "c3", "other");
        final Map<String, CommandFate> told = outbox.fates("g1", asked);
        assertThat(told.keySet()).as("none of another group").containsOnly("c1", "c2", "c3");
        assertThat(told.get("c1")).isEqualTo(new CommandFate(CommandFate.State.STANDS, "AD4", ""));
        assertThat(told.get("c2").state()).isEqualTo(CommandFate.State.REFUSED);
        assertThat(told.get("c2").words()).as("why, in words").isNotEmpty();
        assertThat(told.get("c3").state()).isEqualTo(CommandFate.State.WAITS);
        outbox.begin("c3");
        outbox.refused("c3", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        final Map<String, CommandFate> after = again.fates("g1", asked);
        assertThat(after.get("c1")).as("with what it made").isEqualTo(told.get("c1"));
        assertThat(after.get("c2")).isEqualTo(told.get("c2"));
        assertThat(after.get("c3").state())
                .as("it may stand, so it is never told unwritten")
                .isIn(CommandFate.State.UNSEEN, CommandFate.State.HELD);
        assertThat(again.fates("g2", asked)).as("a group it never took").isEmpty();
    }

    @Test
    void aStopHoldsEveryCommandOfAChainThatNamesOnlyTheOneBeforeIt() {
        // Harm: the rest of a plan's marks or blockers is written after one of them was refused.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building"),
                                        move("c3", "AC3", "Building")))
                        .needing(Map.of("c2", List.of("c1"), "c3", List.of("c2"))));

        outbox.begin("c1");
        assertThat(outbox.refused("c1", new StoreException.Changed(List.of("AA1")), false, BEFORE))
                .isEqualTo(State.REFUSED);

        assertThat(state(outbox, "c2")).as("held behind the first").isEqualTo(State.HELD);
        assertThat(state(outbox, "c3")).as("held behind the second").isEqualTo(State.HELD);
    }

    @Test
    void aTextEditOfTheTitleOrTheLabelsAloneIsQueuedAndReadBack() {
        // Harm: a GitHub project's rename, or a change of its topic labels alone, is refused at the
        // outbox, so the person's edit is never saved.
        final org.fuin.porelo.planner.store.TextEdit title =
                new org.fuin.porelo.planner.store.TextEdit(
                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                        "A new title",
                        Map.of(),
                        java.util.Set.of(),
                        null);
        final org.fuin.porelo.planner.store.TextEdit labels =
                new org.fuin.porelo.planner.store.TextEdit(
                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                        null,
                        Map.of(),
                        java.util.Set.of(),
                        List.of("tests"));
        final List<Command> edits =
                List.of(
                        new Command.SetText("c1", "AA1", title, Basis.of(BEFORE), Recheck.none()),
                        new Command.SetText("c2", "AA1", labels, Basis.of(BEFORE), Recheck.none()));
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", edits));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        for (final Command queued : edits) {
            assertThat(withoutRule(again.command(queued.id())))
                    .as(queued.id())
                    .isEqualTo(withoutRule(queued));
        }
    }

    @Test
    void aClearedSizeEstimateAndRankAreReadBackAsCleared() {
        // Harm: a clearing refused before it is queued, or one that a restart turns into a value.
        final java.util.Set<org.fuin.porelo.planner.store.Fields.Field> clearable =
                java.util.EnumSet.complementOf(
                        java.util.EnumSet.of(org.fuin.porelo.planner.store.Fields.Field.PRIORITY));
        final List<Command> clearings = new ArrayList<>();
        clearable.forEach(
                field -> clearings.add(clearing("clear " + field, java.util.Set.of(field))));
        clearings.add(clearing("clear all", clearable));
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", clearings));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        for (final Command queued : clearings) {
            assertThat(withoutRule(again.command(queued.id())))
                    .as(queued.id())
                    .isEqualTo(withoutRule(queued));
        }
    }

    private static Command clearing(
            final String id,
            final java.util.Set<org.fuin.porelo.planner.store.Fields.Field> named) {
        return new Command.SetFields(
                id,
                "AA1",
                new org.fuin.porelo.planner.store.Fields(named, null, null, null, null),
                Basis.of(BEFORE),
                Recheck.none());
    }

    @Test
    void everyKindOfCommandIsReadBackAsItWasQueued() {
        // Harm: a command read back after a restart writing other changes than those judged.
        final org.fuin.porelo.planner.store.Fields fields =
                new org.fuin.porelo.planner.store.Fields(
                        java.util.Set.of(
                                org.fuin.porelo.planner.store.Fields.Field.SIZE,
                                org.fuin.porelo.planner.store.Fields.Field.RANK),
                        "M",
                        null,
                        null,
                        12);
        final org.fuin.porelo.planner.store.TextEdit text =
                new org.fuin.porelo.planner.store.TextEdit(
                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                        "A title",
                        Map.of(org.fuin.porelo.planner.store.TextEdit.Part.PLAN, "The plan."),
                        java.util.Set.of(org.fuin.porelo.planner.store.TextEdit.Part.FINDINGS),
                        List.of());
        final NewIssue issue =
                new NewIssue(
                        "porelo-lib",
                        "New",
                        "It works.",
                        "S",
                        Worker.MANUAL,
                        null,
                        "High",
                        null,
                        "Ready",
                        List.of(),
                        42,
                        Map.of(
                                TextEdit.Part.PLAN,
                                "1. Build it.\n2. Try it.",
                                TextEdit.Part.COVERS,
                                "All of it."));
        final List<Command> all =
                List.of(
                        close("c1", "AA1"),
                        new Command.SetFields(
                                "c2", "AA1", fields, Basis.of(BEFORE), Recheck.none()),
                        new Command.SetText("c3", "AA1", text, Basis.of(BEFORE), Recheck.none()),
                        new Command.SetBlockers(
                                "c4", "AA1", List.of("AC3"), Basis.of(BEFORE), Recheck.none()),
                        new Command.SetStoryIssues(
                                "c5", "ST1", List.of("AA1"), Basis.of(BEFORE), Recheck.none()),
                        new Command.CorrectLabels(
                                "c6",
                                "porelo-lib",
                                List.of(
                                        new org.fuin.porelo.planner.store.RepositoryWarning.Call(
                                                org.fuin.porelo.planner.store.RepositoryWarning.Call
                                                        .Action.CREATE,
                                                "topic",
                                                "ffffff",
                                                null))),
                        new Command.Comment("c7", "AA1", "Seen."),
                        new Command.CreateIssue("c8", issue, Basis.of(BEFORE), Recheck.none()),
                        new Command.CreateIdea(
                                "c9",
                                new org.fuin.porelo.planner.store.NewIdea(
                                        "Idea", "Gain", "Test", "Medium", List.of(issue)),
                                Basis.of(BEFORE),
                                Recheck.none()),
                        new Command.CreateStory(
                                "c10",
                                new org.fuin.porelo.planner.store.StoryFromIssues(
                                        "Story", "Gain", "Test", "High", List.of("AA1")),
                                Basis.of(BEFORE),
                                Recheck.none()),
                        new Command.AddUnlisted("c11", "AC3", Basis.of(BEFORE), Recheck.none()));
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", all));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        for (final Command queued : all) {
            final Command read = again.command(queued.id());
            assertThat(withoutRule(read)).as(queued.id()).isEqualTo(withoutRule(queued));
        }
        assertThat(again.pending().getFirst().commands())
                .extracting(CommandOutbox.Told::target)
                .as("each names its target")
                .containsExactly(
                        "AA1",
                        "AA1",
                        "AA1",
                        "AA1",
                        "ST1",
                        "porelo-lib",
                        "AA1",
                        "porelo-lib",
                        "porelo-lib",
                        "porelo-lib",
                        "AC3");
    }

    @Test
    void anIdeaWrittenRightBeforeAStopIsToldWrittenWithItsStoryAtTheNextOpen() {
        // Harm: a stop between the write and its keeping leaves no trace of the save, so the
        // report's reader takes it for never sent and makes the idea a second time.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(idea("c1"))));
        outbox.begin(List.of("c1"));
        outbox.done(
                List.of("c1"),
                Map.of(
                        "c1",
                        new org.fuin.porelo.planner.store.CommandOutcome.Created(
                                "porelo-lib#7", List.of("porelo-lib#8"))));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.saved("g1").orElseThrow().items())
                .as("the story made, then its issues")
                .containsExactly("porelo-lib#7", "porelo-lib#8");
    }

    @Test
    void anIdeaKeptWrittenStillTellsItsStoryFirst() {
        // Harm: the keeping that follows the write forgets which story was made.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(idea("c1"))));
        outbox.begin(List.of("c1"));
        outbox.done(
                List.of("c1"),
                Map.of(
                        "c1",
                        new org.fuin.porelo.planner.store.CommandOutcome.Created(
                                "porelo-lib#7", List.of())));

        outbox.keep("g1", "", "r2", List.of("porelo-lib"), Map.of());

        assertThat(outbox.saved("g1").orElseThrow().items())
                .as("the story made, and no repository beside it")
                .containsExactly("porelo-lib#7");
        assertThat(outbox.saved("g1").orElseThrow().revision()).isEqualTo("r2");
    }

    @Test
    void aSaveKeptWrittenForAnotherSourceIsToldToHaveLeft() {
        // Harm: a save of the old repository is taken for one that never came and is sent again to
        // the new one.
        final CommandOutbox outbox = outbox("main");
        outbox.open(ids -> BEFORE);
        outbox.keep("g1", "", "r2", List.of(), Map.of());
        outbox.close();
        final List<String> left = new ArrayList<>();

        final CommandOutbox other = outbox("next");
        other.onLeft(left::addAll);
        other.open(ids -> BEFORE);

        assertThat(left).containsExactly("g1");
    }

    private static Command.CreateIdea idea(final String id) {
        return new Command.CreateIdea(
                id,
                new org.fuin.porelo.planner.store.NewIdea(
                        "Idea", "Gain", "Test", "Medium", List.of()),
                Basis.none(),
                Recheck.none());
    }

    @Test
    void theTextsOfANewIssueLieInTheFileInTheOrderOfTheirNames() throws IOException {
        // Harm: one save is kept as another file at each start of the planner.
        final Map<TextEdit.Part, String> parts = new java.util.EnumMap<>(TextEdit.Part.class);
        for (final TextEdit.Part part : TextEdit.Part.values()) {
            if (part != TextEdit.Part.WHAT_MUST_BE_TRUE && part.isOf(TextEdit.Kind.ISSUE)) {
                parts.put(part, "A text.");
            }
        }
        final org.fuin.porelo.planner.store.NewIssue made =
                new org.fuin.porelo.planner.store.NewIssue(
                        "porelo-lib",
                        "New",
                        "It works.",
                        null,
                        org.fuin.porelo.planner.store.Worker.MANUAL,
                        null,
                        null,
                        null,
                        null,
                        List.of(),
                        null,
                        parts);
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(
                                new Command.CreateIssue(
                                        "c1", made, Basis.none(), Recheck.none()))));

        final List<String> names =
                java.util.regex.Pattern.compile("\"part ([A-Z_]+)\"")
                        .matcher(Files.readString(file()))
                        .results()
                        .map(found -> found.group(1))
                        .toList();

        assertThat(names).as("the texts' names").hasSize(parts.size()).isSorted();
    }

    @Test
    void aStorysSectionsAreQueuedAndReadBackInTheOrderSentWithTheirRemovals() {
        // Harm: a held section edit that comes back from the file in another order, a removal
        // turned into a write of nothing, or sections lost with the restart.
        final Command.SetText text =
                new Command.SetText(
                        "c1",
                        "ST1",
                        new org.fuin.porelo.planner.store.TextEdit(
                                org.fuin.porelo.planner.store.TextEdit.Kind.STORY,
                                null,
                                Map.of(org.fuin.porelo.planner.store.TextEdit.Part.PLAN, "A plan."),
                                java.util.Set.of(
                                        org.fuin.porelo.planner.store.TextEdit.Part.ACCEPTANCE),
                                null,
                                List.of(
                                        new org.fuin.porelo.planner.store.TextEdit.Section(
                                                "The shape", "One window.\r\n\r\nTwo."),
                                        new org.fuin.porelo.planner.store.TextEdit.Section(
                                                "Why", null),
                                        new org.fuin.porelo.planner.store.TextEdit.Section(
                                                "Risks: few", "Few."))),
                        Basis.of(BEFORE),
                        Recheck.none());
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(text)));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(withoutRule(again.command("c1"))).isEqualTo(withoutRule(text));
    }

    @Test
    void aSectionRenameAndParagraphEditsSurviveAnOutboxRestart() {
        // Harm: a queued cleanup loses its heading rename or paragraph changes on restart.
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        null,
                        Map.of(),
                        java.util.Set.of(),
                        null,
                        List.of(new TextEdit.Section("Why", "Chosen.", "Decided")),
                        List.of(
                                new TextEdit.Paragraph("Filed.\r\nStill waiting.", null),
                                new TextEdit.Paragraph("Another note.", "Ready."),
                                new TextEdit.Paragraph("x".repeat(60_000), "Shorter.")));
        final Command.SetText command =
                new Command.SetText("c1", "AA1", edit, Basis.of(BEFORE), Recheck.none());
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(command)));
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(withoutRule(again.command("c1")))
                .as("the entire command survives the file")
                .isEqualTo(withoutRule(command));
    }

    @Test
    void anAnsweredEntrySurvivesAnOutboxRestart() {
        // Harm: after a restart the issue still names as open what the person decided.
        final Command.SetText command =
                new Command.SetText(
                        "c1",
                        "AA1",
                        new TextEdit(
                                TextEdit.Kind.ISSUE,
                                null,
                                Map.of(),
                                java.util.Set.of(),
                                null,
                                List.of(new TextEdit.Section("Operator decisions", "- One.")),
                                List.of(),
                                null,
                                List.of("No language\nis set.", "Which size?")),
                        Basis.of(BEFORE),
                        Recheck.none());
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(command)));
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(withoutRule(again.command("c1"))).isEqualTo(withoutRule(command));
    }

    @Test
    void anAttachmentAddedOrRemovedSurvivesAnOutboxRestart() {
        // Harm: a file uploaded is never linked, or a removal takes another line, after a restart.
        final List<Command> all = new ArrayList<>();
        for (final AttachmentEdit edit :
                List.of(
                        new AttachmentEdit.Add(
                                "https://files.example.org/a/1",
                                "![a.png](https://files.example.org/a/1)"),
                        new AttachmentEdit.Remove(
                                "https://files.example.org/a/2",
                                "- b.mp4 (1.2 MB)\n\n  [b.mp4](https://files.example.org/a/2) ",
                                2))) {
            all.add(
                    new Command.SetText(
                            "c" + all.size(),
                            "AA1",
                            TextEdit.of(TextEdit.Kind.ISSUE, edit),
                            Basis.of(BEFORE),
                            Recheck.none()));
        }
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", all));
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        for (final Command queued : all) {
            assertThat(withoutRule(again.command(queued.id())))
                    .as(queued.id())
                    .isEqualTo(withoutRule(queued));
        }
    }

    @Test
    void aKeptOutboxWithoutRenamesOrParagraphsReadsThemAsNone() throws IOException {
        // Harm: a planner update cannot open a queued edit written before these edit kinds.
        final TextEdit edit =
                new TextEdit(
                        TextEdit.Kind.STORY,
                        null,
                        Map.of(),
                        java.util.Set.of(),
                        null,
                        List.of(new TextEdit.Section("Why", "Chosen.")));
        final Command.SetText command =
                new Command.SetText("c1", "ST1", edit, Basis.of(BEFORE), Recheck.none());
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(command)));
        outbox.close();
        assertThat(Files.readString(file()))
                .as("the kept form has only the original section data")
                .contains("section:Why")
                .doesNotContain("as:", "paragraph:", "attachment");
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(withoutRule(again.command("c1")))
                .as("the old form keeps its meaning")
                .isEqualTo(withoutRule(command));
    }

    @Test
    void aTextEditWritingNoPartIsQueuedAndReadBackAsItWasQueued() {
        // Harm: a rename, or the removal of a part alone, that can never be saved at all.
        final List<Command> all =
                List.of(
                        new Command.SetText(
                                "c1",
                                "AA1",
                                new org.fuin.porelo.planner.store.TextEdit(
                                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                        "A new title",
                                        Map.of(),
                                        java.util.Set.of(),
                                        null),
                                Basis.of(BEFORE),
                                Recheck.none()),
                        new Command.SetText(
                                "c2",
                                "AA1",
                                new org.fuin.porelo.planner.store.TextEdit(
                                        org.fuin.porelo.planner.store.TextEdit.Kind.ISSUE,
                                        null,
                                        Map.of(),
                                        java.util.Set.of(
                                                org.fuin.porelo.planner.store.TextEdit.Part
                                                        .FINDINGS),
                                        null),
                                Basis.of(BEFORE),
                                Recheck.none()));
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", all));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        for (final Command queued : all) {
            assertThat(withoutRule(again.command(queued.id())))
                    .as(queued.id())
                    .isEqualTo(withoutRule(queued));
        }
    }

    /** A command's data without its rule, which is code and never kept. */
    private static String withoutRule(final Command command) {
        return command.toString()
                .replaceAll(
                        "recheck=Recheck\\[needs=\\[[^\\]]*\\], from=\\[[^\\]]*\\], rule=[^\\]]*\\]",
                        "");
    }

    @Test
    void aSyncFailureAfterTheMoveKeepsMemoryWithTheFileAndSaysTheGroupMayStand() {
        // Harm: a group told "not queued" that the file holds, so it is run after a restart while
        // the caller made the save again.
        final PrivateFiles files = PrivateFiles.ofSystem();
        final AtomicInteger syncs = new AtomicInteger();
        final DurableFile unsynced =
                new DurableFile(
                        files,
                        (written, target) ->
                                Files.move(
                                        written,
                                        target,
                                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                        java.nio.file.StandardCopyOption.REPLACE_EXISTING),
                        dir -> {
                            if (syncs.incrementAndGet() == 1) {
                                throw new IOException("the disk did not answer");
                            }
                        });
        final CommandOutbox outbox =
                new CommandOutbox(
                        environment(), directory, "planning", "porelo-lib", "main", unsynced);
        outbox.open(ids -> BEFORE);

        assertThatThrownBy(
                        () ->
                                outbox.enqueue(
                                        new CommandGroup(
                                                "g1", List.of(move("c1", "AA1", "Building")))))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("SavesUnavailable");
                            assertThat(refused.parameters())
                                    .as("what may stand is never told as unsaved")
                                    .containsEntry("project", "planning")
                                    .containsEntry("nothingSaved", false);
                        })
                .hasMessageContaining("may stand");

        assertThat(state(outbox, "c1")).as("memory follows the file").isEqualTo(State.QUEUED);
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(state(again, "c1")).as("the file holds it").isEqualTo(State.QUEUED);
    }

    @Test
    void aCommandResumedAndThenRefusedIsHeldNeverToldUnwritten() {
        // Harm: a command that may stand in part from before the restart told as never written,
        // so the owner account sends it again over what it wrote.
        begunAndStopped(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        final CommandOutbox again = outbox();
        assertThat(again.open(ids -> BEFORE)).containsEntry("c1", State.QUEUED);
        again.begin("c1");

        assertThat(again.refused("c1", new StoreException.Changed(List.of("AA1")), false, BEFORE))
                .isEqualTo(State.HELD);
    }

    @Test
    void aConflictKeepsItsPlacesForTheOwnerAccountAndHoldsTheTail() {
        // Harm: the owner account told of a conflict without where it lies, or a tail written after
        // it.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE", "FIELD:Size"));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        final List<CommandOutbox.Told> told = again.told("g1");
        assertThat(told.getFirst().state()).isEqualTo(State.REFUSED);
        assertThat(told.getFirst().places()).containsExactly("STATE", "FIELD:Size");
        assertThat(told.get(1).state()).isEqualTo(State.HELD);
    }

    @Test
    void aCommandBegunBeforeAStopThatMeetsAConflictIsHeldNotRefused() {
        // Harm: a change that may stand from before the stop told as surely not written.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin("c1");
        first.close();
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        assertThat(outbox.resumed("c1")).isTrue();
        outbox.begin("c1");

        outbox.end(
                List.of(
                        new CommandOutbox.Failed(
                                "c1",
                                new StoreException.Changed(List.of("AA1")),
                                false,
                                false,
                                List.of("STATE"),
                                "AA1",
                                CommandOutbox.Looked.NOT)),
                List.of(),
                BEFORE);

        assertThat(state(outbox, "c1")).isEqualTo(State.HELD);
        assertThat(outbox.told("g1").getFirst().places()).containsExactly("STATE");
    }

    @Test
    void onlyAHeldGroupIsDroppedOrResentAndOneOfAnotherSourceIsNeverResent() {
        // Harm: a waiting save dropped unseen, or a save judged on one branch sent to another.
        final CommandOutbox outbox = outbox("main");
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        assertThatThrownBy(() -> outbox.drop("g1")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> outbox.resend("g1")).isInstanceOf(IllegalStateException.class);
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.resend("g1");
        assertThat(state(outbox, "c1")).as("waits again").isEqualTo(State.QUEUED);
        assertThat(outbox.command("c1").basis())
                .as("with the versions it was judged on")
                .isEqualTo(Basis.of(BEFORE));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();

        final CommandOutbox other = outbox("feature");
        other.open(ids -> BEFORE);
        assertThatThrownBy(() -> other.resend("g1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("porelo-lib on main");
        other.drop("g1");
        assertThat(other.pending()).as("dropped").isEmpty();
    }

    @Test
    void aGroupWrittenWholeIsForgottenInMemoryToo() {
        // Harm: memory growing with every save, and a command run again from memory once its group
        // left the file.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        outbox.done("c1");

        assertThatThrownBy(() -> outbox.command("c1")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anOpenReadsTheBoardOnlyWhenACommandWasBegun() {
        // Harm: every project open paying a whole board read, though nothing was begun.
        final AtomicInteger reads = new AtomicInteger();
        final CommandOutbox first = outbox();
        first.open(
                ids -> {
                    reads.incrementAndGet();
                    return BEFORE;
                });
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        final CommandOutbox waiting = outbox();
        waiting.open(
                ids -> {
                    reads.incrementAndGet();
                    return BEFORE;
                });
        waiting.close();
        assertThat(reads).as("nothing begun, nothing read").hasValue(0);

        begunAndStopped(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        final CommandOutbox begun = outbox();
        begun.open(
                ids -> {
                    reads.incrementAndGet();
                    return BEFORE;
                });
        assertThat(reads).as("one read for the begun command").hasValue(1);
    }

    @Test
    void anOpenSettlesCommandsBegunTogetherFromAReadOfTheItemsTheyName() {
        // Harm: a command written before a stop held against a board copy taken before the write,
        // and the commands begun beside it held with it, so nothing of the group runs again.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AC3", "Building"))));
        first.begin(List.of("c1", "c2"));
        first.close();
        final List<java.util.Set<String>> asked = new ArrayList<>();
        final Board written =
                board(
                        issue("AA1", "Building", List.of("AB2")),
                        issue("AB2", "Ready", List.of()),
                        issue("AC3", "Ready", List.of()));

        final Map<String, State> settled =
                outbox().open(
                                ids -> {
                                    asked.add(ids);
                                    return written;
                                });

        assertThat(asked).as("one read at open").hasSize(1);
        assertThat(asked.getFirst())
                .as("the items the begun commands name, read by name")
                .contains("AA1", "AC3");
        assertThat(settled)
                .as("the one written before the stop is done, the other waits again")
                .containsEntry("c1", State.DONE)
                .containsEntry("c2", State.QUEUED);
    }

    @Test
    void aGroupHeldByTheRepairAtOpenWaitsForTheOwnerAccountWithItsReason() {
        // Harm: a group the run's pending mark names sent again by itself, though its run halted.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.begin("c1");
        outbox.done("c1");

        outbox.hold("g1", new StoreException.Changed(List.of("AB2")));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.told("g1"))
                .extracting(CommandOutbox.Told::state)
                .containsExactly(State.DONE, State.HELD);
        assertThat(again.told("g1").get(1).why()).isNotNull();
        assertThat(again.waiting()).as("never run by itself").isEmpty();
    }

    @Test
    void aRunsGroupKeepsItsStoryAndIsNeverSentAgainByTheOwnerAccount() {
        // Harm: a run's save sent again behind its halt, so the story moves while its run stopped.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.settles("g1")).as("kept in the file").isTrue();
        assertThat(again.pending().getFirst().settles()).isTrue();
        assertThatThrownBy(() -> again.resend("g1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("settled by the run");
    }

    /** Runs whose kept event is saved again at the first resave, or refused as given. */
    private static final class Resaves implements org.fuin.porelo.planner.core.RefusedEventResave {
        boolean kept = true;
        @org.jspecify.annotations.Nullable RuntimeException refusal;

        @Override
        public boolean resavable(final String group) {
            return kept;
        }

        @Override
        public Board resave(final String group) {
            final RuntimeException refused = refusal;
            if (refused != null) {
                throw refused;
            }
            kept = false;
            return BEFORE;
        }
    }

    private static OutboxResave resaves(final Resaves runs, final CommandOutbox outbox) {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return BEFORE;
                    }

                    @Override
                    public Board refresh() {
                        return BEFORE;
                    }
                };
        return new OutboxResave(
                runs, new OutboxHeldSaves(outbox, new CommandRunner(outbox, store)));
    }

    @Test
    void aRunsGroupRefusedBeforeWritingLeavesTheOutboxOnceItsEndIsSavedAgain() {
        // Harm: a run's refused group kept in the outbox after its event was saved again, shown
        // to the owner account as a save still waiting, or kept while the run still needs it.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building")),
                        true));
        outbox.begin("c1");
        outbox.refused("c1", new StoreException.NotSavable("AA1", "failed"), false, null);
        final Resaves runs = new Resaves();
        final OutboxResave resaves = resaves(runs, outbox);
        runs.refusal = new StoreException.Busy("porelo-lib");

        assertThatThrownBy(() -> resaves.resave("g1")).isSameAs(runs.refusal);
        assertThat(outbox.refusedUnwritten("g1"))
                .as("kept while the run keeps the event under it")
                .isTrue();

        runs.refusal = null;
        assertThat(resaves.resave("g1")).as("the board").isSameAs(BEFORE);
        assertThat(outbox.pending()).as("the group left the outbox").isEmpty();
    }

    @Test
    void aRunsGroupThatMayStandInPartStaysInTheOutbox() {
        // Harm: a group that may have written in part dropped unseen, so the owner account never
        // learns what of it stands.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true));
        outbox.begin("c1");
        outbox.refused("c1", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        final Resaves runs = new Resaves();
        runs.kept = false;
        runs.refusal = WorkRefusal.runChanged("ST1", "No event is kept.");

        assertThatThrownBy(() -> resaves(runs, outbox).resave("g1"))
                .isInstanceOf(WorkRefusal.class);
        assertThat(outbox.pending()).extracting(CommandOutbox.Group::id).containsExactly("g1");
    }

    @Test
    void onlyAWriteTheTrackerDidNotTellIsKeptUntoldWithItsBeginAndAFormerTryIsTold()
            throws IOException {
        // Harm: a part the tracker told written is judged as a write it did not tell and sent
        // again on its own; a create's look has no begin to search from and takes an older issue
        // of the title for the try's; or a try kept before begins were kept is taken as untold
        // and its create made a second time.
        final Ticking clock = new Ticking();
        final CommandOutbox outbox = timed(clock);
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.begin("c1");
        outbox.refused(
                "c1",
                new StoreException.PartlySaved("porelo-lib", List.of(), "the tracker did not say"),
                true,
                null,
                true);
        outbox.begin("c2");
        outbox.refused(
                "c2",
                new StoreException.PartlySaved("porelo-lib", List.of(), "the tracker wrote part"),
                true,
                null);
        outbox.close();

        final CommandOutbox again = timed(clock);
        again.open(ids -> BEFORE);
        assertThat(again.tries("g1"))
                .as("untold, with when its write began")
                .singleElement()
                .satisfies(
                        tried -> {
                            assertThat(tried.untold()).isTrue();
                            assertThat(tried.begins()).isTrue();
                            assertThat(tried.begun()).isBefore(tried.at());
                        });
        assertThat(again.tries("g2"))
                .as("a part told written is no untold try")
                .singleElement()
                .satisfies(
                        tried -> {
                            assertThat(tried.why().name()).isEqualTo("PartlySaved");
                            assertThat(tried.untold()).isFalse();
                        });
        again.close();

        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 8);
        begunless(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));
        final CommandOutbox upgraded = timed(clock);
        upgraded.open(ids -> BEFORE);
        assertThat(upgraded.tries("g1"))
                .as("a try of form 8 is told, its begin not known")
                .singleElement()
                .satisfies(
                        tried -> {
                            assertThat(tried.untold()).isFalse();
                            assertThat(tried.begins()).isFalse();
                        });
        upgraded.close();
        assertThat(Files.readString(file()))
                .as("written in the new form")
                .contains("\"format\":17", "\"untold\":false");
    }

    @Test
    void everyTryOfAHeldGroupIsKeptWithItsTimeAndResultAcrossAResendAndARestart() {
        // Harm: the person cannot tell how often and when a held save was tried, because a resend
        // overwrites the try before it or a restart forgets it.
        final Ticking clock = new Ticking();
        final CommandOutbox outbox = timed(clock);
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.begin("c1");
        outbox.done("c1");
        outbox.begin("c2");
        outbox.conflict("c2", List.of("STATE"));
        outbox.resend("g1");
        outbox.begin("c2");
        outbox.refused("c2", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        outbox.resend("g1");
        outbox.begin("c2");
        outbox.requeue("c2");
        outbox.hold("g1", new StoreException.Busy("porelo-lib"));
        outbox.close();

        final CommandOutbox again = timed(clock);
        again.open(ids -> BEFORE);
        // The clock is read once at each begin, for the try's begin, and once at each end: c1's
        // begin reads START, so c2's three tries begin at +1, +3 and +5 and end at +2, +4 and +6.
        assertThat(again.tries("g1"))
                .extracting(
                        CommandOutbox.Try::at, CommandOutbox.Try::result, each -> each.why().name())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                START.plusSeconds(2), State.REFUSED, "Changed"),
                        org.assertj.core.groups.Tuple.tuple(
                                START.plusSeconds(4), State.HELD, "Unreachable"),
                        org.assertj.core.groups.Tuple.tuple(
                                START.plusSeconds(6), State.HELD, "Busy"));
        assertThat(again.tries("g1"))
                .as("each try ended by its write keeps when that write began")
                .extracting(CommandOutbox.Try::begun)
                .startsWith(START.plusSeconds(1), START.plusSeconds(3));
        assertThat(again.tries("g1").getFirst().why().places())
                .as("the try keeps its own reason")
                .containsExactly("STATE");
        assertThat(again.told("g1"))
                .extracting(CommandOutbox.Told::state)
                .containsExactly(State.DONE, State.HELD);
    }

    @Test
    void resendsOfOneRefusedGroupKeepOnlyTheNewestTriesAndALaterRefusalIsStillRecorded()
            throws IOException {
        // Harm: resends of one refused save, each with the forge's longest answer, grow the file
        // into the reserve, so a later refusal of another save can no longer be recorded.
        final Ticking clock = new Ticking();
        final CommandOutbox outbox = timed(clock);
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        outbox.refused("c1", loud(), false, null);
        final Instant first = outbox.tries("g1").getFirst().at();
        outbox.resend("g1");
        for (int i = 0; i < CommandOutbox.MOST_TRIES + 20; i++) {
            outbox.begin("c1");
            outbox.refused("c1", loud(), false, null);
            outbox.resend("g1");
        }
        outbox.begin("c1");
        outbox.refused("c1", loud(), false, null);

        assertThat(outbox.tries("g1"))
                .as("only the newest tries")
                .hasSize(CommandOutbox.MOST_TRIES)
                .allSatisfy(each -> assertThat(each.at()).isAfter(first))
                .isSortedAccordingTo(java.util.Comparator.comparing(CommandOutbox.Try::at));
        assertThat(Files.size(file()))
                .as("the reserve whole")
                .isLessThanOrEqualTo(CommandOutbox.MOST - CommandOutbox.RESERVE);
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.hold("g2", loud());
        assertThat(outbox.tries("g2")).as("a later refusal recorded").hasSize(1);
        outbox.close();
        final CommandOutbox again = timed(clock);
        again.open(ids -> BEFORE);
        assertThat(again.tries("g1")).hasSize(CommandOutbox.MOST_TRIES);
    }

    private static StoreException loud() {
        return new StoreException.Busy("porelo-lib")
                .answered(
                        org.fuin.porelo.planner.store.ForgeAnswer.of(
                                503,
                                "\\"
                                        .repeat(
                                                2
                                                        * org.fuin.porelo.planner.store.ForgeAnswer
                                                                .MOST_BYTES),
                                List.of(),
                                "C0DE:1234:ABCD",
                                List.of()));
    }

    @Test
    void aTryCutByAStopEndsHeldWhenTheRepairAtOpenHoldsIt() {
        // Harm: a save tried just before the planner stopped shows fewer tries than were made.
        begunAndStopped(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        final Board moved = with(BEFORE, issue("AA1", "Review", List.of("AB2")));

        final CommandOutbox again = timed(Clock.fixed(START, ZoneOffset.UTC));
        again.open(ids -> moved);

        assertThat(again.tries("g1"))
                .as("one try, ended at the command begun")
                .extracting(
                        CommandOutbox.Try::at, CommandOutbox.Try::result, each -> each.why().name())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(START, State.HELD, "Changed"));
    }

    @Test
    void aTasksGroupKeepsItsCallerAcrossARestartAndAForgedCallerIsRefused() throws IOException {
        // Harm: a task's save resumed after a restart written as the window's, or a name the
        // task never had written to the tracker from the file.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                        .by("task:walk357:coord"));
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.caller("g1")).isEqualTo("task:walk357:coord");
        assertThat(again.caller("g2")).as("the window's").isEmpty();
        again.close();

        final String good = Files.readString(file());
        Files.writeString(file(), good.replace("task:walk357:coord", "task:walk357:coord x"));
        assertThatThrownBy(() -> outbox().open(ids -> BEFORE)).isInstanceOf(WorkRefusal.class);
    }

    @Test
    void anOutboxOfTheFormerFormReadsWithNoTriesAndIsWrittenInTheNewForm() throws IOException {
        // Harm: saves held by the planner before an update refused or lost by the updated one.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();
        final String text = Files.readString(file());
        assertThat(text).as("a try kept").contains("\"tries\":[{");
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(text);
        former.put("format", 1);
        former.remove("recordsDue");
        planless(former);
        former.get("entries")
                .values()
                .forEach(
                        each -> {
                            ((tools.jackson.databind.node.ObjectNode) each).remove("tries");
                            ((tools.jackson.databind.node.ObjectNode) each).remove("caller");
                            ((tools.jackson.databind.node.ObjectNode) each).remove("notBefore");
                        });
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));
        assertThat(Files.readString(file())).as("the former form").doesNotContain("\"tries\"");

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.tries("g1")).as("no tries").isEmpty();
        assertThat(again.told("g1"))
                .extracting(CommandOutbox.Told::state)
                .containsExactly(State.REFUSED);
        assertThat(Files.readString(file()))
                .as("written in the new form")
                .contains("\"format\":17", "\"tries\":[]", "\"caller\":\"\"", "\"recordsDue\":[]");
    }

    @Test
    void aMoveKeepsWhereItLeavesItsIssueAcrossARestartAndOneWrittenBeforeKeptNone()
            throws IOException {
        // Harm: a move that leaves an issue closed under its new state judged by its state alone
        // after a restart; or a file written before landings were kept refused as unreadable.
        final Writes.Landing stays = new Writes.Landing(false, false);
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(
                                new Command.Write(
                                        "c1",
                                        "AA1",
                                        new Writes(
                                                Map.of("AA1", "Building"),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of("AA1", stays)),
                                        Basis.of(BEFORE),
                                        Recheck.none()))));
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.pending().getFirst().commands().getFirst().changes().landings())
                .as("kept")
                .containsEntry("AA1", stays);
        final CommandOutbox.Told told = again.pending().getFirst().commands().getFirst();
        final CommandOutbox.Entry entry =
                new CommandOutbox.Entry(
                        "g1",
                        "c1",
                        "write",
                        "AA1",
                        Map.of(),
                        told.changes(),
                        State.QUEUED,
                        CommandOutbox.Why.NONE,
                        false,
                        false,
                        "",
                        List.of());
        assertThat(((Command.Write) CommandOutbox.command(entry)).writes().landings())
                .as("given back to the command")
                .containsEntry("AA1", stays);
        again.close();

        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.get("entries")
                .values()
                .forEach(
                        each ->
                                ((tools.jackson.databind.node.ObjectNode) each.get("changes"))
                                        .remove("landings"));
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));
        assertThat(Files.readString(file())).as("the former form").doesNotContain("landings");

        final CommandOutbox older = outbox();
        older.open(ids -> BEFORE);

        assertThat(older.pending().getFirst().commands().getFirst().changes().landings())
                .as("none kept")
                .isEmpty();
    }

    @Test
    void aTryWithoutAnEndOrWithAReasonOutOfPlaceIsRefused() throws IOException {
        // Harm: a forged try shown to the person as one the planner made.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();
        final String good = Files.readString(file());
        final String result = "\"result\":\"REFUSED\"";
        assertThat(good).contains(result);

        final tools.jackson.databind.node.ObjectNode done =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(good);
        ((tools.jackson.databind.node.ArrayNode) done.get("entries").get(0).get("tries"))
                .set(
                        0,
                        WorkRecord.JSON.valueToTree(
                                new CommandOutbox.Try(
                                        START,
                                        State.DONE,
                                        CommandOutbox.Why.NONE,
                                        CommandOutbox.Answer.NONE)));

        for (final String text :
                List.of(
                        good.replace(result, "\"result\":\"QUEUED\""),
                        good.replace(result, "\"result\":\"DONE\""),
                        WorkRecord.JSON.writeValueAsString(done),
                        good.replace("\"at\":\"", "\"at\":\"then"))) {
            assertThat(text).as("forged").isNotEqualTo(good);
            Files.writeString(file(), text);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(text)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aGroupQueuedAtTheBoundStillKeepsTheReserveWholeAfterItsLongestHoldAndAnswerAndReopens()
            throws IOException {
        // Harm: a save queued near the cap whose hold, with its try, eats into the reserve, so
        // later ends and holds of other saves can no longer be written.
        final CommandOutbox probe = outbox();
        probe.open(ids -> BEFORE);
        probe.enqueue(new CommandGroup("g1", List.of(new Command.Comment("c1", "AA1", "x"))));
        final int base =
                CommandOutbox.worst(
                                WorkRecord.JSON.readValue(
                                        Files.readAllBytes(file()), CommandOutbox.Document.class))
                        - 1;
        probe.unqueue("g1");
        final String large = "x".repeat(CommandOutbox.MOST - CommandOutbox.RESERVE - base);
        probe.enqueue(new CommandGroup("g1", List.of(new Command.Comment("c1", "AA1", large))));
        assertThatThrownBy(
                        () ->
                                probe.enqueue(
                                        new CommandGroup(
                                                "g2",
                                                List.of(new Command.Comment("c2", "AB2", "")))))
                .as("the bound is reached")
                .isInstanceOf(WorkRefusal.class);

        probe.hold(
                "g1",
                new StoreException.Busy("😀".repeat(CommandOutbox.MOST_SUBJECT))
                        .answered(
                                org.fuin.porelo.planner.store.ForgeAnswer.of(
                                        503,
                                        "\\"
                                                .repeat(
                                                        2
                                                                * org.fuin.porelo.planner.store
                                                                        .ForgeAnswer.MOST_BYTES),
                                        List.of(),
                                        "C0DE:1234:ABCD",
                                        List.of())));

        assertThat(Files.size(file()))
                .as("the reserve whole")
                .isLessThanOrEqualTo(CommandOutbox.MOST - CommandOutbox.RESERVE);
        probe.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.tries("g1"))
                .extracting(CommandOutbox.Try::result)
                .containsExactly(State.HELD);
    }

    @Test
    void aTryKeepsTheForgesAnswerThatRefusedItAcrossARestart() {
        // Harm: the person cannot see what GitHub answered when it refused a save, or the answer
        // of one try is shown for another.
        final CommandOutbox outbox = timed(new Ticking());
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        final org.fuin.porelo.planner.store.ForgeAnswer answer =
                org.fuin.porelo.planner.store.ForgeAnswer.of(
                        422, "Validation Failed", List.of(), "C0DE:1234:ABCD", List.of());
        outbox.refused(
                "c1",
                new StoreException.Unreachable("porelo-lib", "refused").answered(answer),
                true,
                null);
        outbox.resend("g1");
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.tries("g1"))
                .extracting(CommandOutbox.Try::answer)
                .containsExactly(
                        new CommandOutbox.Answer(422, "Validation Failed", "C0DE:1234:ABCD"),
                        CommandOutbox.Answer.NONE);
    }

    @Test
    void anOutboxOfTheSecondFormReadsItsTriesWithNoAnswerAndAForgedAnswerIsRefused()
            throws IOException {
        // Harm: saves held by the planner before an update refused or lost by the updated one, or
        // a forged answer shown as the forge's.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin("c1");
        outbox.conflict("c1", List.of("STATE"));
        outbox.close();
        final String good = Files.readString(file());
        final tools.jackson.databind.node.ObjectNode second =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(good);
        second.put("format", 2);
        second.remove("recordsDue");
        planless(second);
        second.get("entries")
                .values()
                .forEach(
                        each -> {
                            ((tools.jackson.databind.node.ObjectNode) each).remove("caller");
                            ((tools.jackson.databind.node.ObjectNode) each).remove("notBefore");
                        });
        second.get("entries")
                .values()
                .forEach(
                        each ->
                                each.get("tries")
                                        .values()
                                        .forEach(
                                                tried ->
                                                        ((tools.jackson.databind.node.ObjectNode)
                                                                        tried)
                                                                .remove("answer")));
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(second));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.tries("g1"))
                .extracting(CommandOutbox.Try::answer)
                .containsExactly(CommandOutbox.Answer.NONE);
        again.close();

        final String text = Files.readString(file());
        assertThat(text).as("written in the new form").contains("\"format\":17");
        for (final String forged :
                List.of(
                        text.replace("\"format\":17", "\"format\":2"),
                        text.replace(
                                "\"answer\":{\"status\":0,\"text\":\"\"",
                                "\"answer\":{\"status\":0,\"text\":\"\\u0007\""),
                        text.replace("\"answer\":{\"status\":0", "\"answer\":{\"status\":1000"),
                        text.replace(
                                "\"answer\":{\"status\":0,\"text\":\"\"",
                                "\"answer\":{\"status\":0,\"text\":\""
                                        + "x"
                                                .repeat(
                                                        org.fuin.porelo.planner.store.ForgeAnswer
                                                                        .MOST_BYTES
                                                                + 1)
                                        + "\""),
                        text.replace("\"requestId\":\"\"", "\"requestId\":\"a b\""))) {
            assertThat(forged).as("forged").isNotEqualTo(text);
            Files.writeString(file(), forged);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(forged)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    /** A task's group whose one command stands written, its record due with what it made. */
    private void doneUnrecorded() {
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                        .by("task:walk357:coord"));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        first.begin("c1");
        first.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AD4", List.of("AE5"))));
        assertThat(first.pending())
                .as("a group kept only for its record is no held or waiting save")
                .extracting(CommandOutbox.Group::id)
                .containsExactly("g2");
        first.close();
    }

    @Test
    void aTasksCommandWrittenButNotRecordedIsHandedOnAtEveryOpenUntilRecordedThenNever()
            throws IOException {
        // Harm: a task's change that stands in the tracker with no record naming the task after
        // a stop, or one named again at every start.
        doneUnrecorded();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        final List<CommandOutbox.Unnamed> due = again.unnamed();
        assertThat(due).extracting(found -> found.command().id()).containsExactly("c1");
        assertThat(due.getFirst().caller()).isEqualTo("task:walk357:coord");
        assertThat(due.getFirst().created())
                .as("what the create made, for its record")
                .isEqualTo(new CommandOutcome.Created("AD4", List.of("AE5")));
        again.close();

        final CommandOutbox unnamed = outbox();
        unnamed.open(ids -> BEFORE);
        assertThat(unnamed.unnamed())
                .as("still due after a start that did not name it")
                .extracting(found -> found.command().id())
                .containsExactly("c1");
        unnamed.recorded(List.of("c1"));
        unnamed.close();

        final CommandOutbox named = outbox();
        named.open(ids -> BEFORE);
        assertThat(named.unnamed()).as("never handed on once named").isEmpty();
        assertThat(named.pending()).extracting(CommandOutbox.Group::id).containsExactly("g2");
        named.close();
        assertThat(Files.readString(file()))
                .as("the written group left the file")
                .doesNotContain("\"id\":\"c1\"");
    }

    @Test
    void theCommentsNamingATaskAreQueuedAsItsMarkGoesAndOnce() {
        // Harm: a stop between the two loses the comment, or has the next start queue it again.
        doneUnrecorded();
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        final CommandGroup comments =
                new CommandGroup("n1", List.of(new Command.Comment("n1/0", "AD4", "By a task")));

        assertThat(outbox.recorded(List.of("c1"), comments)).isTrue();
        assertThat(outbox.recorded(List.of("c1"), comments)).as("no mark is left").isFalse();
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.unnamed()).isEmpty();
        assertThat(again.waiting()).containsExactly("g2", "n1");
        assertThat(again.left("n1", false))
                .containsExactly(new Command.Comment("n1/0", "AD4", "By a task"));
    }

    @Test
    void aRecordDueOfNoTasksWrittenCommandIsRefused() throws IOException {
        // Harm: a forged file that has the tracker name a task on a change it never made.
        doneUnrecorded();
        final String good = Files.readString(file());
        final String mark = "{\"id\":\"c1\",\"made\":\"AD4\",\"issues\":[\"AE5\"]}";
        assertThat(good).as("the mark kept").contains(mark);
        assertThat(good).as("the task that made it").contains("\"caller\":\"task:walk357:coord\"");

        for (final String forged :
                List.of(
                        good.replace(mark, "{\"id\":\"c2\",\"made\":\"AD4\",\"issues\":[]}"),
                        good.replace(mark, mark + "," + mark),
                        good.replace(mark, "{\"id\":\"c1\",\"made\":\"\",\"issues\":[\"AE5\"]}"),
                        good.replace(mark, "{\"id\":\"c1\",\"made\":\"A D4\",\"issues\":[]}"),
                        good.replace("\"caller\":\"task:walk357:coord\"", "\"caller\":\"\""))) {
            assertThat(forged).as("forged").isNotEqualTo(good);
            Files.writeString(file(), forged);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(forged)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void droppingAHeldTasksGroupWithARecordDueLeavesAFileThatOpensAndHandsNothingOn() {
        // Harm: a dropped group whose record due stays behind, so the next open refuses the file
        // and the project can no longer save, or names a change the owner account gave up.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building")))
                        .by("task:walk357:coord"));
        first.begin("c1");
        first.done(List.of("c1"), Map.of());
        first.hold("g1", new StoreException.Busy("porelo-lib"));
        first.drop("g1");
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.unnamed()).as("nothing handed on").isEmpty();
        assertThat(again.pending()).as("nothing kept").isEmpty();
    }

    @Test
    void aFileWithARecordDueOpenedForAnotherBranchOpensWithoutItsMarks() throws IOException {
        // Harm: a mark of another source's command kept, so this source names a task on an item
        // it never wrote, or the file is refused at its next open.
        doneUnrecorded();

        final CommandOutbox other = outbox("feature");
        other.open(ids -> BEFORE);
        assertThat(other.unnamed()).as("nothing handed on here").isEmpty();
        other.close();

        assertThat(
                        WorkRecord.JSON
                                .readValue(Files.readAllBytes(file()), CommandOutbox.Document.class)
                                .recordsDue())
                .as("the marks are gone")
                .isEmpty();
        final CommandOutbox reopened = outbox("feature");
        reopened.open(ids -> BEFORE);
        assertThat(reopened.unnamed()).as("still nothing handed on").isEmpty();
    }

    @Test
    void aTasksCommandSettledDoneByTheBoardAfterARefusalIsHandedOnAtTheNextOpen() {
        // Harm: a task's change that stands in the tracker after a refused call is never named,
        // because the planner stopped before the record of it.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                        .by("task:walk357:coord"));
        first.begin("c1");
        final State state =
                first.refused(
                        "c1",
                        new StoreException.Unreachable("porelo-lib", "timed out"),
                        true,
                        board(
                                issue("AA1", "Building", List.of("AB2")),
                                issue("AB2", "Ready", List.of()),
                                issue("AC3", "Ready", List.of())));
        assertThat(state).as("the board shows it").isEqualTo(State.DONE);
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.unnamed())
                .as("its record handed on")
                .extracting(found -> found.caller() + ":" + found.command().id())
                .containsExactly("task:walk357:coord:c1");
        assertThat(again.pending()).as("no held or waiting save").isEmpty();
    }

    @Test
    void aFileOfForm4WithACallerOpensAndIsWrittenInTheNewForm() throws IOException {
        // Harm: a planner that kept a task's save in the form before the marks cannot open its
        // outbox after the update, or loses the task's name on it.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                        .by("task:walk357:coord"));
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        assertThat(former.get("format").asInt()).as("written in this form").isEqualTo(17);
        former.put("format", 4);
        former.remove("recordsDue");
        planless(former);
        former.get("entries")
                .values()
                .forEach(
                        each ->
                                ((tools.jackson.databind.node.ObjectNode) each)
                                        .remove("notBefore"));
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.caller("g1")).as("the task kept").isEqualTo("task:walk357:coord");
        assertThat(again.waiting()).containsExactly("g1");
        final CommandOutbox.Document written =
                WorkRecord.JSON.readValue(Files.readAllBytes(file()), CommandOutbox.Document.class);
        assertThat(written.format()).as("written in the new form").isEqualTo(17);
        assertThat(written.recordsDue()).as("with no record due").isEmpty();
        assertThat(Files.readString(file())).contains("\"recordsDue\":[]");
    }

    /** Every kind of a stage's result, one with every value and the stage's figures. */
    private static List<Command.SaveResult> results() {
        final org.fuin.porelo.planner.store.StageResult full =
                new org.fuin.porelo.planner.store.StageResult(
                        org.fuin.porelo.planner.store.StageResult.Kind.ANALYSIS,
                        List.of(
                                new org.fuin.porelo.planner.store.StageResult.ForIssue(
                                        "AA1",
                                        "Ready",
                                        "Building",
                                        "1. Read.\n2. Write.",
                                        "M",
                                        "Two modules.",
                                        60,
                                        List.of("One line", "Another"),
                                        List.of("A finding"))));
        final org.fuin.porelo.planner.store.StageResult estimate =
                new org.fuin.porelo.planner.store.StageResult(
                        org.fuin.porelo.planner.store.StageResult.Kind.ESTIMATE,
                        List.of(
                                new org.fuin.porelo.planner.store.StageResult.ForIssue(
                                        "AB2",
                                        "Ready",
                                        "Building",
                                        null,
                                        "S",
                                        "One file.",
                                        30,
                                        List.of(),
                                        List.of())));
        final org.fuin.porelo.planner.store.StageResult verdict =
                new org.fuin.porelo.planner.store.StageResult(
                        org.fuin.porelo.planner.store.StageResult.Kind.READINESS,
                        List.of(),
                        List.of(
                                new org.fuin.porelo.planner.store.StageResult.Verdict(
                                        "AC3", "Ready", "Ready", "It names no plan")));
        return List.of(
                new Command.SaveResult(
                        "r/0",
                        "AA1",
                        full,
                        new org.fuin.porelo.planner.store.StageEntry(
                                "k1",
                                "plan",
                                "ok",
                                "agent",
                                "a model",
                                "high",
                                12.5,
                                1,
                                Map.of("a model input", 7L, "a model output", 8L)),
                        new org.fuin.porelo.planner.store.Basis(
                                Map.of("AA1", new org.fuin.porelo.planner.store.Version("v1"))),
                        Recheck.none(),
                        Map.of("Plan", "", "Size", "M")),
                new Command.SaveResult("r/1", "AB2", estimate, null, Basis.none(), Recheck.none()),
                new Command.SaveResult("r/2", "AC3", verdict, null, Basis.none(), Recheck.none()));
    }

    @Test
    void aStagesResultIsReadBackAfterAStopAsItWasQueued() {
        // Harm: a result sent after a stop loses its plan, a finding or the stage's minutes, or is
        // written over an edit since its version is gone.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("r", List.copyOf(results()), true));
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.waiting()).as("the group waits").containsExactly("r");
        assertThat(again.left("r", false))
                .as("each result with its stage's figures and the parts it writes over")
                .extracting(
                        command -> ((Command.SaveResult) command).issue(),
                        command -> ((Command.SaveResult) command).result(),
                        command -> ((Command.SaveResult) command).stage(),
                        command -> ((Command.SaveResult) command).basis(),
                        command -> ((Command.SaveResult) command).stood())
                .containsExactlyElementsOf(
                        results().stream()
                                .map(
                                        each ->
                                                org.assertj.core.groups.Tuple.tuple(
                                                        each.issue(),
                                                        each.result(),
                                                        each.stage(),
                                                        each.basis(),
                                                        each.stood()))
                                .toList());
    }

    @Test
    void aRunsFiguresAreReadBackAfterAStopAsTheyWereQueued() {
        // Harm: figures sent after a stop add another part or count than the run took, for good.
        final List<Command> figures =
                List.of(
                        new Command.AddFigures(
                                "f/0",
                                "AA1",
                                new org.fuin.porelo.planner.store.RunFigures(
                                        "task:1", 2, 12.5, 0.25, 2 / 3.0, 1_500_000_000L)),
                        new Command.AddFigures(
                                "f/1",
                                "AB2",
                                new org.fuin.porelo.planner.store.RunFigures(
                                        "task:1", 2, null, 2 / 3.0, 1, null)));
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("f", figures, true));
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.left("f", false)).as("the figures").isEqualTo(figures);
    }

    @Test
    void aRunsFiguresAStopCutOffAreSentAgainAndAskNobody() {
        // Harm: a stop between the comment and the fields leaves the sums short for good, or asks
        // the person to settle a save they never made.
        final CommandOutbox first = timed(Clock.fixed(START, ZoneOffset.UTC));
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup(
                        "f",
                        List.of(
                                new Command.AddFigures(
                                        "f/0",
                                        "AA1",
                                        new org.fuin.porelo.planner.store.RunFigures(
                                                "task:1", 1, 12.5, 0, 1, 900L))),
                        true));
        first.begin(List.of("f/0"));
        first.close();

        final CommandOutbox again = timed(Clock.fixed(START, ZoneOffset.UTC));

        assertThat(again.open(ids -> BEFORE)).as("waits again").containsEntry("f/0", State.QUEUED);
        assertThat(again.waitsUntil("f").orElseThrow())
                .as("not before the tracker must show what the try wrote")
                .isAfter(START);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResultTheTrackerLimitedIsNotTakenForOneAStopCutOff(final boolean limited) {
        // Harm: a result put back by the tracker's limit loses its place at the next start and is
        // judged anew, so it is written over what a person changed meanwhile.
        final CommandOutbox first = timed(Clock.fixed(START, ZoneOffset.UTC));
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("r", List.copyOf(results()), true));
        first.begin(List.of("r/0", "r/1", "r/2"));
        if (limited) {
            first.waitFor(
                    List.of("r/0", "r/1", "r/2"), Duration.ofMinutes(2), java.util.Set.of("r/0"));
        }
        first.close();

        final CommandOutbox again = timed(Clock.fixed(START, ZoneOffset.UTC));
        again.open(ids -> BEFORE);

        assertThat(again.resultCutOff("r")).as("cut off by the stop").isEqualTo(!limited);
    }

    @ParameterizedTest
    @CsvSource({"0, 300", "600, 900", "34560000, 86700"})
    void aResultAStopCutOffWaitsFromItsOwnTryThoughTheClockRanBack(
            final long ahead, final long waits) {
        // Harm: the clock is set back before the start and right again after it, so the result is
        // sent before the tracker must show its try; or it ran far ahead, and nothing is ever sent.
        final CommandOutbox first = timed(Clock.fixed(START.plusSeconds(ahead), ZoneOffset.UTC));
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("r", List.copyOf(results()), true));
        first.begin(List.of("r/0", "r/1", "r/2"));
        first.close();
        final CommandOutbox second = timed(Clock.fixed(START, ZoneOffset.UTC));
        second.open(ids -> BEFORE);
        second.close();

        // A second stop during the wait, after which the clock tells a later time.
        final CommandOutbox third = timed(Clock.fixed(START.plusSeconds(60), ZoneOffset.UTC));
        third.open(ids -> BEFORE);

        assertThat(third.waitsUntil("r")).as("sent at").contains(START.plusSeconds(waits));
    }

    @Test
    void aStagesResultInAFileOfAnEarlierFormIsRefused() throws IOException {
        // Harm: a file no planner ever wrote is taken for one, and what it holds is sent.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("r", List.copyOf(results()), true));
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        formTwelve(former);
        former.put("format", 11);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                .as("a result in form 11")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void resendsThatWouldEatTheReserveAreRefusedAndALaterRefusalIsStillRecorded()
            throws IOException {
        // Harm: resends of refused saves in a file near its bound grow it into the reserve, so a
        // later refusal of another save can no longer be recorded.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.enqueue(new CommandGroup("g3", List.of(move("c3", "AC3", "Building"))));
        outbox.enqueue(new CommandGroup("g4", List.of(new Command.Comment("c4", "AA1", "x"))));
        final int base =
                CommandOutbox.worst(
                                WorkRecord.JSON.readValue(
                                        Files.readAllBytes(file()), CommandOutbox.Document.class))
                        - 1;
        outbox.unqueue("g4");
        // Room for a few tries only, far fewer than a command keeps.
        final int margin = 10 * 2 * org.fuin.porelo.planner.store.ForgeAnswer.MOST_BYTES;
        outbox.enqueue(
                new CommandGroup(
                        "g4",
                        List.of(
                                new Command.Comment(
                                        "c4",
                                        "AA1",
                                        "x"
                                                .repeat(
                                                        CommandOutbox.MOST
                                                                - CommandOutbox.RESERVE
                                                                - base
                                                                - margin)))));

        final List<String> refused = new ArrayList<>();
        for (final String group : List.of("g1", "g3")) {
            final String command = "c" + group.substring(1);
            for (int i = 0; i < CommandOutbox.MOST_TRIES && !refused.contains(group); i++) {
                outbox.begin(command);
                outbox.refused(command, loud(), false, null);
                assertThat(Files.size(file()))
                        .as("the reserve whole after try %d of %s", i, group)
                        .isLessThanOrEqualTo(CommandOutbox.MOST - CommandOutbox.RESERVE);
                try {
                    outbox.resend(group);
                } catch (final WorkRefusal full) {
                    refused.add(group);
                }
            }
        }

        assertThat(refused)
                .as("each group's resend refused at the bound")
                .containsExactly("g1", "g3");
        assertThat(outbox.told("g1"))
                .as("a refused resend leaves the group refused")
                .extracting(CommandOutbox.Told::state)
                .containsExactly(State.REFUSED);
        outbox.hold("g2", loud());
        assertThat(outbox.tries("g2")).as("a later refusal recorded").hasSize(1);
        assertThat(Files.size(file()))
                .as("the reserve whole")
                .isLessThanOrEqualTo(CommandOutbox.MOST - CommandOutbox.RESERVE);
    }

    @Test
    void aFileOfForm5OpensWithEveryCommandSentAtOnceAndAWaitIsRefusedWhereItIsOutOfPlace()
            throws IOException {
        // Harm: an outbox kept before the tracker's wait cannot be opened after the update, or a
        // forged wait holds a save back, or one the owner account holds is sent by the planner.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.close();
        final String good = Files.readString(file());
        assertThat(good).contains("\"notBefore\":\"1970-01-01T00:00:00Z\"");
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(good);
        former.put("format", 5);
        planless(former);
        final String waited = WorkRecord.JSON.writeValueAsString(former);
        former.get("entries")
                .values()
                .forEach(
                        each ->
                                ((tools.jackson.databind.node.ObjectNode) each)
                                        .remove("notBefore"));
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.waiting()).as("sent at once").containsExactly("g1");
        again.close();
        assertThat(Files.readString(file()))
                .as("written in the new form")
                .contains("\"format\":17");

        for (final String forged : List.of(waited, refusedWaiting())) {
            Files.writeString(file(), forged);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(forged)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    /** Takes from a file of this form what a form before the plan's events did not keep. */
    private static void planless(final tools.jackson.databind.node.ObjectNode document) {
        windowless(document);
        document.get("entries")
                .values()
                .forEach(each -> ((tools.jackson.databind.node.ObjectNode) each).remove("plan"));
        final tools.jackson.databind.JsonNode marks = document.get("recordsDue");
        if (marks != null) {
            marks.values()
                    .forEach(
                            each -> {
                                ((tools.jackson.databind.node.ObjectNode) each).remove("name");
                                ((tools.jackson.databind.node.ObjectNode) each).remove("plan");
                            });
        }
    }

    /** Takes a file back to form 7: no window on its commands, no group kept written. */
    private static void windowless(final tools.jackson.databind.node.ObjectNode document) {
        begunless(document);
        document.remove("written");
        document.get("entries")
                .values()
                .forEach(
                        each -> {
                            ((tools.jackson.databind.node.ObjectNode) each).remove("window");
                            ((tools.jackson.databind.node.ObjectNode) each).remove("behind");
                        });
    }

    /** Takes a file back to form 16: no work rule on a command or an ended group. */
    static void formSixteen(final tools.jackson.databind.node.ObjectNode document) {
        document.get("entries").values().forEach(CommandOutboxTest::ruleless);
        final tools.jackson.databind.JsonNode earlier = document.get("earlier");
        if (earlier != null) {
            earlier.values()
                    .forEach(
                            each ->
                                    each.get("entries")
                                            .values()
                                            .forEach(CommandOutboxTest::ruleless));
        }
        final tools.jackson.databind.JsonNode written = document.get("written");
        if (written != null) {
            written.values()
                    .forEach(
                            each -> {
                                ((tools.jackson.databind.node.ObjectNode) each).remove("rules");
                                final tools.jackson.databind.JsonNode refused = each.get("refused");
                                if (refused != null) {
                                    refused.values().forEach(CommandOutboxTest::ruleless);
                                }
                            });
        }
    }

    private static void ruleless(final tools.jackson.databind.JsonNode command) {
        ((tools.jackson.databind.node.ObjectNode) command).remove("rule");
    }

    /** Takes a file back to form 15: no number of a create on an ended group. */
    static void formFifteen(final tools.jackson.databind.node.ObjectNode document) {
        formSixteen(document);
        final tools.jackson.databind.JsonNode written = document.get("written");
        if (written != null) {
            written.values()
                    .forEach(
                            each ->
                                    ((tools.jackson.databind.node.ObjectNode) each)
                                            .remove("numbers"));
        }
    }

    /** Takes a file back to form 14: no issue made in a story on an ended group. */
    static void formFourteen(final tools.jackson.databind.node.ObjectNode document) {
        formFifteen(document);
        final tools.jackson.databind.JsonNode written = document.get("written");
        if (written != null) {
            written.values()
                    .forEach(
                            each -> ((tools.jackson.databind.node.ObjectNode) each).remove("made"));
        }
    }

    /** Takes a file back to form 13: the story whose run settles a command, or none. */
    static void formThirteen(final tools.jackson.databind.node.ObjectNode document) {
        formFourteen(document);
        document.get("entries")
                .values()
                .forEach(
                        each -> {
                            final tools.jackson.databind.node.ObjectNode command =
                                    (tools.jackson.databind.node.ObjectNode) each;
                            command.put(
                                    "story", command.remove("settles").booleanValue() ? "ST1" : "");
                        });
    }

    /** Takes a file back to form 12: the plan's events due instead of where each item came from. */
    static void formTwelve(final tools.jackson.databind.node.ObjectNode document) {
        formThirteen(document);
        document.get("entries")
                .values()
                .forEach(
                        each -> {
                            final tools.jackson.databind.node.ObjectNode command =
                                    (tools.jackson.databind.node.ObjectNode) each;
                            command.remove("before");
                            final tools.jackson.databind.node.ObjectNode due =
                                    command.putObject("plan");
                            due.put("plan", "").put("since", 0);
                            due.putArray("moves");
                        });
        final tools.jackson.databind.JsonNode marks = document.get("recordsDue");
        if (marks != null) {
            marks.values()
                    .forEach(
                            each ->
                                    ((tools.jackson.databind.node.ObjectNode) each)
                                            .put("name", true)
                                            .put("plan", false));
        }
    }

    /** Takes a file back to form 10: nothing that tells how a save or a command ended by itself. */
    static void formTen(final tools.jackson.databind.node.ObjectNode document) {
        formTwelve(document);
        document.remove("ended");
        document.remove("parts");
        final tools.jackson.databind.JsonNode written = document.get("written");
        if (written != null) {
            written.values()
                    .forEach(
                            each ->
                                    ((tools.jackson.databind.node.ObjectNode) each)
                                            .remove(
                                                    List.of(
                                                            "number", "caller", "why", "before",
                                                            "after", "refused")));
        }
        document.get("entries")
                .values()
                .forEach(
                        each -> {
                            ((tools.jackson.databind.node.ObjectNode) each)
                                    .remove(List.of("begun", "needs"));
                            ((tools.jackson.databind.node.ObjectNode) each.get("why"))
                                    .remove("thrown");
                            final tools.jackson.databind.JsonNode tries = each.get("tries");
                            if (tries != null) {
                                tries.values()
                                        .forEach(
                                                tried -> {
                                                    ((tools.jackson.databind.node.ObjectNode) tried)
                                                            .remove(
                                                                    List.of(
                                                                            "lookedUp",
                                                                            "matches",
                                                                            "outcomes"));
                                                    ((tools.jackson.databind.node.ObjectNode)
                                                                    tried.get("why"))
                                                            .remove("thrown");
                                                });
                            }
                        });
    }

    /** Takes a file back to form 8: no begin and no untold mark on its tries. */
    private static void begunless(final tools.jackson.databind.node.ObjectNode document) {
        formTen(document);
        document.get("entries")
                .values()
                .forEach(
                        each -> {
                            final tools.jackson.databind.JsonNode tries = each.get("tries");
                            if (tries != null) {
                                tries.values()
                                        .forEach(
                                                tried -> {
                                                    ((tools.jackson.databind.node.ObjectNode) tried)
                                                            .remove("begun");
                                                    ((tools.jackson.databind.node.ObjectNode) tried)
                                                            .remove("untold");
                                                });
                            }
                        });
    }

    /** Where AA1 stands before the move of c1. */
    private static final Map<String, Map<String, String>> READY =
            Map.of("c1", Map.of("AA1", "Ready"));

    @Test
    void aSaveThatEndedIsReadWithItsMovesAndItsCallerAfterItsNumberAlsoAfterARestart() {
        // Harm: whoever reads the saves later cannot tell where an item came from or who moved it,
        // or reads one again as a newer one.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")))
                        .by("task:walk357:coord"));
        first.begin(List.of("c1"), READY);
        assertThat(first.since(0).open()).as("what is being written").containsExactly("AA1");
        assertThat(first.since(0).saves()).as("nothing ended yet").isEmpty();
        first.done(List.of("c1"));
        first.recorded(List.of("c1"));
        first.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.number()).as("its number").isEqualTo(1);
                            assertThat(save.id()).as("its id").isEqualTo("g1");
                            assertThat(save.caller()).as("who").isEqualTo("task:walk357:coord");
                            assertThat(save.before()).as("from").isEqualTo(Map.of("AA1", "Ready"));
                            assertThat(save.after()).as("to").isEqualTo(Map.of("AA1", "Building"));
                        });
        assertThat(again.since(1).saves()).as("after it").isEmpty();
        assertThat(again.since(1).newest()).as("the newest").isEqualTo(1);
        assertThat(again.since(0).open()).as("nothing open").isEmpty();
    }

    private static CommandGroup making(final String group) {
        return new CommandGroup(group, List.of(create("c1")));
    }

    private static Command create(final String id) {
        return new Command.CreateIssue(
                id,
                new NewIssue(
                        "porelo-lib", "More", "It works.", "S", Worker.AGENT, null, null, "ST1"),
                Basis.none(),
                Recheck.none());
    }

    @Test
    void aSaveNamesTheIssueItMadeWithItsStoryAlsoAfterARestartAndWhenTheBoardShowedIt() {
        // Harm: a plan never learns of an issue made in one of its stories, as the planner
        // stopped before the plan read the save or the tracker's answer was lost.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(making("g1"));
        first.begin(List.of("c1"), Map.of());
        first.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AA9", List.of())));
        first.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.made())
                                        .as("answered")
                                        .isEqualTo(Map.of("AA9", "ST1")));

        again.enqueue(making("g2"));
        again.begin(List.of("c1"), Map.of());
        again.refused("c1", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        again.landed("g2", "r2", List.of("AA8"));

        assertThat(again.since(1).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.made())
                                        .as("found on the board")
                                        .isEqualTo(Map.of("AA8", "ST1")));
        again.close();
    }

    @Test
    void aSaveOfTwoCreatesWithTheSecondsAnswerLostLeavesOnceItIsFoundAndIsNotSentAgain() {
        // Harm: the save stays held for good, and the person who sends it again makes the issue
        // twice.
        leavesOnceFound(create("c2"), "AA8", Map.of("AA9", "ST1", "AA8", "ST1"));
    }

    @Test
    void aSaveOfACreateAndAMoveWithTheMovesAnswerLostLeavesOnceItIsFoundAndIsNotSentAgain() {
        // Harm: the save stays held for good, and the issue it made is told to no plan.
        leavesOnceFound(move("c2", "AA1", "Building"), "AA1", Map.of("AA9", "ST1"));
    }

    /** A save whose first create was answered and whose second command's answer was lost. */
    private void leavesOnceFound(
            final Command second, final String found, final Map<String, String> made) {
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(create("c1"), second)));
        outbox.begin(List.of("c1"), Map.of());
        outbox.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AA9", List.of())));
        outbox.begin(List.of("c2"), second instanceof Command.CreateIssue ? Map.of() : READY);
        outbox.refused("c2", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);

        outbox.landed("g1", "r2", List.of(found));
        assertThatThrownBy(() -> outbox.resend("g1"))
                .as("the person's resend of a save found written")
                .isInstanceOf(IllegalStateException.class);
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.pending()).as("held no more").isEmpty();
        assertThat(again.saved("g1").orElseThrow().items())
                .as("the items it wrote")
                .containsExactly("AA9", found);
        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save -> assertThat(save.made()).as("the issues it made").isEqualTo(made));
        again.close();
    }

    @Test
    void anEndedSaveTellsTheIssueEachOfItsCreatesMadeAlsoAfterARestart() {
        // Harm: whoever asks for its new issue after a stop is told of none, looks for it on the
        // board and makes it again once somebody changed it.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup("g1", List.of(create("c1"), move("c2", "AA1", "Building"))));
        outbox.begin(List.of("c1"), Map.of());
        outbox.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AA9", List.of())));
        outbox.begin(List.of("c2"), READY);
        outbox.done(List.of("c2"));
        outbox.enqueue(new CommandGroup("g2", List.of(create("d1"), create("d2"))));
        outbox.begin(List.of("d1"), Map.of());
        outbox.refused("d1", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        outbox.landed("g2", "r2", List.of("AA8", "AA7"));
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.fates("g1", List.of("c1", "c2")))
                .as("as the tracker answered")
                .isEqualTo(Map.of("c1", stands("AA9"), "c2", stands("")));
        assertThat(again.fates("g2", List.of("d1", "d2")))
                .as("as the board showed them, in the order of the commands")
                .isEqualTo(Map.of("d1", stands("AA8"), "d2", stands("AA7")));
        again.close();
    }

    private static CommandFate stands(final String made) {
        return new CommandFate(CommandFate.State.STANDS, made, "");
    }

    @Test
    void aSaveGivenUpInPartStillTellsWhatOfItStandsAndNothingOfWhatMayStand() {
        // Harm: a write that stands is made a second time once the rest of its save is given up,
        // or the caller waits for ever for one nobody sends any more.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(create("c1"), create("c2"))));
        outbox.begin(List.of("c1"), Map.of());
        outbox.done(List.of("c1"), Map.of("c1", new CommandOutcome.Created("AA9", List.of())));
        outbox.begin(List.of("c2"), Map.of());
        outbox.refused("c2", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        outbox.drop("g1");
        outbox.close();

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.fates("g1", List.of("c1", "c2"))).isEqualTo(Map.of("c1", stands("AA9")));
        again.close();
    }

    @Test
    void aFileOfForm16OpensWithItsSavesNamingNoWorkRule() throws IOException {
        // Harm: the outbox kept before the update cannot be opened, and every save held in it is
        // lost to the person.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin(List.of("c1"), READY);
        first.done(List.of("c1"));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building")), true));
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 16);
        formSixteen(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.waiting()).as("what waits").containsExactly("g2");
        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.rules()).as("none kept then").isEmpty();
                            assertThat(save.after()).isEqualTo(Map.of("AA1", "Building"));
                        });
        again.close();
    }

    @Test
    void thePlannersOwnMovesEndWithTheirStatesAndRulesAlsoAfterARestartInTheirMiddle() {
        // Harm: the planner stops between its write and the plan's event, and nobody ever learns
        // which issues it moved on, from where and by which rule.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        new Command.SaveResult(
                                                "c2",
                                                "AB2",
                                                results().get(1).result(),
                                                null,
                                                Basis.of(BEFORE),
                                                Recheck.none()),
                                        move("c3", "AC3", "Building"),
                                        move("c1", "AA1", "Building")),
                                true)
                        .under(Map.of("AA1", "Analysis", "AB2", "Estimate")));
        first.begin(List.of("c2"), Map.of("c2", Map.of("AB2", "Ready")));
        first.done(List.of("c2"));
        first.begin(List.of("c3"), Map.of("c3", Map.of("AC3", "Ready")));
        first.done(List.of("c3"));
        first.begin(List.of("c1"), READY);
        first.close();

        final CommandOutbox again = outbox();
        again.open(
                ids ->
                        board(
                                issue("AA1", "Building", List.of("AB2")),
                                issue("AB2", "Building", List.of()),
                                issue("AC3", "Building", List.of())));
        again.close();
        final CommandOutbox third = outbox();
        third.open(ids -> BEFORE);

        assertThat(third.since(0).saves())
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.rules())
                                    .as("each with the rule it was made under")
                                    .isEqualTo(Map.of("AA1", "Analysis", "AB2", "Estimate"));
                            assertThat(save.before())
                                    .as("where each came from, none for a move of no rule")
                                    .isEqualTo(Map.of("AA1", "Ready", "AB2", "Ready"));
                            assertThat(save.after())
                                    .as("where each went")
                                    .isEqualTo(Map.of("AA1", "Building", "AB2", "Building"));
                        });
        third.close();
    }

    @Test
    void ofARunsSaveRefusedInPartTheMovesThatStandAreToldOnceAndTheRestOnceItIsWritten() {
        // Harm: a task's end whose second issue the tracker refuses hides the move of the first,
        // or tells it again with each try of the rest.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                                "g1",
                                List.of(
                                        move("c1", "AA1", "Building"),
                                        move("c2", "AB2", "Building")),
                                true)
                        .under(Map.of("AA1", "Analysis", "AB2", "Analysis")));
        outbox.begin(List.of("c1"), READY);
        outbox.done(List.of("c1"));
        assertThat(outbox.since(0).saves()).as("while the rest may still stand").isEmpty();
        outbox.begin(List.of("c2"), Map.of("c2", Map.of("AB2", "Ready")));
        outbox.refused("c2", new StoreException.NotSavable("AB2", "failed"), false, null);

        assertThat(outbox.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.after())
                                        .as("what stands")
                                        .isEqualTo(Map.of("AA1", "Building")));
        assertThat(outbox.settles("g1")).as("still its run's to settle").isTrue();
        outbox.close();
        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);
        assertThat(again.since(0).saves()).as("once, also after a restart").hasSize(1);

        again.drop("g1");

        assertThat(again.since(0).saves()).as("and once it is dropped").hasSize(1);
        again.close();
    }

    @Test
    void aRunsSaveThatWroteNothingTellsNoMove() {
        // Harm: the plan's report names a move the tracker refused.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true)
                        .under(Map.of("AA1", "Analysis")));
        outbox.begin(List.of("c1"), READY);
        outbox.refused("c1", new StoreException.NotSavable("AA1", "failed"), false, null);

        assertThat(outbox.since(0).saves()).isEmpty();
        outbox.drop("g1");
        assertThat(outbox.since(0).saves()).as("dropped").isEmpty();
    }

    @Test
    void aFileOfForm15OpensWithItsEndedSavesTellingNoNumberOfACreate() throws IOException {
        // Harm: the outbox kept before the update cannot be opened, and every save held in it is
        // lost to the person.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.keep("g1", "", "r1", List.of("AA1"), Map.of());
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 15);
        formFifteen(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.fates("g1", List.of("c1"))).isEqualTo(Map.of("c1", stands("")));
        again.close();
    }

    @Test
    void aFileOfForm14OpensWithItsEndedSavesNamingNoIssueMade() throws IOException {
        // Harm: the outbox kept before the update cannot be opened, and every save held in it is
        // lost to the person.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.keep("g1", "", "r1", List.of("AA1"), Map.of());
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 14);
        formFourteen(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(save -> assertThat(save.made()).as("none").isEmpty());
        again.close();
    }

    @Test
    void aSaveInFlightAtAStopAndFoundStandingEndsWithTheStatesReadBeforeItsWrite() {
        // Harm: a save the planner stopped in the middle of stands on the tracker, and its move
        // is never told, or told from the board as it stands after the restart.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin(List.of("c1"), READY);
        first.close();

        final CommandOutbox again = outbox();
        final Map<String, State> settled =
                again.open(
                        ids ->
                                board(
                                        issue("AA1", "Building", List.of("AB2")),
                                        issue("AB2", "Ready", List.of()),
                                        issue("AC3", "Ready", List.of())));

        assertThat(settled).as("found standing").containsEntry("c1", State.DONE);
        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.before())
                                        .as("as read before the write")
                                        .isEqualTo(Map.of("AA1", "Ready")));
    }

    @Test
    void aSaveSentAgainThatMayStandKeepsWhereItsItemCameFrom() {
        // Harm: a save whose first try stood unseen is sent again and then told as a move from the
        // state it gave itself, which is no move at all.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin(List.of("c1"), READY);
        outbox.refused("c1", new StoreException.Unreachable("porelo-lib", "timed out"), true, null);
        outbox.resend("g1");

        outbox.begin(List.of("c1"), Map.of("c1", Map.of("AA1", "Building")));
        outbox.done(List.of("c1"));

        assertThat(outbox.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.before())
                                        .as("from")
                                        .isEqualTo(Map.of("AA1", "Ready")));
    }

    @Test
    void aHeldSaveStandsOpenToNobodyAndWhatStandsOfItIsToldOnceItIsDropped() {
        // Harm: a save held for days hides every move of its items, or what it did write is told
        // by nobody once the person drops the rest.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(
                new CommandGroup(
                        "g1",
                        List.of(move("c1", "AA1", "Building"), move("c2", "AB2", "Building"))));
        outbox.begin(List.of("c1"), READY);
        outbox.done(List.of("c1"));
        outbox.begin(List.of("c2"), Map.of("c2", Map.of("AB2", "Ready")));
        outbox.refused("c2", new StoreException.NotSavable("AB2", "failed"), false, null);

        assertThat(outbox.since(0).open()).as("nothing waits or runs").isEmpty();
        assertThat(outbox.since(0).standing())
                .as("what stands of it")
                .isEqualTo(Map.of("AA1", "Building"));
        assertThat(outbox.since(0).saves()).as("not ended yet").isEmpty();

        outbox.drop("g1");

        assertThat(outbox.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.after())
                                        .as("what stands")
                                        .isEqualTo(Map.of("AA1", "Building")));
        assertThat(outbox.since(0).standing()).as("ended").isEmpty();
    }

    @Test
    void aRunsSaveEndsWithNoMoveToTellAndNumbersGoOnAboveOneAReaderNamed() {
        // Harm: a run's save told twice in the plan's log, once by its run and once as a save that
        // ended;
        // or a save after a lost file numbered below what a plan read, and so never told.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true));
        outbox.begin("c1");
        outbox.done("c1");
        assertThat(outbox.since(0).saves())
                .as("a run's, kept for its run alone")
                .allSatisfy(save -> assertThat(save.after()).as("its moves").isEmpty());

        outbox.past(7);
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.begin(List.of("c2"), Map.of("c2", Map.of("AB2", "Ready")));
        outbox.done(List.of("c2"));

        assertThat(outbox.since(7).saves())
                .singleElement()
                .satisfies(save -> assertThat(save.number()).isEqualTo(8));
        assertThat(outbox.since(3).lost()).as("some between are not kept").isTrue();
        assertThat(outbox.since(7).lost()).as("none after it is missing").isFalse();
    }

    @Test
    void aSaveWhoseEndingWasUnknownEndsOnceWithItsMoveHoweverItIsFoundOut() {
        // Harm: a save whose answer was lost and which a look found standing is told by nobody, or
        // twice, or the rest sent again is told without what stood already.
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        final CommandOutbox.Failed lost =
                new CommandOutbox.Failed(
                        "c1",
                        new StoreException.Unreachable("porelo-lib", "timed out"),
                        true,
                        true);
        outbox.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        outbox.begin(List.of("c1"), READY);
        outbox.end(List.of(lost.shown(true)), List.of(), null);
        assertThat(outbox.since(0).saves())
                .as("found by the look at once")
                .singleElement()
                .satisfies(save -> assertThat(save.before()).isEqualTo(Map.of("AA1", "Ready")));

        outbox.enqueue(
                new CommandGroup(
                        "g2",
                        List.of(move("c3", "AB2", "Building"), move("c4", "AC3", "Building"))));
        outbox.begin(
                List.of("c3", "c4"),
                Map.of("c3", Map.of("AB2", "Ready"), "c4", Map.of("AC3", "Ready")));
        outbox.end(
                List.of("c3", "c4").stream()
                        .map(
                                id ->
                                        new CommandOutbox.Failed(
                                                id,
                                                new StoreException.Unreachable(
                                                        "porelo-lib", "timed out"),
                                                true,
                                                true))
                        .toList(),
                List.of(),
                null);
        assertThat(outbox.since(1).saves()).as("not known yet").isEmpty();
        outbox.resendUntold("g2", List.of("c3"), Map.of());
        outbox.begin(List.of("c4"), Map.of("c4", Map.of("AC3", "Ready")));
        outbox.done(List.of("c4"));

        assertThat(outbox.since(1).saves())
                .as("found later, the rest sent again")
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.after())
                                        .isEqualTo(Map.of("AB2", "Building", "AC3", "Building")));
    }

    @Test
    void aStateBeforeOfARunsSaveOrOfAnItemItDoesNotMoveIsRefused() throws IOException {
        // Harm: a forged file that tells a run's moves twice, or moves a save never made.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin(List.of("c1"), READY);
        first.close();
        final String good = Files.readString(file());
        assertThat(good).as("the state kept").contains("\"before\":{\"AA1\":\"Ready\"}");
        final CommandOutbox reread = outbox();
        reread.open(ids -> BEFORE);
        reread.close();

        for (final String forged :
                List.of(
                        good.replace("\"settles\":false", "\"settles\":true"),
                        good.replace(
                                "\"before\":{\"AA1\":\"Ready\"}", "\"before\":{\"AB2\":\"Ready\"}"),
                        good.replace(
                                "\"before\":{\"AA1\":\"Ready\"}", "\"before\":{\"AA1\":\" \"}"))) {
            assertThat(forged).as("forged").isNotEqualTo(good);
            Files.writeString(file(), forged);
            assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                    .as(forged)
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aFileOfForm13KeepsWhichSavesARunSettlesWithoutNamingItsStory() throws IOException {
        // Harm: after the update a refused save of a run sent again by the person beside its run,
        // or a window's save that no one can send any more.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building")), true));
        first.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        first.close();
        final String text = Files.readString(file());
        assertThat(text).as("the file names no story").doesNotContain("\"story\"");
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode) WorkRecord.JSON.readTree(text);
        former.put("format", 13);
        formThirteen(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.settles("g1")).as("the run's").isTrue();
        assertThat(again.settles("g2")).as("the window's").isFalse();
        again.close();
        former.put("format", 17);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));
        assertThatThrownBy(() -> outbox().open(ids -> BEFORE))
                .as("this form never names a story")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void aFileOfForm12KeepsWhereEachItemCameFromAndLosesTheMarksOfThePlanAlone()
            throws IOException {
        // Harm: the outbox kept before the plans read the saves cannot be opened after the update,
        // or a save under way then is told from nowhere, or a task is named twice.
        final CommandOutbox first = outbox();
        first.open(ids -> BEFORE);
        first.enqueue(new CommandGroup("g1", List.of(move("c1", "AA1", "Building"))));
        first.begin(List.of("c1"), READY);
        first.close();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 12);
        formTwelve(former);
        final tools.jackson.databind.node.ObjectNode due =
                (tools.jackson.databind.node.ObjectNode) former.get("entries").get(0).get("plan");
        due.put("plan", "plan-1").put("since", 3);
        due.putArray("moves").addObject().put("item", "AA1").put("from", "Ready");
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(
                ids ->
                        board(
                                issue("AA1", "Building", List.of("AB2")),
                                issue("AB2", "Ready", List.of()),
                                issue("AC3", "Ready", List.of())));

        assertThat(again.since(0).saves())
                .singleElement()
                .satisfies(
                        save ->
                                assertThat(save.before())
                                        .as("from")
                                        .isEqualTo(Map.of("AA1", "Ready")));

        final tools.jackson.databind.JsonNode marks =
                WorkRecord.JSON.readTree(
                        "{\"entries\":[],\"earlier\":[],\"recordsDue\":["
                                + "{\"id\":\"c1\",\"name\":false,\"plan\":true},"
                                + "{\"id\":\"c2\",\"name\":true,\"plan\":true}]}");
        assertThat(OutboxFile.plansRead(marks)).isTrue();
        assertThat(marks.get("recordsDue").toString())
                .as("the task's naming alone stays due")
                .isEqualTo("[{\"id\":\"c2\"}]");
    }

    @Test
    void aFileOfForm6WithARecordDueOpensWithItsTaskStillToBeNamed() throws IOException {
        // Harm: a planner that kept a task's save before the plan's events were kept cannot open
        // its outbox after the update, or loses the task's record due on it.
        doneUnrecorded();
        final tools.jackson.databind.node.ObjectNode former =
                (tools.jackson.databind.node.ObjectNode)
                        WorkRecord.JSON.readTree(Files.readString(file()));
        former.put("format", 6);
        planless(former);
        Files.writeString(file(), WorkRecord.JSON.writeValueAsString(former));

        final CommandOutbox again = outbox();
        again.open(ids -> BEFORE);

        assertThat(again.unnamed()).extracting(found -> found.command().id()).containsExactly("c1");
        again.close();
        assertThat(Files.readString(file()))
                .as("written in the new form")
                .contains("\"format\":17")
                .doesNotContain("\"name\":true");
    }

    /** A file whose command is refused for the owner account and yet waits for the tracker. */
    private String refusedWaiting() throws IOException {
        Files.delete(file());
        final CommandOutbox outbox = outbox();
        outbox.open(ids -> BEFORE);
        outbox.enqueue(new CommandGroup("g2", List.of(move("c2", "AB2", "Building"))));
        outbox.begin("c2");
        outbox.conflict("c2", List.of("STATE"));
        outbox.close();
        final String refused = Files.readString(file());
        assertThat(refused).contains("\"state\":\"REFUSED\"");
        return refused.replace(
                "\"notBefore\":\"1970-01-01T00:00:00Z\"", "\"notBefore\":\"2026-03-04T05:06:07Z\"");
    }
}
