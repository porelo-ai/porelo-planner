package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.fuin.porelo.planner.store.local.UnforcedDirectories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Where a local project's items are kept as a use case, over a local store in a directory of the
 * test's own and without HTTP.
 */
@EnabledOnOs(OS.LINUX)
class TrackerServiceTest {

    private static final TrackedProject PROJECT =
            new TrackedProject(
                    null,
                    "",
                    LocalDirectoryStores.KIND,
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of("plans")),
                    new Workflow(List.of("Idea", "Backlog", "Done"), List.of(), List.of("Done")),
                    "files",
                    states -> states.isEmpty() ? "Idea" : states.getFirst());

    @TempDir Path temp;

    private final List<String> opened = new ArrayList<>();

    private final UnforcedDirectories disk = new UnforcedDirectories();

    private ItemsDirectories directories;

    private Projects projects;

    private TrackerService service;

    @BeforeEach
    void serve() throws Exception {
        final Path data =
                Files.createDirectory(
                        temp.resolve("data"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwxr-xr-x")));
        final Map<String, String> environment =
                Map.of(
                        "HOME",
                        temp.toString(),
                        "XDG_DATA_HOME",
                        data.toString(),
                        "XDG_STATE_HOME",
                        temp.resolve("state").toString());
        directories = disk.itemsDirectories(environment);
        final LocalDirectoryStores local =
                new LocalDirectoryStores(
                        PrivateFiles.ofSystem(), environment, Clock.systemUTC(), directories);
        projects =
                TestProjects.of(
                        (project, repository, branch) -> {
                            opened.add(project);
                            return project.equals("github")
                                    ? github()
                                    : local.open(project, PROJECT, () -> PROJECT);
                        });
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        projects.put("github", "git@example.org:a/porelo-store.git", null);
        opened.clear();
        service = new TrackerService(projects.tracker(), directories);
    }

    private static PlanningStore github() {
        return new PlanningStore() {
            @Override
            public Board board() {
                throw new StoreException.Unreadable("porelo-store", "not read in this test");
            }

            @Override
            public Board refresh() {
                return board();
            }

            @Override
            public Tracker tracker() {
                return Tracker.adapter("github", "GitHub");
            }
        };
    }

    private Path own(final String name) throws Exception {
        return Files.createDirectory(
                temp.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @Test
    void aChosenDirectoryIsKeptAndTheStoreIsOpenedAnewOnIt() throws Exception {
        // Harm: the choice is kept but the store goes on reading the old directory, or the
        // reverse, so the person's items are written where nobody looks.
        final Path own = own("own");

        final Tracker tracker = service.setItemsDirectory("alpha", service.checked(own.toString()));

        assertThat(tracker.items()).as("the directory in use").isEqualTo(own.toString());
        assertThat(directories.kept("alpha"))
                .as("the choice kept")
                .isEqualTo(new ItemsDirectories.Chosen(own));
        assertThat(opened).as("the store opened anew on the choice").containsExactly("alpha");
    }

    @Test
    void aChoiceThatMayNotLastIsInUseAndRefusedUntilItsDirectoryIsForced() throws Exception {
        // Harm: the file names one directory and the running store another, so what is saved until
        // the next start is missing after it; or a choice sent again is told as kept unforced.
        final Path own = own("own");
        for (final Path chosen : new Path[] {own, null}) {
            disk.fails = true;
            for (final String call : List.of("the choice", "the same choice again")) {
                assertThat(catchThrowable(() -> service.setItemsDirectory("alpha", chosen)))
                        .as("%s of %s", call, chosen)
                        .isInstanceOfSatisfying(
                                WorkRefusal.class,
                                refused -> {
                                    assertThat(refused.name()).isEqualTo("SavesUnavailable");
                                    assertThat(refused.parameters())
                                            .containsEntry("nothingSaved", false);
                                });
                final Tracker used = projects.store("alpha").tracker();
                assertThat(used.items())
                        .as("the directory in use after %s of %s", call, chosen)
                        .isEqualTo(chosen == null ? used.defaultItems() : chosen.toString());
                assertThat(directories.kept("alpha"))
                        .as("the choice kept after %s of %s", call, chosen)
                        .isEqualTo(
                                chosen == null
                                        ? new ItemsDirectories.Default()
                                        : new ItemsDirectories.Chosen(chosen));
            }

            disk.fails = false;
            disk.forced = 0;
            service.setItemsDirectory("alpha", chosen);
            assertThat(disk.forced).as("forced before %s is told as kept", chosen).isEqualTo(1);
        }
    }

    @Test
    void theDirectoryInUseChosenAgainOpensNothing() {
        // Harm: a choice of nothing new closes and opens the store under a save that runs.
        service.setItemsDirectory("alpha", null);

        assertThat(opened).as("no store opened").isEmpty();
        assertThat(directories.kept("alpha"))
                .as("the default kept")
                .isInstanceOf(ItemsDirectories.Default.class);
    }

    @Test
    void aProjectNotKeptLocallyIsRefusedAsNotOffered() {
        // Harm: a GitHub project keeps a directory that nothing reads.
        final Throwable refused = catchThrowable(() -> service.keepsItemsDirectory("github"));

        assertThat(refused).as("the refusal").isInstanceOf(WorkRefusal.class);
        assertThat(((WorkRefusal) refused).name()).as("its name").isEqualTo("NotOffered");
        service.keepsItemsDirectory("alpha");
    }

    @Test
    void aDirectoryThatCannotBeUsedIsRefusedAndNothingIsKept() {
        // Harm: items are kept in a directory made by a typo.
        final Path missing = temp.resolve("missing");

        assertThat(catchThrowable(() -> service.checked(missing.toString())))
                .as("a missing directory")
                .isInstanceOf(StoreException.ItemsDirectoryRefused.class);
        assertThat(missing).as("never made").doesNotExist();
        assertThat(directories.kept("alpha"))
                .as("nothing kept")
                .isInstanceOf(ItemsDirectories.Default.class);
    }
}
