package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.fuin.porelo.planner.app.answers.HeldChange;
import org.fuin.porelo.planner.app.answers.HeldSave;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

/** A held window save whose every change the board already holds leaves on its own. */
class HeldSettlingTest {

    private static final String FIRST = "11111111-1111-4111-8111-111111111111";

    private static final String SECOND = "22222222-2222-4222-8222-222222222222";

    private static final String THIRD = "33333333-3333-4333-8333-333333333333";

    private static final CommandOutbox.Source OWN = new CommandOutbox.Source("porelo-store", "");

    private static final Instant TRIED = Instant.parse("2026-05-06T07:00:00Z");

    private static final Instant READ = Instant.parse("2026-05-06T08:00:00Z");

    private static final Workflow FLOW =
            new Workflow(
                            List.of("Ready", "Implementing", "Review", "Done"),
                            List.of(),
                            List.of("Done"))
                    .marked(List.of("Implementing"), "Review");

    @TempDir Path directory;

    private Board current = board(Map.of("AA1", "Review", "AA2", "Review"));

    private Optional<Instant> readAt = Optional.of(READ);

    private final List<CommandOutbox.Group> kept = new ArrayList<>();

    private final List<String> dropped = new ArrayList<>();

    /** How often the outbox was asked for its groups. */
    private int asked;

    /** The group the outbox holds from its second answer on, as after a resend's newer try. */
    private CommandOutbox.@Nullable Group later;

    /** The groups whose drop the outbox refuses, as while its saves stop. */
    private final List<String> refusing = new ArrayList<>();

    private final HeldSaves saves =
            new HeldSaves() {
                // Each answer and drop is atomic, as the outbox's are: a window's poll settles
                // beside a save's settling, and only one of them drops a group.
                @Override
                public synchronized List<CommandOutbox.Group> groups() {
                    final CommandOutbox.Group then = later;
                    if (++asked == 2 && then != null) {
                        kept.replaceAll(each -> each.id().equals(then.id()) ? then : each);
                    }
                    return List.copyOf(kept);
                }

                @Override
                public CommandOutcome resend(final String group) {
                    throw new AssertionError("nothing is resent here");
                }

                @Override
                public synchronized void drop(final String group) {
                    if (refusing.contains(group)) {
                        throw new StoreException.Busy("porelo-store");
                    }
                    if (kept.stream().noneMatch(each -> each.id().equals(group))) {
                        throw new IllegalStateException("The group " + group + " is not held.");
                    }
                    dropped.add(group);
                    kept.removeIf(each -> each.id().equals(group));
                }

                @Override
                public RefusedEventResave runs() {
                    return HeldSaves.NO_RUNS;
                }
            };

    private ChangesRegistry changes;

    private HeldSavesService service;

    private static Issue issue(final String id, final String state, final Worker worker) {
        return new Issue(
                id,
                "porelo-store",
                "Title of " + id,
                state,
                "M",
                List.of(),
                null,
                null,
                "",
                worker,
                Risk.ORDINARY,
                30.0,
                null,
                "High",
                List.of(),
                List.of());
    }

    private static Board board(final Map<String, String> states) {
        return board(states, Worker.AGENT);
    }

    private static Board board(final Map<String, String> states, final Worker worker) {
        return new Board(
                new Revision("r1"),
                FLOW,
                List.of(
                        new Story(
                                "ST1",
                                "A story",
                                "Review",
                                "High",
                                null,
                                List.of("AA1", "AA2"),
                                "",
                                null)),
                states.entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .map(each -> issue(each.getKey(), each.getValue(), worker))
                        .toList(),
                new Work(Map.of(), List.of()));
    }

    /** The command as the outbox keeps it, with its changes and the versions it was judged on. */
    private CommandOutbox.Told kept(final Command command) {
        final Path own = directory.resolve(java.util.UUID.randomUUID().toString());
        try {
            java.nio.file.Files.createDirectory(own);
        } catch (final java.io.IOException failed) {
            throw new java.io.UncheckedIOException(failed);
        }
        final CommandOutbox outbox =
                new CommandOutbox(
                        Map.of("XDG_STATE_HOME", own.toString()),
                        own,
                        "planning",
                        "porelo-store",
                        "main",
                        PrivateFiles.ofSystem());
        outbox.open(ids -> current);
        outbox.enqueue(new CommandGroup("g1", List.of(command)));
        final CommandOutbox.Told told = outbox.told("g1").getFirst();
        outbox.close();
        return told;
    }

    /** A held group of a window, tried once at {@link #TRIED}. */
    private CommandOutbox.Group held(final String id, final Command... commands) {
        return held(id, "", false, TRIED, commands);
    }

