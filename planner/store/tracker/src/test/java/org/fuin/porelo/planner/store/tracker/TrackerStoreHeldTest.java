package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubExceptions;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GraphQlCost;
import org.fuin.porelo.forge.github.model.IssuesCreateRequestIssueFieldValuesInner;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.ChangeCursor;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.cache.OverlaidItem;
import org.fuin.porelo.planner.store.cache.TrackedItem;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The planner's own saves held until GitHub's list shows them, and looks folded beside saves. */
class TrackerStoreHeldTest {

    private static final String TOKEN = "invented-token-held-0123456789";

    private static final String OWNER = "example-org";

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private static final ProjectConfig CONFIG =
            new ProjectConfig(
                    URI.create("https://github.com"),
                    new ProjectRef(OWNER, 7),
                    "c0ffee0",
                    WORKFLOW,
                    new Work(Map.of(), List.of()),
                    org.fuin.porelo.planner.store.ProjectRepository.named(
                            List.of("example-project")),
                    Map.of(),
                    Map.of());

    private static final BoardCopy.Project PROJECT = new BoardCopy.Project("github.com", OWNER, 7);

    private static final GraphQlCost COST = new GraphQlCost(1, 4999, Instant.EPOCH);

    private static final GitHubGraphQl.PageInfo NONE = new GitHubGraphQl.PageInfo(false, null);

    private static final Instant BEFORE = Instant.parse("2026-11-20T10:00:00Z");

    private static final Instant SAVED = Instant.parse("2026-11-21T10:00:00Z");

    @TempDir Path directory;

    private final CopyFiles files =
            new CopyFiles() {
                @Override
                public FileAttribute<?>[] ownerOnlyFile() {
                    return new FileAttribute<?>[0];
                }

                @Override
                public void requireOwnFile(final Path file, final boolean alone) {
                    if (Files.isSymbolicLink(file)) {
                        throw new IllegalStateException("a link");
                    }
                }
            };

    /**
     * GitHub's project: its item list may lag what an issue read by id shows, as GitHub's lists
     * show a save a moment after it.
     */
    private static final class GitHub implements ProjectQueries {

        private final List<String> calls = new ArrayList<>();

        private final List<String> issueReads = new ArrayList<>();

        /** The story's title and time as an issue read by id gives them. */
        private String title = "One";

        private Instant updatedAt = BEFORE;

        /** The story's title and time as the item list gives them. */
        private String listedTitle = "One";

        private Instant listedAt = BEFORE;

        /** Whether the project holds the story, or no item at all. */
        private boolean storyOnProject = true;

        /** Whether GitHub holds a second issue, and whether its list shows it yet. */
        private boolean second;

        private boolean secondListed;

        private boolean recentIssues;

        /** Whether the story holds the second issue as its sub-issue, and that issue's title. */
        private boolean storyHoldsTwo;

        private String twoTitle = "Two";

        /** The second issue's title as the item list gives it, or null for the one read by id. */
        private @Nullable String twoTitleListed;

        /** When the second issue changed, as an issue read by id gives it. */
        private Instant twoAt = SAVED;

        @Override
        public GitHubGraphQl.ProjectFields projectFields(
                final String token, final String owner, final int number, final String after) {
            calls.add("projectFields");
            final List<GitHubGraphQl.ProjectField> fields = new ArrayList<>();
            fields.add(
                    new GitHubGraphQl.ProjectField(
                            "F_status",
                            FieldNames.STATUS,
                            "SINGLE_SELECT",
                            List.of(
                                    new GitHubGraphQl.FieldOption("O_idea", "Idea", "GRAY", ""),
                                    new GitHubGraphQl.FieldOption(
                                            "O_finished", "Finished", "GRAY", "")),
                            11L));
            if (recentIssues) {
                final Map<String, List<String>> options =
                        Map.of(
                                FieldNames.WORKER, List.of("Agent", "Manual"),
                                FieldNames.SIZE, IssueMapping.SIZES,
                                FieldNames.PRIORITY, Story.PRIORITIES);
                options.forEach(
                        (name, values) ->
                                fields.add(
                                        new GitHubGraphQl.ProjectField(
                                                "F_" + name,
                                                name,
                                                "SINGLE_SELECT",
                                                values.stream()
                                                        .map(
                                                                value ->
                                                                        new GitHubGraphQl
                                                                                .FieldOption(
                                                                                "O_" + value,
                                                                                value,
                                                                                "GRAY",
                                                                                ""))
                                                        .toList(),
                                                12L)));
                fields.add(
                        new GitHubGraphQl.ProjectField(
                                "F_rank", FieldNames.RANK, "NUMBER", List.of(), 13L));
            }
            return new GitHubGraphQl.ProjectFields(
                    "PVT_7", "Plan", Instant.EPOCH, fields, NONE, COST);
        }

