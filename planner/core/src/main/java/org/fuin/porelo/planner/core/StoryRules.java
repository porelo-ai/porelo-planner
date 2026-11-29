package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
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
        ISSUE_IN_NO_STORY("IssueInNoStory"),
        /**
         * A story's priority is below the highest priority of its issues still to be built: open
         * and, where the workflow gives a story its state, before its review state.
         */
        STORY_PRIORITY_BELOW_ISSUE("StoryPriorityBelowIssue");

        private final String spelled;

        Rule(final String spelled) {
            this.spelled = spelled;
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
     * @param issues the issues the breach names: the open issue a story's priority is below, or the
     *     issue that stands in no story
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
        final Map<String, Issue> issues = new HashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Map<String, List<String>> children = children(board);
        final Optional<StoryState> rule = StoryState.of(workflow, List.of());
        final List<Breach> breaches = new ArrayList<>();
        for (final Story story : board.stories()) {
            belowIssue(story, issues, children, workflow, rule).ifPresent(breaches::add);
        }
        if (board.stories().stream().anyMatch(story -> !story.issuesWhole())) {
            // A story whose issues are not all known may name any issue, so none is in no story.
            return List.copyOf(breaches);
        }
        final Set<String> inStories = inStories(board);
        for (final Issue issue : board.issues()) {
            if (!inStories.contains(issue.id())
                    && workflow.states().indexOf(issue.state()) > 0
                    && !workflow.closed().contains(issue.state())) {
                breaches.add(
                        new Breach(
                                issue.id(),
                                Rule.ISSUE_IN_NO_STORY,
                                issue.id()
                                        + " stands past the workflow's first state in no"
                                        + " story.",
                                List.of(issue.id())));
            }
        }
        return List.copyOf(breaches);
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
        final Workflow workflow = board.workflow();
        final Map<String, Issue> issues = new HashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Map<String, List<String>> children = children(board);
        final Optional<StoryState> rule = StoryState.of(workflow, List.of());
        final Map<String, Floor> floors = new java.util.LinkedHashMap<>();
        for (final Story story : board.stories()) {
            floor(story, issues, children, workflow, rule)
                    .ifPresent(floor -> floors.put(story.id(), floor));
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
        final Workflow workflow = board.workflow();
        final Map<String, Issue> issues = new HashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Map<String, List<String>> children = children(board);
        final Optional<StoryState> rule = StoryState.of(workflow, List.of());
        final Map<String, String> least = new java.util.LinkedHashMap<>();
        for (final Story story : board.stories()) {
            int best = Story.PRIORITIES.size();
            for (final String id : withSubIssues(story.issues(), children)) {
                final Issue issue = issues.get(id);
                if (issue != null && !builtOrClosed(issue, workflow, rule)) {
                    best = Math.min(best, rank(issue.priority()).orElse(best));
                }
            }
            if (best < Story.PRIORITIES.size()) {
                least.put(story.id(), Story.PRIORITIES.get(best));
            }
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
        final Workflow workflow = board.workflow();
        final Optional<StoryState> rule = StoryState.of(workflow, List.of());
        final Map<String, Issue> issues = new HashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Set<String> open = new LinkedHashSet<>();
        board.story(story)
                .ifPresent(
                        held ->
                                withSubIssues(held.issues(), children(board))
                                        .forEach(
                                                id -> {
                                                    final Issue issue = issues.get(id);
                                                    if (issue != null
                                                            && !builtOrClosed(
                                                                    issue, workflow, rule)) {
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
        final Workflow workflow = board.workflow();
        final Optional<StoryState> rule = StoryState.of(workflow, List.of());
        final Map<String, Issue> issues = new HashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        @Nullable String highest = null;
        int best = Integer.MAX_VALUE;
        for (final String id : withSubIssues(issueIds, children(board))) {
            final Issue issue = issues.get(id);
            if (issue == null || builtOrClosed(issue, workflow, rule)) {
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

    /**
     * Whether an issue standing in a state is open before review, so a story follows its priority.
     *
     * @param workflow the workflow
     * @param state the issue's state
     * @return false for a closed state, for review or later, and for a state the workflow lacks
     */
    public static boolean openBeforeReview(final Workflow workflow, final String state) {
        if (!workflow.states().contains(state) || workflow.closed().contains(state)) {
            return false;
        }
        return !StoryState.of(workflow, List.of()).map(r -> r.reviewOrLater(state)).orElse(false);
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
                                                    priced.labels());
                                })
                        .toList(),
                board.issues().stream()
                        .map(
                                issue -> {
                                    final @Nullable String to = issuePriorities.get(issue.id());
                                    return to == null ? issue : issue.withPriority(to);
                                })
                        .toList(),
                board.work(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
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
                board.work(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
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
        before.stories().forEach(story -> was.addAll(openIssues(before, story.id())));
        final Set<String> now = new LinkedHashSet<>();
        after.stories().forEach(story -> now.addAll(openIssues(after, story.id())));
        now.removeAll(was);
        return now;
    }

    /** An issue in review or later is built, and a closed one is done: neither asks for more. */
    private static boolean builtOrClosed(
            final Issue issue, final Workflow workflow, final Optional<StoryState> rule) {
        return workflow.closed().contains(issue.state())
                || rule.map(r -> r.reviewOrLater(issue.state())).orElse(false);
    }

    private static Optional<Floor> floor(
            final Story story,
            final Map<String, Issue> issues,
            final Map<String, List<String>> children,
            final Workflow workflow,
            final Optional<StoryState> rule) {
        final OptionalInt own = rank(story.priority());
        if (own.isEmpty()) {
            return Optional.empty();
        }
        @Nullable String highest = null;
        int best = own.getAsInt();
        for (final String id : withSubIssues(story.issues(), children)) {
            final Issue issue = issues.get(id);
            if (issue == null || builtOrClosed(issue, workflow, rule)) {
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

    private static Optional<Breach> belowIssue(
            final Story story,
            final Map<String, Issue> issues,
            final Map<String, List<String>> children,
            final Workflow workflow,
            final Optional<StoryState> rule) {
        return floor(story, issues, children, workflow, rule)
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
        final Set<String> all = new LinkedHashSet<>(issues);
        final ArrayDeque<String> pending = new ArrayDeque<>(issues);
        while (!pending.isEmpty()) {
            for (final String id : children.getOrDefault(pending.remove(), List.of())) {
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
