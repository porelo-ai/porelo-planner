package org.fuin.porelo.planner.store;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A project's whole board, read at one revision: every answer about a story or an issue at that
 * revision comes from it.
 *
 * <p>Every store keeps two rules. An item is never left out: what a store cannot read in a story or
 * an issue is a {@link Warning} on it, and only what has no place on the board at all is a fault. A
 * value an item states - its state, its priority, its sums - counts as stated; a store never checks
 * it against the item's text or history, and never warns because they differ.
 *
 * @param revision the commits it was read from
 * @param workflow the states and phases
 * @param stories every story
 * @param issues every issue of every repository
 * @param repositories the project's repositories, its own first, each with the folder a task
 *     reading the whole project finds it in
 * @param faults what has no place on the board at all, such as a file that names no item, naming it
 *     and why; an item the store could not fully read is on the board with its warnings instead
 * @param tracked whether a tracker keeps the stories and issues; false for a board the project's
 *     own files hold
 * @param unlisted the open issues of the project's repositories that are no items of the project,
 *     none on the board; empty for a store without a tracker
 * @param repositoryWarnings what is wrong in the project's repositories themselves, at most one of
 *     a kind per repository, in the repositories' order; empty for a store that keeps no
 *     repository's labels
 * @param takes what the project's tracker takes of an item, and the priorities it has
 */