    private CommandOutbox.Group held(
            final String id,
            final String story,
            final boolean earlier,
            final @Nullable Instant tried,
            final Command... commands) {
        final List<CommandOutbox.Told> told = new ArrayList<>();
        for (int at = 0; at < commands.length; at++) {
            final Command command = commands[at];
            final CommandOutbox.Told data = kept(command);
            told.add(
                    new CommandOutbox.Told(
                            id + "/" + at,
                            kind(command),
                            target(command),
                            CommandOutbox.State.REFUSED,
                            new SaveFailure("Changed", "porelo-store", List.of()),
                            List.of(),
                            data.changes(),
                            data.judged()));
        }
        return new CommandOutbox.Group(
                OWN,
                id,
                told,
                earlier,
                story,
                tried == null
                        ? List.of()
                        : List.of(
                                new CommandOutbox.Try(
                                        tried,
                                        CommandOutbox.State.REFUSED,
                                        new CommandOutbox.Why("Changed", "porelo-store", ""),
                                        CommandOutbox.Answer.NONE)));
    }

    private static String kind(final Command command) {
        return switch (command) {
            case Command.Write w -> "write";
            case Command.SetFields f -> "fields";
            case Command.Comment c -> "comment";
            default -> throw new IllegalArgumentException(command.toString());
        };
    }

    private static String target(final Command command) {
        return switch (command) {
            case Command.Write w -> w.target();
            case Command.SetFields f -> f.issue();
            case Command.Comment c -> c.issue();
            default -> throw new IllegalArgumentException(command.toString());
        };
    }

    private Command.Write state(final String issue, final String to) {
        return write(issue, Map.of(issue, to), Map.of(), Map.of());
    }

    private Command.Write write(
            final String target,
            final Map<String, String> states,
            final Map<String, Worker> workers,
            final Map<String, String> priorities) {
        return new Command.Write(
                "c1",
                target,
                new Writes(states, Map.of(), workers, priorities, Map.of(), Map.of()),
                Basis.of(current),
                Recheck.none());
    }

    private List<String> answered() {
        return HeldSaveLines.answers("alpha", saves, current, readAt).stream()
                .map(HeldSave::id)
                .toList();
    }

