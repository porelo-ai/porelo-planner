package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The analyses' journal files in a project's state directory. */
class AnalysisJournalTest {

    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");

    @TempDir Path project;

    private AnalysisJournal journal() {
        return new AnalysisJournal(PrivateFiles.ofSystem(), () -> project);
    }

    private Path file(final String id) {
        return project.resolve("analyses").resolve(id + ".jsonl");
    }

    // Harm: a restart loses an analysis, or reads its events back otherwise than journaled.
    @Test
    void aNewJournalOverTheSameDirectoryReadsBackEveryAnalysisAsJournaled() {
        final AnalysisJournal before = journal();
        AnalysisCodecTest.every().forEach(event -> before.append("a2", event));
        before.append("a1", new Event.Accepted(AT));

        final AnalysisJournal after = journal();

        assertThat(after.analyses()).as("every analysis, sorted").containsExactly("a1", "a2");
        assertThat(after.events("a2"))
                .as("every event in order")
                .containsExactlyElementsOf(AnalysisCodecTest.every());
    }

    // Harm: a project that never had an analysis cannot be read, or gets a directory unasked.
    @Test
    void aProjectWithoutAnalysesHasNoneAndNoDirectory() {
        assertThat(journal().analyses()).isEmpty();
        assertThat(project.resolve("analyses")).doesNotExist();
    }

    // Harm: another account on the machine reads the person's answers and the agents' results.
    @Test
    void eachFileIsTheAccountsAlone() throws IOException {
        journal().append("a1", new Event.Accepted(AT));

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file("a1"))))
                .as("the file read and written by its owner only")
                .isEqualTo("rw-------");
        assertThat(
                        PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(project.resolve("analyses"))))
                .as("the directory the owner's only")
                .isEqualTo("rwx------");
    }

    // Harm: an analysis whose file was changed by hand is read as something it never was.
    @Test
    void aBrokenLineBeforeTheLastFailsClosed() throws IOException {
        final AnalysisJournal journal = journal();
        journal.append("a1", new Event.Accepted(AT));
        Files.writeString(file("a1"), "{\"broken\":true}\n", StandardOpenOption.APPEND);
        journal.append("a1", new Event.Accepted(AT));

        assertThatThrownBy(() -> journal.events("a1"))
                .as("refused, not read past")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Harm: an append a stop cut short makes the whole analysis unreadable, or its half event is
    // taken.
    @Test
    void aLastLineWithoutItsLineBreakIsLeftOutAndCutBack() throws IOException {
        final AnalysisJournal journal = journal();
        journal.append("a1", new Event.Accepted(AT));
        Files.writeString(
                file("a1"),
                "{\"at\":\"2026-12-21T10:00:00Z\",\"kind\":\"acc",
                StandardOpenOption.APPEND);

        assertThat(journal.events("a1")).as("the whole event alone").hasSize(1);
        journal.append("a1", new Event.BoundReached(AT, Event.Bound.USAGE, 5L));
        assertThat(journal().events("a1"))
                .as("the next append follows the last whole line")
                .containsExactly(
                        new Event.Accepted(AT), new Event.BoundReached(AT, Event.Bound.USAGE, 5L));
        assertThat(Files.readString(file("a1"), StandardCharsets.UTF_8))
                .as("ends with its line break")
                .endsWith("\n");
    }

    // Harm: a file named outside the pattern is written or read as an analysis.
    @Test
    void anIdOutsideThePatternIsRefused() {
        assertThatThrownBy(() -> journal().events("../a1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
