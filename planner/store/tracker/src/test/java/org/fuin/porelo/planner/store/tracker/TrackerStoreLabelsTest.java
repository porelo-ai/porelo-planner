package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/**
 * The tracker store's check of each repository's labels against the topic labels, over a tracker
 * behind the issues interface whose own repository holds the tracker's eight defaults, one topic
 * label with another color and one label of the project's own: the warning, the correction's one
 * batch, a second run, and when the labels are read.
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
                    new ProjectRef(OWNER, 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(List.of(OWN, LIB)),
                    Map.of(),
                    Map.of());

    private static final String BOARD = FORGE + "/orgs/" + OWNER + "/projects/7";

    /** The tracker's labels, of every repository's scope. */
    private final MemoryTracker memory = new MemoryTracker(List.of("Idea"));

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
                        public List<BatchResult> execute(final List<Batch> batches) {
                            return memory.execute(batches);
                        }
                    });

    TrackerStoreLabelsTest() {
        TopicLabels.DEFAULTS.forEach(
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
        final TrackerBoardReader reader =
                new TrackerBoardReader(
                        board, BOARD, issueStates -> issueStates.isEmpty() ? null : "Idea");
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reader, states -> null)
                        .probe(reader.probe())
                        .labels(labels),
                origin -> {
                    origins.add(origin);
                    return TOKEN;
                },
                Duration.ofSeconds(5),
                new Touched());
    }

    private TrackerStore store() {
        return store(new RepositoryLabels(tracker, TrackerStoreLabelsTest::scope));
    }

    private static RepositoryWarning warningOf(final Board board, final String repository) {
        return board.repositoryWarning(repository, RepositoryWarning.TOPIC_LABELS).orElseThrow();
    }

    @Test
    void theWarningNamesTheDefaultsTheMissingAndTheDifferingButNeverTheOwnLabel() {
        // Harm: a repository with the tracker's defaults and a topic label of another color showed
        // no warning, or one that offered to delete the project's own label.
        final Board board = store().board();

        final RepositoryWarning warning = warningOf(board, OWN);
        assertThat(warning.defaults()).as("defaults").isEqualTo(TopicLabels.DEFAULTS);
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
        final List<RepositoryWarning.Call> calls = warningOf(store.board(), OWN).calls();

        final Board after = store.correctLabels(OWN, calls);

        final List<String> expected = new ArrayList<>();
        TopicLabels.DEFAULTS.forEach(name -> expected.add("delete " + OWN + " " + name));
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
        final Board again = store.refresh();
        assertThat(again.repositoryWarnings()).as("no warning at the next refresh").isEmpty();
        assertThat(tracker.executes()).as("no write by the read").isEmpty();
    }

    @Test
    void aPlainReadKeepsTheLabelsReadAndOnlyARefreshReadsThemAgain() {
        // Harm: every read of the board asked the tracker for each repository's labels, spending
        // the person's rate limit on what changes only by hand; or a refresh never saw a change.
        final TrackerStore store = store();
        store.board();
        final int first = reads().size();
        memory.label(scope(LIB), new Label("bug", "d73a4a", "Something isn't working"));

        assertThat(store.board().repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a plain read: the labels as kept")
                .isEmpty();
        assertThat(reads()).as("no label read by a plain read").hasSize(first);

        final Board refreshed = store.refresh();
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
        store.board();
        memory.execute(
                new Batch(
                        new org.fuin.porelo.issues.api.model.BatchId("a person's delete"),
                        List.of(
                                new Command.DeleteLabel(
                                        new org.fuin.porelo.issues.api.model.CommandId("d"),
                                        scope(OWN),
                                        "wontfix"))));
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
        store.board();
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
        final List<RepositoryWarning.Call> calls = warningOf(store.board(), OWN).calls();
        memory.failLabel("security", new Failure.Refused(null, "secret words"));

        assertThatThrownBy(() -> store.correctLabels(OWN, calls))
                .as("a call the tracker refused")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("the tracker refused the call: Refused")
                .hasMessageNotContaining("secret words");
        assertThat(held(OWN))
                .as("every call made but the one refused")
                .doesNotContainKeys(TopicLabels.DEFAULTS.toArray(String[]::new))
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

        final Board board = store().board();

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
        store.correctLabels(OWN, warningOf(store.board(), OWN).calls());

        assertThat(origins).as("the origins asked").isNotEmpty().containsOnly(FORGE);
    }

    @Test
    void aRateLimitOnACorrectionIsToldWithItsWait() {
        // Harm: a rate limit on a correction told as a refusal without its wait, so the window
        // asks again at once.
        final TrackerStore store = store();
        final List<RepositoryWarning.Call> calls = warningOf(store.board(), OWN).calls();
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
