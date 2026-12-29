package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.Label;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/**
 * The tracker store's check of each repository's labels against the topic labels, over a tracker
 * behind the issues interface whose own repository holds the tracker's eight defaults, one topic
 * label with another color and one label of the project's own: the warning, the correction's one
 * batch, a second run, and when the labels are read: right after the first board and each reload
 * was answered, on a thread of their own.
 */
class TrackerStoreLabelsTest {

    private static final String TOKEN = "invented-token-labels-0123456789";

    private static final String OWNER = "example-org";

    private static final String OWN = "example-project";

    private static final String LIB = "example-lib";

    private static final URI FORGE = URI.create("https://github.com");

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                            FORGE,
                            OWNER,
                            "c0ffee0",
                            WORKFLOW,
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of(OWN, LIB)),
                            Map.of(),
                            Map.of())
                    .withOptions(MemoryTracker.PRIORITIES);

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    /** The tracker's labels, of every repository's scope. */
    private final MemoryTracker memory = new MemoryTracker(List.of("Idea", "Finished"));

    /** The origins a token was asked for. */
    private final List<URI> origins = new ArrayList<>();

    /** A failure every read of a repository's labels meets, by repository. */
    private final Map<String, Failure> unreadable = new LinkedHashMap<>();

    /** The tracker the labels are read and corrected through, counted. */
    private final CountingTracker tracker =
            new CountingTracker(
                    new IssueTracker() {
                        @Override
                        public <R> R read(final View<R> view, final Progress progress) {
                            if (view instanceof View.Labels labels) {
                                final Failure fails = unreadable.get(repositoryOf(labels.scope()));
                                if (fails != null) {
                                    throw new TrackerException(fails);
                                }
                            }
                            return memory.read(view, progress);
                        }

                        @Override
                        public List<BatchResult> execute(
                                final List<Batch> batches, final Duration within) {
                            return memory.execute(batches, within);
                        }
                    });

    TrackerStoreLabelsTest() {
        MemoryTracker.OWN_DEFAULTS.forEach(
                name -> memory.label(scope(OWN), new Label(name, "ededed", "A default")));
        memory.label(scope(OWN), new Label("tests", "ff0000", "Tests and what runs them"));
        memory.label(scope(OWN), new Label("customer", "123456", "Asked for by a customer"));
        TopicLabels.ALL.forEach(
                topic ->
                        memory.label(
                                scope(LIB),
                                new Label(
                                        topic.name(),
                                        topic.color().toUpperCase(java.util.Locale.ROOT),
                                        topic.description())));
    }

    private static ScopeRef scope(final String repository) {
        return new ScopeRef(FORGE + "/" + OWNER + "/" + repository);
    }

    private static String repositoryOf(final ScopeRef scope) {
        return scope.value().substring(scope.value().lastIndexOf('/') + 1);
    }

    /** The repositories whose labels were read, in the order read. */
    private List<String> reads() {
        return tracker.reads(View.Labels.class).stream()
                .map(labels -> repositoryOf(labels.scope()))
                .toList();
    }

    /** Every label command sent, as action, repository and label, in the order sent. */
    private List<String> writes() {
        final List<String> all = new ArrayList<>();
        for (final List<Batch> call : tracker.executes()) {
            for (final Batch batch : call) {
                for (final Command command : batch.commands()) {
                    all.add(
                            switch (command) {
                                case Command.DeleteLabel delete ->
                                        "delete "
                                                + repositoryOf(delete.scope())
                                                + " "
                                                + delete.name();
                                case Command.CreateLabel create ->
                                        "create "
                                                + repositoryOf(create.scope())
                                                + " "
                                                + create.label().name();
                                case Command.UpdateLabel update ->
                                        "update "
                                                + repositoryOf(update.scope())
                                                + " "
                                                + update.name();
                                default -> "other " + command.id();
                            });
                }
            }
        }
        return all;
    }

    /** The labels the tracker holds of a repository, by lower-cased name. */
    private Map<String, Label> held(final String repository) {
        final Map<String, Label> all = new LinkedHashMap<>();
        memory.labels(scope(repository)).forEach(label -> all.put(label.name(), label));
        return all;
    }

    /** The tracker's board, empty, with the columns the store reads a story's state from. */
    private final MemoryTracker board = new MemoryTracker(List.of("Idea", "Finished"));

    private TrackerStore store(final RepositoryLabels labels) {
        return store(
                labels,
                origin -> {
                    origins.add(origin);
                    return TOKEN;
                });
    }

    private TrackerStore store(final RepositoryLabels labels, final TokenSource tokens) {
        return store(board, labels, tokens);
    }

    private static TrackerStore store(
            final IssueTracker items, final RepositoryLabels labels, final TokenSource tokens) {
        final TrackerBoardReader reader =
                new TrackerBoardReader(
                        items, BOARD, issueStates -> issueStates.isEmpty() ? null : "Idea");
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reader, states -> null)
                        .probe(reader.probe())
                        .labels(labels),
                tokens,
                Duration.ofSeconds(5),
                new Touched());
    }

    /**
     * The counted tracker, whose {@code Labels} call of the given number waits until released; each
     * {@code Labels} call is counted, runs what is given after it, and fails once the tracker is
     * closed, as a call to an adapter that ended does.
     */
    private final class Gate implements IssueTracker {

        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean closed = new AtomicBoolean();
        private final int held;
        private final java.util.function.IntConsumer after;

        Gate(final int held, final java.util.function.IntConsumer after) {
            this.held = held;
            this.after = after;
        }

        @Override
        public <R> R read(final View<R> view, final Progress progress) {
            if (!(view instanceof View.Labels)) {
                return tracker.read(view, progress);
            }
            final int call = calls.incrementAndGet();
            if (call == held) {
                asked.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("never released");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            if (closed.get()) {
                throw new IllegalStateException("the adapter ended");
            }
            final R answer = tracker.read(view, progress);
            after.accept(call);
            return answer;
        }

        @Override
        public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
            return tracker.execute(batches, within);
        }

        void asked() throws InterruptedException {
            assertThat(asked.await(10, TimeUnit.SECONDS)).as("the labels asked for").isTrue();
        }
    }

    /** The lines the labels and the store log at WARN or above while open. */
    private static final class Warnings implements AutoCloseable {

        private final List<ch.qos.logback.classic.Logger> loggers =
                List.of(
                        (ch.qos.logback.classic.Logger)
                                org.slf4j.LoggerFactory.getLogger(RepositoryLabels.class),
                        (ch.qos.logback.classic.Logger)
                                org.slf4j.LoggerFactory.getLogger(TrackerStore.class));
        private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

        Warnings() {
            lines.start();
            loggers.forEach(logger -> logger.addAppender(lines));
        }

        List<String> logged() {
            return lines.list.stream()
                    .filter(line -> line.getLevel().isGreaterOrEqual(Level.WARN))
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
        }

        @Override
        public void close() {
            loggers.forEach(logger -> logger.detachAppender(lines));
        }
    }

    /** Runs the labels' reads on a thread of their own and completes once it ended. */
    private static CompletableFuture<Void> readEnds(final TrackerStore store) {
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        store.labelReads(
                task ->
                        Thread.ofVirtual()
                                .start(
                                        () -> {
                                            try {
                                                task.run();
                                            } finally {
                                                ended.complete(null);
                                            }
                                        }));
        return ended;
    }

    private static List<String> labelFaults(final Board board) {
        return board.faults().stream()
                .filter(fault -> fault.startsWith("The labels of repository"))
                .toList();
    }

    private TrackerStore store() {
        return store(
                new RepositoryLabels(
                        tracker,
                        TrackerStoreLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS));
    }

    /**
     * The board once the labels' first read, which the first board's answer begins, ended and was
     * told.
     */
    private static Board labelled(final TrackerStore store) {
        final CountDownLatch told = toldTimes(store, 1);
        store.board();
        awaitTold(told);
        return store.board();
    }

    /** The board once the labels' read that a reload begins ended and was told. */
    private static Board reloaded(final TrackerStore store) {
        final CountDownLatch told = toldTimes(store, 1);
        store.refresh();
        awaitTold(told);
        return store.board();
    }

    /** Counts down each time the store tells its board's followers. */
    private static CountDownLatch toldTimes(final TrackerStore store, final int times) {
        final CountDownLatch told = new CountDownLatch(times);
        store.whenChanged(told::countDown);
        return told;
    }

    private static void awaitTold(final CountDownLatch told) {
        try {
            assertThat(told.await(10, TimeUnit.SECONDS)).as("the labels read and told").isTrue();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while the labels were read", e);
        }
    }

    /** The board a reload answers while a label read is held, which the reload never waits for. */
    private static Board reloadedMeanwhile(final TrackerStore store) {
        final CompletableFuture<Board> answered = new CompletableFuture<>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                answered.complete(store.refresh());
                            } catch (final RuntimeException | Error e) {
                                answered.completeExceptionally(e);
                            }
                        });
        assertThat(answered)
                .as("the reload answered while a label read is held")
                .succeedsWithin(Duration.ofSeconds(10));
        return answered.join();
    }

    private static RepositoryWarning warningOf(final Board board, final String repository) {
        return board.repositoryWarning(repository, RepositoryWarning.TOPIC_LABELS).orElseThrow();
    }

    @Test
    void theWarningNamesTheDefaultsTheMissingAndTheDifferingButNeverTheOwnLabel() {
        // Harm: a repository with the tracker's defaults and a topic label of another color showed
        // no warning, or one that offered to delete the project's own label.
        final Board board = labelled(store());

        final RepositoryWarning warning = warningOf(board, OWN);
        assertThat(warning.defaults()).as("defaults").isEqualTo(MemoryTracker.OWN_DEFAULTS);
        assertThat(warning.missing())
                .as("missing")
                .containsExactly(
                        "documentation",
                        "security",
                        "build",
                        "dependencies",
                        "performance",
                        "usability",
                        "windows",
                        "macos");
        assertThat(warning.differing()).as("differing").containsExactly("tests");
        assertThat(warning.correction()).as("the correction offered").isNotNull();
        assertThat(warning.calls())
                .as("no call names the own label")
                .extracting(RepositoryWarning.Call::label)
                .doesNotContain("customer");
        assertThat(board.repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a repository whose labels are right, its color in upper case")
                .isEmpty();
        assertThat(reads()).as("each repository read with one view").containsExactly(OWN, LIB);
    }

    @Test
    void theCorrectionDeletesCreatesAndUpdatesInOrderKeepsTheOwnLabelAndASecondRunWritesNothing() {
        // Harm: the correction left a default or the differing color behind, deleted the
        // project's own label, or a second run wrote the same labels again.
        final TrackerStore store = store();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();

        final Board after = store.correctLabels(OWN, calls);

        final List<String> expected = new ArrayList<>();
        MemoryTracker.OWN_DEFAULTS.forEach(name -> expected.add("delete " + OWN + " " + name));
        List.of(
                        "documentation",
                        "security",
                        "build",
                        "dependencies",
                        "performance",
                        "usability",
                        "windows",
                        "macos")
                .forEach(name -> expected.add("create " + OWN + " " + name));
        expected.add("update " + OWN + " tests");
        assertThat(writes()).as("the commands, in the preview's order").isEqualTo(expected);
        assertThat(tracker.executes()).as("the correction's calls of execute").hasSize(1);
        assertThat(held(OWN)).as("the own label kept").containsKey("customer");
        assertThat(held(OWN).get("tests").color()).as("the color set").isEqualTo("fbca04");
        assertThat(after.repositoryWarnings()).as("no warning after the correction").isEmpty();

        tracker.reset();
        final Board again = reloaded(store);
        assertThat(again.repositoryWarnings()).as("no warning at the next refresh").isEmpty();
        assertThat(tracker.executes()).as("no write by the read").isEmpty();
    }

    @Test
    void aPlainReadKeepsTheLabelsReadAndOnlyARefreshReadsThemAgain() {
        // Harm: every read of the board asked the tracker for each repository's labels, spending
        // the person's rate limit on what changes only by hand; or a refresh never saw a change.
        final TrackerStore store = store();
        labelled(store);
        final int first = reads().size();
        memory.label(scope(LIB), new Label("bug", "d73a4a", "Something isn't working"));

        assertThat(store.board().repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a plain read: the labels as kept")
                .isEmpty();
        assertThat(reads()).as("no label read by a plain read").hasSize(first);

        final Board refreshed = reloaded(store);
        assertThat(warningOf(refreshed, LIB).defaults())
                .as("after a refresh")
                .containsExactly("bug");
        assertThat(reads()).as("read again by the refresh").hasSizeGreaterThan(first);
    }

    @Test
    void oneRepositorysLabelsReadAnewShowNoCallForALabelGoneSinceTheLastRead() {
        // Harm: a correction computed from labels a colleague changed since they were read
        // calls on a label already deleted, or reads every repository for one.
        final TrackerStore store = store();
        labelled(store);
        memory.execute(
                new Batch(
                        new org.fuin.porelo.issues.api.model.BatchId("a person's delete"),
                        List.of(
                                new Command.DeleteLabel(
                                        new org.fuin.porelo.issues.api.model.CommandId("d"),
                                        scope(OWN),
                                        "wontfix"))),
                TrackerLimits.WRITE_WITHIN);
        tracker.reset();

        final Board board = store.rereadLabels(OWN);

        assertThat(warningOf(board, OWN).calls())
                .as("no call names the label gone")
                .extracting(call -> call.action().spelled() + " " + call.label())
                .contains("Delete bug")
                .doesNotContain("Delete wontfix");
        assertThat(reads()).as("the one repository read with one view").containsExactly(OWN);

        tracker.reset();
        assertThat(store.rereadLabels("elsewhere").repositoryWarnings())
                .as("a repository not the project's")
                .hasSize(1);
        assertThat(reads()).as("nothing read for it").isEmpty();
    }

    @Test
    void oneRepositorysLabelsThatCannotBeReadAnewAreRefusedByTheRefusalAndNoLongerWarnedOf() {
        // Harm: a correction computed from labels kept from before, though the tracker could not
        // say what they are now, or the tracker's words reaching the window.
        final TrackerStore store = store();
        labelled(store);
        unreadable.put(OWN, new Failure.NotFound(scope(OWN).value(), "secret words"));

        assertThatThrownBy(() -> store.rereadLabels(OWN))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessage(
                        "The labels of repository "
                                + OWN
                                + " could not be read: the tracker refused the read: NotFound");
        assertThat(store.board().repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("no warning from the labels read before")
                .isEmpty();
    }

    @Test
    void aRefusedCallIsNamedByItsRefusalAloneAndTheOtherCallsStayMade() {
        // Harm: the tracker's own words reached the window, or the calls beside a refusal, each a
        // batch of its own, were lost with it.
        final TrackerStore store = store();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        memory.failLabel("security", new Failure.Refused(null, "secret words"));

        assertThatThrownBy(() -> store.correctLabels(OWN, calls))
                .as("a call the tracker refused")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("the tracker refused the call: Refused")
                .hasMessageNotContaining("secret words");
        assertThat(held(OWN))
                .as("every call made but the one refused")
                .doesNotContainKeys(MemoryTracker.OWN_DEFAULTS.toArray(String[]::new))
                .containsKeys("documentation", "build")
                .doesNotContainKey("security");
        assertThat(warningOf(store.board(), OWN).defaults())
                .as("the defaults deleted are no longer warned of")
                .isEmpty();
    }

    @Test
    void aRepositoryWhoseLabelsCannotBeReadIsAFaultNamingTheRefusalAlone() {
        // Harm: a repository whose labels the tracker refused showed the tracker's words, or a
        // warning built from nothing.
        unreadable.put(LIB, new Failure.Refused(null, "secret words"));

        final Board board = labelled(store());

        assertThat(board.faults())
                .as("the fault")
                .contains(
                        "The labels of repository "
                                + LIB
                                + " could not be read: the tracker refused the read: Refused")
                .noneMatch(fault -> fault.contains("secret words"));
        assertThat(board.repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("no warning for it")
                .isEmpty();
        assertThat(board.repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("the other read")
                .isPresent();
    }

    @Test
    void theTokenIsAskedForTheTrackerAlone() {
        // Harm: the person's token was asked for another origin than the tracker's.
        final TrackerStore store = store();
        store.correctLabels(OWN, warningOf(labelled(store), OWN).calls());

        assertThat(origins).as("the origins asked").isNotEmpty().containsOnly(FORGE);
    }

    @Test
    void aRateLimitOnACorrectionIsToldWithItsWait() {
        // Harm: a rate limit on a correction told as a refusal without its wait, so the window
        // asks again at once.
        final TrackerStore store = store();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        memory.failNextExecute(new Failure.RateLimited(Duration.ofSeconds(42), "slow down"));

        assertThatThrownBy(() -> store.correctLabels(OWN, calls))
                .as("the rate limit")
                .isInstanceOfSatisfying(
                        StoreException.Unreachable.class,
                        limited ->
                                assertThat(limited.retryAfter())
                                        .as("the wait the tracker asked for")
                                        .isEqualTo(Duration.ofSeconds(42)));
        assertThat(warningOf(store.board(), OWN).calls())
                .as("the correction offered as before, since nothing was written")
                .isEqualTo(calls);
    }

    /** Sends a labels correction kept from before, whose only rule is the one a restart has. */
    private org.fuin.porelo.planner.store.GroupWritten sentAgain(
            final TrackerStore store, final List<RepositoryWarning.Call> calls) {
        final List<org.fuin.porelo.planner.store.Command> kept =
                List.of(new org.fuin.porelo.planner.store.Command.CorrectLabels("g/0", OWN, calls));
        tracker.reset();
        return store.write(
                store.judgment(new org.fuin.porelo.planner.store.CommandGroup("g", kept)), kept);
    }

    private TrackerStore storeOfTheLabelsTracker() {
        return store(
                tracker,
                new RepositoryLabels(
                        tracker,
                        TrackerStoreLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS),
                origin -> TOKEN);
    }

    @Test
    void aCorrectionSentAgainMakesOnlyTheCallsStillMissing() {
        // Harm: a label a person created while the correction waited is created once more, which
        // the forge refuses, so the whole correction is held though it had calls left to make.
        final TrackerStore store = storeOfTheLabelsTracker();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        calls.stream().limit(calls.size() - 2).forEach(this::madeByHand);

        final org.fuin.porelo.planner.store.GroupWritten written = sentAgain(store, calls);

        assertThat(written.commands())
                .singleElement()
                .isInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
        assertThat(writes())
                .as("the calls still missing alone")
                .containsExactly("create " + OWN + " macos", "update " + OWN + " tests");
    }

    @Test
    void aCorrectionSentAgainWithNoCallMissingMakesNoneAndIsSaved() {
        // Harm: a correction whose labels a person set right by hand stays held for good, as each
        // call of it is refused.
        final TrackerStore store = storeOfTheLabelsTracker();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        calls.forEach(this::madeByHand);

        final org.fuin.porelo.planner.store.GroupWritten written = sentAgain(store, calls);

        assertThat(written.commands())
                .singleElement()
                .isInstanceOfAny(
                        org.fuin.porelo.planner.store.CommandWritten.Done.class,
                        org.fuin.porelo.planner.store.CommandWritten.Unchanged.class);
        assertThat(writes()).as("calls made").isEmpty();
    }

    @Test
    void aCorrectionWhoseAnswerWasLostIsLookedUpOnLabelsReadAfresh() {
        // Harm: a correction that was never made told as saved, since the board held from before
        // shows no label to correct; or one that was made asked about for good.
        final TrackerStore store = storeOfTheLabelsTracker();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        final org.fuin.porelo.planner.store.Command correction =
                new org.fuin.porelo.planner.store.Command.CorrectLabels("g/0", OWN, calls);

        calls.forEach(this::madeByHand);
        assertThat(store.sought(correction))
                .as("the labels stand, though the held board still shows them to correct")
                .isNotNull()
                .satisfies(sought -> assertThat(sought.stands()).isTrue());

        reloaded(store);
        calls.stream()
                .filter(call -> call.action() == RepositoryWarning.Call.Action.CREATE)
                .forEach(call -> memory.unlabel(scope(OWN), call.label()));
        assertThat(store.sought(correction))
                .as("labels are missing again, though the held board shows none to correct")
                .isNotNull()
                .satisfies(sought -> assertThat(sought.stands()).isFalse());
    }

    @Test
    void aCorrectionWrittenThroughTheQueueTakesItsWarningOffTheBoardHeld() {
        // Harm: the person is told the labels were set right while the board still warns of them.
        final TrackerStore store = storeOfTheLabelsTracker();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();

        final org.fuin.porelo.planner.store.GroupWritten written = sentAgain(store, calls);

        assertThat(written.commands())
                .singleElement()
                .isInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
        assertThat(writes()).as("the calls made").hasSameSizeAs(calls);
        assertThat(store.board().repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("the warning on the board held after the save")
                .isEmpty();
    }

    @Test
    void aCorrectionWrittenInPartHasItsRepositorysLabelsReadAgain() {
        // Harm: the board warns of labels the correction set right before a call was refused, or
        // no longer warns of the one that was not made.
        final TrackerStore store = storeOfTheLabelsTracker();
        final List<RepositoryWarning.Call> calls = warningOf(labelled(store), OWN).calls();
        memory.failLabel("security", new Failure.Refused(null, "secret words"));

        final org.fuin.porelo.planner.store.GroupWritten written = sentAgain(store, calls);

        assertThat(written.commands())
                .singleElement()
                .isNotInstanceOf(org.fuin.porelo.planner.store.CommandWritten.Done.class);
        final RepositoryWarning left = warningOf(store.board(), OWN);
        assertThat(left.defaults()).as("the defaults deleted").isEmpty();
        assertThat(left.missing())
                .as("the label refused, but not the one made before it")
                .contains("security")
                .doesNotContain("documentation");
    }

    @Test
    void aReadUnderWayDuringTheSaveDoesNotBringTheOldLabelsBack() throws Exception {
        // Harm: a reload that asked for the labels just before the save ends just after it, and the
        // warning set right stands on the board again until the next reload.
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean holds = new AtomicBoolean();
        final IssueTracker slow =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        final R answer = tracker.read(view, progress);
                        if (view instanceof View.Labels && holds.compareAndSet(true, false)) {
                            asked.countDown();
                            try {
                                assertThat(release.await(30, TimeUnit.SECONDS))
                                        .as("the read released")
                                        .isTrue();
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                        }
                        return answer;
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        return tracker.execute(batches, within);
                    }
                };
        final RepositoryLabels labels =
                new RepositoryLabels(
                        slow,
                        TrackerStoreLabelsTest::scope,
                        TrackerLimits.WRITE_WITHIN,
                        () -> MemoryTracker.GITHUB_DEFAULTS);
        final List<String> names = List.of(OWN, LIB);
        labels.read(names, () -> false);
        final List<RepositoryWarning.Call> calls = labels.warnings(names).getFirst().calls();
        holds.set(true);
        final Thread read = Thread.ofVirtual().start(() -> labels.read(names, () -> false));
        assertThat(asked.await(10, TimeUnit.SECONDS)).as("the old labels read").isTrue();

        calls.forEach(this::madeByHand);
        assertThat(CompletableFuture.runAsync(() -> labels.written(OWN, calls)))
                .as("the save waits for no read under way")
                .succeedsWithin(Duration.ofSeconds(10));
        assertThat(labels.warnings(names)).as("right after the save").isEmpty();
        release.countDown();
        assertThat(read.join(Duration.ofSeconds(10))).as("the read ended").isTrue();

        assertThat(labels.warnings(names)).as("after the read under way ended").isEmpty();
    }

    /** Makes a call's change at the forge as a person does, beside the planner. */
    private void madeByHand(final RepositoryWarning.Call call) {
        switch (call.action()) {
            case DELETE -> memory.unlabel(scope(OWN), call.label());
            case CREATE, UPDATE ->
                    memory.label(
                            scope(OWN), new Label(call.label(), call.color(), call.description()));
        }
    }

    @Test
    void theFirstBoardIsAnsweredBeforeTheLabelsAreReadAndTheirReadIsToldOnce() throws Exception {
        // Harm: a person's first board waited for one call to the tracker per repository, or a
        // window that holds the board saw the labels' warnings only at its next poll.
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final IssueTracker held =
                new IssueTracker() {
                    @Override
                    public <R> R read(final View<R> view, final Progress progress) {
                        if (view instanceof View.Labels) {
                            asked.countDown();
                            try {
                                if (!release.await(30, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("never released");
                                }
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                        }
                        return tracker.read(view, progress);
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        return tracker.execute(batches, within);
                    }
                };
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                held,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS));
        final AtomicInteger toldTimes = new AtomicInteger();
        final CountDownLatch told = new CountDownLatch(1);
        store.whenChanged(
                () -> {
                    toldTimes.incrementAndGet();
                    told.countDown();
                });
        final CompletableFuture<Board> answered = new CompletableFuture<>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                answered.complete(store.board());
                            } catch (final RuntimeException | Error e) {
                                answered.completeExceptionally(e);
                            }
                        });
        try {
            final Board first = answered.get(10, TimeUnit.SECONDS);

            assertThat(asked.await(10, TimeUnit.SECONDS)).as("the labels asked for").isTrue();
            assertThat(first.repositoryWarnings())
                    .as("no label warning before the labels are read")
                    .isEmpty();
            assertThat(first.faults())
                    .as("no label fault before the labels are read")
                    .noneMatch(fault -> fault.startsWith("The labels of repository"));
            assertThat(store.board().repositoryWarnings())
                    .as("a second answer while the read runs")
                    .isEmpty();
            assertThat(toldTimes).as("told before the read ended").hasValue(0);
        } finally {
            release.countDown();
        }

        assertThat(told.await(10, TimeUnit.SECONDS)).as("the read told").isTrue();
        final Board after = store.board();
        assertThat(warningOf(after, OWN).defaults())
                .as("the warning once read")
                .isEqualTo(MemoryTracker.OWN_DEFAULTS);
        assertThat(after.faults())
                .as("no label fault once read")
                .noneMatch(fault -> fault.startsWith("The labels of repository"));
        assertThat(store.board().repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("on every answer after")
                .isPresent();
        assertThat(toldTimes).as("told once").hasValue(1);
        assertThat(reads()).as("each repository read once").containsExactly(OWN, LIB);
    }

    @Test
    void aStoreRetiredDuringTheFirstLabelReadAsksNoFurtherRepositoryAndLogsAndTellsNothing()
            throws Exception {
        // Harm: a label read begun before the project was given anew goes on calling the adapter
        // the retire ended, logs one warning per repository and tells followers of a store no one
        // holds any more.
        final Gate gate = new Gate(1, call -> {});
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                gate,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS));
        final CompletableFuture<Void> ended = readEnds(store);
        final AtomicInteger toldTimes = new AtomicInteger();
        store.whenChanged(toldTimes::incrementAndGet);
        try (Warnings warnings = new Warnings()) {
            store.board();
            try {
                gate.asked();
                store.retire();
                gate.closed.set(true);
            } finally {
                gate.release.countDown();
            }
            ended.get(10, TimeUnit.SECONDS);

            assertThat(gate.calls).as("the Labels calls, the one under way alone").hasValue(1);
            assertThat(warnings.logged()).as("the warnings logged").isEmpty();
            assertThat(toldTimes).as("told").hasValue(0);
        }
    }

    @Test
    void aReloadIsAnsweredBeforeTheLabelsAreReadWithTheWarningsLastReadAndTheirReadIsTold()
            throws Exception {
        // Harm: a person's Refresh waits for one call to the tracker per repository, drops the
        // label warnings until they are read again, or needs a second Refresh to show a new one.
        final Gate gate = new Gate(3, call -> {});
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                gate,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS));
        final RepositoryWarning before = warningOf(labelled(store), OWN);
        memory.label(scope(LIB), new Label("bug", "d73a4a", "Something isn't working"));
        final CountDownLatch told = toldTimes(store, 1);
        try {
            final Board answer = reloadedMeanwhile(store);

            gate.asked();
            assertThat(answer.repositoryWarnings())
                    .as("the warnings last read, on the reload's answer")
                    .containsExactly(before);
            assertThat(store.board().repositoryWarnings())
                    .as("the warnings last read, on an answer while the read runs")
                    .containsExactly(before);
            assertThat(told.getCount()).as("not told before the read ended").isEqualTo(1);
        } finally {
            gate.release.countDown();
        }

        awaitTold(told);
        assertThat(warningOf(store.board(), LIB).defaults())
                .as("the new warning without a second reload")
                .containsExactly("bug");
        assertThat(reads())
                .as("each repository read once for the first board and once for the reload")
                .containsExactly(OWN, LIB, OWN, LIB);
    }

    @Test
    void reloadsDuringALabelReadLeadToOneMoreReadAfterItWhichSeesWhatThatReadPassed()
            throws Exception {
        // Harm: a reload asked while labels are read is dropped, so a label changed in a
        // repository that read had passed is never seen, or each such reload reads them all again.
        final Gate gate =
                new Gate(
                        1,
                        call -> {
                            if (call == 2) {
                                // Once the read under way passed both repositories, a label is
                                // added that only a read after it sees.
                                memory.label(
                                        scope(LIB),
                                        new Label("bug", "d73a4a", "Something isn't working"));
                            }
                        });
        final List<Runnable> begun = new java.util.concurrent.CopyOnWriteArrayList<>();
        final TrackerStore store =
                store(
                                new RepositoryLabels(
                                        gate,
                                        TrackerStoreLabelsTest::scope,
                                        TrackerLimits.WRITE_WITHIN,
                                        () -> MemoryTracker.GITHUB_DEFAULTS))
                        .labelReads(
                                task -> {
                                    begun.add(task);
                                    Thread.ofVirtual().start(task);
                                });
        final CountDownLatch told = toldTimes(store, 2);
        store.board();
        try {
            gate.asked();
            reloadedMeanwhile(store);
            reloadedMeanwhile(store);
        } finally {
            gate.release.countDown();
        }

        awaitTold(told);
        assertThat(warningOf(store.board(), LIB).defaults())
                .as("the label added behind the read under way")
                .containsExactly("bug");
        assertThat(begun).as("the read under way and one more for both reloads").hasSize(2);
        assertThat(reads())
                .as("the two reads one after the other, each repository once")
                .containsExactly(OWN, LIB, OWN, LIB);
    }

    @Test
    void aStoreRetiredDuringAReloadsLabelReadBeginsNoFurtherReadAndLogsAndTellsNothing()
            throws Exception {
        // Harm: a store given up during a reload's label read goes on asking the adapter the
        // retire ended, for this read or the one asked meanwhile, logs a warning per repository or
        // tells followers of a board no one holds any more.
        final Gate gate = new Gate(3, call -> {});
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                gate,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS));
        labelled(store);
        final AtomicInteger begun = new AtomicInteger();
        final CompletableFuture<Void> ended = new CompletableFuture<>();
        store.labelReads(
                task -> {
                    begun.incrementAndGet();
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            task.run();
                                        } finally {
                                            ended.complete(null);
                                        }
                                    });
                });
        final AtomicInteger told = new AtomicInteger();
        store.whenChanged(told::incrementAndGet);
        try (Warnings warnings = new Warnings()) {
            try {
                reloadedMeanwhile(store);
                gate.asked();
                reloadedMeanwhile(store);
                store.retire();
                gate.closed.set(true);
            } finally {
                gate.release.countDown();
            }
            ended.get(10, TimeUnit.SECONDS);

            assertThat(gate.calls).as("the first read's calls and the one under way").hasValue(3);
            assertThat(begun).as("the reads begun, none for the reload meanwhile").hasValue(1);
            assertThat(warnings.logged()).as("the warnings logged").isEmpty();
            assertThat(told).as("told").hasValue(0);
        }
    }

    @Test
    void aReloadWhoseLabelReadFailsTellsTheFaultAndTheNextReloadClearsIt() {
        // Harm: a repository whose labels can no longer be read keeps its old warning and shows no
        // fault until the window's next poll, or the failed read keeps later reloads from reading.
        final TrackerStore store = store();
        labelled(store);
        unreadable.put(OWN, new Failure.Refused(null, "secret words"));

        final Board failed = reloaded(store);

        assertThat(labelFaults(failed))
                .as("the fault of the repository not read")
                .containsExactly(
                        "The labels of repository "
                                + OWN
                                + " could not be read: the tracker refused the read: Refused");
        assertThat(failed.repositoryWarnings()).as("no warning from older labels").isEmpty();

        unreadable.clear();
        final Board after = reloaded(store);

        assertThat(labelFaults(after)).as("no fault once read again").isEmpty();
        assertThat(warningOf(after, OWN).defaults())
                .as("the warning once read again")
                .isEqualTo(MemoryTracker.OWN_DEFAULTS);
    }

    @Test
    void aTokenMissingWhenTheReadAskedMeanwhileIsDueIsToldAsAFault() throws Exception {
        // Harm: the vault locked during a label read leaves the read a reload asked for undone
        // without a word, or ends in one nameless fault per repository.
        final Gate gate = new Gate(1, call -> {});
        final AtomicBoolean lent = new AtomicBoolean(true);
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                gate,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS),
                        origin -> {
                            if (!lent.get()) {
                                throw new StoreException.NoForgeAccess(FORGE.toString(), null);
                            }
                            return TOKEN;
                        });
        final CountDownLatch told = toldTimes(store, 1);
        final List<String> faults =
                List.of(
                        "The labels of repository "
                                + OWN
                                + " could not be read: no token for the tracker is at hand",
                        "The labels of repository "
                                + LIB
                                + " could not be read: no token for the tracker is at hand");
        store.board();
        try {
            gate.asked();
            reloadedMeanwhile(store);
            lent.set(false);
        } finally {
            gate.release.countDown();
        }

        awaitTold(told);
        assertThat(labelFaults(store.board())).as("the faults told").isEqualTo(faults);
        assertThat(labelFaults(store.refresh()))
                .as("the faults on the answer of a reload without a token")
                .isEqualTo(faults);
        assertThat(reads()).as("no label read without a token").containsExactly(OWN, LIB);
    }

    @Test
    void labelsUnreadForWantOfATokenAreReadByTheNextBoardAnswerOnceATokenIsAtHand() {
        // Harm: a person who unlocks the vault after the first board never sees the labels'
        // warnings until a reload, since the first read was spent without a token.
        final AtomicBoolean lent = new AtomicBoolean();
        final TrackerStore store =
                store(
                        new RepositoryLabels(
                                tracker,
                                TrackerStoreLabelsTest::scope,
                                TrackerLimits.WRITE_WITHIN,
                                () -> MemoryTracker.GITHUB_DEFAULTS),
                        origin -> {
                            if (!lent.get()) {
                                throw new StoreException.NoForgeAccess(FORGE.toString(), null);
                            }
                            return TOKEN;
                        });

        final Board first = store.board();

        assertThat(labelFaults(first))
                .as("each repository's fault without a token")
                .containsExactly(
                        "The labels of repository "
                                + OWN
                                + " could not be read: no token for the tracker is at hand",
                        "The labels of repository "
                                + LIB
                                + " could not be read: no token for the tracker is at hand");
        assertThat(reads()).as("no label read without a token").isEmpty();

        lent.set(true);
        final Board after = labelled(store);

        assertThat(warningOf(after, OWN).defaults())
                .as("the warning once a token is at hand")
                .isEqualTo(MemoryTracker.OWN_DEFAULTS);
        assertThat(labelFaults(after)).as("no label fault once read").isEmpty();
        assertThat(reads()).as("each repository read once").containsExactly(OWN, LIB);
    }

    @Test
    void labelsOfNoRepositoryReadAreFaultsToldOnceWithoutAWarning() throws Exception {
        // Harm: a tracker that refuses every repository's labels leaves the window without the
        // faults until its next poll, tells them again with every answer, or logs a warning for
        // what the board already says.
        unreadable.put(OWN, new Failure.Refused(null, "secret words"));
        unreadable.put(LIB, new Failure.Refused(null, "secret words"));
        final TrackerStore store = store();
        final AtomicInteger toldTimes = new AtomicInteger();
        final CountDownLatch told = new CountDownLatch(1);
        store.whenChanged(
                () -> {
                    toldTimes.incrementAndGet();
                    told.countDown();
                });
        try (Warnings warnings = new Warnings()) {
            store.board();
            assertThat(told.await(10, TimeUnit.SECONDS)).as("the read told").isTrue();
            final Board board = store.board();
            store.board();

            assertThat(labelFaults(board))
                    .as("each repository's fault")
                    .containsExactly(
                            "The labels of repository "
                                    + OWN
                                    + " could not be read: the tracker refused the read: Refused",
                            "The labels of repository "
                                    + LIB
                                    + " could not be read: the tracker refused the read: Refused");
            assertThat(board.repositoryWarnings()).as("no repository warning").isEmpty();
            assertThat(toldTimes).as("told once").hasValue(1);
            assertThat(reads()).as("each repository asked once").containsExactly(OWN, LIB);
            assertThat(warnings.logged()).as("the warnings logged").isEmpty();
        }
    }

    @Test
    void aStoreWithoutLabelsWarnsOfNoneAndOffersNoCorrection() {
        // Harm: a store that reads no labels showed a warning, or made a call it was never set up
        // to make.
        final TrackerStore store = store(RepositoryLabels.NONE);

        assertThat(store.keepsRepositoryLabels()).as("kept").isFalse();
        assertThat(store.board().repositoryWarnings()).as("warnings").isEmpty();
        assertThatThrownBy(() -> store.correctLabels(OWN, List.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(reads()).as("no label read").isEmpty();
    }
}
