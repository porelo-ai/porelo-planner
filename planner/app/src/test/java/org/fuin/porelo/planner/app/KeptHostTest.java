package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The planner's host id, made once in its state directory and read at each start. */
class KeptHostTest {

    private static final PrivateFiles FILES = PrivateFiles.ofSystem();

    private Path runtime;

    @BeforeEach
    void ownDirectory() throws IOException {
        runtime = RuntimeDirectories.create();
    }

    @AfterEach
    void delete() throws IOException {
        RuntimeDirectories.delete(runtime);
    }

    private Map<String, String> environment() {
        return Map.of("XDG_STATE_HOME", runtime.resolve("state").toString());
    }

    /** The state directory the planner keeps its records and its host id in. */
    private Path state() {
        return FILES.directories(
                FILES.base(PrivateFiles.Kind.STATE, environment()),
                true,
                PrivateFiles.Kind.STATE,
                FILES.steps(PrivateFiles.Kind.STATE));
    }

    /** A start of the planner, counting the ids it makes. */
    private KeptHost start(final AtomicInteger made) {
        return new KeptHost(
                FILES,
                environment(),
                "",
                new DurableFile(FILES),
                () -> {
                    made.incrementAndGet();
                    return UUID.randomUUID();
                });
    }

    @Test
    void theFirstStartMakesTheIdOnceAndKeepsIt() throws IOException {
        // Harm: an id made at every read, so the issues a plan marked name a host the planner no
        // longer is, and the plan never starts them.
        final AtomicInteger made = new AtomicInteger();
        final KeptHost host = start(made);

        final String first = host.id();

        assertThat(UUID.fromString(first).toString()).as("an opaque id").isEqualTo(first);
        assertThat(host.id()).as("read again").isEqualTo(first);
        assertThat(made).as("made once").hasValue(1);
        assertThat(Files.readString(state().resolve(KeptHost.FILE), UTF_8).strip())
                .as("kept in the state directory")
                .isEqualTo(first);
    }

    @Test
    void aRestartReadsTheIdKept() {
        // Harm: a restart takes a new id, so every issue a released plan marked is left to a
        // host that no longer exists.
        final AtomicInteger made = new AtomicInteger();
        final String before = start(made).id();

        final String after = start(made).id();

        assertThat(after).as("the same id after a restart").isEqualTo(before);
        assertThat(made).as("made only at the first start").hasValue(1);
    }

    @Test
    void anIdThatCannotBeReadStopsTheStart() throws IOException {
        // Harm: an unreadable id quietly replaced by a new one, so the plans' marked issues are
        // never started and never freed.
        Files.writeString(
                state().resolve(KeptHost.FILE),
                "echo marker\n",
                UTF_8,
                java.nio.file.StandardOpenOption.CREATE_NEW);
        Files.setPosixFilePermissions(
                state().resolve(KeptHost.FILE), PosixFilePermissions.fromString("rw-------"));
        final AtomicInteger made = new AtomicInteger();

        assertThatThrownBy(() -> start(made).id())
                .as("no id the planner wrote")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(KeptHost.FILE);
        assertThat(made).as("none made in its place").hasValue(0);
        assertThat(Files.readString(state().resolve(KeptHost.FILE), UTF_8))
                .as("the file left as it was")
                .isEqualTo("echo marker\n");
    }

    @Test
    void anIdOpenToOthersStopsTheStart() throws IOException {
        // Harm: an id another account could write is taken, so that account decides which issues
        // this planner's plans start.
        final AtomicInteger made = new AtomicInteger();
        start(made).id();
        Files.setPosixFilePermissions(
                state().resolve(KeptHost.FILE), PosixFilePermissions.fromString("rw-rw-rw-"));

        assertThatThrownBy(() -> start(made).id())
                .as("refused as not the account's own")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(KeptHost.FILE);
        assertThat(made).as("none made in its place").hasValue(1);
    }

    @Test
    void anIdGoneWhilePlansAreKeptStopsTheStart() throws IOException {
        // Harm: a lost id replaced by a new one while plans are kept, so their released issues
        // name a host that no longer exists and stay held for good.
        final AtomicInteger made = new AtomicInteger();
        start(made).id();
        Files.createDirectories(state().resolve("example-project").resolve("plans"));
        Files.delete(state().resolve(KeptHost.FILE));

        assertThatThrownBy(() -> start(made).id())
                .as("gone while plans are kept")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("plans are kept");
        assertThat(made).as("none made in its place").hasValue(1);
        assertThat(state().resolve(KeptHost.FILE)).as("still none written").doesNotExist();
    }

    @Test
    void aProjectFolderThatCannotBeLookedIntoMakesNoNewId() throws IOException {
        // Harm: plans kept behind a folder the planner cannot enter are taken as none, so a new id
        // leaves their released issues to a host that no longer exists.
        final AtomicInteger made = new AtomicInteger();
        final Path project = state().resolve("example-project");
        Files.createDirectories(project.resolve("plans"));
        Files.setPosixFilePermissions(project, PosixFilePermissions.fromString("rw-------"));
        try {
            assertThatThrownBy(() -> start(made).id())
                    .as("plans may be kept there")
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            Files.setPosixFilePermissions(project, PosixFilePermissions.fromString("rwx------"));
        }
        assertThat(made).as("none made").hasValue(0);
        assertThat(state().resolve(KeptHost.FILE)).as("none written").doesNotExist();
    }

    @Test
    void aPlansEntryThatIsNoFolderOrALinkedProjectMakesNoNewId() throws IOException {
        // Harm: a plans entry or a project the scan cannot judge is taken as no plan, so a new id
        // is made where plans may be kept.
        final AtomicInteger made = new AtomicInteger();
        Files.createDirectories(state().resolve("example-project"));
        Files.writeString(state().resolve("example-project").resolve("plans"), "echo marker\n");

        assertThatThrownBy(() -> start(made).id())
                .as("a plans entry that is a file")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is no folder");

        Files.delete(state().resolve("example-project").resolve("plans"));
        final Path elsewhere = Files.createDirectories(runtime.resolve("elsewhere"));
        Files.createSymbolicLink(state().resolve("linked-project"), elsewhere);

        assertThatThrownBy(() -> start(made).id())
                .as("a project that is a link")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("linked-project");
        assertThat(made).as("none made").hasValue(0);
    }

    @Test
    void aFileBesideTheProjectsIsPassedOver() throws IOException {
        // Harm: a stray file in the state directory stops every first start.
        final AtomicInteger made = new AtomicInteger();
        Files.createDirectories(state().resolve("example-project"));
        Files.writeString(state().resolve("notes.txt"), "echo marker\n");

        start(made).id();

        assertThat(made).as("made, no plan being kept").hasValue(1);
    }
}
