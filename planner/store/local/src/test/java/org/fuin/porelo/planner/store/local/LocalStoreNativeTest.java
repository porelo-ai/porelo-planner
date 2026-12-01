package org.fuin.porelo.planner.store.local;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StageMetrics;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The local store's item files read and written in a native image that holds no metadata but the
 * jars' own, run by {@code -Pnative}.
 */
@Tag("linux")
@EnabledOnOs(OS.LINUX)
class LocalStoreNativeTest {

    @TempDir Path temp;

    // Prevents a native planner from losing an item it wrote to the local directory, or its stage
    // result, for want of the Jackson metadata the local store must ship itself.
    @Test
    void anItemAndItsStageResultSurviveBeingWrittenAndReadBack() throws Exception {
        final Path items =
                Files.createDirectory(
                        temp.resolve("items"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        final TrackedProject project =
                new TrackedProject(
                        null,
                        "",
                        "local",
                        "",
                        ProjectRepository.named(List.of("plans", "engine")),
                        new Workflow(
                                List.of("Idea", "Backlog", "Analyzing", "Analyzed", "Done"),
                                List.of(),
                                List.of("Done")),
                        new Work(Map.of(), List.of()),
                        "files",
                        states -> states.isEmpty() ? "Idea" : states.getFirst());
        final Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        final PrivateFiles files = PrivateFiles.of(Map.of());
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items, files, project, () -> project, StageMetrics.NONE, clock);

        final NewIssue.Added added =
                store.createIssue(
                        store.board().revision(),
                        new NewIssue("engine", "Keep the data", "The data survives", "S"));
        store.save(added.board().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        store.saveResult(
                new StageResult(
                        WorkRule.Result.ANALYSIS,
                        List.of(
                                new StageResult.ForIssue(
                                        added.id(),
                                        "Analyzing",
                                        "Analyzed",
                                        "Keep one copy.",
                                        "S",
                                        "One file",
                                        null,
                                        List.of(),
                                        List.of())),
                        List.of()));

        final Issue read =
                new LocalDirectoryStore(
                                items, files, project, () -> project, StageMetrics.NONE, clock)
                        .issue(added.id());
        assertThat(read.title()).as("the title read back from the file").isEqualTo("Keep the data");
        assertThat(read.state()).as("the state the stage result moved it to").isEqualTo("Analyzed");
        assertThat(Files.readString(items.resolve("engine-1.md")))
                .as("the head the file keeps, written as JSON, and the plan the stage added")
                .contains("\"format\" : \"local-item-1\"", "Keep one copy.");
    }
}