        @Override
        public GitHubGraphQl.ProjectItems projectItems(
                final String token, final String owner, final int number, final String after) {
            calls.add("projectItems");
            final List<GitHubGraphQl.ProjectItem> items = new ArrayList<>();
            if (storyOnProject) {
                items.add(story(listedTitle, listedAt, storyHoldsTwo));
            }
            if (second && secondListed) {
                items.add(
                        issue2(
                                twoTitleListed != null ? twoTitleListed : twoTitle,
                                twoTitleListed != null ? SAVED : twoAt,
                                storyHoldsTwo));
            }
            if (recentIssues) {
                items.add(item("PVTI_3", "I_3", 3, "Recent three", BEFORE, null));
                items.add(item("PVTI_4", "I_4", 4, "Recent four", BEFORE, null));
            }
            return new GitHubGraphQl.ProjectItems(items, NONE, COST, items.size());
        }

        @Override
        public GitHubGraphQl.IssueBoard issueBoard(
                final String token, final List<String> issueIds, final String projectId) {
            calls.add("issueBoard of " + issueIds);
            issueReads.addAll(issueIds);
            final List<GitHubGraphQl.@Nullable IssueOnBoard> on = new ArrayList<>();
            for (final String id : issueIds) {
                final GitHubGraphQl.ProjectItem item =
                        "I_1".equals(id)
                                ? storyOnProject ? story(title, updatedAt, storyHoldsTwo) : null
                                : "I_3".equals(id)
                                        ? item("PVTI_3", "I_3", 3, "Recent three", BEFORE, null)
                                        : "I_4".equals(id)
                                                ? item(
                                                        "PVTI_4",
                                                        "I_4",
                                                        4,
                                                        "Recent four",
                                                        BEFORE,
                                                        null)
                                                : second
                                                        ? issue2(twoTitle, twoAt, storyHoldsTwo)
                                                        : null;
                on.add(
                        item == null
                                ? null
                                : new GitHubGraphQl.IssueOnBoard(
                                        item.issue(),
                                        item.id(),
                                        item.values(),
                                        NONE,
                                        item.valueCount(),
                                        false));
            }
            return new GitHubGraphQl.IssueBoard(on, COST);
        }

        private static GitHubGraphQl.ProjectItem story(
                final String title, final Instant at, final boolean holdsTwo) {
            return item(
                    "PVTI_1",
                    "I_1",
                    1,
                    title,
                    at,
                    IssueMapping.STORY_TYPE,
                    null,
                    holdsTwo
                            ? List.of(
                                    new GitHubGraphQl.IssueRef(
                                            "I_2", 12L, 2, OWNER + "/example-project"))
                            : List.of());
        }

        private static GitHubGraphQl.ProjectItem issue2(
                final String title, final Instant at, final boolean held) {
            return item("PVTI_2", "I_2", 2, title, at, null, held ? "I_1" : null, List.of());
        }

        private static GitHubGraphQl.ProjectItem item(
                final String itemId,
                final String issueId,
                final int number,
                final String title,
                final Instant at,
                final @Nullable String type) {
            return item(itemId, issueId, number, title, at, type, null, List.of());
        }

        private static GitHubGraphQl.ProjectItem item(
                final String itemId,
                final String issueId,
                final int number,
                final String title,
                final Instant at,
                final @Nullable String type,
                final @Nullable String parent,
                final List<GitHubGraphQl.IssueRef> children) {
            final GitHubGraphQl.IssueRefs none = new GitHubGraphQl.IssueRefs(List.of(), NONE, 0);
            final GitHubGraphQl.IssueRefs subIssues =
                    new GitHubGraphQl.IssueRefs(children, NONE, children.size());
            return new GitHubGraphQl.ProjectItem(
                    itemId,
                    false,
                    new GitHubGraphQl.BoardIssue(
                            issueId,
                            10L + number,
                            number,
                            title,
                            "A body",
                            "OPEN",
                            null,
                            at,
                            OWNER + "/example-project",
                            List.of(),
                            parent,
                            subIssues,
                            none,
                            NONE,
                            type,
                            null,
                            List.of(new GitHubGraphQl.IssueFieldOption("Priority", "Medium")),
                            0,
                            List.of(),
                            null,
                            "NONE"),
                    List.of(
                            new GitHubGraphQl.ItemValue(
                                    "F_status", "O_idea", "Idea", null, null, null)),
                    NONE,
                    0);
        }
    }