    @BeforeEach
    void serve() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        return current;
                    }

                    @Override
                    public Board refresh() {
                        return current;
                    }

                    @Override
                    public Optional<Instant> boardReadAt(final Board board) {
                        return readAt;
                    }
                };
        final Projects projects =
                new Projects(
                        (project, repository, branch) -> store,
                        new WorkRecord(Map.of(), true, Duration.ofSeconds(3)));
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        changes =
                new ChangesRegistry(
                        projects,
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor(),
                        Duration.ofHours(1),
                        project -> saves);
        service = new HeldSavesService(projects, changes, project -> saves);
    }

    @AfterEach
    void close() {
        changes.close();
    }

    @Test
    void twoSavesOfAStateTheIssuesHavePassedLeaveWithoutAClick() throws Exception {
        // Harm: saves the work has long carried on stay in Needs you, and a resend sets the issues
        // back.
        current = board(Map.of("AA1", "Implementing", "AA2", "Implementing"));
        kept.add(held(FIRST, state("AA1", "Implementing")));
        kept.add(held(SECOND, state("AA2", "Implementing")));
        final Changes.Subscription window = changes.subscribe("alpha");
        assertThat(window.firstFrame().held()).as("both held while not written").hasSize(2);

        current = board(Map.of("AA1", "Review", "AA2", "Review"));
        changes.saved("alpha");

        assertThat(dropped).as("both leave the outbox").containsExactly(FIRST, SECOND);
        assertThat(answered()).as("and the board's held saves").isEmpty();
        Changes.Frame last = window.nextFrame(Duration.ofSeconds(2)).orElseThrow();
        while (true) {
            final Optional<Changes.Frame> next = window.nextFrame(Duration.ofMillis(200));
            if (next.isEmpty()) {
                break;
            }
            last = next.get();
        }
        assertThat(last.held()).as("the window is told the board without them").isEmpty();
    }

    @Test
    void aSaveWithAChangeStillOpenStaysWholeAndTellsTheMoveBack() {
        // Harm: a priority never written dropped with a state the issue passed, or the person
        // resends the move back unwarned.
        current = board(Map.of("AA1", "Implementing", "AA2", "Implementing"));
        kept.add(
                held(
                        FIRST,
                        state("AA1", "Implementing"),
                        write("ST1", Map.of(), Map.of(), Map.of("ST1", "Low"))));

        current = board(Map.of("AA1", "Review", "AA2", "Review"));
        changes.saved("alpha");

        assertThat(dropped).as("nothing dropped").isEmpty();
        final List<HeldChange> told =
                HeldSaveLines.answers("alpha", saves, current, readAt).getFirst().changes();
        assertThat(told)
                .extracting(HeldChange::field, HeldChange::movesBack)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("state", true),
                        org.assertj.core.groups.Tuple.tuple("priority", null));
    }

    @Test
    void aMoveBackThePersonMadeIsNeverTakenAsPassed() {
        // Harm: the person moves an issue back on purpose, the save is held for a passing
        // reason, and the next read, which still shows the issue where it stood, drops the save:
        // the change the person wants is lost.
        kept.add(held(FIRST, state("AA1", "Implementing")));

        changes.saved("alpha");

        assertThat(dropped).as("the item has not moved since the save").isEmpty();
        assertThat(
                        HeldSaveLines.answers("alpha", saves, current, readAt)
                                .getFirst()
                                .changes()
                                .getFirst()
                                .movesBack())
                .as("nor is it told as a move back")
                .isNull();
    }

    @Test
    void aGroupTriedAgainBetweenItsJudgmentAndItsDropStays() {
        // Harm: a resend that ended between the judgment and the drop, held again with a newer
        // try, is dropped on the older judgment, so the person's save is lost.
        current = board(Map.of("AA1", "Implementing", "AA2", "Implementing"));
        kept.add(held(FIRST, state("AA1", "Implementing")));
        later = held(FIRST, "", false, READ.plusSeconds(60), state("AA1", "Implementing"));
        current = board(Map.of("AA1", "Review", "AA2", "Review"));

        changes.saved("alpha");

        assertThat(dropped).as("judged again before its drop").isEmpty();
    }

    @Test
    void aCommentARunsAnEarlierSaveAndABoardWithoutReadTimeAreNeverDropped() {
        // Harm: a comment, a run's event or another source's save lost because its fields match.
        kept.add(held(FIRST, new Command.Comment("c1", "AA1", "A word.")));
        kept.add(held(SECOND, "ST1", false, TRIED, state("AA1", "Review")));
        kept.add(held(THIRD, "", true, TRIED, state("AA1", "Review")));

        changes.saved("alpha");
        assertThat(dropped).as("none of them").isEmpty();

        kept.clear();
        kept.add(held(FIRST, state("AA1", "Review")));
        readAt = Optional.empty();
        changes.saved("alpha");
        assertThat(dropped).as("nothing on a board read at no known time").isEmpty();
    }

    @Test
    void aBoardReadBeforeTheSaveWasTriedDropsNothing() {
        // Harm: a move back the person made after that read taken as passed, and lost.
        kept.add(held(FIRST, "", false, READ.plusSeconds(60), state("AA1", "Implementing")));
        kept.add(held(SECOND, "", false, null, state("AA2", "Implementing")));

        changes.saved("alpha");

        assertThat(dropped).as("a stale board and a save of unknown time drop nothing").isEmpty();
    }

    @Test
    void aFoldedLineLeavesOnlyWholeAndARefusedDropLeavesItShown() {
        // Harm: a line half dropped, or a refusal of the outbox losing what it kept.
        current = board(Map.of("AA1", "Implementing", "AA2", "Implementing"));
        kept.add(held(FIRST, state("AA1", "Implementing")));
        kept.add(held(SECOND, state("AA1", "Implementing")));
        refusing.add(FIRST);

        current = board(Map.of("AA1", "Review", "AA2", "Review"));
        changes.saved("alpha");

        assertThat(dropped).as("nothing of the line left").isEmpty();
        assertThat(answered()).as("the line still shown").containsExactly(SECOND);

        refusing.clear();
        changes.saved("alpha");
        assertThat(dropped)
                .as("the whole line once the outbox lets it")
                .containsExactly(FIRST, SECOND);
    }

    @Test
    void theWindowsDropOfASaveThePlannerDroppedIsNoSuchSave() {
        // Harm: a window that still shows the save answered with a fault of the planner.
        current = board(Map.of("AA1", "Implementing", "AA2", "Implementing"));
        kept.add(held(FIRST, state("AA1", "Implementing")));
        current = board(Map.of("AA1", "Review", "AA2", "Review"));
        changes.saved("alpha");
        assertThat(dropped).containsExactly(FIRST);

        final Throwable thrown = catchThrowable(() -> service.drop("alpha", FIRST));

        assertThat(thrown).isInstanceOf(WorkRefusal.class);
        final Refusal answered = Refusal.work((WorkRefusal) thrown);
        assertThat(answered.name()).isEqualTo("NoSuchSave");
        assertThat(answered.status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aWorkerSettlesOnlyWhereTheItemHasIt() {
        // Harm: a worker taken as written while the item still has another.
        current = board(Map.of("AA1", "Review"));
        kept.add(held(FIRST, write("AA1", Map.of(), Map.of("AA1", Worker.MANUAL), Map.of())));
        changes.saved("alpha");
        assertThat(dropped).as("the item still has another worker").isEmpty();

        current = board(Map.of("AA1", "Review"), Worker.MANUAL);
        changes.saved("alpha");
        assertThat(dropped).as("the item has it").containsExactly(FIRST);
    }

    @Test
    void heldFieldsTheBoardNowHoldsLeave() {
        // Harm: a size and estimate cut by a restart stay in Needs you once the tracker holds them.
        kept.add(
                held(
                        FIRST,
                        new Command.SetFields(
                                "c1",
                                "AA1",
                                new Fields(
                                        EnumSet.of(Fields.Field.SIZE, Fields.Field.ESTIMATE),
                                        "M",
                                        30,
                                        null,
                                        null),
                                Basis.of(current),
                                Recheck.none())));

        changes.saved("alpha");

        assertThat(dropped).containsExactly(FIRST);
    }
}
