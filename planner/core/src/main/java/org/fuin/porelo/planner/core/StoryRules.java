package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * The stories' rules, one set for every store: what on a board breaks them, shown to the person and
 * never read by a move, a preview or a save.
 */
public final class StoryRules {

    private StoryRules() {}

    /** A rule of the stories. */
    public enum Rule {
        /** An open issue past the workflow's first state stands in no story. */
        ISSUE_IN_NO_STORY("IssueInNoStory", false),
        /**
         * A story's priority is below the highest priority of its issues still to be built: open
         * and, where the workflow gives a story its state, before its review state.
         */
        STORY_PRIORITY_BELOW_ISSUE("StoryPriorityBelowIssue", true),
        /**
         * An issue is finished, in the workflow's first closed state, while an issue it waits on is
         * open; a rejected issue waits on nothing.
         */
        ISSUE_FINISHED_OVER_OPEN_BLOCKER("IssueFinishedOverOpenBlocker", false),
        /** A closed issue has an open sub-issue, one level down. */
        ISSUE_CLOSED_OVER_OPEN_SUB_ISSUE("IssueClosedOverOpenSubIssue", false),
        /**
         * A story is finished while one of its issues, its sub-issues included, is not closed; a
         * story whose issues are not all known is not judged.
         */
        STORY_FINISHED_OVER_OPEN_ISSUE("StoryFinishedOverOpenIssue", true);

        private final String spelled;

        private final boolean ofStory;

        Rule(final String spelled, final boolean ofStory) {
            this.spelled = spelled;
            this.ofStory = ofStory;
        }

        /**
         * Whether a story breaks the rule, rather than an issue.
         *
         * @return true when a breach's item is a story
         */
        public boolean ofStory() {
            return ofStory;
        }

        /**
         * Answers the rule's name as the board answer spells it.
         *
         * @return the name
         */
        public String spelled() {
            return spelled;
        }
    }

    /**
     * One breach of a rule.
     *
     * @param item the story's or the issue's id
     * @param rule the rule broken
     * @param words what is broken, in fixed words and ids only
     * @param issues the board's issues the breach names: the open issues a story's priority is
     *     below or it is finished over; for an issue's breach the issue itself, then the open
     *     issues it is closed over
     */
    public record Breach(String item, Rule rule, String words, List<String> issues) {

        /** Copies the issues. */
        public Breach {
            issues = List.copyOf(issues);
        }
    }

    /**
     * Answers every breach on a board: each story's in the board's order, then each issue's.
     *
     * @param board the board
     * @return the breaches
     */
    public static List<Breach> of(final Board board) {
        final Workflow workflow = board.workflow();
        final Index index = Index.of(board);
        final List<Breach> breaches = new ArrayList<>();
        for (final Story story : board.stories()) {
            breaches.addAll(
                    storyBreaches(
                            story, index::highest, workflow, index.issues::get, index::childrenOf));
        }
        final boolean allWhole = board.stories().stream().allMatch(Story::issuesWhole);
        final Set<String> inStories = inStories(board);
        for (final Issue issue : board.issues()) {
            breaches.addAll(
                    issueBreaches(
                            issue,
                            knownPlace(issue, allWhole) && !inStories.contains(issue.id()),
                            workflow,
                            index.issues::get,
                            index::childrenOf));
        }
        return List.copyOf(breaches);
    }

