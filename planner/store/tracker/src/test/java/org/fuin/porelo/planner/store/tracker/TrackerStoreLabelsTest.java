package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.BoardField;
import org.fuin.porelo.issues.api.ForgeIssuesRefused;
import org.fuin.porelo.issues.api.IssueLabel;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;

/**
 * The tracker store's check of each repository's labels against the topic labels, over a fake
 * tracker whose own repository holds the tracker's eight defaults, one topic label with another
 * color and one label of the project's own: the warning, the correction's calls, a second run, and
 * when the labels are read; and the same over an adapter, which deletes and updates a label by its
 * name.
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

    /** The labels a fake page carries, fewer than a repository holds, so a read must page. */
    private static final int FAKE_PAGE = 4;

    /** Each repository's labels as the fake tracker holds them, by name. */
    private final Map<String, Map<String, RepositoryLabels.Label>> held = new LinkedHashMap<>();

    /** The pages of labels read, as repository and page. */
    private final List<String> reads = new ArrayList<>();

    /** The writes made, as action, repository and label. */
    private final List<String> writes = new ArrayList<>();

    /** The tokens each forge call was given. */
    private final List<String> tokensGiven = new ArrayList<>();

    /** The origins a token was asked for. */
    private final List<URI> origins = new ArrayList<>();

    /** A failure the next write meets, by label name. */
    private final Map<String, ForgeIssuesRefused> failing = new LinkedHashMap<>();

    /** A failure the next read of a repository meets, by repository. */
    private final Map<String, RuntimeException> unreadable = new LinkedHashMap<>();

    TrackerStoreLabelsTest() {
        final Map<String, RepositoryLabels.Label> own = new LinkedHashMap<>();
        TopicLabels.DEFAULTS.forEach(name -> own.put(name, label(name, "ededed", "A default")));
        own.put("tests", label("tests", "ff0000", "Tests and what runs them"));
        own.put("customer", label("customer", "123456", "Asked for by a customer"));
        held.put(OWN, own);
        final Map<String, RepositoryLabels.Label> lib = new LinkedHashMap<>();
        TopicLabels.ALL.forEach(
                topic ->
                        lib.put(
                                topic.name(),
                                label(
                                        topic.name(),
                                        topic.color().toUpperCase(),
                                        topic.description())));
        held.put(LIB, lib);
    }

    private static RepositoryLabels.Label label(
            final String name, final String color, final String description) {
        return new RepositoryLabels.Label(name, color, description);
    }

    private final RepositoryLabels.Forge forge =
            new RepositoryLabels.Forge() {
                @Override
                public RepositoryLabels.Page<RepositoryLabels.Label> labels(
                        final String token,
                        final String owner,
                        final String repository,
                        final int page) {
                    tokensGiven.add(token);
                    reads.add(repository + "/" + page);
                    final RuntimeException fails = unreadable.get(repository);
                    if (fails != null) {
                        throw fails;
                    }
                    final List<RepositoryLabels.Label> all =
                            List.copyOf(held.get(repository).values());
                    final int from = Math.min(all.size(), (page - 1) * FAKE_PAGE);
                    final int to = Math.min(all.size(), from + FAKE_PAGE);
                    return new RepositoryLabels.Page<>(all.subList(from, to), to < all.size());
                }

                @Override
                public void delete(
                        final String token,
                        final String owner,
                        final String repository,
                        final String name) {
                    write(token, "delete", repository, name);
                    held.get(repository).remove(name);
                }

                @Override
                public void create(
                        final String token,
                        final String owner,
                        final String repository,
                        final String name,
                        final String color,
                        final String description) {
                    write(token, "create", repository, name);
                    held.get(repository).put(name, label(name, color, description));
                }

                @Override
                public void update(
                        final String token,
                        final String owner,
                        final String repository,
                        final String name,
                        final String color,
                        final String description) {
                    write(token, "update", repository, name);
                    held.get(repository).put(name, label(name, color, description));
                }
            };

    private void write(
            final String token, final String action, final String repository, final String name) {
        tokensGiven.add(token);
        final ForgeIssuesRefused fails = failing.remove(name);
        if (fails != null) {
            throw fails;
        }
        writes.add(action + " " + repository + " " + name);
    }

    /** The tracker's board, empty, with the field the store reads a story's state from. */
    private final FakeIssues issues = new FakeIssues();

    {
        issues.board(BOARD).field(FieldNames.STATUS, BoardField.Kind.SELECT, "Idea", "Finished");
    }

    private TrackerStore store(final RepositoryLabels labels) {
        final IssuesBoardReader reader =
                new IssuesBoardReader(
                        issues,
                        () -> new ForgeAccess(FORGE.toString(), TOKEN),
                        BOARD,
                        issueStates -> issueStates.isEmpty() ? null : "Idea");
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reader, states -> null)
                        .probe(reader.probe())
                        .refusals(new IssuesRefusals(FORGE))
                        .labels(labels),
                origin -> {
                    origins.add(origin);
                    return TOKEN;
                },
                Duration.ofSeconds(5),
                new Touched());
    }

    private TrackerStore store() {
        return store(new RepositoryLabels(forge));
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
                        "usability");
        assertThat(warning.differing()).as("differing").containsExactly("tests");
        assertThat(warning.correction()).as("the correction offered").isNotNull();
        assertThat(warning.calls())
                .as("no call names the own label")
                .extracting(RepositoryWarning.Call::label)
                .doesNotContain("customer");
        assertThat(board.repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a repository whose labels are right, its color in upper case")
                .isEmpty();
        assertThat(reads)
                .as("each repository read to its last page")
                .containsExactly(OWN + "/1", OWN + "/2", OWN + "/3", LIB + "/1", LIB + "/2");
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
        List.of("documentation", "security", "build", "dependencies", "performance", "usability")
                .forEach(name -> expected.add("create " + OWN + " " + name));
        expected.add("update " + OWN + " tests");
        assertThat(writes).as("the calls, in the preview's order").isEqualTo(expected);
        assertThat(held.get(OWN)).as("the own label kept").containsKey("customer");
        assertThat(held.get(OWN).get("tests").color()).as("the color set").isEqualTo("fbca04");
        assertThat(after.repositoryWarnings()).as("no warning after the correction").isEmpty();

        writes.clear();
        final Board again = store.refresh();
        assertThat(again.repositoryWarnings()).as("no warning at the next refresh").isEmpty();
        assertThat(writes).as("no write by the read").isEmpty();
    }

    @Test
    void aPlainReadKeepsTheLabelsReadAndOnlyARefreshReadsThemAgain() {
        // Harm: every read of the board asked the tracker for each repository's labels, spending
        // the person's rate limit on what changes only by hand; or a refresh never saw a change.
        final TrackerStore store = store();
        store.board();
        final int first = reads.size();
        held.get(LIB).put("bug", label("bug", "d73a4a", "Something isn't working"));

        assertThat(store.board().repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a plain read: the labels as kept")
                .isEmpty();
        assertThat(reads).as("no label read by a plain read").hasSize(first);

        final Board refreshed = store.refresh();
        assertThat(warningOf(refreshed, LIB).defaults())
                .as("after a refresh")
                .containsExactly("bug");
        assertThat(reads).as("read again by the refresh").hasSizeGreaterThan(first);
    }

    @Test
    void oneRepositorysLabelsReadAnewShowNoCallForALabelGoneSinceTheLastRead() {
        // Harm: a correction computed from labels a colleague changed since they were read
        // calls on a label already deleted, or reads every repository for one.
        final TrackerStore store = store();
        store.board();
        held.get(OWN).remove("wontfix");
        reads.clear();

        final Board board = store.rereadLabels(OWN);

        assertThat(warningOf(board, OWN).calls())
                .as("no call names the label gone")
                .extracting(call -> call.action().spelled() + " " + call.label())
                .contains("Delete bug")
                .doesNotContain("Delete wontfix");
        assertThat(reads)
                .as("the one repository read to its last page")
                .containsExactly(OWN + "/1", OWN + "/2", OWN + "/3");

        reads.clear();
        assertThat(store.rereadLabels("elsewhere").repositoryWarnings())
                .as("a repository not the project's")
                .hasSize(1);
        assertThat(reads).as("nothing read for it").isEmpty();
    }

    @Test
    void oneRepositorysLabelsThatCannotBeReadAnewAreRefusedByTheRefusalAndNoLongerWarnedOf() {
        // Harm: a correction computed from labels kept from before, though the tracker could not
        // say what they are now, or the tracker's words reaching the window.
        final TrackerStore store = store();
        store.board();
        unreadable.put(OWN, new ForgeIssuesRefused(ForgeIssuesRefused.Reason.NO_SUCH_SCOPE));

        assertThatThrownBy(() -> store.rereadLabels(OWN))
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessage(
                        "The labels of repository "
                                + OWN
                                + " could not be read: the tracker refused the read: "
                                + ForgeIssuesRefused.Reason.NO_SUCH_SCOPE.wire());
        assertThat(store.board().repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("no warning from the labels read before")
                .isEmpty();
    }

    @Test
    void aRefusedCallIsNamedByItsRefusalAloneAndTheCallsBeforeItStayMade() {
        // Harm: the tracker's own words reached the window, or the calls after a refusal went on.
        final TrackerStore store = store();
        final List<RepositoryWarning.Call> calls = warningOf(store.board(), OWN).calls();
        failing.put("security", ForgeIssuesRefused.refused("secret words", null));

        assertThatThrownBy(() -> store.correctLabels(OWN, calls))
                .as("a call the tracker refused")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(
                        "the tracker refused the call: " + ForgeIssuesRefused.Reason.REFUSED.wire())
                .hasMessageNotContaining("secret words");
        assertThat(writes)
                .as("the calls before the refusal, none after")
                .hasSize(TopicLabels.DEFAULTS.size() + 1)
                .last()
                .isEqualTo("create " + OWN + " documentation");
        assertThat(warningOf(store.board(), OWN).defaults())
                .as("the defaults deleted are no longer warned of")
                .isEmpty();
    }

    @Test
    void aRepositoryWhoseLabelsCannotBeReadIsAFaultNamingTheRefusalAlone() {
        // Harm: a repository whose labels the tracker refused showed the tracker's words, or a
        // warning built from nothing.
        unreadable.put(LIB, ForgeIssuesRefused.refused("secret words", null));

        final Board board = store().board();

        assertThat(board.faults())
                .as("the fault")
                .contains(
                        "The labels of repository "
                                + LIB
                                + " could not be read: the tracker refused the read: "
                                + ForgeIssuesRefused.Reason.REFUSED.wire())
                .noneMatch(fault -> fault.contains("secret words"));
        assertThat(board.repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("no warning for it")
                .isEmpty();
        assertThat(board.repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("the other read")
                .isPresent();
    }

    @Test
    void aListLongerThanThePlannerReadsIsAFault() {
        // Harm: a repository answering more pages without end held the read forever.
        final Map<String, RepositoryLabels.Label> many = held.get(LIB);
        for (int i = 0; i < RepositoryLabels.MOST_PAGES * FAKE_PAGE; i++) {
            many.put("own-" + i, label("own-" + i, "123456", ""));
        }

        final Board board = store().board();

        assertThat(board.faults())
                .as("the fault")
                .contains(
                        "The labels of repository "
                                + LIB
                                + " could not be read: it has more than 3000 labels");
        assertThat(reads.stream().filter(read -> read.startsWith(LIB + "/")))
                .as("pages read")
                .hasSize(RepositoryLabels.MOST_PAGES);
    }

    @Test
    void theTokenIsAskedForTheTrackerAloneAndGoesOnlyToItsCalls() {
        // Harm: the person's token was asked for another origin, or sent to a call not the
        // tracker's.
        final TrackerStore store = store();
        store.correctLabels(OWN, warningOf(store.board(), OWN).calls());

        assertThat(origins).as("the origins asked").isNotEmpty().containsOnly(FORGE);
        assertThat(tokensGiven).as("the tokens given").containsOnly(TOKEN);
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
        assertThat(reads).as("no label read").isEmpty();
    }

    /** The store with its labels kept over the fake tracker's adapter. */
    private TrackerStore overAdapter() {
        held.forEach(
                (repository, labels) ->
                        labels.values()
                                .forEach(
                                        label ->
                                                issues.label(
                                                        scope(repository),
                                                        new IssueLabel(
                                                                label.name(),
                                                                label.color(),
                                                                java.util.Objects
                                                                        .requireNonNullElse(
                                                                                label.description(),
                                                                                "")))));
        return store(new RepositoryLabels(new AdapterLabels(issues, FORGE.toString())));
    }

    private static String scope(final String repository) {
        return FORGE + "/" + OWNER + "/" + repository;
    }

    @Test
    void overAnAdapterTheLabelsAreReadWholeInOneCallWithTheTokenForTheTracker() {
        // Harm: an adapter's labels asked page by page, which it answers whole each time, or
        // asked for another repository's scope or with another token.
        final Board board = overAdapter().board();

        assertThat(warningOf(board, OWN).defaults())
                .as("the defaults the adapter's list holds")
                .isEqualTo(TopicLabels.DEFAULTS);
        assertThat(board.repositoryWarning(LIB, RepositoryWarning.TOPIC_LABELS))
                .as("a repository whose labels are right")
                .isEmpty();
        assertThat(issues.log())
                .as("the label reads, one per repository")
                .filteredOn(call -> call.fn() == FakeIssues.Fn.LABELS)
                .extracting(FakeIssues.Call::target, FakeIssues.Call::token)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(scope(OWN), TOKEN),
                        org.assertj.core.groups.Tuple.tuple(scope(LIB), TOKEN));
    }

    @Test
    void overAnAdapterACorrectionDeletesCreatesAndUpdatesUntilNoWarningIsLeft() {
        // Harm: a correction over an adapter that stops at a delete or an update, so the
        // repository keeps GitHub's defaults or a topic label of another color.
        final TrackerStore store = overAdapter();
        final List<RepositoryWarning.Call> calls = warningOf(store.board(), OWN).calls();
        assertThat(calls)
                .as("the correction holds a delete, a create and an update")
                .extracting(RepositoryWarning.Call::action)
                .contains(
                        RepositoryWarning.Call.Action.DELETE,
                        RepositoryWarning.Call.Action.CREATE,
                        RepositoryWarning.Call.Action.UPDATE);

        final Board after = store.correctLabels(OWN, calls);

        assertThat(after.repositoryWarning(OWN, RepositoryWarning.TOPIC_LABELS))
                .as("no warning left once every call was made")
                .isEmpty();
        assertThat(issues.calls(FakeIssues.Fn.DELETE_LABEL))
                .as("the defaults deleted through the adapter")
                .isEqualTo(TopicLabels.DEFAULTS.size());
        assertThat(issues.calls(FakeIssues.Fn.UPDATE_LABEL))
                .as("the differing label updated through the adapter")
                .isPositive();
        assertThat(issues.labels(new ForgeAccess(FORGE.toString(), TOKEN), scope(OWN)))
                .as("the labels the adapter holds")
                .extracting(IssueLabel::name)
                .doesNotContainAnyElementsOf(TopicLabels.DEFAULTS)
                .contains("documentation", "usability");
    }

    @Test
    void overAnAdapterALabelGoneBeforeItsDeleteCountsAsDeleted() {
        // Harm: a correction refused because a person deleted a default label meanwhile.
        final TrackerStore store = overAdapter();
        final List<RepositoryWarning.Call> deletes =
                warningOf(store.board(), OWN).calls().stream()
                        .filter(call -> call.action() == RepositoryWarning.Call.Action.DELETE)
                        .toList();
        final ForgeAccess access = new ForgeAccess(FORGE.toString(), TOKEN);
        issues.deleteLabel(access, scope(OWN), deletes.get(0).label());

        store.correctLabels(OWN, deletes);

        assertThat(issues.labels(access, scope(OWN)))
                .as("every default gone")
                .extracting(IssueLabel::name)
                .doesNotContainAnyElementsOf(TopicLabels.DEFAULTS);
    }

    @Test
    void overAnAdapterAnUpdateOfALabelGoneIsRefusedNamingTheLabel() {
        // Harm: an update of a label a person deleted meanwhile reported as made.
        final TrackerStore store = overAdapter();
        final List<RepositoryWarning.Call> updates =
                warningOf(store.board(), OWN).calls().stream()
                        .filter(call -> call.action() == RepositoryWarning.Call.Action.UPDATE)
                        .toList();
        issues.deleteLabel(
                new ForgeAccess(FORGE.toString(), TOKEN), scope(OWN), updates.get(0).label());

        assertThatThrownBy(() -> store.correctLabels(OWN, updates))
                .as("the update of a label the tracker no longer has")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(updates.get(0).label());
    }

    @Test
    void overAnAdapterACorrectionCreatesTheMissingLabelsAndRefusesACreateOfOneItHas() {
        // Harm: a label the adapter did not add counted as made.
        final TrackerStore store = overAdapter();
        final List<RepositoryWarning.Call> creates =
                warningOf(store.board(), OWN).calls().stream()
                        .filter(call -> call.action() == RepositoryWarning.Call.Action.CREATE)
                        .toList();

        final Board after = store.correctLabels(OWN, creates);

        assertThat(warningOf(after, OWN).missing())
                .as("no topic label missing after the creates")
                .isEmpty();
        assertThatThrownBy(() -> store.correctLabels(OWN, creates.subList(0, 1)))
                .as("a create of a label the adapter has already")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining(
                        "the tracker refused the call: "
                                + ForgeIssuesRefused.Reason.REFUSED.wire());
    }
}
