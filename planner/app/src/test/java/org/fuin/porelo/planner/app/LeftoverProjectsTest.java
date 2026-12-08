package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the planner does with the projects file an earlier planner left in its state directory. */
class LeftoverProjectsTest {

    private static final PrivateFiles FILES = PrivateFiles.ofSystem();

    private Path base;

    @BeforeEach
    void makeBase() throws IOException {
        base = RuntimeDirectories.create();
    }

    @AfterEach
    void deleteBase() throws IOException {
        RuntimeDirectories.delete(base);
    }

    private Path state() {
        return FILES.directories(
                base, true, PrivateFiles.Kind.STATE, FILES.steps(PrivateFiles.Kind.STATE));
    }

    @Test
    void aFileLeftByAnEarlierPlannerIsDeletedOnceAtTheStart() throws Exception {
        // Harm: the file stays, names projects and repositories nobody reads, and misleads.
        final Path file = state().resolve("projects.json");
        Files.writeString(file, "{}", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(
                file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));

        assertThat(LeftoverProjects.remove(FILES, Map.of(), base.toString()))
                .as("a file was there to delete")
                .isTrue();
        assertThat(file).as("the file after the start").doesNotExist();
        assertThat(LeftoverProjects.remove(FILES, Map.of(), base.toString()))
                .as("nothing is there the second time")
                .isFalse();
    }

    @Test
    void aLinkNamedLikeTheFileIsLeftAloneAndItsTargetIsNeverTouched() throws Exception {
        // Harm: a link someone else placed would lead the delete to a file that is not ours.
        final Path target = base.resolve("precious");
        Files.writeString(target, "keep", StandardCharsets.UTF_8);
        final Path link = state().resolve("projects.json");
        Files.createSymbolicLink(link, target);

        assertThat(LeftoverProjects.remove(FILES, Map.of(), base.toString()))
                .as("a link is no file of ours to delete")
                .isFalse();
        assertThat(target).as("the link's target").exists();
        assertThat(Files.isSymbolicLink(link)).as("the link itself").isTrue();
    }
}
