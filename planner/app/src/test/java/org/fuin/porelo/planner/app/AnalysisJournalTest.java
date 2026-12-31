package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/** The analyses' journal files in a project's state directory. */
class AnalysisJournalTest {

    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");

    @TempDir Path project;

    private AnalysisJournal journal() {
        return new AnalysisJournal(PrivateFiles.ofSystem(), () -> project);
    }

    /** A journal whose disk refuses the force of the append with the given number, from 1. */
    private AnalysisJournal refusingForce(final int refused) {
        return new AnalysisJournal(
                PrivateFiles.ofSystem(),
                () -> project,
                new DiskForce() {
                    private int forced;

                    @Override
                    public void file(final Path file) throws IOException {
                        forced++;
                        if (forced == refused) {
                            throw new IOException("the disk refused");
                        }
                        super.file(file);
                    }
                });
    }

    private static Event made() {
        return AnalysisCodecTest.every().stream()
                .filter(Event.Made.class::isInstance)
                .findFirst()
                .orElseThrow();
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

    // Harm: an analysis is missing from the person's list and nothing says why, or the log shows
    // what stands in the journal.
    @Test
    void aJournalThatCannotBeReadIsNamedInTheLogWithItsLineAndNothingOfIt() throws IOException {
        final AnalysisJournal journal = journal();
        journal.append("a1", new Event.Accepted(AT));
        Files.writeString(
                file("a1"),
                "{\"at\":\"a word of the person\",\"kind\":\"accepted\"}\n",
                StandardOpenOption.APPEND);
        final Logger logger = (Logger) LoggerFactory.getLogger(AnalysisJournal.class);
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            assertThatThrownBy(() -> journal.events("a1"))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            logger.detachAppender(lines);
        }

        assertThat(lines.list)
                .as("one line for each time it is opened")
                .singleElement()
                .satisfies(
                        line -> {
                            assertThat(line.getFormattedMessage())
                                    .contains("The analysis a1 cannot be read", "line 2")
                                    .doesNotContain("a word of the person");
                            assertThat(line.getThrowableProxy()).as("no trace").isNull();
                        });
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
        journal.append("a1", new Event.BoundReached(AT, Event.Bound.USAGE, 5L, List.of()));
        assertThat(journal().events("a1"))
                .as("the next append follows the last whole line")
                .containsExactly(
                        new Event.Accepted(AT),
                        new Event.BoundReached(AT, Event.Bound.USAGE, 5L, List.of()));
        assertThat(Files.readString(file("a1"), StandardCharsets.UTF_8))
                .as("ends with its line break")
                .endsWith("\n");
    }

    // Harm: a restart shows two analyses of the same stories, one of which was answered as failed.
    @Test
    void anAnalysisWhoseFirstAppendFailedIsNotThereAfterARestart() {
        final AnalysisJournal journal = refusingForce(1);
        assertThatThrownBy(() -> journal.append("a1", made()))
                .as("the failed append is told")
                .isInstanceOf(UncheckedIOException.class);
        journal.append("a2", made());

        final AnalysisJournal after = journal();

        assertThat(after.analyses()).as("the next try's analysis alone").containsExactly("a2");
        assertThat(after.events("a2")).as("as it was journaled").containsExactly(made());
    }

    // Harm: an accepted proposal's issue stands on the board, the restart has forgotten it, and the
    // next acceptance creates it a second time.
    @Test
    void anAnswerThatNamesACreatedIssueIsReadAfterARestartThoughItsForceFailed() {
        final Event answered =
                AnalysisCodecTest.every().stream()
                        .filter(
                                event ->
                                        event instanceof Event.Answered answer
                                                && answer.filed() != null)
                        .findFirst()
                        .orElseThrow();
        final AnalysisJournal journal = refusingForce(2);
        journal.append("a1", made());
        assertThatThrownBy(() -> journal.append("a1", answered))
                .as("the failed append is told")
                .isInstanceOf(UncheckedIOException.class);

        assertThat(journal().events("a1"))
                .as("the answer with the created issue's id")
                .containsExactly(made(), answered);
    }

    // Harm: a file named outside the pattern is written or read as an analysis.
    @Test
    void anIdOutsideThePatternIsRefused() {
        assertThatThrownBy(() -> journal().events("../a1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
