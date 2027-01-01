package org.fuin.porelo.planner.store.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CallPhases;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageEntry;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class LocalDirectoryStoreTest {

    @TempDir Path temp;

    private Path items;

    private final PrivateFiles files = PrivateFiles.ofSystem();

    private static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

    private static final Workflow WORKFLOW =
            new Workflow(
                            List.of("Idea", "Backlog", "Analyzing", "Analyzed", "Done"),
                            List.of(),
                            List.of("Done"))
                    .marked(List.of("Analyzing"), null);

    static final TrackedProject PROJECT =
            new TrackedProject(
                    null,
                    "",
                    "local",
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("plans", "engine")),
                    WORKFLOW,
                    "files",
                    states -> states.isEmpty() ? "Idea" : states.getFirst());

    @BeforeEach
    void directory() throws Exception {
        items =
                Files.createDirectory(
                        temp.resolve("items"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
    }

    /** Empty local stores must not look as if they know a release has no completions. */
    @Test
    void releaseCutsAreUnsupportedEvenWhenTheLocalDirectoryIsEmpty() {
        assertThatThrownBy(() -> store().finishedStories(java.time.LocalDate.of(2026, 1, 2)))
                .as("the local format stores no story close times")
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("close times");
    }

    private LocalDirectoryStore store() {
        return new LocalDirectoryStore(items, files, PROJECT, () -> PROJECT, CLOCK);
    }

    private LocalDirectoryStore store(final TrackedProject project) {
        return new LocalDirectoryStore(items, files, project, () -> project, CLOCK);
    }

    private static TrackedProject ruledBy(final TrackedProject.StoryStates states) {
        return new TrackedProject(
                null,
                "",
                "local",
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("plans", "engine")),
                WORKFLOW,
                "files",
                states);
    }

    @Test
    void theFoldersTheProjectFileNamesReachTheAssistantsBriefThroughTheBoard() {
        // Harm: an assistant of a local project is sent to folders Porelo never made.
        final TrackedProject project =
                new TrackedProject(
                        null,
                        "",
                        "local",
                        List.of(
                                new org.fuin.porelo.planner.store.ProjectRepository(
                                        "plans", "example"),
                                new org.fuin.porelo.planner.store.ProjectRepository(
                                        "engine", "lib")),
                        WORKFLOW,
                        "files",
                        states -> states.isEmpty() ? "Idea" : states.getFirst());

        assertThat(
                        org.fuin.porelo.planner.core.BoardAssistant.offer(
                                        store(project).board(), agents(), "An idea", null, null)
                                .prompt())
                .as("each repository beside the folder the project file names")
                .contains(
                        "`plans`, read at `/workspace/example/`",
                        "`engine`, read at `/workspace/lib/`");
    }

    /** Work rules that name one agent, which the assistant runs with. */
    private static org.fuin.porelo.planner.core.Work agents() {
        return new org.fuin.porelo.planner.core.Work(
                java.util.Map.of(
                        "Analyzing",
                        new org.fuin.porelo.planner.core.WorkRule(
                                List.of("Backlog"),
                                "Analyzed",
                                null,
                                null,
                                org.fuin.porelo.planner.core.WorkRule.Per.STORY,
                                List.of("AGENT"),
                                "Analyze it.",
                                java.util.Map.of("codex", "model"),
                                new org.fuin.porelo.planner.core.Role(
                                        "author",
                                        org.fuin.porelo.planner.core.Role.End.PUSHES_WORK,
                                        org.fuin.porelo.planner.core.Role.Workspace.OWN,
                                        false,
                                        false,
                                        List.of(org.fuin.porelo.planner.core.Role.Right.PUSH)))),
                List.of());
    }

    @Test
    void noIssueOfALocalDirectorySaysSinceWhenItStandsInItsState() {
        // Harm: a file's time, which moves with any edit, is told as when the issue entered its
        // state.
        final LocalDirectoryStore store = store();
        issue(store);

        assertThat(store.board().issues())
                .isNotEmpty()
                .allSatisfy(issue -> assertThat(issue.stateSince()).isNull());
    }

    @Test
    void aLocalStoryWarnsOfItsIssueBehindIt() {
        // Harm: a local story shown as built hides the issue still waiting, so nobody plans it.
        final LocalDirectoryStore store =
                store(
                        ruledBy(
                                new TrackedProject.StoryStates() {
                                    @Override
                                    public String storyState(final List<String> issueStates) {
                                        return "Analyzed";
                                    }

                                    @Override
                                    public Optional<Warning> behind(
                                            final String storyState,
                                            final List<String> ids,
                                            final List<String> issueStates) {
                                        return Optional.of(
                                                Warning.issueBehindStory(ids, storyState));
                                    }
                                }));
        final NewIssue.Added first = issue(store);
        final NewIdea.Added story =
                store.createStoryFromIssues(
                        first.board().revision(),
                        new StoryFromIssues("One", "Gain", "Test", "High", List.of(first.id())));

        assertThat(store.board().story(story.story()).orElseThrow().warnings())
                .extracting(Warning::kind)
                .contains(Warning.ISSUE_BEHIND_STORY);
    }

    @Test
    void aLocalWorkflowWithoutARuleIsTheBoardsFaultAndPlacesNoStory() {
        // Harm: a local workflow the rule cannot read puts every story in its first state,
        // unwarned.
        final LocalDirectoryStore store =
                store(
                        ruledBy(
                                new TrackedProject.StoryStates() {
                                    @Override
                                    public @org.jspecify.annotations.Nullable String storyState(
                                            final List<String> issueStates) {
                                        return null;
                                    }

                                    @Override
                                    public Optional<String> fault() {
                                        return Optional.of("no rule");
                                    }
                                }));
        final NewIssue.Added first = issue(store);
        final NewIdea.Added story =
                store.createStoryFromIssues(
                        first.board().revision(),
                        new StoryFromIssues("One", "Gain", "Test", "High", List.of(first.id())));

        final Board read = store.board();
        assertThat(read.faults()).contains("no rule");
        assertThat(read.story(story.story()).orElseThrow().state()).isEmpty();
    }

    private LocalDirectoryStore store(final PrivateFiles hooked) {
        return new LocalDirectoryStore(items, hooked, PROJECT, () -> PROJECT, CLOCK);
    }

    private LocalDirectoryStore store(
            final PrivateFiles given, final TrackedStores.Source again, final DiskForce force) {
        return new LocalDirectoryStore(
                items,
                items,
                given,
                PROJECT,
                again,
                CLOCK,
                LocalDirectoryStore.LOCK_WAIT,
                message -> {},
                force);
    }

    private static NewIssue.Added issue(final LocalDirectoryStore store) {
        return store.createIssue(
                store.board().revision(),
                new NewIssue("engine", "Keep the data", "The data survives", "S"));
    }

    private void edit(final String name, final UnaryOperator<String> edit) throws Exception {
        final Path file = items.resolve(name);
        Files.writeString(file, edit.apply(Files.readString(file)));
    }

    @Test
    void aWaitForTheDirectorysLockIsCountedAsALocksAlsoWhenItEndsRefused() throws Exception {
        // Harm: a call refused after a long wait, the one a person asks about, looks like slow
        // code.
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items,
                        files,
                        PROJECT,
                        () -> PROJECT,
                        CLOCK,
                        java.time.Duration.ofMillis(50));
        final CompletableFuture<String> line;
        try (var held = new org.fuin.porelo.planner.store.files.FileProjectLock(items).acquire()) {
            line =
                    CompletableFuture.supplyAsync(
                            () -> {
                                final CallPhases phases = CallPhases.open(System::nanoTime);
                                assertThatThrownBy(store::refresh)
                                        .as("refused after the lock wait")
                                        .isInstanceOf(StoreException.Busy.class);
                                return phases.end();
                            });
            assertThat(line.get(5, TimeUnit.SECONDS))
                    .as("the wait stands as a lock's")
                    .contains(", lock 1 in ");
        }
    }

    @Test
    void retireReturnsOnlyOnceTheCallHoldingTheLockHasEnded() throws Exception {
        // Harm: a store opened over the directory while the retired store's save still writes
        // interleaves their files.
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items,
                        files,
                        PROJECT,
                        () -> PROJECT,
                        CLOCK,
                        java.time.Duration.ofMillis(50));
        final var save = new org.fuin.porelo.planner.store.files.FileProjectLock(items).acquire();
        final CompletableFuture<Void> retiring = CompletableFuture.runAsync(store::retire);
        try {
            assertThatThrownBy(() -> retiring.get(500, TimeUnit.MILLISECONDS))
                    .as("retire while the save holds the lock, well past the lock wait")
                    .isInstanceOf(TimeoutException.class);
        } finally {
            save.close();
        }
        retiring.get(5, TimeUnit.SECONDS);
    }

    @Test
    void retireWarnsWhileItWaitsNamingTheProjectAndTheHolder() throws Exception {
        // Harm: a retire that waits for a save says nothing, so a hang is not told to anyone.
        final List<String> said = new java.util.concurrent.CopyOnWriteArrayList<>();
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items,
                        items,
                        files,
                        PROJECT,
                        () -> PROJECT,
                        CLOCK,
                        java.time.Duration.ofMillis(50),
                        said::add,
                        new DiskForce());
        final var save = new org.fuin.porelo.planner.store.files.FileProjectLock(items).acquire();
        final java.util.concurrent.CompletableFuture<Void> retiring =
                java.util.concurrent.CompletableFuture.runAsync(store::retire);
        try {
            final long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (said.isEmpty() && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            assertThat(said).as("the warnings said").isNotEmpty();
            assertThat(said.getFirst())
                    .as("names the repository and the holder")
                    .contains("repository plans")
                    .contains("this planner");
        } finally {
            save.close();
        }
        retiring.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void retireOfAnInterruptedThreadEndsAtOnceAndKeepsTheFlag() throws Exception {
        // Harm: a retiring thread that is interrupted while a save holds the lock spins at full
        // speed and never returns.
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items,
                        files,
                        PROJECT,
                        () -> PROJECT,
                        CLOCK,
                        java.time.Duration.ofMillis(50));
        final var save = new org.fuin.porelo.planner.store.files.FileProjectLock(items).acquire();
        final java.util.concurrent.atomic.AtomicReference<Throwable> thrown =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean flag =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Thread retiring =
                new Thread(
                        () -> {
                            try {
                                store.retire();
                            } catch (final Throwable e) {
                                thrown.set(e);
                                flag.set(Thread.currentThread().isInterrupted());
                            }
                        });
        retiring.setDaemon(true);
        try {
            retiring.start();
            Thread.sleep(200);
            retiring.interrupt();
            retiring.join(2_000);

            assertThat(retiring.isAlive()).as("the interrupted retire ended").isFalse();
        } finally {
            save.close();
            retiring.interrupt();
            retiring.join(5_000);
        }
        assertThat(thrown.get())
                .as("the retire fails loudly")
                .isInstanceOf(StoreException.Busy.class);
        assertThat(flag.get()).as("the interrupt flag stays set").isTrue();
    }

    @Test
    void aPlansMarkIsRefusedAndNothingIsWritten() throws Exception {
        // Harm: a release on a local project writes a field this store never reads back, so the
        // plan runs on issues no planner sees as held.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);

        assertThatThrownBy(
                        () ->
                                store.save(
                                        added.board().revision(),
                                        Writes.plans(Map.of(added.id(), "host-1/plan-2"))))
                .isInstanceOfSatisfying(
                        StoreException.NotSavable.class,
                        refused -> assertThat(refused.field()).isEqualTo("Plan"));

        assertThat(store().board().issue(added.id()).orElseThrow().plan())
                .as("no plan holds the issue")
                .isNull();
    }

    @Test
    void aBoardAndAMoveReadBackFromTheDirectory() throws Exception {
        // Harm: planning without a forge loses a new issue or its move, or sends a local id to one.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        store.save(added.board().revision(), new Writes(Map.of(added.id(), "Backlog"), Map.of()));

        final Board read = store().board();
        assertThat(added.id()).as("the repository's first number").isEqualTo("engine#1");
        assertThat(read.issue(added.id()).orElseThrow().state())
                .as("the move survives reopening")
                .isEqualTo("Backlog");
        assertThat(Files.readString(items.resolve("engine-1.md")))
                .as("the file holds the state")
                .contains("\"Status\" : \"Backlog\"");
        assertThat(read.tracked()).as("no tracker keeps a local board").isFalse();
        assertThat(read.issue(added.id()).orElseThrow().link()).as("no invented link").isNull();
    }

    /** A local save's project-file reads belong to the same helper phase as a tracker save's. */
    @Test
    void aLocalWriteTimesItsProjectFileReads() {
        // Harm: a local save's Git reads are reported as slow planner work.
        final AtomicLong nanos = new AtomicLong();
        final LocalDirectoryStore store =
                new LocalDirectoryStore(
                        items,
                        files,
                        PROJECT,
                        () -> {
                            nanos.addAndGet(11_000);
                            return PROJECT;
                        },
                        CLOCK);
        final NewIssue.Added added = issue(store);
        final CallPhases phases = CallPhases.open(nanos::get);
        final String line;
        try {
            store.save(
                    added.board().revision(), new Writes(Map.of(added.id(), "Backlog"), Map.of()));
        } finally {
            line = phases.end();
        }

        assertThat(store.board().issue(added.id()).orElseThrow().state())
                .as("the save still writes the move")
                .isEqualTo("Backlog");
        assertThat(line)
                .as("the project-file reads before and after the write are helper time")
                .contains("took 22 us", "files helper 2 in 22 us", "tracker 0 calls 0 us")
                .endsWith("not named 0 us");
    }

    @Test
    void pollingSeesContentsAndAStaleSaveWritesNothing() throws Exception {
        // Harm: a stale window overwrites a hand edit that kept the file's size and time.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        final var modified = Files.getLastModifiedTime(items.resolve("engine-1.md"));
        edit("engine-1.md", text -> text.replace("Keep the data", "Save the data"));
        Files.setLastModifiedTime(items.resolve("engine-1.md"), modified);

        final Board polled = store.poll();
        assertThat(polled.issue(added.id()).orElseThrow().title())
                .as("the contents count in the poll's digest")
                .isEqualTo("Save the data");
        assertThatThrownBy(
                        () ->
                                store.save(
                                        added.board().revision(),
                                        new Writes(Map.of(added.id(), "Done"), Map.of())))
                .as("a write reads the directory again")
                .isInstanceOf(StoreException.StaleRevision.class);
        assertThat(store().issue(added.id()).state())
                .as("the stale move wrote nothing")
                .isEqualTo("Idea");
    }

    @Test
    void twoWritersTakeDifferentNumbers() throws Exception {
        // Harm: two writers give two issues one file, and one overwrites the other.
        final LocalDirectoryStore first = store();
        final LocalDirectoryStore second = store();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Callable<String>> writers =
                    List.of(() -> createWithRetry(first), () -> createWithRetry(second));
            final var results = executor.invokeAll(writers);
            assertThat(Set.of(results.get(0).get(), results.get(1).get()))
                    .as("one number per writer")
                    .containsExactlyInAnyOrder("engine#1", "engine#2");
        }
        assertThat(store().board().issues()).as("both issues stand").hasSize(2);
    }

    private static String createWithRetry(final LocalDirectoryStore store) {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                return issue(store).id();
            } catch (final StoreException.StaleRevision stale) {
                store.refresh();
            }
        }
        throw new AssertionError("The writer could not retry a moved revision");
    }

    @Test
    void aStageSavedTwiceIsKeptOnceAndAddsNoFigures() throws Exception {
        // Harm: a stage handed in again is kept twice, or counts the work its run adds a second
        // time.
        final StageEntry stage =
                new StageEntry(
                        "task/1:2",
                        "plan",
                        "done",
                        "agent",
                        "model",
                        "high",
                        7,
                        2,
                        Map.of("codex_input_tokens", 100L));
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        store.save(added.board().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        final StageResult result =
                new StageResult(
                        StageResult.Kind.ANALYSIS,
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
                                        List.of())));
        saved(store, result, stage);
        // The issue is moved back by hand, so the same result can be handed in again.
        store.save(store.board().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        saved(store, result, stage);

        final String text = Files.readString(items.resolve("engine-1.md"));
        assertThat(store().issue(added.id()).minutes())
                .as("the minutes, which the run alone adds")
                .isNull();
        assertThat(text)
                .as("the stage, with the end the store wrote, and no figure of it")
                .contains("1970-01-01T00:00:00Z")
                .doesNotContain("\"Stages\"", "\"Tokens\"");
        assertThat(text.split("task/1:2", -1)).as("the stage is kept once").hasSize(2);
    }

    @Test
    void aResultSentAgainOnceItsIssueMovedWritesNothingMore() throws Exception {
        // Harm: a result whose answer was lost is refused when it is sent again, since its issue
        // stands in the state it moved it to, or counts its stage twice.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        store.save(added.board().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        saved(store, analysis(added.id()), STAGE);
        final String written = Files.readString(items.resolve("engine-1.md"));

        saved(store, analysis(added.id()), STAGE);

        assertThat(Files.readString(items.resolve("engine-1.md")))
                .as("the issue after the second save")
                .isEqualTo(written);
    }

    @Test
    void aResultOverAPartAPersonWroteSinceItsJudgingIsAnsweredAsAConflictNamingIt()
            throws Exception {
        // Harm: a result put off is sent again on the file as a person left it meanwhile, and
        // their plan is written over.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        store.save(added.board().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        final Map<String, String> stood = store.stood(store().issue(added.id()));
        final Path file = items.resolve("engine-1.md");
        Files.writeString(file, Files.readString(file) + "\n## Plan\n\nTheirs.\n");
        final Board read = store.refresh();
        final String text = Files.readString(file);

        final org.fuin.porelo.planner.store.Written written =
                store.writeAlone(
                        new org.fuin.porelo.planner.store.Command.SaveResult(
                                "save/0",
                                added.id(),
                                analysis(added.id()),
                                null,
                                org.fuin.porelo.planner.store.Basis.of(read),
                                org.fuin.porelo.planner.store.Recheck.none(),
                                stood));

        assertThat(Files.readString(file)).as("the file").isEqualTo(text);
        assertThat(written)
                .as("the answer")
                .isEqualTo(
                        new org.fuin.porelo.planner.store.Written.Conflict(List.of("THEIRS:Plan")));
    }

    @Test
    void aReadinessCheckMovesTheIssueAndAddsWhyItIsNotReadyOnceToItsFindings() throws Exception {
        // Harm: a readiness check sizes an issue or rewrites its body, loses why it went back, or
        // adds the reason again when the same save is sent after a move by hand.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        final NewIssue.Added ready = issue(store);
        store.save(
                store.board().revision(),
                new Writes(Map.of(added.id(), "Analyzing", ready.id(), "Analyzing"), Map.of()));
        final String before = Files.readString(items.resolve("engine-1.md"));
        final String why = "Not ready: it lacks a plan. None.";
        final StageResult back =
                new StageResult(
                        StageResult.Kind.READINESS,
                        List.of(),
                        List.of(
                                new StageResult.Verdict(added.id(), "Analyzing", "Idea", why),
                                new StageResult.Verdict(ready.id(), "Analyzing", "Backlog", null)));

        saved(store, back, null);
        store.save(
                store.board().revision(),
                new Writes(Map.of(added.id(), "Analyzing", ready.id(), "Analyzing"), Map.of()));
        saved(store, back, null);

        final Issue read = store().issue(added.id());
        assertThat(read.state()).as("moved back").isEqualTo("Idea");
        assertThat(read.size()).as("its size as it was").isEqualTo("S");
        final String text = Files.readString(items.resolve("engine-1.md"));
        assertThat(text).as("the reason under the findings").contains("## Findings", "- " + why);
        assertThat(text.split(java.util.regex.Pattern.quote(why), -1))
                .as("the reason kept once")
                .hasSize(2);
        assertThat(before).as("the file had no findings before").doesNotContain("## Findings");
        final Issue moved = store().issue(ready.id());
        assertThat(moved.state()).as("the ready one moved on").isEqualTo("Backlog");
        assertThat(Files.readString(items.resolve("engine-2.md")))
                .as("the ready one's file holds no finding")
                .doesNotContain("## Findings", "Not ready");
    }

    @Test
    void badFieldsStayOnTheBoardWithWarnings() throws Exception {
        // Harm: a broken field or link makes a named item vanish from planning.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        edit(
                "engine-1.md",
                text ->
                        text.replace("\"Idea\"", "\"Unknown state\"")
                                .replace("\"S\"", "\"Enormous\"")
                                .replace(
                                        "\"blockedBy\" : [ ]", "\"blockedBy\" : [ \"engine#9\" ]"));

        final Issue read = store.refresh().issue(added.id()).orElseThrow();
        assertThat(read.warnings())
                .as("a bad state, size and blocker are warnings on the item")
                .extracting(Warning::kind)
                .contains(
                        Warning.STATE_OUTSIDE_WORKFLOW,
                        Warning.UNKNOWN_SIZE,
                        Warning.BLOCKER_OUTSIDE_PROJECT);
    }

    @Test
    void aCreatedIdeaAndIssueAreOnTheBoardEachCreateAnswersWithTheirVersions() {
        // Harm: a story or issue just made answers 404, or a write on it right after is refused
        // as missing its version, since the board answered lacks it.
        final LocalDirectoryStore store = store();

        final NewIdea.Added idea =
                store.createIdea(
                        store.board().revision(),
                        new NewIdea(
                                "An idea",
                                "A gain",
                                "A test",
                                "High",
                                List.of(new NewIssue("engine", "First", "One.", "S"))));
        final NewIssue.Added issue =
                store.createIssue(
                        idea.board().revision(),
                        new NewIssue(
                                "engine",
                                "Second",
                                "Two.",
                                "S",
                                Worker.AGENT,
                                null,
                                null,
                                idea.story(),
                                null,
                                List.of()));

        assertThat(idea.board().story(idea.story()).map(Story::issues))
                .as("the idea's story on the board it answered, with its issue")
                .contains(idea.issues());
        assertThat(idea.issues())
                .as("each issue of the idea on that board, with its version")
                .allSatisfy(
                        id -> assertThat(idea.board().issue(id).map(Issue::version)).isPresent());
        assertThat(issue.board().issue(issue.id()))
                .as("the issue on the board its create answered")
                .isPresent();
        assertThat(issue.board().story(idea.story()).map(Story::issues))
                .as("its story lists it")
                .hasValueSatisfying(ids -> assertThat(ids).contains(issue.id()));
        assertThat(store().board().issue(issue.id())).as("the board read again").isPresent();
    }

    @Test
    void aStoryMadeWithoutIssuesHoldsTheFirstStateAndOneWithThemFollowsThem() throws Exception {
        // Harm: a story whose issues its analysis finds states none, or one made with its issues
        // states one of its own.
        final LocalDirectoryStore store = store();
        final NewIdea.Added alone =
                store.createIdea(
                        store.board().revision(),
                        new NewIdea("Alone", "A gain", "A test", "High", List.of()));
        final NewIdea.Added with =
                store.createIdea(
                        alone.board().revision(),
                        new NewIdea(
                                "With",
                                "A gain",
                                "A test",
                                "High",
                                List.of(new NewIssue("engine", "First", "One.", "S"))));

        final String first = alone.board().workflow().states().getFirst();
        assertThat(Files.readString(items.resolve(alone.story().replace('#', '-') + ".md")))
                .as("the story alone")
                .contains("\"Status\" : \"" + first + "\"");
        assertThat(Files.readString(items.resolve(with.story().replace('#', '-') + ".md")))
                .as("the story with an issue")
                .doesNotContain("\"Status\"");
    }

    @Test
    void aStoryWithoutIssuesStandsWhereItWasMovedAndOneWithThemFollowsThem() {
        // Harm: a story whose pre-analysis runs still stands in the first state on a local board,
        // so nobody finds its assistant and a second one is started for it.
        final TrackedProject building =
                new TrackedProject(
                        null,
                        "",
                        "local",
                        PROJECT.repositories(),
                        new Workflow(
                                List.of("Idea", "Backlog", "Building", "Done"),
                                List.of(),
                                List.of("Done"),
                                List.of("Building")),
                        "files",
                        states -> states.isEmpty() ? null : states.getFirst());
        final LocalDirectoryStore store = store(building);
        final NewIdea.Added alone =
                store.createIdea(
                        store.board().revision(),
                        new NewIdea("Alone", "A gain", "A test", "High", List.of()));
        final NewIdea.Added with =
                store.createIdea(
                        alone.board().revision(),
                        new NewIdea(
                                "With",
                                "A gain",
                                "A test",
                                "High",
                                List.of(new NewIssue("engine", "First", "One.", "S"))));
        final List<String> states = with.board().workflow().states();
        store.save(
                with.board().revision(),
                new Writes(
                        Map.of(),
                        Map.of(alone.story(), states.get(1), with.story(), states.get(1))));

        final Board read = store(building).board();
        assertThat(read.story(alone.story()).orElseThrow().state())
                .as("the story without issues, read anew")
                .isEqualTo(states.get(1));
        assertThat(read.story(with.story()).orElseThrow().state())
                .as("the story that follows its issue")
                .isEqualTo(states.getFirst());

        store(building)
                .save(
                        read.revision(),
                        new Writes(Map.of(), Map.of(alone.story(), states.getFirst())));
        assertThat(store(building).board().story(alone.story()).orElseThrow().state())
                .as("the story moved back")
                .isEqualTo(states.getFirst());
    }

    @Test
    void theVersionsACreateAnswersAreTheOnesTheNextReadGives() {
        // Harm: the first change of a story just made from an idea is refused as changed, though
        // nobody touched it, since the board read next holds it at another version.
        final NewIdea.Added idea =
                store().createIdea(
                                store().board().revision(),
                                new NewIdea(
                                        "An idea",
                                        "A gain",
                                        "A test",
                                        "High",
                                        List.of(new NewIssue("engine", "First", "One.", "S"))));
        final Set<String> made = new java.util.HashSet<>(idea.issues());
        made.add(idea.story());

        final Basis answered = Basis.of(idea.board());

        assertThat(made).as("the story and its issue").hasSize(2);
        assertThatCode(() -> answered.unchanged(store().board(), made))
                .as("the versions answered, judged on the board read again")
                .doesNotThrowAnyException();
    }

    @Test
    void topicLabelsAreSavedAndALabelOfTheFilesOwnIsShownKeptAndWarned() throws Exception {
        // Harm: a label written into the file by hand vanishes on the next save, a new issue's
        // labels are lost, or one that hides text reaches the window.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added =
                store.createIssue(
                        store.board().revision(),
                        new NewIssue(
                                "engine",
                                "Keep the data",
                                "The data survives",
                                "S",
                                Worker.AGENT,
                                null,
                                null,
                                null,
                                null,
                                List.of("tests")));
        final Issue made = store().board().issue(added.id()).orElseThrow();
        assertThat(made.labels()).as("the new issue's label").containsExactly("tests");
        assertThat(made.warnings()).as("a topic label warns of nothing").isEmpty();

        edit(
                "engine-1.md",
                text -> text.replace("\"tests\"", "\"needs-design\", \"a\\u202Eb\", \"tests\""));
        final Issue read = store.refresh().issue(added.id()).orElseThrow();
        assertThat(read.labels())
                .as("the file's own label shown, the one that hides text left out")
                .containsExactly("needs-design", "tests");
        assertThat(read.warnings()).extracting(Warning::kind).containsExactly("UnknownLabel");
        assertThat(read.warnings().getFirst().holdsWork()).as("it holds nothing back").isFalse();

        store.setText(
                store.board().revision(),
                added.id(),
                new TextEdit(TextEdit.Kind.ISSUE, null, Map.of(), Set.of(), List.of("usability")));

        assertThat(store().board().issue(added.id()).orElseThrow().labels())
                .as("the topic label replaced, the file's own kept")
                .containsExactly("needs-design", "usability");
        assertThat(Files.readString(items.resolve("engine-1.md")))
                .as("the label that hides text kept in the file")
                .contains("a\u202Eb");
    }

    @Test
    void aPlatformLabelIsSavedAndReadBackWithoutAWarning() throws Exception {
        // Harm: macos written by an edit read back as a label of the file's own, warned of as
        // unknown, so every issue about a platform carries a warning.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added =
                store.createIssue(
                        store.board().revision(),
                        new NewIssue(
                                "engine",
                                "Run on a Mac",
                                "The engine starts on macOS",
                                "S",
                                Worker.AGENT,
                                null,
                                null,
                                null,
                                null,
                                List.of("windows")));

        store.setText(
                store.board().revision(),
                added.id(),
                new TextEdit(
                        TextEdit.Kind.ISSUE, null, Map.of(), Set.of(), List.of("tests", "macos")));

        final Issue read = store().board().issue(added.id()).orElseThrow();
        assertThat(read.labels())
                .as("windows taken off, macos put on")
                .containsExactly("tests", "macos");
        assertThat(read.warnings()).as("a platform label warns of nothing").isEmpty();
    }

    @Test
    void linkedOversizedAndSecondNamedFilesAreFaultsAndOtherEntriesDoNotWakePolling()
            throws Exception {
        // Harm: a placed link or hard link reads another file, or a huge file is read whole.
        final LocalDirectoryStore store = store();
        issue(store);
        final Board before = store.board();
        Files.createDirectory(items.resolve("engine-9.md"));
        Files.writeString(items.resolve(".engine-1.md.swp"), "noise");
        Files.createDirectory(items.resolve(".git"));
        assertThat(store.poll())
                .as("entries of no item's name do not wake polling")
                .isSameAs(before);

        final Path secret = Files.writeString(temp.resolve("secret"), "a secret");
        Files.createSymbolicLink(items.resolve("engine-2.md"), secret);
        Files.writeString(items.resolve("engine-3.md"), "x".repeat((1 << 20) + 1));
        Files.createLink(items.resolve("engine-4.md"), secret);
        final Board read = store.poll();
        assertThat(read.issues()).as("no refused file is read").hasSize(1);
        assertThat(read.faults())
                .as("each refused name is told")
                .anyMatch(f -> f.startsWith("engine-2.md") && f.contains("link"))
                .anyMatch(f -> f.startsWith("engine-3.md") && f.contains("1 MiB"))
                .anyMatch(f -> f.startsWith("engine-4.md") && f.contains("second name"))
                .noneMatch(f -> f.contains(temp.toString()));
    }

    @Test
    void tooManyItemFilesAreRefusedUnread() throws Exception {
        // Harm: a directory flooded with item files is read whole on every poll.
        final LocalDirectoryStore store = store();
        for (int number = 1; number <= LocalReader.MOST_ITEMS + 1; number++) {
            Files.createFile(items.resolve("engine-" + number + ".md"));
        }

        final Board read = store.refresh();
        assertThat(read.faults())
                .as("the directory is named, no file is read")
                .containsExactly(
                        "The items directory holds more than "
                                + LocalReader.MOST_ITEMS
                                + " item files; none is read");
    }

    @Test
    void mismatchedHeadsAndCaseCollisionsAreFaults() throws Exception {
        // Harm: two case variants or a mismatched head redirect a save to the wrong item.
        final LocalDirectoryStore store = store();
        issue(store);
        Files.copy(items.resolve("engine-1.md"), items.resolve("engine-2.md"));
        Files.copy(items.resolve("engine-1.md"), items.resolve("Engine-1.md"));

        final Board read = store.refresh();
        assertThat(read.issues()).as("ambiguous names and mismatched heads are left out").isEmpty();
        assertThat(read.faults())
                .as("all three files are named")
                .anyMatch(f -> f.startsWith("engine-1.md"))
                .anyMatch(f -> f.startsWith("Engine-1.md"))
                .anyMatch(f -> f.startsWith("engine-2.md"));
    }

    @Test
    void everyReadAndWriteChecksTheDirectoryAgain() throws Exception {
        // Harm: a directory replaced after opening is made again or written through a link.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        final Path elsewhere = temp.resolve("elsewhere");
        Files.move(items, elsewhere);

        assertThatThrownBy(store::refresh)
                .as("a missing directory is refused")
                .isInstanceOf(StoreException.ItemsDirectoryRefused.class)
                .hasMessageNotContaining(temp.toString());
        assertThatThrownBy(store::board)
                .as("the board held is refused too")
                .isInstanceOf(StoreException.ItemsDirectoryRefused.class);
        assertThat(items).as("a read does not make it").doesNotExist();
        Files.createSymbolicLink(items, elsewhere);
        assertThatThrownBy(
                        () ->
                                store.setFields(
                                        added.board().revision(),
                                        added.id(),
                                        new Fields(
                                                Set.of(Fields.Field.SIZE), "M", null, null, null)))
                .as("a write does not follow a replaced directory")
                .isInstanceOf(StoreException.ItemsDirectoryRefused.class);
        assertThat(Files.readString(elsewhere.resolve("engine-1.md")))
                .as("nothing was written through the link")
                .doesNotContain("\"M\"");
    }

    @Test
    void anEditToWhatAnIssueHoldsIsToldAsNoChange() throws Exception {
        // Harm: a board change that writes nothing is answered as saved.
        final LocalDirectoryStore store = store();
        final String id = issue(store).id();
        final String title = store.board().issue(id).orElseThrow().title();

        assertThat(store.textChanges(id, titled(title))).as("the title it has").isFalse();
        assertThat(store.textChanges(id, titled(" " + title + " ")))
                .as("the title it has, with spaces around")
                .isFalse();
        assertThat(store.textChanges(id, titled(title + " more"))).as("another title").isTrue();
    }

    private static TextEdit titled(final String title) {
        return new TextEdit(TextEdit.Kind.ISSUE, title, Map.of(), Set.of());
    }

    @Test
    void aStorysOpeningParagraphAndWhatMustBeTrueAreSavedInItsFile() throws Exception {
        // Harm: a story's goal edited in the window is refused or lost on reopening, or written
        // below the story's test where it is not read as the goal.
        final LocalDirectoryStore store = store();
        final NewIssue.Added first = issue(store);
        final NewIdea.Added story =
                store.createStoryFromIssues(
                        store.board().revision(),
                        new StoryFromIssues(
                                "A story", "Keep data", "Read it", "High", List.of(first.id())));

        store.setText(
                store.board().revision(),
                story.story(),
                new TextEdit(
                        TextEdit.Kind.STORY,
                        null,
                        Map.of(
                                TextEdit.Part.COVERS,
                                "The data of one engine.",
                                TextEdit.Part.WHAT_MUST_BE_TRUE,
                                "Every read finds the data."),
                        Set.of()));

        assertThat(store().board().story(story.story()).orElseThrow().description())
                .as("the story read again from its file")
                .containsSubsequence(
                        "The data of one engine.\n\n**What must be true.** Every read finds the"
                                + " data.\n\n",
                        "**What a user gains.** Keep data",
                        "**The test.** Read it");

        store.setText(
                store.board().revision(),
                story.story(),
                new TextEdit(
                        TextEdit.Kind.STORY,
                        null,
                        Map.of(TextEdit.Part.WHAT_MUST_BE_TRUE, "Every read.\n\nEvery write."),
                        Set.of()));

        assertThat(store().board().story(story.story()).orElseThrow().description())
                .as("several paragraphs as a section after the story's test")
                .containsSubsequence(
                        "The data of one engine.",
                        "**What a user gains.** Keep data",
                        "**The test.** Read it",
                        "## What must be true\n\nEvery read.\n\nEvery write.")
                .doesNotContain("**What must be true.**");
    }

    @Test
    void everyPriorityOfAStoryAndAnIssueIsReadBackAsItWasSet() {
        // Harm: a story or an issue a person set to Highest or Lowest comes back without a
        // priority, sorted among those of Medium and warned of a priority nobody knows.
        final LocalDirectoryStore store = store();
        final String issue = issue(store).id();
        final String story =
                store.createStoryFromIssues(
                                store.board().revision(),
                                new StoryFromIssues(
                                        "A story", "Keep data", "Read it", "Low", List.of(issue)))
                        .story();
        for (final String priority : Story.PRIORITIES) {
            store.save(
                    store.board().revision(),
                    new Writes(Map.of(), Map.of(), Map.of(), Map.of(story, priority)));
            store.setFields(
                    store.board().revision(),
                    issue,
                    new Fields(Set.of(Fields.Field.PRIORITY), null, null, priority, null));

            final Board read = store().board();

            assertThat(read.story(story).orElseThrow().priority())
                    .as("the story set to %s", priority)
                    .isEqualTo(priority);
            assertThat(read.issue(issue).orElseThrow().priority())
                    .as("the issue set to %s", priority)
                    .isEqualTo(priority);
            assertThat(
                            java.util.stream.Stream.concat(
                                            read.story(story).orElseThrow().warnings().stream(),
                                            read.issue(issue).orElseThrow().warnings().stream())
                                    .map(Warning::kind))
                    .as("no warning of a priority set to %s", priority)
                    .doesNotContain(Warning.UNKNOWN_PRIORITY, Warning.NO_PRIORITY);
        }
    }

    @Test
    void storiesFieldsLinksAndTextAreSavedTogether() throws Exception {
        // Harm: an edit by hand in the window is lost on reopening, or the stages are edited.
        final LocalDirectoryStore store = store();
        final NewIssue.Added first = issue(store);
        final NewIssue.Added second = issue(store);
        store.save(
                second.board().revision(), new Writes(Map.of(first.id(), "Analyzing"), Map.of()));
        saved(store, analysis(first.id()), STAGE);
        final String stages = stages("engine-1.md");
        final NewIdea.Added story =
                store.createStoryFromIssues(
                        store.board().revision(),
                        new StoryFromIssues(
                                "A story", "Keep data", "Read it", "High", List.of(first.id())));
        store.setStoryIssues(
                story.board().revision(), story.story(), List.of(second.id(), first.id()));
        store.setBlockedBy(store.board().revision(), second.id(), List.of(first.id()));
        store.setFields(
                store.board().revision(),
                first.id(),
                new Fields(Set.of(Fields.Field.ESTIMATE), null, 20, null, null));
        store.setText(
                store.board().revision(),
                first.id(),
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        "A new title",
                        Map.of(TextEdit.Part.PLAN, "One safe write."),
                        Set.of()));

        final Board read = store().board();
        assertThat(story.story())
                .as("the story in the project's own repository")
                .isEqualTo("plans#1");
        assertThat(read.story(story.story()).orElseThrow().priority())
                .as("the story keeps its priority, read back from its head")
                .isEqualTo("High");
        assertThat(read.story(story.story()).orElseThrow().issues())
                .as("the story keeps its order")
                .containsExactly(second.id(), first.id());
        assertThat(read.issue(second.id()).orElseThrow().blockedBy())
                .as("the blocker stands")
                .containsExactly(first.id());
        assertThat(read.issue(first.id()).orElseThrow().estimate())
                .as("the estimate stands")
                .isEqualTo(20.0);
        assertThat(read.issue(first.id()).orElseThrow().text())
                .as("the edited section stands")
                .contains("One safe write.");
        assertThat(read.issue(first.id()).orElseThrow().warnings())
                .as("parent and list agree")
                .isEmpty();
        assertThat(stages("engine-1.md")).as("the stages are not edited").isEqualTo(stages);
    }

    @Test
    void aStoryFromIssuesTakesAnIssueAnotherStoryHoldsOutOfThatStory() throws Exception {
        // Harm: an issue ends in two stories, and a work rule counts it under the wrong one.
        final LocalDirectoryStore store = store();
        final NewIssue.Added first = issue(store);
        final NewIdea.Added story =
                store.createStoryFromIssues(
                        first.board().revision(),
                        new StoryFromIssues("One", "Gain", "Test", "High", List.of(first.id())));

        final NewIdea.Added moved =
                store.createStoryFromIssues(
                        story.board().revision(),
                        new StoryFromIssues("Two", "Gain", "Test", "High", List.of(first.id())));

        assertThat(moved.board().story(moved.story()).orElseThrow().issues())
                .as("the new story holds the issue")
                .containsExactly(first.id());
        assertThat(moved.board().story(story.story()).orElseThrow().issues())
                .as("the story it left stays, without it")
                .isEmpty();
        assertThat(moved.board().issue(first.id()).orElseThrow().warnings())
                .as("parent and lists agree")
                .isEmpty();
    }

    @Test
    void anIssueHungIntoAStoryLeavesTheStoryThatHeldItInOneSave() throws Exception {
        // Harm: an issue stands in two stories, or moving it takes two saves a failure splits.
        final LocalDirectoryStore store = store();
        final NewIssue.Added first = issue(store);
        final NewIdea.Added from =
                store.createStoryFromIssues(
                        first.board().revision(),
                        new StoryFromIssues("From", "Gain", "Test", "High", List.of(first.id())));
        final NewIssue.Added second = issue(store);
        final NewIdea.Added to =
                store.createStoryFromIssues(
                        second.board().revision(),
                        new StoryFromIssues("To", "Gain", "Test", "High", List.of(second.id())));

        final Board moved =
                store.setStoryIssues(
                        to.board().revision(), to.story(), List.of(second.id(), first.id()));

        assertThat(moved.story(to.story()).orElseThrow().issues())
                .as("the story it joined")
                .containsExactly(second.id(), first.id());
        assertThat(moved.story(from.story()).orElseThrow().issues())
                .as("the story it left stays, without it")
                .isEmpty();
        assertThat(store().board().issue(first.id()).orElseThrow().warnings())
                .as("read back, parent and lists agree")
                .isEmpty();
    }

    /** Three issues and a story over the first, its body naming the second under Also needs. */
    private LocalDirectoryStore alsoNeedsBoard(final List<String> ids) throws Exception {
        final LocalDirectoryStore store = store();
        final NewIssue.Added first = issue(store);
        final NewIssue.Added second = issue(store);
        final NewIssue.Added third = issue(store);
        ids.addAll(List.of(first.id(), second.id(), third.id()));
        store.createStoryFromIssues(
                third.board().revision(),
                new StoryFromIssues("Holder", "Gain", "Test", "High", List.of(first.id())));
        edit("plans-1.md", text -> text + "\n## Also needs\n\n- " + second.id() + "\n");
        return store;
    }

    @Test
    void anIssueAnotherStoryHoldsOnlyUnderAlsoNeedsIsRefusedForAStoryListAndForANewStory()
            throws Exception {
        // Harm: the issue is added to the story and stays listed in the other story's body, so it
        // stands in two stories, and the body is never edited to make it one.
        final List<String> ids = new ArrayList<>();
        final LocalDirectoryStore store = alsoNeedsBoard(ids);
        final Board board = store.refresh();
        assertThat(board.story("plans#1").orElseThrow().issues())
                .as("the holder lists the second issue by its body")
                .containsExactly(ids.get(0), ids.get(1));
        final String holder = Files.readString(items.resolve("plans-1.md"));

        assertThatThrownBy(
                        () ->
                                store.createStoryFromIssues(
                                        board.revision(),
                                        new StoryFromIssues(
                                                "New",
                                                "Gain",
                                                "Test",
                                                "High",
                                                List.of(ids.get(1), ids.get(2)))))
                .as("a new story over an issue only an Also needs line holds")
                .isInstanceOfSatisfying(
                        StoreException.NotSavable.class,
                        e ->
                                assertThat(e.getMessage())
                                        .as("it names the issue and the story")
                                        .contains(ids.get(1), "plans#1", "Also needs"));

        assertThat(Files.readString(items.resolve("plans-1.md")))
                .as("the holder's body is never edited")
                .isEqualTo(holder);
        assertThat(store().board().stories())
                .as("no story was made")
                .extracting(Story::id)
                .containsExactly("plans#1");
    }

    @Test
    void aStoryListTakingAnIssueAnotherStoryHoldsOnlyUnderAlsoNeedsIsRefused() throws Exception {
        // Harm: the story takes the issue while another story's body still lists it.
        final List<String> ids = new ArrayList<>();
        final LocalDirectoryStore store = alsoNeedsBoard(ids);
        final Board board = store.refresh();
        final NewIdea.Added other =
                store.createStoryFromIssues(
                        board.revision(),
                        new StoryFromIssues("Other", "Gain", "Test", "High", List.of(ids.get(2))));

        assertThatThrownBy(
                        () ->
                                store.setStoryIssues(
                                        other.board().revision(),
                                        other.story(),
                                        List.of(ids.get(2), ids.get(1))))
                .as("a story list over an issue only an Also needs line holds")
                .isInstanceOfSatisfying(
                        StoreException.NotSavable.class,
                        e ->
                                assertThat(e.getMessage())
                                        .as("it names the issue and the story")
                                        .contains(ids.get(1), "plans#1", "Also needs"));

        assertThat(store().board().issue(ids.get(1)).orElseThrow().parent())
                .as("the issue was not hung under the story")
                .isNull();
    }

    private static final StageEntry STAGE =
            new StageEntry(
                    "task/1:2",
                    "plan",
                    "done",
                    "agent",
                    "model",
                    "high",
                    7,
                    2,
                    Map.of("codex_input_tokens", 100L));

    private static StageResult analysis(final String id) {
        return new StageResult(
                StageResult.Kind.ANALYSIS,
                List.of(
                        new StageResult.ForIssue(
                                id,
                                "Analyzing",
                                "Analyzed",
                                "Keep one copy.",
                                "S",
                                "One file",
                                null,
                                List.of(),
                                List.of())));
    }

    private String stages(final String name) throws Exception {
        final String text = Files.readString(items.resolve(name));
        return text.substring(text.indexOf(LocalItem.STAGES_LINE));
    }

    @Test
    void unreadableStagesAreKeptThroughEveryWriteAndNoStageIsSavedOverThem() throws Exception {
        // Harm: a typo in the stages by hand, then a move, erases every recorded stage for good.
        final LocalDirectoryStore store = store();
        final NewIssue.Added added = issue(store);
        final String broken =
                "\n"
                        + LocalItem.STAGES_LINE
                        + "\n## Stages\n\n```json\n[ { \"key\" : \"task/1:1\",\n```\n";
        edit("engine-1.md", text -> text + broken);
        store.save(
                store.refresh().revision(), new Writes(Map.of(added.id(), "Analyzing"), Map.of()));
        store.setText(
                store.board().revision(),
                added.id(),
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        "A new title",
                        Map.of(TextEdit.Part.PLAN, "One safe write."),
                        Set.of()));

        final String written = Files.readString(items.resolve("engine-1.md"));
        assertThat(written)
                .as("the unread stages stand as they were written")
                .contains("One safe write.")
                .endsWith(broken);
        assertThat(store.board().issue(added.id()).orElseThrow().warnings())
                .as("the board still warns")
                .extracting(Warning::kind)
                .contains("LocalStagesUnclear");
        assertThatThrownBy(() -> saved(store, analysis(added.id()), STAGE))
                .as("a stage is refused in fixed words")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("its stages cannot be read, so no stage is saved over them");
        assertThat(Files.readString(items.resolve("engine-1.md")))
                .as("nothing was written over them")
                .isEqualTo(written);
    }

    @Test
    void aPipeSwappedInForAnItemFileAfterItWasListedIsLeftOutAtOnce() throws Exception {
        // Harm: a named pipe put in an item file's place between the look at it and its read
        // blocks the read until a writer comes, holding the project's lock, so no poll or save of
        // the project ever ends.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        issue(store);
        final Path file = items.resolve("engine-2.md");
        hooked.beforeReadOf(
                "engine-2.md",
                () -> {
                    Files.delete(file);
                    if (new ProcessBuilder("mkfifo", file.toString()).start().waitFor() != 0) {
                        throw new IllegalStateException("the pipe could not be made");
                    }
                });
        final java.util.concurrent.CompletableFuture<Board> polled =
                java.util.concurrent.CompletableFuture.supplyAsync(
                        store::poll,
                        run -> {
                            final Thread thread = new Thread(run, "poll");
                            thread.setDaemon(true);
                            thread.start();
                        });
        try {
            final Board read = polled.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(read.issue("engine#2")).as("the pipe is no item").isEmpty();
            assertThat(read.issue("engine#1")).as("the others are read").isPresent();
        } finally {
            if (!polled.isDone()) {
                // The reader hung on the pipe is let go by a writer that comes and goes.
                Files.newOutputStream(file).close();
            }
        }
    }

    @Test
    void aFileGoneWhileReadIsNoItemAndOneChangedWhileReadIsReadAgain() throws Exception {
        // Harm: an editor saving a file while the board is polled makes the item a fault or the
        // whole project unreadable, or the window is shown a board with the item gone and then
        // one with it back.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        issue(store);
        hooked.beforeReadOf("engine-2.md", () -> Files.delete(items.resolve("engine-2.md")));
        final Board gone = store.poll();
        assertThat(gone.issue("engine#2")).as("the vanished file is no item").isEmpty();
        assertThat(gone.issue("engine#1")).as("the others are read").isPresent();
        assertThat(gone.faults()).as("a vanished file is no fault").isEmpty();

        final Path file = items.resolve("engine-1.md");
        final String text = Files.readString(file);
        hooked.beforeReadOf(
                "engine-1.md",
                () -> Files.writeString(file, text.replace("Keep the data", "Keep all data")));
        final Board changing = store.poll();
        assertThat(changing.issue("engine#1").orElseThrow().title())
                .as("a file changed while read is read again in the same poll")
                .isEqualTo("Keep all data");
        assertThat(changing.faults()).as("a changed file is no fault").isEmpty();
    }

    @Test
    void anItemWhoseFileIsWrittenThroughEveryLookKeepsWhatWasReadLastForOnePoll() throws Exception {
        // Harm: a file written while each look of a poll reads it drops its item from the board,
        // so the window shows the board with the issue gone and then with it back; or an item kept
        // for good hides that its file never settles.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        issue(store);
        final Board before = store.board();
        final Path file = items.resolve("engine-1.md");
        final String text = Files.readString(file);
        final AtomicInteger writes = new AtomicInteger();
        hooked.beforeEachReadOf(
                "engine-1.md",
                () ->
                        Files.writeString(
                                file,
                                text.replace(
                                        "Keep the data",
                                        "Keep the data " + writes.incrementAndGet())));
        final Board written = store.poll();
        assertThat(written.issue("engine#1").orElseThrow().title())
                .as("the item as the read before found it")
                .isEqualTo("Keep the data");
        assertThat(written.issue("engine#2")).as("the others are read").isPresent();
        assertThat(written.faults()).as("a file being written is no fault").isEmpty();
        assertThat(written.revision())
                .as("the board unchanged keeps its revision, so no change is told")
                .isEqualTo(before.revision());
        assertThat(writes.get()).as("the first look and three looks again").isEqualTo(4);

        final Board still = store.poll();
        assertThat(still.issue("engine#1")).as("not kept for a second poll").isEmpty();
        assertThat(still.faults())
                .as("a file still being written after a poll is a fault")
                .containsExactly("engine-1.md is left out: it is being written");

        hooked.beforeEachReadOf("engine-1.md", null);
        assertThat(store.poll().issue("engine#1").orElseThrow().title())
                .as("the next poll reads it once it is whole")
                .isEqualTo("Keep the data " + writes.get())
                .isEqualTo("Keep the data 8");
    }

    @Test
    void aFileBeingWrittenAtTheFirstReadIsAFault() throws Exception {
        // Harm: the first read after a start drops an item without a word, so the person never
        // learns why the issue is missing.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore first = store(hooked);
        issue(first);
        issue(first);
        final Path file = items.resolve("engine-1.md");
        final String text = Files.readString(file);
        final HookedFiles writing = new HookedFiles();
        writing.beforeEachReadOf("engine-1.md", () -> Files.writeString(file, text + "more\n"));
        final Board read = store(writing).board();
        assertThat(read.issue("engine#1")).as("no read before holds it").isEmpty();
        assertThat(read.issue("engine#2")).as("the others are read").isPresent();
        assertThat(read.faults())
                .as("named as a fault")
                .containsExactly("engine-1.md is left out: it is being written");
    }

    @Test
    void anEmptiedFileIsLookedAtAgainAndKeepsItsItemWhileItIsEmpty() throws Exception {
        // Harm: a writer that empties a file before it writes it anew drops the item as one that
        // cannot be read, and no look again sees it whole.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        issue(store);
        final Path file = items.resolve("engine-1.md");
        final String text = Files.readString(file);
        hooked.beforeReadOf("engine-1.md", () -> Files.writeString(file, ""));
        final Board emptied = store.poll();
        assertThat(emptied.issue("engine#1").orElseThrow().title())
                .as("the item kept while its file is empty")
                .isEqualTo("Keep the data");
        assertThat(emptied.faults()).as("no fault for a file being written").isEmpty();

        hooked.beforeReadOf(
                "engine-1.md",
                () -> {
                    Files.writeString(file, "");
                    hooked.beforeReadOf(
                            "engine-1.md",
                            () -> Files.writeString(file, text.replace("Keep the", "Keep our")));
                });
        assertThat(store.poll().issue("engine#1").orElseThrow().title())
                .as("emptied, then written whole while the poll looks again")
                .isEqualTo("Keep our data");
    }

    @Test
    void aWriteOverAnItemWhoseFileIsBeingWrittenIsRefusedAndLeavesTheFile() throws Exception {
        // Harm: a save built on the item the board kept writes the old item over the person's
        // file being written, so the person's edit is lost.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        final NewIssue.Added added = issue(store);
        issue(store);
        final Revision seen = store.board().revision();
        final Path file = items.resolve("engine-1.md");
        final String text = Files.readString(file);
        final String persons = text.replace("Keep the data", "Keep the person's data");
        hooked.beforeEachReadOf("engine-1.md", () -> Files.writeString(file, persons));
        assertThatThrownBy(() -> store.save(seen, new Writes(Map.of(added.id(), "Done"), Map.of())))
                .as("refused as an item the board does not hold")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        hooked.beforeEachReadOf("engine-1.md", null);
        assertThat(Files.readString(file)).as("the person's file stands").isEqualTo(persons);
    }

    /** Makes the second move of the next save of engine#1 and engine#2 fail. */
    private void failTheSecondMove(final HookedFiles hooked) {
        hooked.beforeNewFile(
                2,
                () -> {
                    final String first;
                    try (var names = Files.list(items)) {
                        first =
                                names.map(path -> path.getFileName().toString())
                                        .filter(name -> name.endsWith(".tmp"))
                                        .findFirst()
                                        .orElseThrow();
                    }
                    // The other item's file becomes a directory with an entry, so its move fails.
                    final Path other =
                            items.resolve(
                                    first.startsWith(".engine-1.md.")
                                            ? "engine-2.md"
                                            : "engine-1.md");
                    Files.delete(other);
                    Files.writeString(Files.createDirectory(other).resolve("entry"), "x");
                });
    }

    private static final Writes BOTH_TO_BACKLOG =
            new Writes(Map.of("engine#1", "Backlog", "engine#2", "Backlog"), Map.of());

    /** How many item files, not the temporary ones, hold the state Backlog. */
    private long inBacklog() throws java.io.IOException {
        long count = 0;
        for (final String name : List.of("engine-1.md", "engine-2.md")) {
            final Path file = items.resolve(name);
            if (Files.isRegularFile(file)
                    && Files.readString(file).contains("\"Status\" : \"Backlog\"")) {
                count++;
            }
        }
        return count;
    }

    @Test
    void aSaveForcesEachFileBeforeTheFirstMoveAndTheDirectoryAfterTheLast() throws Exception {
        // Harm: a save answered as saved is empty, half or gone after a power cut.
        final List<String> steps = new ArrayList<>();
        final DiskForce recorded =
                new DiskForce() {
                    @Override
                    public void file(final Path file) throws java.io.IOException {
                        final boolean whole =
                                Files.readString(file).contains("\"Status\" : \"Backlog\"");
                        steps.add(
                                (whole ? "whole file, " : "part of a file, ")
                                        + inBacklog()
                                        + " moved");
                        super.file(file);
                    }

                    @Override
                    public void directory(final Path directory) throws java.io.IOException {
                        assertThat(directory).as("the directory forced").isEqualTo(items);
                        steps.add("directory, " + inBacklog() + " moved");
                        super.directory(directory);
                    }
                };
        final LocalDirectoryStore store = store(files, () -> PROJECT, recorded);
        issue(store);
        issue(store);
        steps.clear();

        store.save(store.board().revision(), BOTH_TO_BACKLOG);

        assertThat(steps)
                .as("the steps to the disk, each with the moves done before it")
                .containsExactly(
                        "whole file, 0 moved", "whole file, 0 moved", "directory, 2 moved");
    }

    @Test
    void aFileThatCannotBeForcedRefusesTheSaveAndLeavesNothing() throws Exception {
        // Harm: a file the disk did not take replaces the item's good one.
        final FailingForce force = new FailingForce();
        final LocalDirectoryStore store = store(files, () -> PROJECT, force);
        issue(store);
        issue(store);
        force.files = true;

        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .as("the save")
                .isInstanceOf(StoreException.NotSavable.class);

        assertThat(inBacklog()).as("the files changed").isZero();
        try (var names = Files.list(items)) {
            assertThat(names.map(path -> path.getFileName().toString()))
                    .as("no temporary file is left")
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }

    @Test
    void aSaveWhoseDirectoryCannotBeForcedNamesWhatStandsAndMayBeLost() {
        // Harm: a save a power cut may still undo is told as saved, or a task's result that stands
        // is recorded as refused.
        final FailingForce force = new FailingForce();
        final LocalDirectoryStore store = store(files, () -> PROJECT, force);
        issue(store);
        issue(store);
        force.directories = true;

        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly.issues())
                                    .as("the items written")
                                    .containsExactlyInAnyOrder("engine#1", "engine#2");
                            assertThat(partly.pushed())
                                    .as("their repositories")
                                    .containsExactly("engine");
                            assertThat(partly.getCause())
                                    .as("the cause that tells a save that may stand")
                                    .isInstanceOf(StoreException.Unreachable.class);
                        });
        assertThat(store.board().issues())
                .as("the board shows what stands")
                .extracting(Issue::state)
                .containsExactly("Backlog", "Backlog");

        assertThatThrownBy(() -> issue(store))
                .as("a new issue is named too, so nobody makes it again")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> assertThat(partly.issues()).containsExactly("engine#3"));
    }

    @Test
    void aSaveSentAgainIsSavedOnlyOnceTheDirectoryIsForced() {
        // Harm: the same save sent again changes no text, so it is told as saved while a power cut
        // may still undo the first one.
        final FailingForce force = new FailingForce();
        final LocalDirectoryStore store = store(files, () -> PROJECT, force);
        issue(store);
        issue(store);
        force.directories = true;
        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .as("the first save")
                .isInstanceOf(StoreException.PartlySaved.class);

        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .as("the same save while the directory still cannot be forced")
                .isInstanceOf(StoreException.PartlySaved.class);
        force.directories = false;
        force.forced = 0;
        store.save(store.board().revision(), BOTH_TO_BACKLOG);

        assertThat(force.forced).as("the directory forced by the save told as saved").isEqualTo(1);
    }

    @Test
    void whatStandsUnforcedIsForcedWhenAskedUntilItIsOnTheDisk() {
        // Harm: a save sent again that finds nothing to write is told as standing while a power
        // cut may still undo it, or every such answer costs the disk a force.
        final FailingForce force = new FailingForce();
        final LocalDirectoryStore store = store(files, () -> PROJECT, force);
        issue(store);
        issue(store);
        force.directories = true;
        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .isInstanceOf(StoreException.PartlySaved.class);

        assertThatThrownBy(() -> store.force(List.of("engine#1", "engine#2")))
                .as("asked while the directory still cannot be forced")
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly ->
                                assertThat(partly)
                                        .hasMessage(
                                                "engine#1, engine#2 are saved, but could be lost if"
                                                        + " the power fails now, since the disk did"
                                                        + " not confirm it."));
        force.directories = false;
        force.forced = 0;
        store.force(List.of("engine#1"));
        store.force(List.of("engine#1"));

        assertThat(force.forced).as("the directory forced, once").isEqualTo(1);

        final LocalDirectoryStore restarted = store(files, () -> PROJECT, force);
        restarted.force(List.of("engine#1"));
        assertThat(force.forced).as("forced once more after a start").isEqualTo(2);
    }

    @Test
    void aSaveCutOffHalfWayForcesWhatWasMovedAndKeepsItsAnswerOverLaterFailures() throws Exception {
        // Harm: the item told as written is lost in a power cut, or a second failure hides which
        // item was written.
        final HookedFiles hooked = new HookedFiles();
        final FailingForce force = new FailingForce();
        final java.util.concurrent.atomic.AtomicBoolean unread =
                new java.util.concurrent.atomic.AtomicBoolean();
        final LocalDirectoryStore store =
                store(
                        hooked,
                        () -> {
                            if (unread.get()) {
                                throw new StoreException.Unreadable("plans", "gone meanwhile");
                            }
                            return PROJECT;
                        },
                        force);
        issue(store);
        issue(store);
        failTheSecondMove(hooked);
        force.directories = true;
        force.forced = 0;
        force.before = () -> unread.set(true);

        assertThatThrownBy(() -> store.save(store.board().revision(), BOTH_TO_BACKLOG))
                .isInstanceOfSatisfying(
                        StoreException.PartlySaved.class,
                        partly -> {
                            assertThat(partly)
                                    .as("the answer names both items")
                                    .hasMessageContainingAll("engine#1", "engine#2");
                            assertThat(partly.getSuppressed())
                                    .as("the failed force and the failed read, kept beside it")
                                    .hasExactlyElementsOfTypes(
                                            java.io.IOException.class,
                                            StoreException.Unreadable.class);
                        });
        assertThat(force.forced).as("the directory forced for the item moved").isEqualTo(1);
    }

    /** Steps to the disk that fail while a test says so. */
    private static final class FailingForce extends DiskForce {

        private boolean files;

        private boolean directories;

        /** How often a directory was to be forced. */
        private int forced;

        private Runnable before = () -> {};

        @Override
        public void file(final Path file) throws java.io.IOException {
            if (files) {
                throw new java.io.IOException("the disk takes no file");
            }
            super.file(file);
        }

        @Override
        public void directory(final Path directory) throws java.io.IOException {
            forced++;
            before.run();
            if (directories) {
                throw new java.io.IOException("the disk takes no directory");
            }
            super.directory(directory);
        }
    }

    @Test
    void aSaveCutOffHalfWayAnswersWhatIsOnDisk() throws Exception {
        // Harm: after a partly written save the window is shown the board before it, and its next
        // save is refused or decided on items that changed.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        issue(store);
        failTheSecondMove(hooked);
        final Board before = store.board();

        assertThatThrownBy(
                        () ->
                                store.save(
                                        before.revision(),
                                        new Writes(
                                                Map.of(
                                                        "engine#1",
                                                        "Backlog",
                                                        "engine#2",
                                                        "Backlog"),
                                                Map.of())))
                .isInstanceOf(StoreException.PartlySaved.class);
        final Board shown = store.board();
        assertThat(shown.revision()).as("the revision on disk").isNotEqualTo(before.revision());
        assertThat(shown.issues())
                .as("the item written shows its move")
                .extracting(Issue::state)
                .containsExactly("Backlog");
        try (var names = Files.list(items)) {
            assertThat(names.map(path -> path.getFileName().toString()))
                    .as("no temporary file is left")
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }

    @Test
    void aFailedSaveRemovesTheEmptyFileItClaimedAndNothingElse() throws Exception {
        // Harm: a failed save leaves an empty item file that stays a fault on the board, or removes
        // a link put in its place, judging it by the file the link names.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        hooked.beforeNewFile(
                2,
                () -> {
                    throw new java.io.UncheckedIOException(
                            new java.io.IOException("the disk is full"));
                });
        assertThatThrownBy(() -> issue(store)).isInstanceOf(RuntimeException.class);
        assertThat(items.resolve("engine-1.md")).as("the claimed file is removed").doesNotExist();
        assertThat(store.refresh().faults()).as("no fault is left").isEmpty();

        final Path empty = Files.createFile(temp.resolve("empty"));
        hooked.beforeNewFile(
                2,
                () -> {
                    final Path claimed = items.resolve("engine-1.md");
                    Files.delete(claimed);
                    Files.createSymbolicLink(claimed, empty);
                    throw new java.io.UncheckedIOException(
                            new java.io.IOException("the disk is full"));
                });
        assertThatThrownBy(() -> issue(store)).isInstanceOf(RuntimeException.class);
        assertThat(items.resolve("engine-1.md"))
                .as("a link in the claimed file's place is no file the save made")
                .isSymbolicLink();

        Files.delete(items.resolve("engine-1.md"));
        Files.createFile(items.resolve("engine-1.md"));
        assertThat(store.refresh().faults())
                .as("an empty file a cut-off save left is named")
                .singleElement()
                .satisfies(fault -> assertThat(fault).startsWith("engine-1.md"));
    }

    @Test
    void aNameTakenSinceTheReadIsNeverWrittenOverAndTheNewRevisionIsTold() throws Exception {
        // Harm: a file placed by hand or by another planner after the read is overwritten by a new
        // issue, or the window retries with the revision that was already stale.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        issue(store);
        final Board shown = store.board();
        hooked.beforeReadOf(
                "engine-1.md",
                () -> Files.writeString(items.resolve("engine-2.md"), "written by hand"));

        assertThatThrownBy(
                        () ->
                                store.createIssue(
                                        shown.revision(),
                                        new NewIssue("engine", "Another", "More", "S")))
                .isInstanceOfSatisfying(
                        StoreException.StaleRevision.class,
                        stale -> {
                            assertThat(stale.current())
                                    .as("the revision read anew")
                                    .isNotEqualTo(shown.revision().value())
                                    .isEqualTo(store.refresh().revision().value());
                            assertThat(stale.changed()).isEqualTo("engine#2");
                        });
        assertThat(Files.readString(items.resolve("engine-2.md")))
                .as("the file placed is kept")
                .isEqualTo("written by hand");
    }

    @Test
    void itemFilesPastTheTotalBoundAreRefusedUnread() throws Exception {
        // Harm: a poll holds gigabytes of item files at once and stalls the planner.
        final LocalDirectoryStore store = store();
        issue(store);
        final byte[] full = new byte[LocalReader.MOST_BYTES];
        java.util.Arrays.fill(full, (byte) 'x');
        for (int number = 2; number <= 65; number++) {
            Files.write(items.resolve("engine-" + number + ".md"), full);
        }

        final Board read = store.refresh();
        assertThat(read.faults())
                .as("the bound is named, nothing further is read")
                .containsExactly("The item files hold more than 64 MiB together; none is read");
        assertThat(read.issues()).isEmpty();
    }

    @Test
    void eachReadAndWriteChecksTheDirectoryOnce() throws Exception {
        // Harm: each poll walks the directories twice, and a save three times.
        final HookedFiles hooked = new HookedFiles();
        final LocalDirectoryStore store = store(hooked);
        final NewIssue.Added added = issue(store);

        hooked.directoryChecks.set(0);
        store.refresh();
        assertThat(hooked.directoryChecks).as("a read").hasValue(1);
        hooked.directoryChecks.set(0);
        final Revision held = store.board().revision();
        assertThat(hooked.directoryChecks).as("the board held").hasValue(1);
        hooked.directoryChecks.set(0);
        store.save(held, new Writes(Map.of(added.id(), "Backlog"), Map.of()));
        assertThat(hooked.directoryChecks).as("a write").hasValue(1);
    }

    /** Saves a stage's result, with the stage's figures given. */
    private static Board saved(
            final LocalDirectoryStore store,
            final StageResult result,
            final @Nullable StageEntry stage) {
        return store.saveResult(store.board().revision(), result, stage);
    }
}