    /** GitHub's writes as a save sends them: each does nothing but is recorded as touched. */
    private static ProjectWrites writes(final GitHub github) {
        return (ProjectWrites)
                Proxy.newProxyInstance(
                        ProjectWrites.class.getClassLoader(),
                        new Class<?>[] {ProjectWrites.class},
                        (proxy, method, args) ->
                                switch (method.getName()) {
                                    case "createIssue" -> {
                                        github.second = true;
                                        yield new ProjectWrites.Created(
                                                "I_2",
                                                12L,
                                                2,
                                                null,
                                                OrganizationFields.answered(
                                                        (List<
                                                                        IssuesCreateRequestIssueFieldValuesInner>)
                                                                args[6]));
                                    }
                                    case "issuesCreatedSince" ->
                                            new ProjectWrites.FoundPage(
                                                    List.of(
                                                            new ProjectWrites.Found(
                                                                    new ProjectWrites.Created(
                                                                            "I_3", 13L, 3, null),
                                                                    "Recent three",
                                                                    "A body"),
                                                            new ProjectWrites.Found(
                                                                    new ProjectWrites.Created(
                                                                            "I_4", 14L, 4, null),
                                                                    "Recent four",
                                                                    "A body")),
                                                    false);
                                    case "issueFields" -> OrganizationFields.fields();
                                    case "issueFieldValues" -> List.of();
                                    case "addProjectItems" ->
                                            new Batch<>(
                                                    List.of(Batch.Outcome.of("PVTI_2")),
                                                    null,
                                                    GitHubExceptions.WITHOUT_A_WORD);
                                    case "setFieldValues" -> {
                                        final List<?> values = (List<?>) args[2];
                                        yield new Batch<>(
                                                values.stream()
                                                        .map(value -> Batch.Outcome.of("PVTI_2"))
                                                        .toList(),
                                                null,
                                                GitHubExceptions.WITHOUT_A_WORD);
                                    }
                                    default -> null;
                                });
    }

    private BoardCopies copies() {
        return new BoardCopies(directory, files);
    }

    /** A writer that retitles the story, or makes a second issue, on the GitHub given. */
    private static BoardWriter writer(final GitHub github, final Touched touched) {
        final ProjectWrites recorded = touched.recording(writes(github));
        if (github.recentIssues) {
            return new FieldsBoardWriter(
                    recorded,
                    origin -> TOKEN,
                    AccessRefusals.DEFAULT,
                    () -> SAVED,
                    duration -> {},
                    LimitFactors.DEFAULT);
        }
        return new BoardWriter() {
            @Override
            public void save(
                    final Snapshot current, final Revision revision, final Writes changes) {
                recorded.updateIssue(TOKEN, OWNER, "example-project", 1, "Saved", null, null);
                github.title = "Saved";
                github.updatedAt = SAVED;
            }

            @Override
            public String createIssue(
                    final Snapshot current, final Revision revision, final NewIssue issue) {
                recorded.createIssue(TOKEN, OWNER, "example-project", "Two", "", null);
                if (issue.story() != null) {
                    recorded.addSubIssue(TOKEN, OWNER, "example-project", 1, 12L);
                }
                github.second = true;
                return "example-project#2";
            }
        };
    }

    private TrackerStore store(final GitHub github, final TrackerChanges changes) {
        // The repositories' issues unchanged, as the probe tells.
        return store(github, changes, current -> true);
    }

    private TrackerStore store(
            final GitHub github, final TrackerChanges changes, final ChangeProbe probe) {
        final StoryStates states = issueStates -> issueStates.isEmpty() ? null : "Idea";
        final ItemsBoardReader reader =
                new ItemsBoardReader(
                        github,
                        origin -> TOKEN,
                        AccessRefusals.DEFAULT,
                        states,
                        () -> SAVED,
                        ItemsBoardReader.DEADLINE,
                        length -> {});
        final Touched touched = new Touched();
        return new TrackerStore(
                CONFIG,
                () -> CONFIG,
                TrackerStore.Parts.reading(reader, states)
                        .writer(writer(github, touched))
                        .copies(copies())
                        .changes(changes)
                        .probe(probe),
                origin -> TOKEN,
                Duration.ofSeconds(2),
                touched,
                Runnable::run);
    }