public record Board(
        Revision revision,
        Workflow workflow,
        List<Story> stories,
        List<Issue> issues,
        List<ProjectRepository> repositories,
        List<String> faults,
        boolean tracked,
        List<UnlistedIssue> unlisted,
        List<RepositoryWarning> repositoryWarnings,
        Takes takes) {

    /**
     * How a fault starts that says the open issues outside the project were not all read: on a
     * board with it, {@link #unlisted()} does not hold every open issue of its repositories.
     */
    public static final String UNLISTED_CUT_SHORT =
            "The issues outside the project were not all read";

    /**
     * A board of a store without a tracker's limits, which keeps each of the planner's priorities.
     *
     * @param revision the commits it was read from
     * @param workflow the states and phases
     * @param stories every story
     * @param issues every issue of every repository
     * @param repositories the project's repositories, its own first
     * @param faults what has no place on the board at all
     * @param tracked whether a tracker keeps the stories and issues
     * @param unlisted the open issues of the project's repositories that are no items of it
     * @param repositoryWarnings what is wrong in the project's repositories themselves
     */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<ProjectRepository> repositories,
            final List<String> faults,
            final boolean tracked,
            final List<UnlistedIssue> unlisted,
            final List<RepositoryWarning> repositoryWarnings) {
        this(
                revision,
                workflow,
                stories,
                issues,
                repositories,
                faults,
                tracked,
                unlisted,
                repositoryWarnings,
                Takes.ALL);
    }

    /**
     * A board without a warning about a repository itself.
     *
     * @param revision the commits it was read from
     * @param workflow the states and phases
     * @param stories every story
     * @param issues every issue of every repository
     * @param repositories the project's repositories, its own first
     * @param faults what has no place on the board at all
     * @param tracked whether a tracker keeps the stories and issues
     * @param unlisted the open issues of the project's repositories that are no items of it
     */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<ProjectRepository> repositories,
            final List<String> faults,
            final boolean tracked,
            final List<UnlistedIssue> unlisted) {
        this(
                revision,
                workflow,
                stories,
                issues,
                repositories,
                faults,
                tracked,
                unlisted,
                List.of());
    }

    /**
     * The same board with the warnings about its repositories given and the faults added.
     *
     * @param warnings what is wrong in the repositories themselves, in their order
     * @param more faults to add after those it has
     * @return the board
     */
    public Board withRepositories(final List<RepositoryWarning> warnings, final List<String> more) {
        final List<String> all = new java.util.ArrayList<>(faults);
        all.addAll(more);
        return new Board(
                revision,
                workflow,
                stories,
                issues,
                repositories,
                all,
                tracked,
                unlisted,
                warnings,
                takes);
    }

    /**
     * The same board with the stories given after its own, as a run of an issue of no story reads
     * it: nothing else changes, and no item is walked to make it. The stories are put in to the
     * board's own list, so the board checks only them, each id against its index, and lays the
     * index from the one before.
     *
     * @param added the stories to add, each under an id the board holds no story of
     * @return the board, or this board when none is given
     */
    public Board withStories(final List<Story> added) {
        if (added.isEmpty()) {
            return this;
        }
        ItemList<Story> all = ItemList.of(stories);
        for (final Story story : added) {
            all = all.inserted(all.size(), story);
        }
        return new Board(
                revision,
                workflow,
                all,
                issues,
                repositories,
                faults,
                tracked,
                unlisted,
                repositoryWarnings,
                takes);
    }

    /**
     * A board that knows no open issue outside the project.
     *
     * @param revision the commits it was read from
     * @param workflow the states and phases
     * @param stories every story
     * @param issues every issue of every repository
     * @param repositories the project's repositories, its own first
     * @param faults each file or reference left out because it could not be read, naming it and why
     * @param tracked whether a tracker keeps the stories and issues; false for a board the
     *     project's own files hold
     */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<ProjectRepository> repositories,
            final List<String> faults,
            final boolean tracked) {
        this(revision, workflow, stories, issues, repositories, faults, tracked, List.of());
    }

    /**
     * A board the project's own files hold, which no tracker keeps.
     *
     * @param revision the commits it was read from
     * @param workflow the states and phases
     * @param stories every story
     * @param issues every issue of every repository
     * @param repositories the project's repositories, its own first
     * @param faults each file or reference left out because it could not be read
     */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<ProjectRepository> repositories,
            final List<String> faults) {
        this(revision, workflow, stories, issues, repositories, faults, false);
    }

    /**
     * A board with nothing left out.
     *
     * @param revision the commits it was read from
     * @param workflow the states and phases
     * @param stories every story
     * @param issues every issue of every repository
     * @param repositories the project's repositories, its own first
     */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<ProjectRepository> repositories) {
        this(revision, workflow, stories, issues, repositories, List.of());
    }

    /** Keeps repositories in their issues' order for callers without a project definition. */
    public Board(
            final Revision revision,
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues) {
        this(
                revision,
                workflow,
                stories,
                issues,
                ProjectRepository.named(
                        issues.stream().map(Issue::repository).distinct().toList()));
    }

    /**
     * Copies the lists, holding stories and issues as {@link ItemList}s, which no one changes and
     * which a board given them takes as they are, and refuses an id twice, a state the workflow
     * does not know or an issue of a tracker without the name a commit uses.
     */
    public Board {
        repositories = List.copyOf(repositories);
        faults = List.copyOf(faults);
        unlisted = List.copyOf(unlisted);
        repositoryWarnings = List.copyOf(repositoryWarnings);
        final List<String> names = ProjectRepository.names(repositories);
        if (new HashSet<>(names).size() != names.size()) {
            throw new IllegalArgumentException("A board names a repository twice");
        }
        // A task reading the whole project finds each repository in a folder of its own.
        if (repositories.stream().map(ProjectRepository::folder).distinct().count()
                != repositories.size()) {
            throw new IllegalArgumentException("A board gives two repositories one folder");
        }
        final Checked check = new Checked(workflow, repositories, unlisted, tracked);
        if (stories instanceof ItemList<Story> heldStories
                && issues instanceof ItemList<Issue> heldIssues) {
            // Lists a board checked under the same workflow, repositories and offered issues need
            // only their elements changed since checked.
            if (!(check.holds(heldStories.check())
                    && check.holds(heldIssues.check())
                    && changedFit(workflow, names, heldStories, heldIssues, unlisted, tracked))) {
                checkAll(workflow, heldStories, heldIssues, names, unlisted, tracked);
            }
            // A list with nothing put in or taken out, checked as this board checks, is kept as it
            // is, so a board that changes only its stories shares its issues' list.
            stories = unchanged(heldStories, check) ? heldStories : heldStories.checked(check);
            issues = unchanged(heldIssues, check) ? heldIssues : heldIssues.checked(check);
        } else {
            final List<Story> givenStories = List.copyOf(stories);
            final List<Issue> givenIssues = List.copyOf(issues);
            checkAll(workflow, givenStories, givenIssues, names, unlisted, tracked);
            // Held as item lists, so each list holds its own half of the board's index.
            stories = ItemList.of(givenStories).checked(check);
            issues = ItemList.of(givenIssues).checked(check);
        }
        final Set<String> warned = new HashSet<>();
        for (final RepositoryWarning warning : repositoryWarnings) {
            // A correction names its repository and kind alone, so they name one warning.
            if (!names.contains(warning.repository())
                    || !warned.add(warning.repository() + "/" + warning.kind())) {
                throw new IllegalArgumentException(
                        "A repository's warning names one outside the project, or twice");
            }
        }
    }

    /** Whether a list holds nothing put in or taken out since it was checked as given. */
    private static boolean unchanged(final ItemList<?> list, final Checked check) {
        return list.added().isEmpty() && list.removed().isEmpty() && check.holds(list.check());
    }

    /**
     * What a board checked its lists against: its workflow, its repositories and, by identity, its
     * offered issues, whose ids its stories' and issues' must not take.
     */
    private record Checked(
            Workflow workflow,
            List<ProjectRepository> repositories,
            List<UnlistedIssue> unlisted,
            boolean tracked) {

        private boolean holds(final @Nullable Object other) {
            return other instanceof Checked given
                    && given.unlisted == unlisted
                    && given.tracked == tracked
                    && given.workflow.equals(workflow)
                    && given.repositories.equals(repositories);
        }
    }

    /**
     * Whether the stories and issues set, put in or taken out since checked keep the board as
     * checked: each id put in was taken out as often, none of them on two items, and every state
     * and repository put in is one the board knows; a story put in under an id taken out of none
     * fits when its list's index holds that id once and no offered issue takes it.
     */
    private static boolean changedFit(
            final Workflow workflow,
            final List<String> names,
            final ItemList<Story> stories,
            final ItemList<Issue> issues,
            final List<UnlistedIssue> unlisted,
            final boolean tracked) {
        final List<String> storiesIn = new java.util.ArrayList<>();
        final List<String> storiesOut = new java.util.ArrayList<>();
        for (final Story story : stories.added()) {
            if (twice(story.warnings()) || !knows(workflow, story.state(), story.warnings())) {
                return false;
            }
            storiesIn.add(story.id());
        }
        for (final Story story : stories.removed()) {
            if (twice(story.warnings())) {
                return false;
            }
            storiesOut.add(story.id());
        }
        final List<String> issuesIn = new java.util.ArrayList<>();
        final List<String> issuesOut = new java.util.ArrayList<>();
        for (final Issue issue : issues.added()) {
            if (twice(issue.warnings())
                    || tracked && issue.mention() == null
                    || !names.contains(issue.repository())
                    || !knows(workflow, issue.state(), issue.warnings())) {
                return false;
            }
            issuesIn.add(issue.id());
        }
        for (final Issue issue : issues.removed()) {
            if (twice(issue.warnings())) {
                return false;
            }
            issuesOut.add(issue.id());
        }
        // A story put in under a new id, as a run of an issue of no story reads the board, is
        // checked by its list's index, which is laid from the index before.
        for (final String out : storiesOut) {
            if (!storiesIn.remove(out)) {
                return false;
            }
        }
        for (final String fresh : storiesIn) {
            if (BoardIndex.storiesWithId(stories, fresh) != 1
                    || unlisted.stream().anyMatch(made -> made.id().equals(fresh))) {
                return false;
            }
        }
        java.util.Collections.sort(issuesIn);
        java.util.Collections.sort(issuesOut);
        return issuesIn.equals(issuesOut);
    }

    /** Refuses an id twice, a state the workflow does not know or a repository not the board's. */
    private static void checkAll(
            final Workflow workflow,
            final List<Story> stories,
            final List<Issue> issues,
            final List<String> names,
            final List<UnlistedIssue> unlisted,
            final boolean tracked) {
        final Map<String, Story> storyIds = new LinkedHashMap<>();
        for (final Story story : stories) {
            final Story before = storyIds.put(story.id(), story);
            if (before != null && !(twice(before.warnings()) && twice(story.warnings()))) {
                throw new IllegalArgumentException(
                        "Story " + story.id() + " is on the board twice");
            }
            known(workflow, story.state(), story.id(), story.warnings());
        }
        final Map<String, Issue> issueIds = new LinkedHashMap<>();
        for (final Issue issue : issues) {
            if (!names.contains(issue.repository())) {
                throw new IllegalArgumentException(
                        "An issue names a repository outside the project");
            }
            // A task on it could name it to nobody, so its commits would reach no issue.
            if (tracked && issue.mention() == null) {
                throw new IllegalArgumentException(
                        "Issue " + issue.id() + " of a tracker has no name for a commit");
            }
            final Issue before = issueIds.put(issue.id(), issue);
            if (before != null && !(twice(before.warnings()) && twice(issue.warnings()))) {
                throw new IllegalArgumentException(
                        "Issue " + issue.id() + " is on the board twice");
            }
            known(workflow, issue.state(), issue.id(), issue.warnings());
        }
        final Set<String> unlistedIds = new HashSet<>();
        for (final UnlistedIssue made : unlisted) {
            // An add names it by its id alone, so one id must name one issue.
            if (issueIds.containsKey(made.id())
                    || storyIds.containsKey(made.id())
                    || !unlistedIds.add(made.id())) {
                throw new IllegalArgumentException("Issue " + made.id() + " is on the board twice");
            }
            if (!names.contains(made.repository())) {
                throw new IllegalArgumentException(
                        "An issue names a repository outside the project");
            }
        }
    }

    /**
     * Finds the warning of a kind about one of the project's repositories.
     *
     * @param repository the repository's name
     * @param kind the warning's kind
     * @return the warning, or empty when the board holds none
     */
    public Optional<RepositoryWarning> repositoryWarning(
            final String repository, final String kind) {
        return repositoryWarnings.stream()
                .filter(w -> w.repository().equals(repository) && w.kind().equals(kind))
                .findFirst();
    }

    /**
     * The names of the project's repositories, which an issue's repository carries.
     *
     * @return their names, its own first
     */
    public List<String> names() {
        return ProjectRepository.names(repositories);
    }

    /**
     * Finds a story.
     *
     * @param id the story's id
     * @return the story, if the board has it and its id names no other story
     */
    public Optional<Story> story(final String id) {
        final List<Story> found = BoardIndex.of(this).storiesById(id);
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    /**
     * Whether a story has no issue left to give it its state: it holds none, or only issues closed
     * as not planned, so it stands in its own. A story whose issue list is not whole, or that names
     * an issue the board lacks, has one left for all the board knows; so has a story the board does
     * not hold.
     *
     * @param id the story's id
     * @return whether the story stands in its own state
     */
    public boolean noIssueLeft(final String id) {
        final @Nullable Story story = story(id).orElse(null);
        if (story == null || !story.issuesWhole()) {
            return false;
        }
        for (final String each : story.issues()) {
            final @Nullable Issue issue = issue(each).orElse(null);
            if (issue == null || workflow.closed().indexOf(issue.state()) <= 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds an issue.
     *
     * @param id the issue's id
     * @return the issue, if the board has it and its id names no other issue
     */
    public Optional<Issue> issue(final String id) {
        final List<Issue> found = copies(id);
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    /**
     * Says why an id names no one item: the board holds two stories or two issues of it, each
     * warned {@link Warning#ID_TWICE}, and an id alone cannot tell which a move, an edit or a work
     * means.
     *
     * @param id a story's or an issue's id
     * @return the words of a refusal, naming the repositories of each issue; empty when the id
     *     names one item or none
     */
    public Optional<String> twice(final String id) {
        final List<Issue> found = copies(id);
        if (found.size() > 1) {
            return Optional.of(
                    id
                            + " names an issue in "
                            + spoken(found.stream().map(Issue::repository).toList())
                            + "; it can be neither worked nor moved until one id is changed.");
        }
        if (BoardIndex.of(this).storiesById(id).size() > 1) {
            return Optional.of(
                    id
                            + " names two stories; it can be neither worked nor moved until one id"
                            + " is changed.");
        }
        return Optional.empty();
    }

    /**
     * Says why no work may start on an item: its id names two items, it carries a warning that
     * holds work back, or a parent above it is held so. The one check every route to work passes.
     *
     * @param id a story's or an issue's id
     * @return the words of a refusal; empty when nothing holds the item back
     */
    public Optional<String> holdsWork(final String id) {
        return held(id, Warning::holdsWork);
    }

    /**
     * Says why no edit may name an item: what {@link #holdsWork(String)} says, but for an issue its
     * tracker has closed under an open state, its own or a parent's, which holds work alone.
     *
     * @param id a story's or an issue's id
     * @return the words of a refusal; empty when the item may be edited
     */
    public Optional<String> holdsEdit(final String id) {
        return held(id, Warning::holdsChange);
    }

    /**
     * Says why an issue may be neither put into a new story nor taken from the one it is in: what
     * {@link #holdsWork(String)} says, but for an archived parent, its own or one above it, since
     * no work starts by it.
     *
     * @param id an issue's id
     * @return the words of a refusal; empty when a new story may take it
     */
    public Optional<String> holdsNewStory(final String id) {
        return held(
                id,
                warning ->
                        warning.holdsWork()
                                && !warning.concerns()
                                        .equals(Set.of(Warning.Concern.PARENT_ARCHIVED)));
    }

    /**
     * Says why no move may name an item: what {@link #holdsEdit(String)} says, but for a warning
     * about its state alone, its own or a parent's, since a move into a state of the workflow is
     * what sets that right.
     *
     * @param id a story's or an issue's id
     * @return the words of a refusal; empty when the item may be moved
     */
    public Optional<String> holdsMove(final String id) {
        return held(
                id,
                warning ->
                        warning.holdsChange()
                                && !warning.concerns().equals(Set.of(Warning.Concern.STATE)));
    }

    private Optional<String> held(
            final String id, final java.util.function.Predicate<Warning> holds) {
        final Optional<String> own = heldItself(id, holds);
        if (own.isPresent()) {
            return own;
        }
        // Work under a parent a person stopped, or the board cannot place, is stopped with it.
        final Set<String> seen = new HashSet<>(Set.of(id));
        String parent = parentOf(id);
        while (parent != null && seen.add(parent)) {
            final Optional<String> above = heldItself(parent, holds);
            if (above.isPresent()) {
                return Optional.of(
                        id
                                + ": it stands under "
                                + parent
                                + ", which is held back. "
                                + above.get());
            }
            parent = parentOf(parent);
        }
        return Optional.empty();
    }

    /** Why the item itself is held back, by its id or its own warnings. */
    private Optional<String> heldItself(
            final String id, final java.util.function.Predicate<Warning> holds) {
        final Optional<String> twice = twice(id);
        if (twice.isPresent()) {
            return twice;
        }
        final List<Warning> warnings =
                issue(id)
                        .map(Issue::warnings)
                        .or(() -> story(id).map(Story::warnings))
                        .orElse(List.of());
        final List<String> texts = warnings.stream().filter(holds).map(Warning::text).toList();
        return texts.isEmpty()
                ? Optional.empty()
                : Optional.of(id + ": " + String.join(" ", texts));
    }

    /** The parent of the one issue of an id, or null for a story, an id on two issues or none. */
    private @Nullable String parentOf(final String id) {
        final List<Issue> found = copies(id);
        return found.size() == 1 ? found.getFirst().parent() : null;
    }

    /** The issues of an id, from the board's index kept with its lists, never by a walk of it. */
    private List<Issue> copies(final String id) {
        return BoardIndex.of(this).issues(id);
    }

    /** Names joined as words: {@code A and B}, {@code A, B and C}. */
    private static String spoken(final List<String> names) {
        if (names.size() < 2) {
            return String.join("", names);
        }
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.getLast();
    }

    private static boolean twice(final List<Warning> warnings) {
        return Warning.has(warnings, Warning.ID_TWICE);
    }

    /** Whether {@link #known} lets the state of an item with these warnings stand. */
    private static boolean knows(
            final Workflow workflow, final String state, final List<Warning> warnings) {
        if (state.isEmpty()
                ? Warning.has(warnings, Warning.NO_STATE)
                : Warning.anyAboutState(warnings)) {
            return true;
        }
        return workflow.states().contains(state);
    }

    /**
     * Refuses a state the workflow does not know unless the item is warned about its state, and an
     * empty one unless it is warned that no state can be told.
     */
    private static void known(
            final Workflow workflow,
            final String state,
            final String id,
            final List<Warning> warnings) {
        if (state.isEmpty()
                ? Warning.has(warnings, Warning.NO_STATE)
                : Warning.anyAboutState(warnings)) {
            return;
        }
        if (!workflow.states().contains(state)) {
            throw new IllegalArgumentException(id + " has the unknown state '" + state + "'");
        }
    }
}
