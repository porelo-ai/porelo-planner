package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The file of the projects the planner opens again when it starts. */
class GivenProjectsTest {

    private static final String SOURCE = "https://example.org/porelo/store.git";

    @TempDir Path dir;

    private Path state;

    private Map<String, String> environment;

    private GivenProjects kept;

    @BeforeEach
    void make() throws Exception {
        state =
                Files.createDirectory(
                        dir.resolve("state"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        environment = Map.of("XDG_STATE_HOME", state.toString(), "HOME", dir.toString());
        kept = kept(PrivateFiles.of(environment));
    }

    private GivenProjects kept(final PrivateFiles files) {
        return GivenProjects.kept(files, environment, "", LimitFactors.DEFAULT);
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
    void aFileWithAKeyTwiceTextAfterItOrARepositoryNotTakenOpensNoProject() throws Exception {
        // A changed file must not make the planner open a repository other than the one a
        // reader of the file sees, or one putProject would refuse, behind the window's back.
        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        for (final String content :
                List.of(
                        "{\"version\":1,\"version\":1,\"projects\":[]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":"
                                + "\"https://example.org/porelo/other.git\",\"repository\":\""
                                + SOURCE
                                + "\"}]}",
                        "{\"version\":1,\"projects\":[]} {\"version\":1}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":"
                                + "\"https://example.org/porelo/store/\"}]}",
                        "{\"version\":1,\"projects\":[{\"name\":\"alpha\",\"repository\":"
                                + "\"https://example.org/porelo/-store.git\"}]}")) {
            Files.writeString(file(), content);
            final GivenProjects.Read read = kept.read();
            assertThat(read.projects()).as("the projects of %s", content).isEmpty();
            assertThat(read.refused())
                    .as("why, for %s", content)
                    .isEqualTo("the kept projects' file is not one this planner wrote");
        }
    }

    @Test
    void aLinkInPlaceOfTheFileOpensNoProjectAndIsNeverWrittenThrough() throws Exception {
        // A link would make the planner open the projects of, and later replace, a file
        // another account chose.
        assumeThat(RuntimeDirectories.WINDOWS).isFalse();
        final String other =
                "{\"version\":1,\"projects\":[{\"name\":\"other\",\"repository\":\""
                        + SOURCE
                        + "\"}]}";
        final Path elsewhere = dir.resolve("elsewhere.json");
        Files.createFile(
                elsewhere,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(elsewhere, other);
        Files.createDirectories(file().getParent());
        Files.createSymbolicLink(file(), elsewhere);
        final GivenProjects.Read read = kept.read();
        assertThat(read.projects()).as("the projects read through a link").isEmpty();
        assertThat(read.refused())
                .as("why the link is refused")
                .isEqualTo("the kept projects' file is not this account's alone");

        kept.keep(new GivenProjects.Project("alpha", SOURCE, null));
        assertThat(Files.readString(elsewhere)).as("the file the link named").isEqualTo(other);
        assertThat(kept.read().projects())
                .as("the projects kept in a file of the planner's own")
                .containsExactly(new GivenProjects.Project("alpha", SOURCE, null));
    }

    @Test
    void aFileThatCannotBeCheckedForNowKeepsItsProjects() {
        // A file another program holds for a moment would be replaced by one naming a single
        // project, and every other board is no longer polled after a restart.
        final GivenProjects.Project alpha = new GivenProjects.Project("alpha", SOURCE, null);
        final GivenProjects.Project beta = new GivenProjects.Project("beta", SOURCE, "planning");
        kept.keep(alpha);
        kept.keep(beta);
        final AtomicBoolean held = new AtomicBoolean(true);
        final PrivateFiles real = PrivateFiles.of(environment);
        final PrivateFiles files =
                (PrivateFiles)
                        Proxy.newProxyInstance(
                                PrivateFiles.class.getClassLoader(),
                                new Class<?>[] {PrivateFiles.class},
                                (proxy, method, arguments) -> {
                                    if (held.get() && method.getName().equals("requireOwnFile")) {
                                        throw new UncheckedIOException(
                                                "cannot be checked", new IOException("in use"));
                                    }
                                    try {
                                        return method.invoke(real, arguments);
                                    } catch (final InvocationTargetException thrown) {
                                        throw thrown.getCause();
                                    }
                                });
        final GivenProjects unsure = kept(files);

        assertThatThrownBy(() -> unsure.keep(new GivenProjects.Project("gamma", SOURCE, null)))
                .as("a project kept while the file cannot be checked")
                .isInstanceOf(WorkRefusal.class);
        assertThatThrownBy(() -> unsure.forget("alpha"))
                .as("a project forgotten while the file cannot be checked")
                .isInstanceOf(WorkRefusal.class);
        held.set(false);
        assertThat(unsure.read().projects())
                .as("the projects once the file can be checked again")
                .containsExactly(alpha, beta);
    }

    @Test
    void theMockModeKeepsNothing() {
        final GivenProjects none = GivenProjects.none(PrivateFiles.of(Map.of()));
        none.keep(new GivenProjects.Project("alpha", SOURCE, null));
        assertThat(none.read().projects()).isEmpty();
    }
}
