package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.fuin.porelo.planner.store.git.stories.Workflow;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class GitStoreTest {

    private static final String WORKFLOW_TEXT =
            "states:\n  - {name: Idea, closed: false}\n  - {name: Backlog, closed: false, measured: true}\n"
                    + "  - {name: Rework, closed: false}\n  - {name: Finished, closed: true}\n"
                    + "phases:\n  - {name: Open, states: [Idea, Backlog, Rework]}\n";

    private static final Workflow WORKFLOW = Workflow.read(WORKFLOW_TEXT);

    /** A workflow the one story rule reads: building in Review, rejected issues left out. */
    private static final Workflow RULED =
            Workflow.read(
                    "states:\n  - {name: Idea, closed: false}\n  - {name: Backlog, closed: false}\n"
                            + "  - {name: Review, closed: false, measured: true}\n"
                            + "  - {name: Rework, closed: false}\n"
                            + "  - {name: Finished, closed: true}\n  - {name: Rejected, closed: true}\n"
                            + "phases:\n  - {name: Open, states: [Idea, Backlog]}\n"
                            + "  - {name: Build, states: [Review, Rework]}\n"
                            + "  - {name: Done, states: [Finished, Rejected]}\n");

    private static final Repository OWN =
            new Repository("store", new CloneUrl("https://git.example.org/store"), null);

    private static final Repository OTHER =
            new Repository("other", new CloneUrl("https://git.example.org/other"), null);

    /** An issue's state set right by a move into an open state, none entered by work alone. */
    private static final org.fuin.porelo.planner.store.Correction MOVE =
            new org.fuin.porelo.planner.store.Correction(
                    org.fuin.porelo.planner.store.Correction.MOVE,
                    List.of("Idea", "Backlog", "Rework"));

    /** Where the copies of an id stand that the parts give no file for. */
    private static final List<String> ROWS = List.of("the index of store", "the index of other");

    /** A remote whose branches the test moves, counting what the store asks of it. */
    private static final class FakeRemote implements Remote {
        final Map<String, String> heads =
                new ConcurrentHashMap<>(Map.of("store", "a".repeat(40), "other", "b".repeat(40)));
        final Map<String, String> clones = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> fetches = new ConcurrentHashMap<>();
        final AtomicInteger asked = new AtomicInteger();
        volatile @Nullable CountDownLatch hold;
        volatile GitFailure.@Nullable Kind failing;

        @Override
        public String head(
                final String repository, final CloneUrl url, final @Nullable String branch) {
            asked.incrementAndGet();
            final CountDownLatch latch = hold;
            if (latch != null) {
                try {
                    latch.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            final GitFailure.Kind kind = failing;
            if (kind != null) {
                throw new GitFailure(kind, "git exited with 128: fatal: as the test asked");
            }
            return heads.get(repository);
        }

        @Override
        public String fetch(
                final String repository, final CloneUrl url, final @Nullable String branch) {
            fetches.computeIfAbsent(repository, r -> new AtomicInteger()).incrementAndGet();
            clones.put(repository, heads.get(repository));
            return heads.get(repository);
        }

        @Override
        public Optional<String> fetched(final String repository) {
            return Optional.ofNullable(clones.get(repository));
        }

        @Override
        public Optional<String> read(
                final String repository, final String commit, final String path) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> list(
                final String repository, final String commit, final String directory) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> directories(
                final String repository, final String commit, final String directory) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Found> grep(
                final String repository,
                final String commit,
                final java.util.Collection<String> words) {
            throw new UnsupportedOperationException();
        }

        int fetched(final Repository repository) {
            return fetches.getOrDefault(repository.name(), new AtomicInteger()).get();
        }
    }

    /** Reads a part whose one issue's title is the commit it was read at. */
    private static final PartReader READER =
            (repository, commit, project) ->
                    new Part(
                            project == null ? WORKFLOW : null,
                            List.of(),
                            List.of(
                                    new Issue(
                                            project == null ? "XY1" : "QZ1",
                                            repository.name(),
                                            commit,
                                            "Idea",
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "")),
                            null);

    private static final class ManualClock extends Clock {
        volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final class Queue implements Executor {
        final List<Runnable> tasks = new CopyOnWriteArrayList<>();

        @Override
        public void execute(final Runnable task) {
            tasks.add(task);
        }

        void runAll() {
            final List<Runnable> now = new ArrayList<>(tasks);
            tasks.clear();
            now.forEach(Runnable::run);
        }
    }

    private final FakeRemote remote = new FakeRemote();

    private final ManualClock clock = new ManualClock();

    private final Queue queue = new Queue();

    private static ProjectLock inProcess() {
        final ReentrantLock lock = new ReentrantLock();
        return () -> {
            lock.lock();
            return lock::unlock;
        };
    }

    private GitStore store(final Executor background) {
        return new GitStore(
                List.of(OWN, OTHER),
                remote,
                READER,
                inProcess(),
                clock,
                Duration.ofSeconds(10),
                4,
                background);
    }

    @Test
    void theGitStoreWritesNoTextAndAnswersAStorysSectionsNotOffered() {
        // Harm: a section edit that reaches a store whose files hold no story text, or fails as a
        // fault of the store instead of as an edit it does not offer.
        final GitStore store = store(Runnable::run);

        assertThatThrownBy(
                        () ->
                                store.setText(
                                        new org.fuin.porelo.planner.store.Revision("any"),
                                        "ST1",
                                        new org.fuin.porelo.planner.store.TextEdit(
                                                org.fuin.porelo.planner.store.TextEdit.Kind.STORY,
                                                null,
                                                java.util.Map.of(),
                                                java.util.Set.of(),
                                                null,
                                                List.of(
                                                        new org.fuin.porelo.planner.store.TextEdit
                                                                .Section("Why", null)))))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aSaveWaitsForTheProjectAsLongAsTheMachinesFactorSays() {
        // Harm: a slow machine named by the person's machines factor still refusing a save as
        // busy after the default wait for a check under way.
        final List<Duration> waits = new CopyOnWriteArrayList<>();
        final ProjectLock held =
                new ProjectLock() {
                    @Override
                    public Held acquire() {
                        throw new AssertionError("a save waits a bounded time");
                    }

                    @Override
                    public Optional<Held> acquire(final Duration most) {
                        waits.add(most);
                        return Optional.empty();
                    }
                };
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        READER,
                        held,
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        Runnable::run,
                        LocalSaves.none(List.of(OWN, OTHER), remote),
                        LimitFactors.parse("machines=2.0"));

        assertThatThrownBy(
                        () ->
                                store.save(
                                        new org.fuin.porelo.planner.store.Revision("any"),
                                        new org.fuin.porelo.planner.store.Writes(
                                                Map.of("PL1", "Backlog"), Map.of())))
                .as("the save of a project held by another")
                .isInstanceOf(StoreException.Busy.class);
        assertThat(waits)
                .as("the save's wait for the project")
                .containsExactly(Duration.ofMinutes(1));
    }

    private static String title(final Board board, final String id) {
        return board.issue(id).orElseThrow().title();
    }

    /**
     * A store over parts the test gives: the own repository's stories and issues, the other's
     * issues.
     */
    private GitStore store(
            final List<org.fuin.porelo.planner.store.git.stories.Story> stories,
            final List<Issue> own,
            final List<Issue> other) {
        return store(
                stories, own, other, new org.fuin.porelo.planner.store.Work(Map.of(), List.of()));
    }

    /** As {@link #store(List, List, List)}, the own part read with the work rules given. */
    private GitStore store(
            final List<org.fuin.porelo.planner.store.git.stories.Story> stories,
            final List<Issue> own,
            final List<Issue> other,
            final org.fuin.porelo.planner.store.Work work) {
        return store(WORKFLOW, stories, own, other, work);
    }

    /** As {@link #store(List, List, List)} over the workflow given. */
    private GitStore store(
            final Workflow workflow,
            final List<org.fuin.porelo.planner.store.git.stories.Story> stories,
            final List<Issue> own,
            final List<Issue> other,
            final org.fuin.porelo.planner.store.Work work) {
        return new GitStore(
                List.of(OWN, OTHER),
                remote,
                (repository, commit, project) ->
                        project == null
                                ? new Part(workflow, stories, own, work)
                                : new Part(null, List.of(), other, null),
                inProcess(),
                clock,
                Duration.ofSeconds(10),
                4,
                queue);
    }

    private static Issue issue(final String id, final String repository, final String state) {
        return new Issue(id, repository, "Issue " + id, state, null, List.of(), null, null, "");
    }

    private static org.fuin.porelo.planner.store.git.stories.Story story(
            final String id, final @Nullable String state, final String... issues) {
        return new org.fuin.porelo.planner.store.git.stories.Story(
                id, "Story " + id, state, "High", null, List.of(issues), "");
    }

    @Test
    void whileTheWorkRulesHaveFaultsNoStateIsOfferedASetRight() {
        // Harm: a correction into a working state whose rule could not be read, offered as an
        // open one, which a move would refuse.
        final Board board =
                store(
                                List.of(story("ST2", null, "XY1"), story("ST4", "Parked")),
                                List.of(issue("XY1", "store", "Parked")),
                                List.of(),
                                new org.fuin.porelo.planner.store.Work(
                                        Map.of(), List.of("stories/work.yml: Backlog is no rule")))
                        .board();
        final List<org.fuin.porelo.planner.store.Warning> warnings = new java.util.ArrayList<>();
        board.stories().forEach(story -> warnings.addAll(story.warnings()));
        board.issues().forEach(issue -> warnings.addAll(issue.warnings()));

        assertThat(warnings)
                .as("the warnings stand")
                .extracting(org.fuin.porelo.planner.store.Warning::kind)
                .contains(
                        org.fuin.porelo.planner.store.Warning.NO_STATE,
                        org.fuin.porelo.planner.store.Warning.STATE_OUTSIDE_WORKFLOW);
        assertThat(warnings)
                .as("none with a correction")
                .extracting(org.fuin.porelo.planner.store.Warning::correction)
                .containsOnlyNulls();
    }

    @Test
    void anIssueTheBoardCannotPlaceIsShownWithWhyAndLeftOutOfNoBoard() {
        // A hand edit that puts an issue in a state the workflow lacks, or gives two repositories
        // one id, would otherwise hide that issue from the person, who then cannot set it right.
        final Board board =
                store(
                                List.of(),
                                List.of(
                                        issue("XY1", "store", "Parked"),
                                        issue("XY2", "store", "Idea")),
                                List.of(issue("XY2", "other", "Backlog")))
                        .board();

        assertThat(board.faults()).as("nothing named as left out").isEmpty();
        assertThat(board.issues())
                .as("every issue read, each with what is wrong with it")
                .extracting(Issue::id, Issue::repository, Issue::state, Issue::warnings)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "XY1",
                                "store",
                                "Parked",
                                List.of(
                                        org.fuin.porelo.planner.store.Warning.stateOutsideWorkflow()
                                                .offering(MOVE))),
                        org.assertj.core.groups.Tuple.tuple(
                                "XY2",
                                "store",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.idTwice(ROWS))),
                        org.assertj.core.groups.Tuple.tuple(
                                "XY2",
                                "other",
                                "Backlog",
                                List.of(org.fuin.porelo.planner.store.Warning.idTwice(ROWS))));
        assertThat(org.fuin.porelo.planner.store.Warning.stateOutsideWorkflow().text())
                .as("the words the person reads")
                .isEqualTo("Its state is none of the workflow's states, so no work starts on it.");
    }

    @Test
    void anOpenStoryNeverFollowsItsIssuesIntoAClose() {
        // Harm: a story shown Finished, its work taken for tested, while nobody closed it, or
        // while an issue it names that the board cannot read may still be open.
        final Board board =
                store(
                                List.of(
                                        story("ST1", null, "store#XY1", "store#ZZ9"),
                                        story("ST2", null, "store#XY1")),
                                List.of(issue("XY1", "store", "Finished")),
                                List.of())
                        .board();

        assertThat(board.stories())
                .as("each open story in the workflow's last open state, whole or not")
                .extracting(
                        org.fuin.porelo.planner.store.Story::id,
                        org.fuin.porelo.planner.store.Story::issuesWhole,
                        org.fuin.porelo.planner.store.Story::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ST1", false, "Backlog"),
                        org.assertj.core.groups.Tuple.tuple("ST2", true, "Backlog"));
    }

    @Test
    void aStoryTheBoardCannotFullyReadIsShownWithWhyAndItsStateFromItsKnownIssues() {
        // A story left out of the board takes its issues' context away from the person; one that
        // took a state from an issue in doubt would stand in a column no one chose.
        final Board board =
                store(
                                List.of(
                                        story("ST1", null, "store#XY1", "store#XY2"),
                                        story("ST2", null, "store#XY1"),
                                        story("ST3", null, "store#XY2", "store#ZZ9"),
                                        story("ST4", "Parked"),
                                        story("ST5", "Idea"),
                                        story("ST5", "Idea")),
                                List.of(
                                        issue("XY1", "store", "Parked"),
                                        issue("XY2", "store", "Backlog")),
                                List.of())
                        .board();

        assertThat(board.faults()).as("nothing named as left out").isEmpty();
        assertThat(board.stories())
                .as("every story, its state from its known issues, each with why")
                .extracting(
                        org.fuin.porelo.planner.store.Story::id,
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::issues,
                        org.fuin.porelo.planner.store.Story::issuesWhole,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "ST1", "Backlog", List.of("XY1", "XY2"), true, List.of()),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST2",
                                "Idea",
                                List.of("XY1"),
                                true,
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST3",
                                "Backlog",
                                List.of("XY2"),
                                false,
                                List.of(
                                        org.fuin.porelo.planner.store.Warning
                                                .issueOutsideProject())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST4",
                                "Idea",
                                List.of(),
                                true,
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST5",
                                "Idea",
                                List.of(),
                                true,
                                List.of(org.fuin.porelo.planner.store.Warning.idTwice())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST5",
                                "Idea",
                                List.of(),
                                true,
                                List.of(org.fuin.porelo.planner.store.Warning.idTwice())));
    }

    @Test
    void aStoryWithNoIssueLeftStandsInItsOwnStateOnlyBeforeBuildingAsOnGitHub() {
        // Harm: a Git story read in a working state with no issue left, while a move of it is
        // refused, or one shown in another state here than on a GitHub board over the same data.
        final Board board =
                store(
                                List.of(
                                        story("ST1", "Idea"),
                                        story("ST2", "Backlog"),
                                        story("ST3", "Rework"),
                                        story("ST4", "Backlog", "store#ZZ9"),
                                        story("ST5", "Finished")),
                                List.of(),
                                List.of())
                        .board();

        assertThat(board.stories())
                .as("its own state before building, else the first state and told, closed stays")
                .extracting(
                        org.fuin.porelo.planner.store.Story::id,
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ST1", "Idea", List.of()),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST2",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST3",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST4",
                                "Idea",
                                List.of(
                                        org.fuin.porelo.planner.store.Warning.issueOutsideProject(),
                                        org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple("ST5", "Finished", List.of()));
        assertThat(board.noIssueLeft("ST1")).as("a story with no issue").isTrue();
        assertThat(board.noIssueLeft("ST2")).as("a story with no issue").isTrue();
    }

    @Test
    void aStoryOutsideTheWorkflowIsReadInTheFirstStateAsOnAGitHubBoard() {
        // Harm: a story shown in a state the workflow lacks, or in none, which a move of it is
        // never offered from, while a GitHub board over the same data shows the first state.
        final Board board =
                store(
                                List.of(
                                        story("ST1", "Parked"),
                                        story("ST2", null),
                                        story("ST3", null, "store#XY1")),
                                List.of(issue("XY1", "store", "Parked")),
                                List.of())
                        .board();

        assertThat(board.stories())
                .as("the first state; told when the head named another or an issue is in doubt")
                .extracting(
                        org.fuin.porelo.planner.store.Story::id,
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "ST1",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple("ST2", "Idea", List.of()),
                        org.assertj.core.groups.Tuple.tuple(
                                "ST3",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.noState())));
    }

    @Test
    void aHeadWithAnEmptyStateIsTold() {
        // Harm: a head that states an empty state reads like one that states none.
        final Board board =
                store(List.of(story("ST1", ""), story("ST2", null)), List.of(), List.of()).board();

        assertThat(board.story("ST1").orElseThrow().warnings())
                .as("an empty state is named")
                .contains(org.fuin.porelo.planner.store.Warning.noState());
        assertThat(board.story("ST2").orElseThrow().warnings())
                .as("none stated, none told")
                .isEmpty();
    }

    @Test
    void aStoryWhoseListIsInDoubtIsToldEvenWhenItsHeadStatesTheFirstState() {
        // Harm: a story with a reference the board lacks reads without a warning on one store and
        // with one on another, when its stated state is the first.
        final Board board =
                store(List.of(story("ST1", "Idea", "store#ZZ9")), List.of(), List.of()).board();

        assertThat(board.story("ST1").orElseThrow().warnings())
                .contains(org.fuin.porelo.planner.store.Warning.noState());
    }

    @Test
    void aStoryNamingAnIssueIdHeldTwiceNeverStandsInItsOwnState() {
        // Harm: a story whose only issue id is on the board twice, both copies rejected, is read in
        // its head's state while a move of it is refused, since the id names no one issue.
        final Board board =
                store(
                                RULED,
                                List.of(story("ST1", "Backlog", "store#XY1")),
                                List.of(
                                        issue("XY1", "store", "Rejected"),
                                        issue("XY1", "store", "Rejected")),
                                List.of(),
                                new org.fuin.porelo.planner.store.Work(Map.of(), List.of()))
                        .board();

        assertThat(board.story("ST1").orElseThrow().state())
                .as("the first state, as on a GitHub board")
                .isEqualTo("Idea");
        assertThat(board.story("ST1").orElseThrow().warnings())
                .as("told")
                .contains(org.fuin.porelo.planner.store.Warning.noState());
        assertThat(board.noIssueLeft("ST1")).as("a move reads one left").isFalse();
    }

    @Test
    void aStoryWithOnlyRejectedIssuesStandsInItsOwnStateAndTheBoardSaysNoIssueIsLeft() {
        // Harm: the board shows the story in the first state while a move of it is allowed from
        // its own, or the reverse.
        final Board board =
                store(
                                RULED,
                                List.of(story("ST1", "Backlog", "store#XY1")),
                                List.of(issue("XY1", "store", "Rejected")),
                                List.of(),
                                new org.fuin.porelo.planner.store.Work(Map.of(), List.of()))
                        .board();

        assertThat(board.story("ST1").orElseThrow().state()).isEqualTo("Backlog");
        assertThat(board.noIssueLeft("ST1")).isTrue();
    }

    @Test
    void aStoryIsNeverFinishedByItsIssuesWhileOneOfThemStandsOutsideTheWorkflow() {
        // Harm: a story shows as finished over an issue in doubt, which a person's own move to
        // Finished is refused for, or shows one state here and another on a GitHub board.
        final Board board =
                store(
                                List.of(
                                        story("ST1", null, "store#XY1", "store#XY3"),
                                        story("ST2", null, "store#XY1", "store#XY2")),
                                List.of(
                                        issue("XY1", "store", "Parked"),
                                        issue("XY2", "store", "Backlog"),
                                        issue("XY3", "store", "Finished")),
                                List.of())
                        .board();

        assertThat(board.stories())
                .as("the first state while one is in doubt, told, an open one still told")
                .extracting(
                        org.fuin.porelo.planner.store.Story::id,
                        org.fuin.porelo.planner.store.Story::state,
                        org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "ST1",
                                "Idea",
                                List.of(org.fuin.porelo.planner.store.Warning.noState())),
                        org.assertj.core.groups.Tuple.tuple("ST2", "Backlog", List.of()));
    }

    @Test
    void anIdTwiceOrAnIssueOutsideTheProjectIsOfferedNoCorrectionAndNamesWhereToMendItByHand() {
        // Harm: the person picks a copy and the write lands on the other file, or a reference is
        // removed along with the person's link; set right by hand, the place must be named.
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        (repository, commit, project) ->
                                project == null
                                        ? new Part(
                                                WORKFLOW,
                                                List.of(
                                                        story("ST3", "Idea", "store#ZZ9"),
                                                        story("ST5", "Idea"),
                                                        story("ST5", "Idea")),
                                                List.of(
                                                        issue("XY2", "store", "Idea"),
                                                        issue("XY2", "store", "Parked")),
                                                null,
                                                Map.of(Part.story("ST3"), "stories/ST3-Named.md"),
                                                List.of(),
                                                Map.of(
                                                        "XY2",
                                                        List.of(
                                                                "issues/XY2-a.md",
                                                                "issues/XY2-b.md"),
                                                        Part.story("ST5"),
                                                        List.of(
                                                                "stories/ST5-a.md",
                                                                "stories/ST5-b.md")))
                                        : new Part(
                                                null,
                                                List.of(),
                                                List.of(issue("XY2", "other", "Backlog")),
                                                null,
                                                Map.of("XY2", "issues/XY2-c.md")),
                        inProcess(),
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        queue);
        final Board board = store.board();
        final org.fuin.porelo.planner.store.Warning twice =
                org.fuin.porelo.planner.store.Warning.idTwice(
                        List.of(
                                "issues/XY2-a.md of store",
                                "issues/XY2-b.md of store",
                                "issues/XY2-c.md of other"));

        assertThat(board.issues())
                .as("each copy names every file of the id and offers nothing")
                .extracting(Issue::warnings)
                .containsExactly(
                        List.of(twice),
                        List.of(
                                org.fuin.porelo.planner.store.Warning.stateOutsideWorkflow(),
                                twice),
                        List.of(twice));
        assertThat(twice.text())
                .as("the words the person reads")
                .isEqualTo(
                        "Its id names another item too, so it can be neither worked nor moved"
                                + " until one id is changed by hand; it is kept in issues/XY2-a.md"
                                + " of store, issues/XY2-b.md of store and issues/XY2-c.md of"
                                + " other.");
        assertThat(board.stories())
                .as("a story naming an issue outside, and one named twice, each by its files")
                .extracting(org.fuin.porelo.planner.store.Story::warnings)
                .containsExactly(
                        List.of(
                                org.fuin.porelo.planner.store.Warning.issueOutsideProject(
                                        List.of("stories/ST3-Named.md of store")),
                                org.fuin.porelo.planner.store.Warning.noState()),
                        List.of(
                                org.fuin.porelo.planner.store.Warning.idTwice(
                                        List.of(
                                                "stories/ST5-a.md of store",
                                                "stories/ST5-b.md of store"))),
                        List.of(
                                org.fuin.porelo.planner.store.Warning.idTwice(
                                        List.of(
                                                "stories/ST5-a.md of store",
                                                "stories/ST5-b.md of store"))));
        assertThat(board.stories().getFirst().warnings().getFirst().text())
                .isEqualTo(
                        "It names an issue that is no issue of the project's repositories, which is"
                                + " not shown; it is set right by hand in stories/ST3-Named.md of"
                                + " store.");
    }

    @Test
    void aDroppedSaveThatAddedAStoryWithoutATitleNamesTheStory() {
        // Prevents a story added as ST<n>.md and dropped by a push from being told by a path
        // instead of the story the person planned, so the person can tell what is lost.
        assertThat(GitStore.dropped(null, List.of("stories/ST7.md", "stories/ST8-Titled.md")))
                .as("each added story named by its id, the untitled one as the titled one")
                .isEqualTo("ST7, ST8");
    }

    @Test
    void theBoardKeepsTheOwnRepositoryEvenWhenItsPartHasNoIssues() {
        // Story work must not pick another repository just because the own checkout has no issues.
        final PartReader reader =
                (repository, commit, project) ->
                        project == null
                                ? new Part(WORKFLOW, List.of(), List.of(), null)
                                : READER.read(repository, commit, project);
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        reader,
                        inProcess(),
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        queue);
        assertThat(store.board().names())
                .as("the store's declared repository order")
                .containsExactly("store", "other");
    }

    @Test
    void aRetiredStoreTouchesItsClonesNoMoreAndSaysWhy() {
        // A store replaced by a new source would fetch the old one into the new one's clones.
        final GitStore store = store(queue);
        store.board();
        store.retire();
        remote.heads.put("other", "c".repeat(40));
        assertThatThrownBy(store::refresh)
                .as("a refresh after the store was retired")
                .isInstanceOf(StoreException.Unreadable.class)
                .hasMessageContaining("given anew");
        assertThat(remote.fetched(OTHER)).as("nothing fetched after retiring").isEqualTo(1);
    }

    @Test
    void anotherRepositoryIsReadAgainOnlyWhenTheProjectsWorkflowChanged() {
        // Kept from before, its issues would stay checked against states the project no longer
        // has; read again on every own commit, a large project's check would be slow.
        final Workflow wider = Workflow.read(WORKFLOW_TEXT.replace("Backlog", "Waiting"));
        final List<List<String>> checkedAgainst = new CopyOnWriteArrayList<>();
        final PartReader reader =
                (repository, commit, project) -> {
                    if (project == null) {
                        return new Part(
                                commit.startsWith("d") ? wider : Workflow.read(WORKFLOW_TEXT),
                                List.of(),
                                List.of(),
                                null);
                    }
                    checkedAgainst.add(project.states());
                    return READER.read(repository, commit, project);
                };
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        reader,
                        inProcess(),
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        queue);
        store.board();
        remote.heads.put("store", "c".repeat(40));
        store.refresh();
        assertThat(checkedAgainst)
                .as("an own commit with the same workflow leaves the other's part as it was read")
                .containsExactly(WORKFLOW.states());
        remote.heads.put("store", "d".repeat(40));
        store.refresh();
        assertThat(checkedAgainst)
                .as("a changed workflow reads the other repository again against it")
                .containsExactly(WORKFLOW.states(), wider.states());
    }

    @Test
    void anUnmovedRemoteIsNotFetchedAgainAndAMovedOneIs() {
        // Fetching every repository on every check is what makes a large project slow.
        final GitStore store = store(queue);
        store.board();
        remote.heads.put("other", "c".repeat(40));
        final Board board = store.refresh();
        assertThat(remote.fetched(OWN)).as("the unmoved repository is fetched once").isEqualTo(1);
        assertThat(remote.fetched(OTHER)).as("the moved repository is fetched again").isEqualTo(2);
        assertThat(title(board, "QZ1"))
                .as("the moved repository read at its new commit")
                .isEqualTo("c".repeat(40));
        assertThat(board.revision().value())
                .as("the revision names every commit the board was read from")
                .isEqualTo(
                        GitStore.revision(
                                List.of("store", "other"),
                                Map.of("store", "a".repeat(40), "other", "c".repeat(40))));
    }

    @Test
    void aRequestIsAnsweredFromMemoryWhileACheckWaitsOnTheNetwork() throws Exception {
        // A slow or hanging remote must never hold the window's requests.
        final GitStore store = store(task -> Thread.ofVirtual().start(task));
        final Board first = store.board();
        remote.hold = new CountDownLatch(1);
        clock.now = clock.now.plusSeconds(11);
        final long start = System.nanoTime();
        final Board answered = store.board();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("answered without waiting for the remote")
                .isLessThan(Duration.ofSeconds(2));
        assertThat(answered).as("the board in memory").isSameAs(first);
        remote.hold.countDown();
    }

    @Test
    void requestsDuringACheckShareIt() {
        // Concurrent readers must not multiply remote fetches or race their board updates.
        final GitStore store = store(queue);
        store.board();
        final int before = remote.asked.get();
        clock.now = clock.now.plusSeconds(11);
        store.board();
        store.board();
        store.board();
        assertThat(queue.tasks).as("three stale requests start one check").hasSize(1);
        queue.runAll();
        assertThat(remote.asked.get() - before).as("each remote asked once").isEqualTo(2);
    }

    @Test
    void noCheckStartsWithinTheInterval() {
        // Checking on every request would saturate the repository's remote service.
        final GitStore store = store(queue);
        store.board();
        clock.now = clock.now.plusSeconds(9);
        store.board();
        assertThat(queue.tasks).as("a recent check is trusted").isEmpty();
    }

    @Test
    void aReaderSeesTheOldBoardOrTheNewOneNeverAMix() throws Exception {
        // A board mixing two checks would show issues from commits that never stood together.
        final GitStore store = store(queue);
        store.board();
        final List<String> mixed = new CopyOnWriteArrayList<>();
        final Thread reader =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    while (!Thread.currentThread().isInterrupted()) {
                                        final Board board = store.board();
                                        final String own = title(board, "XY1");
                                        final String other = title(board, "QZ1");
                                        if (own.charAt(0) != other.charAt(0) - 1) {
                                            mixed.add(board.revision().value());
                                        }
                                    }
                                });
        for (char c = 'c'; c < 'y'; c += 2) {
            remote.heads.put("store", String.valueOf(c).repeat(40));
            remote.heads.put("other", String.valueOf((char) (c + 1)).repeat(40));
            store.refresh();
        }
        reader.interrupt();
        reader.join();
        assertThat(mixed).as("no board mixes two checks").isEmpty();
    }

    @Test
    void aRefusedLoginNamesTheRepositoryAndAFailedCheckKeepsTheBoard() {
        // A refused login must not erase the board or send credentials to the window.
        final GitStore store = store(queue);
        final Board first = store.board();
        remote.failing = GitFailure.Kind.LOGIN;
        assertThatThrownBy(store::refresh)
                .as("a refresh asked for directly")
                .isInstanceOf(StoreException.CredentialRefused.class)
                .hasMessageContaining("store");
        clock.now = clock.now.plusSeconds(11);
        assertThat(store.board()).as("a request still gets the board").isSameAs(first);
        queue.runAll();
        assertThat(store.board())
                .as("a failed check in the background keeps the board")
                .isSameAs(first);
        assertThat(store.lastFailure())
                .as("the background failure is told")
                .get()
                .isInstanceOf(StoreException.CredentialRefused.class);
    }

    @Test
    void anUnexpectedFailureOfACheckInTheBackgroundIsToldNotSwallowed() {
        // Swallowed, it would leave a stale board that looks as fresh as a checked one.
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        (repository, commit, project) -> {
                            if (commit.equals("c".repeat(40))) {
                                throw new IllegalStateException("a fault nobody foresaw");
                            }
                            return READER.read(repository, commit, project);
                        },
                        inProcess(),
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        queue);
        final Board first = store.board();
        remote.heads.put("other", "c".repeat(40));
        clock.now = clock.now.plusSeconds(11);
        store.board();
        queue.runAll();
        assertThat(store.board()).as("the board is kept").isSameAs(first);
        assertThat(store.lastFailure())
                .as("the failure is told")
                .get()
                .isInstanceOf(StoreException.Unreadable.class)
                .extracting(Throwable::getMessage)
                .asString()
                .contains("a fault nobody foresaw");
    }

    @Test
    void anUnreachableRemoteAndAFaultyStoreAreToldApart() {
        // A transport failure must not be mistaken for invalid stored planning data.
        final GitStore store = store(queue);
        remote.failing = GitFailure.Kind.UNREACHABLE;
        assertThatThrownBy(store::board)
                .as("no answer")
                .isInstanceOf(StoreException.Unreachable.class);
        remote.failing = GitFailure.Kind.FAILED;
        assertThatThrownBy(store::board)
                .as("a fault")
                .isInstanceOf(StoreException.Unreadable.class);
    }

    @Test
    void afterARestartTheBoardIsReadFromTheClonesAndCheckedAtOnce() {
        // The window must see its board at once after a restart, even before the network answers.
        store(queue).board();
        final int asked = remote.asked.get();
        final GitStore restarted = store(queue);
        final Board board = restarted.board();
        assertThat(remote.asked.get())
                .as("the clones answer without asking a remote")
                .isEqualTo(asked);
        assertThat(title(board, "XY1")).as("read at the fetched commit").isEqualTo("a".repeat(40));
        assertThat(queue.tasks).as("a check starts at once").hasSize(1);
    }

    @Test
    void aListenerIsToldOfAChangedBoardAlone() {
        // Unchanged boards must not produce duplicate change events for the window.
        final GitStore store = store(queue);
        final List<Board> told = new CopyOnWriteArrayList<>();
        store.listen(told::add);
        store.board();
        store.refresh();
        remote.heads.put("store", "e".repeat(40));
        store.refresh();
        assertThat(told)
                .as("the first board and the changed one, not the unchanged one")
                .hasSize(2);
    }

    @Test
    void aListenerEndsOnTheBoardHeldWhenAPushToldItWhileARefreshSwappedANewerOne()
            throws Exception {
        // Harm: the window's last change event shows an older board than the planner holds, and
        // stays so until the next change.
        endsOnTheBoardHeld(false);
    }

    @Test
    void aListenerThatFailsLeavesNoBoardUntoldToTheOthers() throws Exception {
        // Harm: one failing listener leaves the boards queued after its own untold, so the last
        // board told is not the board held, until the next change.
        endsOnTheBoardHeld(true);
    }

    private void endsOnTheBoardHeld(final boolean oneFails) throws Exception {
        final AtomicBoolean pending = new AtomicBoolean();
        final LocalRefs refs =
                new LocalRefs() {
                    @Override
                    public Optional<String> local(final String repository) {
                        return pending.get() && repository.equals("other")
                                ? Optional.of("c".repeat(40))
                                : Optional.empty();
                    }

                    @Override
                    public void move(final String r, final String to, final String expected) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public void delete(final String repository, final String expected) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String fetchRemote(
                            final String r, final CloneUrl url, final String branch) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public List<String> changed(
                            final String r, final String from, final String to) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public List<String> added(final String r, final String from, final String to) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public List<String> commits(
                            final String r, final String base, final String tip) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String replay(final String r, final String commit, final String onto) {
                        throw new UnsupportedOperationException();
                    }
                };
        final LocalSaves saves =
                new LocalSaves(
                        List.of(OWN, OTHER), remote, refs, Runnable::run, LimitFactors.DEFAULT);
        final GitStore store =
                new GitStore(
                        List.of(OWN, OTHER),
                        remote,
                        READER,
                        inProcess(),
                        clock,
                        Duration.ofSeconds(10),
                        4,
                        queue,
                        saves,
                        LimitFactors.DEFAULT);
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<Board> told = new CopyOnWriteArrayList<>();
        store.listen(
                board -> {
                    if (!board.faults().isEmpty() && inside.getCount() > 0) {
                        // The push thread's tell, held while a refresh swaps a newer board.
                        inside.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    told.add(board);
                });
        if (oneFails) {
            store.listen(
                    board -> {
                        if (pending.get()) {
                            throw new IllegalStateException("a listener that fails");
                        }
                    });
        }
        store.board();
        pending.set(true);
        final Thread push = Thread.ofVirtual().start(saves::push);
        assertThat(inside.await(10, TimeUnit.SECONDS)).as("the push told its board").isTrue();
        remote.heads.put("store", "e".repeat(40));
        store.refresh();
        release.countDown();
        push.join(10_000);

        final Board held = store.board();
        assertThat(told).as("both boards told").hasSizeGreaterThanOrEqualTo(2);
        assertThat(told.getFirst()).as("the push's board is not the one held").isNotEqualTo(held);
        assertThat(told.getLast()).as("the board the last tell gave").isEqualTo(held);
    }

    @Test
    void aSaveWithTheVersionSeenOfATargetChangedAtTheClonesTipIsRefusedNamingItBeforeAnyWrite() {
        // Harm: a save written over another's change to the same issue, because it was checked
        // against the board in memory instead of the tip the store's clone holds now.
        final GitStore store = store(queue);
        final Board seen = store.board();
        final Basis basis = Basis.none().with("XY1", seen.issue("XY1").orElseThrow().version());
        // The own clone's tip moves, as a round of pushes moves it, while the board in memory
        // stays; the part read there gives XY1 another title.
        remote.clones.put("store", "c".repeat(40));
        final int asked = remote.asked.get();

        final StoreException.Changed refused =
                catchThrowableOfType(
                        StoreException.Changed.class,
                        () -> store.save(basis, new Writes(Map.of("XY1", "Backlog"), Map.of())));

        assertThat(refused)
                .as("refused as changed, before the save reached its writes")
                .isNotNull();
        assertThat(refused.ids()).as("naming the target alone").containsExactly("XY1");
        assertThat(title(store.board(), "XY1"))
                .as("the board in memory read at the tip the check read")
                .isEqualTo("c".repeat(40));
        assertThat(remote.asked.get())
                .as("no remote asked, as a save on the revision asks none")
                .isEqualTo(asked);
    }

    @Test
    void aSaveWhoseBasisLacksAnItemItChangesIsRefusedNamingEveryOneMissing() {
        // Harm: an item the caller never saw written over, a missing version taken as "do not
        // check".
        final GitStore store = store(queue);
        final Board seen = store.board();
        final Basis basis = Basis.none().with("XY1", seen.issue("XY1").orElseThrow().version());

        final StoreException.BasisIncomplete refused =
                catchThrowableOfType(
                        StoreException.BasisIncomplete.class,
                        () ->
                                store.save(
                                        basis,
                                        new Writes(
                                                Map.of("XY1", "Backlog", "QZ1", "Backlog"),
                                                Map.of())));

        assertThat(refused).as("refused as incomplete").isNotNull();
        assertThat(refused.missing())
                .as("naming the item without a version")
                .containsExactly("QZ1");
    }

    @Test
    void aSavesTargetsAreEveryItemItsWritesChange() {
        // Harm: an item a save changes left unchecked, so a change to it since it was seen is
        // written over.
        final Writes writes =
                new Writes(
                        Map.of("XY1", "Backlog"),
                        Map.of("ST1", "Backlog"),
                        Map.of("XY2", org.fuin.porelo.planner.store.Worker.MANUAL),
                        Map.of("ST3", "High"),
                        Map.of(),
                        Map.of());

        assertThat(
                        GitStore.targets(
                                held(org.fuin.porelo.planner.store.Worker.AGENT, "Low"), writes))
                .as("each moved, worked and prioritized item")
                .containsExactly("ST1", "ST3", "XY1", "XY2");
    }

    @Test
    void aSavesTargetsLeaveOutAWorkerOrPriorityTheBoardHoldsAlready() {
        // Harm: a save that writes an issue's worker or a story's priority as it stands refused
        // because the item moved since it was seen, though the save leaves it unwritten.
        final Writes writes =
                new Writes(
                        Map.of(),
                        Map.of(),
                        Map.of(
                                "XY2",
                                org.fuin.porelo.planner.store.Worker.MANUAL,
                                "XY9",
                                org.fuin.porelo.planner.store.Worker.MANUAL),
                        Map.of("ST3", "High", "ST9", "High"),
                        Map.of(),
                        Map.of());

        assertThat(
                        GitStore.targets(
                                held(org.fuin.porelo.planner.store.Worker.MANUAL, "High"), writes))
                .as("the items the board does not hold, never the unchanged ones")
                .containsExactly("ST9", "XY9");
    }

    @Test
    void aSaveOfAnUnchangedWorkerIsNotRefusedAfterItsIssueMoved() {
        // Harm: a save that keeps an issue's worker as it stands refused as changed because the
        // issue's file changed in another way since it was seen.
        final GitStore store = store(queue);
        final Board seen = store.board();
        final Basis basis = Basis.none().with("XY1", seen.issue("XY1").orElseThrow().version());
        // The own clone's tip moves, so the part read there gives XY1 another title.
        remote.clones.put("store", "c".repeat(40));

        final Board saved =
                store.save(
                        basis,
                        new Writes(
                                Map.of(),
                                Map.of(),
                                Map.of("XY1", seen.issue("XY1").orElseThrow().worker()),
                                Map.of(),
                                Map.of(),
                                Map.of()));

        assertThat(title(saved, "XY1"))
                .as("answered with the board at the moved tip, nothing written")
                .isEqualTo("c".repeat(40));
    }

    /** A board holding the issue XY2 with the worker and the story ST3 with the priority. */
    private static Board held(
            final org.fuin.porelo.planner.store.Worker worker, final String priority) {
        return new Board(
                new org.fuin.porelo.planner.store.Revision("r1"),
                new org.fuin.porelo.planner.store.Workflow(List.of("Idea"), List.of(), List.of()),
                List.of(
                        new org.fuin.porelo.planner.store.Story(
                                "ST3", "A story", "Idea", priority, null, List.of(), "", null)),
                List.of(
                        new Issue(
                                        "XY2",
                                        "store",
                                        "An issue",
                                        "Idea",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "")
                                .withWorkerAndRisk(
                                        worker, org.fuin.porelo.planner.store.Risk.ORDINARY)),
                new org.fuin.porelo.planner.store.Work(Map.of(), List.of()));
    }
}
