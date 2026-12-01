package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The file of the projects the planner opens again when it starts. */
class GivenProjectsTest {

    private static final String SOURCE = "https://example.org/porelo/store.git";

    @TempDir Path dir;

    private Path state;

    private GivenProjects kept;

    @BeforeEach
    void make() throws Exception {
        state =
                Files.createDirectory(
                        dir.resolve("state"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        final Map<String, String> environment =
                Map.of("XDG_STATE_HOME", state.toString(), "HOME", dir.toString());
        kept = GivenProjects.kept(PrivateFiles.of(environment), environment, "");
    }

    private Path file() {
        return state.resolve("porelo-planner").resolve(GivenProjects.FILE);
    }

    @Test
    void projectsKeptAreReadBackInTheirOrderAndAForgottenOneIsGone() {
        // A project lost from the file is a board no longer polled after a restart.
        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        kept.keep(new GivenProjects.Project("beta", SOURCE, "planning"));
        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        assertThat(kept.read().projects())
                .as("the projects, a source given again kept once")
                .containsExactly(
                        new GivenProjects.Project("alpha", SOURCE, null),
                        new GivenProjects.Project("beta", SOURCE, "planning"));
        kept.forget("alpha");
        kept.forget("gamma");
        assertThat(kept.read().projects())
                .containsExactly(new GivenProjects.Project("beta", SOURCE, "planning"));
        assertThat(kept.read().refused()).isNull();
    }

    @Test
    void theFileIsTheOwnersAlone() throws Exception {
        // Another account that reads it learns which repositories the person plans in.
        assumeThat(RuntimeDirectories.WINDOWS).isFalse();
        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        assertThat(Files.getPosixFilePermissions(file()))
                .containsExactlyInAnyOrder(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        try (var left = Files.list(file().getParent())) {
            assertThat(left.map(each -> each.getFileName().toString()).toList())
                    .as("no temporary file left beside it")
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }

    @Test
    void aFileThisPlannerDidNotWriteOpensNoProject() throws Exception {
        // A changed file must not make the planner clone a URL with a password, or a branch
        // putProject would refuse, behind the window's back.
        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        for (final String content :
                List.of(
                        "not json",
                        "{\"version\":2,\"projects\":[]}",
                        "{\"version\":1,\"projects\":[],\"more\":1}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":"
                                + "\"https://user:secret@example.org/a.git\"}]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"../x\",\"repository\":\""
                                + SOURCE
                                + "\"}]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":\""
                                + SOURCE
                                + "\",\"branch\":\"-x\"}]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":\""
                                + SOURCE
                                + "\",\"token\":\"t\"}]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":\""
                                + SOURCE
                                + "\"},{\"name\":\"alpha\",\"repository\":\""
                                + SOURCE
                                + "\"}]}")) {
            Files.writeString(file(), content);
            final GivenProjects.Read read = kept.read();
            assertThat(read.projects()).as("the projects of %s", content).isEmpty();
            assertThat(read.refused())
                    .as("why, for %s", content)
                    .isEqualTo("the kept projects' file is not one this planner wrote");
        }
        Files.writeString(file(), "x".repeat(GivenProjects.MOST_BYTES + 1));
        assertThat(kept.read().refused()).contains("larger than");
    }

    @Test
    void aLinkInPlaceOfTheFileOpensNoProject() throws Exception {
        // A link would make the planner read, and later replace, a file another account chose.
        assumeThat(RuntimeDirectories.WINDOWS).isFalse();
        final Path elsewhere = Files.writeString(dir.resolve("elsewhere.json"), "{}");
        Files.createDirectories(file().getParent());
        Files.createSymbolicLink(file(), elsewhere);
        assertThat(kept.read().projects()).isEmpty();
        assertThat(kept.read().refused()).isNotNull();
        assertThat(Set.of(Files.readString(elsewhere))).containsExactly("{}");
    }

    @Test
    void theMockModeKeepsNothing() {
        final GivenProjects none = GivenProjects.none(PrivateFiles.of(Map.of()));
        none.keep(new GivenProjects.Project("alpha", SOURCE, null));
        assertThat(none.read().projects()).isEmpty();
    }
}