    private List<String> heldInCopy() {
        return copies().read(PROJECT, CONFIG.commit()).orElseThrow().held().stream()
                .map(OverlaidItem::id)
                .toList();
    }

    private static String storyTitle(final Board board) {
        return board.stories().stream().map(Story::title).findFirst().orElseThrow();
    }

    /** A look's cursor that lists the story on one page with the tag given. */
    private static ChangeCursor cursor(final String tag) {
        return new ChangeCursor(
                SAVED, List.of(new ChangeCursor.Page(null, tag, false, List.of("PVTI_1"))));
    }

    /** A look that names nothing changed and answers the cursors given, one per look. */
    private static TrackerChanges nothingChanged(final ChangeCursor... cursors) {
        final List<ChangeCursor> next = new ArrayList<>(List.of(cursors));
        return (config, token, cursor, known) ->
                Optional.of(
                        new TrackerChanges.Changed(Set.of(), Set.of(), Set.of(), next.remove(0)));
    }

    @Test
    void aCreateReadsOnlyItsNewIssueAndStoryEvenWhenThePersonFiledOtherIssuesToday() {
        // Harm: each create grows slower with every issue the person filed that day.
        final GitHub github = new GitHub();
        github.recentIssues = true;
        final TrackerStore store = store(github, TrackerChanges.NONE);
        final Board board = store.refresh();
        assertThat(board.issues()).as("the other recent issues already on the board").hasSize(2);
        github.calls.clear();

        final NewIssue.Added added =
                store.createIssue(
                        board.revision(),
                        new NewIssue(
                                "example-project",
                                "Two",
                                "A body",
                                null,
                                Worker.AGENT,
                                null,
                                null,
                                "example-project#1"));

        assertThat(github.calls).as("the reads by id after the save").hasSize(1);
        assertThat(github.issueReads)
                .as("only the new issue and its story are read")
                .containsExactlyInAnyOrder("I_1", "I_2");
        assertThat(added.board().issues())
                .as("the new issue beside the unchanged recent issues")
                .extracting(org.fuin.porelo.planner.store.Issue::id)
                .containsExactlyInAnyOrder(
                        "example-project#2", "example-project#3", "example-project#4");
        // The story's version did not move, so only the new issue is held.
        assertThat(heldInCopy())
                .as("only the new issue held while GitHub's list lags")
                .containsExactly("PVTI_2");
    }

    @Test
    void anOwnSaveStaysOnTheBoardWhileGitHubsListLagsIt() {
        // Harm: a whole read right after a save shows the board from before it, and the person's
        // move seems lost.
        final GitHub github = new GitHub();
        final TrackerStore store = store(github, TrackerChanges.NONE);
        final Board board = store.refresh();

        store.save(board.revision(), new Writes(Map.of(), Map.of()));
        final Board read = store.refresh();

        assertThat(heldInCopy()).as("the save held in the copy").containsExactly("PVTI_1");
        assertThat(storyTitle(read)).as("the title after a whole read").isEqualTo("Saved");
    }

    @Test
    void anOwnNewItemTheListLacksStays() {
        // Harm: an issue just made drops off the board at the next whole read.
        final GitHub github = new GitHub();
        final TrackerStore store = store(github, TrackerChanges.NONE);
        final Board board = store.refresh();

        store.createIssue(
                board.revision(),
                new NewIssue(
                        "example-project",
                        "Two",
                        "- it works",
                        "S",
                        Worker.AGENT,
                        null,
                        null,
                        null));
        final Board read = store.refresh();

        assertThat(read.issues()).as("the issues after a whole read").hasSize(1);
        assertThat(heldInCopy())
                .as("the new issue held while the list lacks it")
                .contains("PVTI_2");
    }

    @Test
    void anIssueMadeInAProjectWithoutItemsStaysWhileTheListLacksIt() {
        // Harm: an issue just made in a project that holds no items yet drops off the board at the
        // next whole read, as an empty list is taken for a board never read from GitHub.
        final GitHub github = new GitHub();
        github.storyOnProject = false;
        final TrackerStore store = store(github, TrackerChanges.NONE);
        final Board board = store.refresh();

        store.createIssue(
                board.revision(),
                new NewIssue(
                        "example-project",
                        "Two",
                        "- it works",
                        "S",
                        Worker.AGENT,
                        null,
                        null,
                        null));
        final Board read = store.refresh();

        assertThat(read.issues()).as("the issues after a whole read of an empty list").hasSize(1);
        assertThat(heldInCopy())
                .as("the new issue held while the list lacks it")
                .containsExactly("PVTI_2");
    }

