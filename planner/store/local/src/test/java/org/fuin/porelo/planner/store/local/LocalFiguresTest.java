package org.fuin.porelo.planner.store.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A run's figures added to an item file once and kept in it. */
class LocalFiguresTest {

    private static final List<String> FIELDS = List.of("Minutes", "Tokens", "Stages");

    @TempDir private Path temp;

    private Path items;

    private LocalDirectoryStore store;

    private String id;

    @BeforeEach
    void anIssue() throws Exception {
        items =
                Files.createDirectory(
                        temp.resolve("items"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        store =
                new LocalDirectoryStore(
                        items,
                        PrivateFiles.ofSystem(),
                        LocalDirectoryStoreTest.PROJECT,
                        () -> LocalDirectoryStoreTest.PROJECT,
                        Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        id = issue();
    }

    private String issue() {
        return store.createIssue(
                        store.board().revision(),
                        new NewIssue("engine", "Keep the data", "The data survives", "S"))
                .id();
    }

    private static RunFigures run(
            final String task,
            final int run,
            final @Nullable Double minutes,
            final @Nullable Long taskTokens) {
        return new RunFigures(task, run, minutes, 0, 1, taskTokens);
    }

    private void write(final RunFigures figures) {
        store.writeAlone(new Command.AddFigures("figures", id, figures));
    }

    private Path file() {
        return items.resolve(id.replace('#', '-') + ".md");
    }

    private LocalItem item() throws Exception {
        return LocalItem.read(
                Files.readString(file()),
                "engine",
                Integer.parseInt(id.substring(id.indexOf('#') + 1)));
    }

    private Map<String, Double> fields() throws Exception {
        return item().fields().entrySet().stream()
                .filter(field -> FIELDS.contains(field.getKey()))
                .collect(
                        Collectors.toMap(
                                Map.Entry::getKey, field -> Double.valueOf(field.getValue())));
    }

    /** Sets a field by hand, or takes it out for null, and lets the store read it. */
    private void sets(final String field, final @Nullable Double value) throws Exception {
        final LocalItem item = item();
        item.number(field, value);
        Files.writeString(file(), item.text());
        store.refresh();
    }

    private static Map<String, Double> sums(
            final double minutes, final double tokens, final double stages) {
        return Map.of("Minutes", minutes, "Tokens", tokens, "Stages", stages);
    }

    @Test
    void theSameRunWrittenTwiceIsAddedOnce() throws Exception {
        // Harm: a save sent again after a lost answer counts the run's work twice.
        write(run("a", 1, 12.5, 100L));
        final String once = Files.readString(file());

        write(run("a", 1, 40.0, 900L));

        assertThat(fields()).as("the run once").isEqualTo(sums(12.5, 100, 1));
        assertThat(store.board().issue(id).orElseThrow().tokens())
                .as("the new tokens are read back as they were added")
                .isEqualTo(100.0);
        assertThat(Files.readString(file())).as("the file untouched").isEqualTo(once);
    }

    @Test
    void fieldsAnEntryNeverReachedAreFinishedByTheNextTry() throws Exception {
        // Harm: an entry kept without its fields, or with the first alone, loses the run's work.
        for (final List<String> missing : List.of(FIELDS, FIELDS.subList(1, 3))) {
            id = issue();
            write(run("a", 1, 12.5, 100L));
            for (final String field : missing) {
                sets(field, null);
            }

            write(run("a", 1, 99.0, 999L));

            assertThat(fields()).as("without %s", missing).isEqualTo(sums(12.5, 100, 1));
            assertThat(item().figures()).as("one entry").hasSize(1);
        }
    }

    @Test
    void anOlderRunReplayedChangesNothing() throws Exception {
        // Harm: a late resend of an older run takes the newer work out.
        write(run("a", 1, 10.0, 100L));
        write(run("b", 1, 5.0, 30L));
        final String both = Files.readString(file());

        write(run("a", 1, 10.0, 100L));

        assertThat(fields()).as("both runs").isEqualTo(sums(15, 130, 2));
        assertThat(Files.readString(file())).as("the file untouched").isEqualTo(both);
    }

    @Test
    void aRunLeftPendingIsInTheSumTheNextOneWrites() throws Exception {
        // Harm: the next run is added to fields the one before never reached.
        write(run("a", 1, 10.0, 100L));
        for (final String field : FIELDS) {
            sets(field, null);
        }

        write(run("b", 1, 5.0, 30L));

        assertThat(fields()).as("both runs").isEqualTo(sums(15, 130, 2));
        write(run("b", 1, 5.0, 30L));
        assertThat(fields()).as("sent again").isEqualTo(sums(15, 130, 2));
    }

    @Test
    void aSecondRunAddsTheNewTokensAndCatchesUpThoseNotKnown() throws Exception {
        // Harm: the task's whole count is added at each run, or an uncounted run's is lost.
        write(run("a", 1, 10.0, 100L));
        write(run("a", 2, 10.0, 160L));
        assertThat(fields()).as("100 and 60").isEqualTo(sums(20, 160, 2));
        write(run("a", 3, null, null));
        assertThat(fields()).as("only the stage").isEqualTo(sums(20, 160, 3));

        write(run("a", 4, 10.0, 200L));

        assertThat(fields()).as("the 40 of both runs").isEqualTo(sums(30, 200, 4));
    }

    @Test
    void theIssuesOfARunGetAllItsTokensTogether() throws Exception {
        // Harm: each part rounded on its own loses or invents tokens at every run.
        double whole = 0;
        for (int at = 0; at < 3; at++) {
            id = issue();
            write(new RunFigures("a", 1, 1.0, at / 3.0, (at + 1) / 3.0, 100L));
            whole += fields().getOrDefault("Tokens", 0.0);
        }

        assertThat(whole).as("the tokens of the three").isEqualTo(100);
    }

    @Test
    void aFieldAPersonEditedIsKeptAndAddedTo() throws Exception {
        // Harm: a person's correction is written over.
        write(run("a", 1, 10.0, 100L));
        sets("Minutes", 50.0);

        write(run("a", 1, 10.0, 100L));
        assertThat(fields()).as("the edit stands").isEqualTo(sums(50, 100, 1));

        write(run("b", 1, 5.0, 30L));
        assertThat(fields()).as("and is added to").isEqualTo(sums(55, 130, 2));
    }

    @Test
    void anEntryThatCannotBeReadRefusesTheSaveAndIsKept() throws Exception {
        // Harm: figures added beside a memory nobody can read count a run twice, or the write
        // erases every entry of the issue.
        write(run("a", 1, 10.0, 100L));
        final String broken = Files.readString(file()).replace("\"run\" : 1", "\"run\" : \"one\"");
        Files.writeString(file(), broken);
        store.refresh();

        assertThatThrownBy(() -> write(run("b", 1, 5.0, 30L)))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("no figures are added beside them");

        assertThat(Files.readString(file())).as("the file untouched").isEqualTo(broken);
    }

    @Test
    void anEarlierRunAddedLateLeavesNoTokensToBeCountedAgain() throws Exception {
        // Harm: a run sent again after the next one sets the count back, so the run after that adds
        // tokens the issue holds already.
        write(run("a", 2, 20.0, 160L));
        write(run("a", 1, 10.0, 100L));

        write(run("a", 3, 30.0, 200L));

        assertThat(fields())
                .as("the task's 200 tokens once, and each run's minutes")
                .isEqualTo(sums(60, 200, 3));
    }

    @Test
    void stagesAndFiguresStandBesideEachOther() throws Exception {
        // Harm: a stage saved after a run drops the run's entry, so the run is added again; or the
        // run's entry makes the stages unreadable.
        write(run("a", 1, 10.0, 100L));
        store.saveResult(
                store.board().revision(),
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(id, "Idea", "Backlog", null))),
                new StageEntry("k1", "plan", "done", "agent", null, null, 7, 2, Map.of()));

        write(run("a", 1, 10.0, 100L));

        assertThat(fields())
                .as("the run once, the stage's figures never")
                .isEqualTo(sums(10, 100, 1));
        assertThat(item().stages()).as("the stage").hasSize(1);
        assertThat(item().figures()).as("the run").hasSize(1);
    }

    @Test
    void anItemWithoutFiguresKeepsItsTextThroughAWriteThatAddsNone() throws Exception {
        // Harm: every item file of a project changes at the first save.
        store.saveResult(
                store.board().revision(),
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(new StageResult.Verdict(id, "Idea", "Backlog", null))),
                new StageEntry("k1", "plan", "done", "agent", null, null, 7, 2, Map.of()));
        final String before = Files.readString(file());

        assertThat(item().copy().text()).as("read and written back").isEqualTo(before);
        assertThat(before).as("no word of figures").doesNotContain("taskTokens");
    }
}
