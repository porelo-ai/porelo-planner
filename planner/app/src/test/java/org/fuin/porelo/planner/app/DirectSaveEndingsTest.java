package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.fuin.porelo.contracts.planner.SaveState;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.DirectQueue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.local.LocalDirectoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ways a save ends in a project whose items lie in a directory of their own: it is written on
 * the call, whole or not at all, so it is saved, refused or needless and never waits or is held.
 */
class DirectSaveEndingsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

    @TempDir Path directory;

    private LocalDirectoryStore store;

    private DirectSaves saves;

    private HeldSavesService service;

    private ChangesRegistry changes;

    private WorkRecord records;

    private String issue;

    @BeforeEach
    void serve() throws Exception {
        final Path items =
                Files.createDirectory(
                        directory.resolve("items"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        final TrackedProject project =
                new TrackedProject(
                        null,
                        "",
                        "local",
                        ProjectRepository.named(List.of("engine")),
                        new Workflow(
                                List.of("Idea", "Backlog", "Done"), List.of(), List.of("Done")),
                        "files",
                        states -> states.isEmpty() ? "Idea" : states.getFirst());
        store =
                new LocalDirectoryStore(
                        items, PrivateFiles.ofSystem(), project, () -> project, CLOCK);
        issue =
                store.createIssue(
                                store.board().revision(),
                                new NewIssue("engine", "Keep the data", "It survives", "S"))
                        .id();
        saves = new DirectSaves("alpha", new DirectQueue(store), CLOCK, store::board);
        records = new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false);
        final Projects projects = TestProjects.of((name, repository, branch) -> store, records);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        service = new HeldSavesService(projects.tracker(), changes, name -> saves);
        GivenInTests.give(
                projects, "alpha", "{\"repository\": \"git@example.org:example-org/engine.git\"}");
    }

    @AfterEach
    void close() {
        changes.close();
        records.close();
    }

    private CommandGroup moving(final Board seen, final String state) {
        return CommandGroups.of(
                new Writes(Map.of(issue, state), Map.of()), Basis.of(seen), Recheck.none(), seen);
    }

    @Test
    void aSaveWrittenOnTheCallIsToldSavedWithWhatItWrote() {
        // Harm: a project without an adapter cannot tell an agent how its save ended.
        final CommandGroup save = moving(store.board(), "Backlog");

        assertThat(saves.submit(save)).isInstanceOf(CommandOutcome.Done.class);

        final SaveState state = service.state("alpha", save.id());
        assertThat(state.state()).isEqualTo(SaveState.StateWords.SAVED);
        assertThat(state.items()).containsExactly(issue);
        assertThat(state.revision()).isEqualTo(store.board().revision().value());
    }

    @Test
    void aSaveOnAnOlderVersionIsRefusedWithItsReasonWritesNothingAndIsNotHeld() {
        // Harm: a refused save overwrites a newer change, or waits for a person whose call was
        // answered already.
        final Board before = store.board();
        saves.submit(moving(before, "Backlog"));
        final CommandGroup late = moving(before, "Done");

        assertThat(saves.submit(late)).isInstanceOf(CommandOutcome.Refused.class);

        final SaveState state = service.state("alpha", late.id());
        assertThat(state.state()).isEqualTo(SaveState.StateWords.HELD);
        assertThat(state.ending()).isEqualTo(org.fuin.porelo.contracts.planner.SaveEnding.REFUSED);
        assertThat(state.reason()).isNotBlank();
        assertThat(store.issue(issue).state()).as("the newer change stays").isEqualTo("Backlog");
        assertThat(saves.groups()).as("the saves that wait for a person").isEmpty();
    }

    @Test
    void aSaveStoppedOnItsCallIsToldRefusedOnlyWhereNothingOfItStands() {
        // Harm: an agent is told that nothing was written though a part stands, and sends the
        // whole anew.
        final String staged = java.util.UUID.randomUUID().toString();
        final StoreException changed = new StoreException.Changed(List.of(issue));
        saves.wroteOnCall(
                staged,
                "r3",
                List.of(issue),
                org.fuin.porelo.planner.core.work.SaveFailure.of(changed));
        assertThat(service.state("alpha", staged).ending()).as("a stage stands").isNull();

        final CommandGroup first = moving(store.board(), "Backlog");
        final Command written = first.commands().getFirst();
        final Command refused =
                new Command.Write(
                        first.id() + "/1",
                        "engine#99",
                        new Writes(Map.of("engine#99", "Done"), Map.of()),
                        Basis.none(),
                        Recheck.none());
        final CommandGroup group = new CommandGroup(first.id(), List.of(written, refused));
        saves =
                new DirectSaves(
                        "alpha",
                        each ->
                                new CommandOutcome.Refused(
                                        refused, changed, false, List.of(written), List.of()),
                        CLOCK,
                        store::board);
        saves.submit(group);

        final SaveState state = service.state("alpha", group.id());
        assertThat(state.ending()).as("its first command stands").isNull();
        assertThat(state.items()).as("what stands").containsExactly(issue);
    }

    @Test
    void aSaveOfWhatStandsAlreadyChangesNothingAndIsToldSaved() {
        // Harm: a save with nothing to write is told as a failure, or touches the item again.
        saves.submit(moving(store.board(), "Backlog"));
        final String revision = store.board().revision().value();
        final CommandGroup again = moving(store.board(), "Backlog");

        assertThat(saves.submit(again)).isInstanceOf(CommandOutcome.Done.class);

        assertThat(service.state("alpha", again.id()).state())
                .isEqualTo(SaveState.StateWords.SAVED);
        assertThat(store.board().revision().value()).isEqualTo(revision);
    }

    @Test
    void eachSaveThatWroteIsNumberedWithItsMoveAndCallerAndARefusedOneIsNot() {
        // Harm: a project without an adapter tells its plans nothing of who moved an issue, or a
        // move that never stood.
        final Board before = store.board();
        saves.submit(moving(before, "Backlog").by("task:alpha:t1"));
        saves.submit(moving(before, "Done"));
        saves.submit(moving(store.board(), "Done"));

        final var since = saves.ended().since(0);
        assertThat(since.saves())
                .extracting(
                        save -> save.number(),
                        save -> save.caller(),
                        save -> save.before(),
                        save -> save.after())
                .as("the saves that wrote")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                1L,
                                "task:alpha:t1",
                                java.util.Map.of(issue, "Idea"),
                                java.util.Map.of(issue, "Backlog")),
                        org.assertj.core.groups.Tuple.tuple(
                                2L,
                                "",
                                java.util.Map.of(issue, "Backlog"),
                                java.util.Map.of(issue, "Done")));
        assertThat(since.open()).as("nothing is being written").isEmpty();
    }

    @Test
    void thePlannersOwnMovesAreNumberedWithTheirStatesAndRulesAndARunsOthersAreNot() {
        // Harm: in a project without an adapter nobody learns which issues the planner moved on
        // after a task's end, or the run's own moves are told a second time.
        final Board seen = store.board();
        final Command result =
                new Command.SaveResult(
                        "r/0",
                        issue,
                        new org.fuin.porelo.planner.store.StageResult(
                                org.fuin.porelo.planner.store.StageResult.Kind.READINESS,
                                List.of(),
                                List.of(
                                        new org.fuin.porelo.planner.store.StageResult.Verdict(
                                                issue, "Idea", "Backlog", "It names no plan"))),
                        null,
                        Basis.of(seen),
                        Recheck.none());
        saves =
                new DirectSaves(
                        "alpha",
                        each -> new CommandOutcome.Done(seen, Map.of()),
                        CLOCK,
                        store::board);

        saves.submit(new CommandGroup("r", List.of(result), true).under(Map.of(issue, "Check")));
        saves.submit(new CommandGroup("s", moving(seen, "Done").commands(), true));

        assertThat(saves.ended().since(0).saves())
                .as("the planner's own alone")
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.rules()).isEqualTo(Map.of(issue, "Check"));
                            assertThat(save.before()).isEqualTo(Map.of(issue, "Idea"));
                            assertThat(save.after()).isEqualTo(Map.of(issue, "Backlog"));
                        });
    }

    @Test
    void aSaveNamesTheIssueItMadeWithTheStoryItWasMadeIn() {
        // Harm: a plan never learns of an issue a task made in one of its stories.
        final Command made =
                new Command.CreateIssue(
                        "c1",
                        new NewIssue(
                                "engine",
                                "More",
                                "It works.",
                                "S",
                                org.fuin.porelo.planner.store.Worker.AGENT,
                                null,
                                null,
                                "engine#7"),
                        Basis.none(),
                        Recheck.none());
        saves =
                new DirectSaves(
                        "alpha",
                        each ->
                                new CommandOutcome.Done(
                                        store.board(),
                                        Map.of(
                                                "c1",
                                                new CommandOutcome.Created(
                                                        "engine#99", List.of()))),
                        CLOCK,
                        store::board);

        saves.submit(new CommandGroup("g1", List.of(made)).by("task:alpha:t1"));

        assertThat(saves.ended().since(0).saves())
                .singleElement()
                .satisfies(
                        save -> {
                            assertThat(save.made())
                                    .as("the issue with its story")
                                    .isEqualTo(Map.of("engine#99", "engine#7"));
                            assertThat(save.caller()).as("who").isEqualTo("task:alpha:t1");
                        });
    }

    @Test
    void afterARestartTheNumbersGoOnAboveWhatAPlanRead() {
        // Harm: the count starts at 1 again, so a plan takes the next saves for ones it read.
        saves.ended().past(5);

        saves.submit(moving(store.board(), "Backlog"));

        assertThat(saves.ended().since(5).saves())
                .singleElement()
                .satisfies(save -> assertThat(save.number()).isEqualTo(6));
    }
}