    @Test
    void aHeldSaveIsReleasedOnlyByAWholeListThatShowsIt() {
        // Harm: a save released by a look while GitHub's list still shows the item from before
        // it, so a whole read puts that back; or a save held for ever, its later change on GitHub
        // hidden behind it.
        final GitHub github = new GitHub();
        final List<ChangeCursor> next =
                new ArrayList<>(List.of(cursor("t1"), cursor("t2"), cursor("t3")));
        final class Look implements TrackerChanges, ItemIssues {
            @Override
            public Optional<Changed> since(
                    final ProjectConfig config,
                    final String token,
                    final ChangeCursor cursor,
                    final Map<String, TrackedItem> known) {
                return Optional.of(new Changed(Set.of(), Set.of(), Set.of(), next.remove(0)));
            }

            @Override
            public @Nullable String issueOf(final String itemId) {
                return null;
            }

            @Override
            public @Nullable Listed listed(final String itemId) {
                return new Listed(false, SAVED, SAVED);
            }
        }
        final TrackerStore store = store(github, new Look());
        final Board board = store.refresh();
        store.poll();

        store.save(board.revision(), new Writes(Map.of(), Map.of()));
        store.poll();
        assertThat(heldInCopy())
                .as("held after a look whose list shows the save's time")
                .containsExactly("PVTI_1");

        github.listedTitle = "Saved";
        github.listedAt = SAVED;
        final Board read = store.refresh();
        assertThat(storyTitle(read)).as("the title after the list shows it").isEqualTo("Saved");
        assertThat(heldInCopy()).as("held once the whole list shows the save").isEmpty();
    }

    @Test
    void anItemNewOnTheBoardIsReadByItsIssueNotTheWholeBoard() {
        // Harm: every issue made on GitHub reads the whole board, minutes on a large project.
        final GitHub github = new GitHub();
        final class Look implements TrackerChanges, ItemIssues {
            @Override
            public Optional<Changed> since(
                    final ProjectConfig config,
                    final String token,
                    final ChangeCursor cursor,
                    final Map<String, TrackedItem> known) {
                return Optional.of(new Changed(Set.of(), Set.of("PVTI_2"), Set.of(), cursor("t1")));
            }

            @Override
            public @Nullable String issueOf(final String itemId) {
                return "PVTI_2".equals(itemId) ? "I_2" : null;
            }
        }
        final TrackerStore store = store(github, new Look());
        store.refresh();
        github.second = true;
        github.calls.clear();

        final Board polled = store.poll();

        assertThat(github.calls).as("GitHub's reads").containsExactly("issueBoard of [I_2]");
        assertThat(polled.issues()).as("the new issue").hasSize(1);
    }

    @Test
    void aChangeToAnIssueTheItemListLacksIsSeenAtTheNextPollByAWholeRead() {
        // Harm: an issue of the project's repositories that is no item of the board's list, such
        // as a story's sub-issue there, changes on GitHub and the board never shows it, since the
        // item list the look asks does not carry it.
        final GitHub github = new GitHub();
        final java.util.concurrent.atomic.AtomicBoolean outside =
                new java.util.concurrent.atomic.AtomicBoolean();
        final TrackerStore store =
                store(
                        github,
                        nothingChanged(cursor("t1"), cursor("t1")),
                        current -> !outside.getAndSet(false));
        store.refresh();
        github.calls.clear();
        store.poll();
        assertThat(github.calls).as("GitHub's reads while nothing changed").isEmpty();

        outside.set(true);
        github.listedTitle = "One, read whole";
        final Board polled = store.poll();

        assertThat(github.calls)
                .as("GitHub's reads after the probe saw the change")
                .containsExactly("projectFields", "projectItems");
        assertThat(storyTitle(polled)).as("the board read whole").isEqualTo("One, read whole");
    }

    @Test
    void anItemChangedOnGitHubIsReadAnewAloneOnRequest() {
        // Harm: an agent that changed an issue by hand on GitHub waits for the next poll, or makes
        // the planner read the whole project, before the board shows it.
        final GitHub github = new GitHub();
        final TrackerStore store = store(github, TrackerChanges.NONE);
        final Board before = store.refresh();
        github.calls.clear();
        github.issueReads.clear();
        github.title = "Changed by hand";
        github.updatedAt = SAVED;

        final Board read = store.refreshItem("example-project#1");

        assertThat(github.issueReads).as("only the item asked for is read").containsExactly("I_1");
        assertThat(github.calls).as("no whole read").noneMatch("projectItems"::equals);
        assertThat(storyTitle(read))
                .as("the item as GitHub holds it now")
                .isEqualTo("Changed by hand");
        assertThat(read.revision()).as("a new revision").isNotEqualTo(before.revision());
        assertThat(storyTitle(store.board())).as("the board held").isEqualTo("Changed by hand");
    }