    /**
     * The sub-issues at any depth of the issues a story names that it does not name itself, in the
     * order they are found from its issues, each once: a story's move carries them and its open
     * work counts them, so every answer that lists a story's issues shows them after its own.
     *
     * @param index the board's index
     * @param story the story
     * @return the sub-issues' ids
     */
    public static Set<String> below(final BoardIndex index, final Story story) {
        final Set<String> named = new HashSet<>(story.issues());
        final Set<String> found = new LinkedHashSet<>();
        final ArrayDeque<String> pending = new ArrayDeque<>(story.issues());
        final Set<String> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            final String at = pending.remove();
            if (!seen.add(at)) {
                continue;
            }
            for (final Issue child : index.children(at)) {
                if (!named.contains(child.id())) {
                    found.add(child.id());
                }
                pending.add(child.id());
            }
        }
        return found;
    }

    /**
     * The issues of the board in a story: each a story names, and their sub-issues at any depth.
     *
     * @param board the board
     * @return the issues' ids
     */
    public static Set<String> inStories(final Board board) {
        final Map<String, List<String>> children = children(board);
        final Set<String> assigned = new HashSet<>();
        final ArrayDeque<String> pending = new ArrayDeque<>();
        for (final Story story : board.stories()) {
            for (final String id : story.issues()) {
                if (assigned.add(id)) {
                    pending.add(id);
                }
            }
        }
        while (!pending.isEmpty()) {
            for (final String id : children.getOrDefault(pending.remove(), List.of())) {
                if (assigned.add(id)) {
                    pending.add(id);
                }
            }
        }
        return assigned;
    }

    /**
     * Answers a priority's rank, 0 the highest; none for no priority or an unknown one, which is
     * never ranked, so no breach is made up from it.
     *
     * @param priority the priority, or null
     * @return its index in {@link Story#PRIORITIES}, or none
     */
    public static OptionalInt rank(final @Nullable String priority) {
        final int index = priority == null ? -1 : Story.PRIORITIES.indexOf(priority);
        return index < 0 ? OptionalInt.empty() : OptionalInt.of(index);
    }

    /**
     * What a story's priority must reach: the highest priority of its open issues, when that is
     * above the story's own.
     *
     * @param priority the highest priority of the story's open issues
     * @param issue the first open issue that has it
     */
    public record Floor(String priority, String issue) {}

    /**
     * Answers each story whose priority is below the highest of its open issues, with that priority
     * and the first issue that has it.
     *
     * @param board the board
     * @return the stories below their issues, by id, in the board's order
     */
    public static Map<String, Floor> floors(final Board board) {
        final Index index = Index.of(board);
        final Map<String, Floor> floors = new java.util.LinkedHashMap<>();
        for (final Story story : board.stories()) {
            floor(story, index).ifPresent(floor -> floors.put(story.id(), floor));
        }
        return floors;
    }

    /**
     * Answers the stories a change leaves below their open issues where the board before had them
     * no further below, and the priority each is raised to.
     *
     * @param before the board as it stands
     * @param after the board as the change would leave it
     * @return the stories to raise, by id, each with the highest priority of its open issues
     */
    public static Map<String, String> raisedBy(final Board before, final Board after) {
        return raisedBy(before, after, Set.of());
    }

    /**
     * Answers the stories a change leaves below their open issues and raises each that the change
     * worsened or that holds an issue the change gave a priority above the story's own or took in:
     * a story already below another of its issues is raised when one more issue is set above it,
     * and a story the change does not touch, such as on an edit of a size, stays as it is.
     *
     * @param before the board as it stands
     * @param after the board as the change would leave it
     * @param touched the issues the change gave another priority or a story
     * @return the stories to raise, by id, each with the highest priority of its open issues
     */
    public static Map<String, String> raisedBy(
            final Board before, final Board after, final Set<String> touched) {
        final Map<String, Floor> held = floors(before);
        final Map<String, String> raised = new java.util.LinkedHashMap<>();
        floors(after)
                .forEach(
                        (story, floor) -> {
                            final Floor was = held.get(story);
                            if (was == null
                                    || rank(floor.priority()).orElseThrow()
                                            < rank(was.priority()).orElseThrow()
                                    || reaches(after, story, touched)) {
                                raised.put(story, floor.priority());
                            }
                        });
        return raised;
    }

    /**
     * Answers the stories that hold one of the issues: each that names the issue or one of its
     * parents at any depth, as a story's floor counts its sub-issues.
     *
     * @param board the board
     * @param issues the issues' ids
     * @return the stories' ids, in the board's order
     */
    public static Set<String> holding(final Board board, final Set<String> issues) {
        final BoardIndex index = BoardIndex.of(board);
        // A story holds an issue when it names the issue or a parent above it, read as under()
        // reads them; the stories naming one are found through the index, not by a walk.
        final Set<Story> found = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (final String id : issues) {
            @Nullable String at = id;
            for (int depth = 0; at != null && depth < 64; depth++) {
                found.addAll(index.stories(at));
                final List<Issue> one = index.issues(at);
                at = one.size() == 1 ? one.getFirst().parent() : null;
            }
        }
        final Set<String> stories = new LinkedHashSet<>();
        found.stream().sorted(index.storyOrder()).forEach(story -> stories.add(story.id()));
        return stories;
    }

    /**
     * Answers a story's issues with their sub-issues at any depth, open or not.
     *
     * @param board the board
     * @param story the story's id
     * @return the issues' ids, none for a story the board lacks
     */
    public static Set<String> issuesOf(final Board board, final String story) {
        return board.story(story)
                .map(held -> withSubIssues(held.issues(), children(board)))
                .orElse(Set.of());
    }

    /** Whether an issue or one of its parents is among the touched. */
    private static boolean under(final Board board, final String id, final Set<String> touched) {
        @Nullable String at = id;
        for (int depth = 0; at != null && depth < 64; depth++) {
            if (touched.contains(at)) {
                return true;
            }
            at = board.issue(at).map(Issue::parent).orElse(null);
        }
        return false;
    }

    /** Whether a touched open issue of the story has a priority above the story's own. */
    private static boolean reaches(
            final Board after, final String story, final Set<String> touched) {
        final OptionalInt own =
                after.story(story).map(s -> rank(s.priority())).orElse(OptionalInt.empty());
        if (own.isEmpty() || touched.isEmpty()) {
            return false;
        }
        for (final String id : openIssues(after, story)) {
            if (!under(after, id, touched)) {
                continue;
            }
            final OptionalInt rank =
                    after.issue(id).map(i -> rank(i.priority())).orElse(OptionalInt.empty());
            if (rank.isPresent() && rank.getAsInt() < own.getAsInt()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Answers the lowest priority each story may be set to: the highest priority of its open issues
     * before review, its sub-issues included, whatever the story's own priority is.
     *
     * @param board the board
     * @return each story's least priority, by id, in the board's order; a story with no open issue
     *     that has a priority is left out
     */
    public static Map<String, String> leastPriorities(final Board board) {
        final Index index = Index.of(board);
        final Map<String, String> least = new java.util.LinkedHashMap<>();
        for (final Story story : board.stories()) {
            index.highest(story.issues())
                    .ifPresent(floor -> least.put(story.id(), floor.priority()));
        }
        return least;
    }

    /**
     * Answers a story's open issues, those a priority above the story's asks it to follow.
     *
     * @param board the board
     * @param story the story's id
     * @return the issues' ids, the story's own and their sub-issues, open and before review
     */
    public static Set<String> openIssues(final Board board, final String story) {
        return openIssues(board, Index.of(board), story);
    }

    private static Set<String> openIssues(
            final Board board, final Index index, final String story) {
        final Set<String> open = new LinkedHashSet<>();
        board.story(story)
                .ifPresent(
                        held ->
                                withSubIssues(held.issues(), index.children)
                                        .forEach(
                                                id -> {
                                                    final Issue issue = index.issues.get(id);
                                                    if (issue != null && index.open(issue)) {
                                                        open.add(id);
                                                    }
                                                }));
        return open;
    }

    /**
     * Answers the highest priority among a story's open issues, whatever the story's own priority.
     *
     * @param board the board
     * @param story the story's id
     * @return the priority and the first issue that has it, or empty when no open issue has one
     */
    public static Optional<Floor> highestOpen(final Board board, final String story) {
        return board.story(story).flatMap(held -> highestOpen(board, held.issues()));
    }

    /**
     * Answers the highest priority among the open issues of a list, their sub-issues included.
     *
     * @param board the board
     * @param issueIds the issues' ids, as a story would hold them
     * @return the priority and the first issue that has it, or empty when no open issue has one
     */
    public static Optional<Floor> highestOpen(final Board board, final List<String> issueIds) {
        return Index.of(board).highest(issueIds);
    }

    /**
     * Whether an issue standing in a state is open before review, so a story follows its priority.
     *
     * @param workflow the workflow
     * @param state the issue's state
     * @return false for a closed state, for review or later, and for a state the workflow lacks
     */
    public static boolean openBeforeReview(final Board board, final String state) {
        return openBeforeReview(
                board.workflow(), StoryState.of(board.workflow(), List.of()), state);
    }

    /** The one definition of open before review, for a caller that holds the story state rule. */
    private static boolean openBeforeReview(
            final Workflow workflow, final Optional<StoryState> rule, final String state) {
        return workflow.states().contains(state)
                && !workflow.closed().contains(state)
                && !rule.map(r -> r.reviewOrLater(state)).orElse(false);
    }

    /**
     * Answers the board as a change would leave it: the given issues and stories with their new
     * priorities and the given stories with their new issue lists.
     *
     * @param board the board as it stands
     * @param issuePriorities each issue's new priority, by id
     * @param storyPriorities each story's new priority, by id
     * @param storyIssues each story's new issue list, by id
     * @return the board after the change
     */
    public static Board leaving(
            final Board board,
            final Map<String, String> issuePriorities,
            final Map<String, String> storyPriorities,
            final Map<String, List<String>> storyIssues) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                story -> {
                                    final @Nullable String to = storyPriorities.get(story.id());
                                    final @Nullable List<String> list = storyIssues.get(story.id());
                                    final Story priced =
                                            to == null ? story : story.withPriority(to);
                                    return list == null
                                            ? priced
                                            : new Story(
                                                    priced.id(),
                                                    priced.title(),
                                                    priced.state(),
                                                    priced.priority(),
                                                    priced.size(),
                                                    list,
                                                    priced.description(),
                                                    priced.link(),
                                                    priced.issuesWhole(),
                                                    priced.closedAt(),
                                                    priced.warnings(),
                                                    priced.version(),
                                                    priced.labels(),
                                                    priced.created(),
                                                    priced.names());
                                })
                        .toList(),
                board.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable String to = issuePriorities.get(issue.id());
                                    return to == null ? issue : issue.withPriority(to);
                                })
                        .toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    /**
     * Answers the board as a change of issue states would leave it.
     *
     * @param board the board as it stands
     * @param states each moved issue's new state, by id
     * @return the board after the change
     */
    public static Board withStates(final Board board, final Map<String, String> states) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable String to = states.get(issue.id());
                                    return to == null ? issue : issue.withState(to);
                                })
                        .toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    /**
     * Answers the issues that stand open before review on a board and did not on the other, in any
     * story: the issues a change of states gave back to the work.
     *
     * @param before the board as it stands
     * @param after the board after the change
     * @return the issues' ids
     */
    public static Set<String> opened(final Board before, final Board after) {
        final Set<String> was = new HashSet<>();
        final Index wasRead = Index.of(before);
        before.stories().forEach(story -> was.addAll(openIssues(before, wasRead, story.id())));
        final Set<String> now = new LinkedHashSet<>();
        final Index nowRead = Index.of(after);
        after.stories().forEach(story -> now.addAll(openIssues(after, nowRead, story.id())));
        now.removeAll(was);
        return now;
    }

    /**
     * What the rules read of a board once: its issues by id, its sub-issues, the workflow and the
     * story state rule. The one place that says which issue is open before review, and which open
     * issue stands highest.
     */
    private record Index(
            Workflow workflow,
            Map<String, Issue> issues,
            Map<String, List<String>> children,
            Optional<StoryState> rule) {

        static Index of(final Board board) {
            final Map<String, Issue> issues = new HashMap<>();
            board.issues().forEach(issue -> issues.put(issue.id(), issue));
            return new Index(
                    board.workflow(),
                    issues,
                    StoryRules.children(board),
                    StoryState.of(board.workflow(), List.of()));
        }

        /**
         * An issue in review or later is built, and a closed one is done: neither asks for more.
         */
        boolean open(final Issue issue) {
            return openBeforeReview(workflow, rule, issue.state());
        }

        /** The highest priority among the open issues of the list and their sub-issues. */
        Optional<Floor> highest(final List<String> ids) {
            return StoryRules.highest(
                    withSubIssues(ids, this::childrenOf), issues::get, this::open);
        }

        /** The ids of an issue's sub-issues, one level down. */
        List<String> childrenOf(final String id) {
            return children.getOrDefault(id, List.of());
        }
    }

    /**
     * The rules read through a board's index, for the stories and issues a change touched alone:
     * each answer equals what the rules over the whole board answer for the same item.
     */
    public static final class Indexed {

        private final Board board;

        private final BoardIndex index;

        private final Optional<StoryState> rule;

        /**
         * Reads the rules through a board's index.
         *
         * @param board the board
         * @param index its index
         */
        public Indexed(final Board board, final BoardIndex index) {
            this.board = board;
            this.index = index;
            this.rule = StoryState.of(board.workflow(), List.of());
        }

        /**
         * A story's least priority, as {@link #leastPriorities(Board)} answers it.
         *
         * @param story the story, of the board
         * @return its least priority, or empty
         */
        public Optional<String> leastPriority(final Story story) {
            return highest(story.issues()).map(Floor::priority);
        }

        /**
         * A story's breaches, as {@link #of(Board)} answers them.
         *
         * @param story the story, of the board
         * @return its breaches, in the rules' order
         */
        public List<Breach> ofStory(final Story story) {
            return storyBreaches(
                    story, this::highest, board.workflow(), this::issue, this::childrenOf);
        }

        /**
         * An issue's breaches, as {@link #of(Board)} answers them.
         *
         * @param issue the issue, of the board
         * @param allWhole whether every story of the board knows all its issues; while one does
         *     not, only one whose parent is archived is in no story
         * @return its breaches, in the rules' order
         */
        public List<Breach> ofIssue(final Issue issue, final boolean allWhole) {
            return issueBreaches(
                    issue,
                    knownPlace(issue, allWhole) && !inStories(issue.id()),
                    board.workflow(),
                    this::issue,
                    this::childrenOf);
        }

        /**
         * Whether an issue stands in a story, as {@link #inStories(Board)} tells: a story names it
         * or a parent above it.
         *
         * @param id the issue's id
         * @return true when it does
         */
        public boolean inStories(final String id) {
            final Set<String> seen = new HashSet<>();
            final ArrayDeque<String> pending = new ArrayDeque<>(List.of(id));
            while (!pending.isEmpty()) {
                final String at = pending.remove();
                if (!seen.add(at)) {
                    continue;
                }
                if (!index.stories(at).isEmpty()) {
                    return true;
                }
                for (final Issue copy : index.issues(at)) {
                    final String parent = copy.parent();
                    if (parent != null) {
                        pending.add(parent);
                    }
                }
            }
            return false;
        }

        private Optional<Floor> highest(final List<String> ids) {
            return StoryRules.highest(
                    withSubIssues(ids, this::childrenOf),
                    this::issue,
                    issue -> openBeforeReview(board.workflow(), rule, issue.state()));
        }

        private @Nullable Issue issue(final String id) {
            final List<Issue> copies = index.issues(id);
            return copies.isEmpty() ? null : copies.getLast();
        }

        private List<String> childrenOf(final String id) {
            return index.children(id).stream().map(Issue::id).toList();
        }
    }

    /** The highest priority among the open issues of the ids, in their order. */
    private static Optional<Floor> highest(
            final Set<String> ids,
            final java.util.function.Function<String, @Nullable Issue> issues,
            final java.util.function.Predicate<Issue> open) {
        @Nullable String highest = null;
        int best = Integer.MAX_VALUE;
        for (final String id : ids) {
            final Issue issue = issues.apply(id);
            if (issue == null || !open.test(issue)) {
                continue;
            }
            final OptionalInt rank = rank(issue.priority());
            if (rank.isPresent() && rank.getAsInt() < best) {
                best = rank.getAsInt();
                highest = id;
            }
        }
        return highest == null
                ? Optional.empty()
                : Optional.of(new Floor(Story.PRIORITIES.get(best), highest));
    }

    private static Optional<Floor> floor(final Story story, final Index index) {
        return floor(story, index::highest);
    }

    private static Optional<Floor> floor(
            final Story story,
            final java.util.function.Function<List<String>, Optional<Floor>> highest) {
        final OptionalInt own = rank(story.priority());
        if (own.isEmpty()) {
            return Optional.empty();
        }
        return highest.apply(story.issues())
                .filter(floor -> rank(floor.priority()).orElseThrow() < own.getAsInt());
    }

    /** A story's breaches in the rules' order, the one judgment of the board and of one item. */
    private static List<Breach> storyBreaches(
            final Story story,
            final java.util.function.Function<List<String>, Optional<Floor>> highest,
            final Workflow workflow,
            final java.util.function.Function<String, @Nullable Issue> issues,
            final java.util.function.Function<String, List<String>> children) {
        final List<Breach> breaches = new ArrayList<>();
        belowIssue(story, highest).ifPresent(breaches::add);
        if (story.issuesWhole() && Moves.completed(workflow, story.state())) {
            final List<String> open =
                    withSubIssues(story.issues(), children).stream()
                            .filter(id -> notClosed(workflow, issues.apply(id)))
                            .toList();
            if (!open.isEmpty()) {
                breaches.add(
                        new Breach(
                                story.id(),
                                Rule.STORY_FINISHED_OVER_OPEN_ISSUE,
                                over(story.id(), "finished", "issue", open),
                                open));
            }
        }
        return breaches;
    }

    /** An issue's breaches in the rules' order, the one judgment of the board and of one item. */
    private static List<Breach> issueBreaches(
            final Issue issue,
            final boolean inNoStory,
            final Workflow workflow,
            final java.util.function.Function<String, @Nullable Issue> issues,
            final java.util.function.Function<String, List<String>> children) {
        final List<Breach> breaches = new ArrayList<>();
        if (inNoStory
                && workflow.states().indexOf(issue.state()) > 0
                && !workflow.closed().contains(issue.state())) {
            breaches.add(noStory(issue));
        }
        if (Moves.completed(workflow, issue.state())) {
            final List<String> blockers =
                    open(workflow, issues, issue.blockedBy()).stream().map(Issue::id).toList();
            final List<String> named = new ArrayList<>(blockers);
            // One that could not be read is not known to be open, so no breach is made up from it.
            issue.waitsOn().stream()
                    .filter(wait -> Boolean.FALSE.equals(wait.done()))
                    .forEach(wait -> named.add(wait.spoken()));
            if (!named.isEmpty()) {
                breaches.add(
                        new Breach(
                                issue.id(),
                                Rule.ISSUE_FINISHED_OVER_OPEN_BLOCKER,
                                over(issue.id(), "finished", "blocker", named),
                                with(issue, blockers)));
            }
        }
        if (workflow.closed().contains(issue.state())) {
            final List<String> subs =
                    open(workflow, issues, children.apply(issue.id())).stream()
                            .map(Issue::id)
                            .toList();
            if (!subs.isEmpty()) {
                breaches.add(
                        new Breach(
                                issue.id(),
                                Rule.ISSUE_CLOSED_OVER_OPEN_SUB_ISSUE,
                                over(issue.id(), "closed", "sub-issue", subs),
                                with(issue, subs)));
            }
        }
        return breaches;
    }

    /**
     * Whether an issue no story names is known to stand in none: a story whose issues are not all
     * known may name any issue but one whose parent is archived, which stands under that parent.
     */
    private static boolean knownPlace(final Issue issue, final boolean allWhole) {
        return allWhole
                || issue.warnings().stream()
                        .anyMatch(warning -> Warning.PARENT_ARCHIVED.equals(warning.kind()));
    }

    /** Whether the board holds an issue in any state but a closed one, the workflow's or not. */
    private static boolean notClosed(final Workflow workflow, final @Nullable Issue issue) {
        return issue != null && !workflow.closed().contains(issue.state());
    }

    /**
     * Whether an issue in a state holds no story open: it is closed or waits in review, which the
     * story's own close accepts.
     */
    static boolean settled(final Workflow workflow, final String state) {
        return workflow.closed().contains(state) || state.equals(workflow.review());
    }

    /**
     * The issues of the ids that stand in an open state of the workflow, each id once; one the
     * board lacks or whose state the workflow lacks is not known to be open.
     */
    private static List<Issue> open(
            final Workflow workflow,
            final java.util.function.Function<String, @Nullable Issue> issues,
            final java.util.Collection<String> ids) {
        final List<Issue> open = new ArrayList<>();
        for (final String id : new LinkedHashSet<>(ids)) {
            final Issue issue = issues.apply(id);
            if (issue != null
                    && workflow.states().contains(issue.state())
                    && !workflow.closed().contains(issue.state())) {
                open.add(issue);
            }
        }
        return open;
    }

    private static List<String> with(final Issue issue, final List<String> others) {
        final List<String> all = new ArrayList<>(List.of(issue.id()));
        all.addAll(others);
        return all;
    }

    private static String over(
            final String id, final String done, final String kind, final List<String> open) {
        final boolean one = open.size() == 1;
        return id
                + " is "
                + done
                + " while its "
                + kind
                + (one ? " " : "s ")
                + String.join(", ", open)
                + (one ? " is open." : " are open.");
    }

    private static Breach noStory(final Issue issue) {
        return new Breach(
                issue.id(),
                Rule.ISSUE_IN_NO_STORY,
                issue.id() + " stands past the workflow's first state in no story.",
                List.of(issue.id()));
    }

    private static Optional<Breach> belowIssue(
            final Story story,
            final java.util.function.Function<List<String>, Optional<Floor>> highest) {
        return floor(story, highest)
                .map(
                        floor ->
                                new Breach(
                                        story.id(),
                                        Rule.STORY_PRIORITY_BELOW_ISSUE,
                                        story.id()
                                                + " has a lower priority than its open issue "
                                                + floor.issue()
                                                + ".",
                                        List.of(floor.issue())));
    }

    private static Set<String> withSubIssues(
            final List<String> issues, final Map<String, List<String>> children) {
        return withSubIssues(issues, id -> children.getOrDefault(id, List.of()));
    }

    private static Set<String> withSubIssues(
            final List<String> issues,
            final java.util.function.Function<String, List<String>> children) {
        final Set<String> all = new LinkedHashSet<>(issues);
        final ArrayDeque<String> pending = new ArrayDeque<>(issues);
        while (!pending.isEmpty()) {
            for (final String id : children.apply(pending.remove())) {
                if (all.add(id)) {
                    pending.add(id);
                }
            }
        }
        return all;
    }

    private static Map<String, List<String>> children(final Board board) {
        final Map<String, List<String>> children = new HashMap<>();
        for (final Issue issue : board.issues()) {
            final String parent = issue.parent();
            if (parent != null) {
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(issue.id());
            }
        }
        return children;
    }
}