    @Test
    void anItemGitHubNoLongerHoldsAnswersNoSuchIssue() {
        // Harm: an item deleted on GitHub stays on the board as if it stood.
        final GitHub github = new GitHub();
        final TrackerStore store = store(github, TrackerChanges.NONE);
        store.refresh();
        github.storyOnProject = false;

        assertThatThrownBy(() -> store.refreshItem("example-project#1"))
                .as("the item gone")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(store.board().stories()).as("the board no longer holds it").isEmpty();
    }

    @Test
    void anItemTheBoardDoesNotHoldAnswersNoSuchIssueWithoutAskingGitHub() {
        final GitHub github = new GitHub();
        final TrackerStore store = store(github, TrackerChanges.NONE);
        store.refresh();
        github.calls.clear();

        assertThatThrownBy(() -> store.refreshItem("example-project#9"))
                .as("an id the board lacks")
                .isInstanceOf(StoreException.NoSuchIssue.class);
        assertThat(github.calls).as("GitHub not asked").isEmpty();
    }

    @Test
    void aStoryIsReadAnewWithItsIssues() {
        // Harm: a story read anew alone keeps its issues as they stood, so its derived state and
        // its card disagree with GitHub.
        final GitHub github = new GitHub();
        github.second = true;
        github.secondListed = true;
        github.storyHoldsTwo = true;
        final TrackerStore store = store(github, TrackerChanges.NONE);
        store.refresh();
        github.issueReads.clear();
        github.twoTitle = "Two, changed by hand";
        github.twoAt = SAVED.plusSeconds(60);

        final Board read = store.refreshItem("example-project#1");

        assertThat(github.issueReads)
                .as("the story and its issue read")
                .containsExactlyInAnyOrder("I_1", "I_2");
        assertThat(read.issue("example-project#2"))
                .as("its issue as GitHub holds it now")
                .hasValueSatisfying(
                        issue -> assertThat(issue.title()).isEqualTo("Two, changed by hand"));
    }

    @Test
    void anIssueAddedToAStoryByHandIsReadAnewInsideTheStory() {
        // Harm: an issue put under a story on GitHub and read anew alone stays outside the story,
        // since the story, which lists it, was not read again with it.
        final GitHub github = new GitHub();
        github.second = true;
        github.secondListed = true;
        final TrackerStore store = store(github, TrackerChanges.NONE);
        store.refresh();
        assertThat(store.board().story("example-project#1").orElseThrow().issues())
                .as("the story holds no issue yet")
                .isEmpty();
        github.issueReads.clear();
        github.storyHoldsTwo = true;
        github.twoAt = SAVED.plusSeconds(60);

        final Board read = store.refreshItem("example-project#2");

        assertThat(github.issueReads).as("the issue and its new story read").contains("I_1", "I_2");
        assertThat(read.story("example-project#1").orElseThrow().issues())
                .as("the story now holds the issue")
                .containsExactly("example-project#2");
    }

    @Test
    void anIssueIsReadAnewAloneAndStaysThroughAWholeReadWhoseListLags() {
        // Harm: the next whole read, whose list GitHub has not brought up to date, takes the
        // item read anew back to what it was.
        final GitHub github = new GitHub();
        github.second = true;
        github.secondListed = true;
        final TrackerStore store = store(github, TrackerChanges.NONE);
        store.refresh();
        github.issueReads.clear();
        github.twoTitle = "Two, changed by hand";
        github.twoAt = SAVED.plusSeconds(60);

        final Board read = store.refreshItem("example-project#2");
        github.twoTitleListed = "Two";
        final Board whole = store.refresh();

        assertThat(github.issueReads)
                .as("only the issue read by id")
                .contains("I_2")
                .doesNotContain("I_1");
        assertThat(read.issue("example-project#2").orElseThrow().title())
                .as("the issue read anew")
                .isEqualTo("Two, changed by hand");
        assertThat(whole.issue("example-project#2").orElseThrow().title())
                .as("after a whole read whose list still lags")
                .isEqualTo("Two, changed by hand");
    }
}
