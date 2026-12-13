package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.app.answers.IssueDetail;
import org.fuin.porelo.planner.app.answers.IssueReply;
import org.fuin.porelo.planner.app.answers.OpenCount;
import org.fuin.porelo.planner.app.answers.Phase;
import org.fuin.porelo.planner.app.answers.RuleBreach;
import org.fuin.porelo.planner.app.answers.State;
import org.fuin.porelo.planner.app.answers.StoryDetail;
import org.fuin.porelo.planner.app.answers.StoryReply;
import org.fuin.porelo.planner.app.answers.Tracker;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRules;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;

/** Maps board and run snapshots to the contract records without HTTP. */
final class WorkViews {
    static final Pattern WHAT_MUST_BE_TRUE =
            Pattern.compile(
                    "(?m)^\\*\\*What must be true\\.\\*\\*[ \\t]*(.+(?:\\r?\\n(?!\\s*\\n).+)*)");

    private WorkViews() {}

    static Tracker tracker(final org.fuin.porelo.planner.store.Tracker tracker) {
        return new Tracker(
                switch (tracker.kind()) {
                    case GITHUB -> Tracker.KindEnum.GITHUB;
                    case LOCAL -> Tracker.KindEnum.LOCAL;
                },
                tracker.items(),
                tracker.defaultItems());
    }

    /**
     * How current a board answered is: when its source confirmed it, and why the last look at the
     * source failed.
     *
     * @param confirmedAt when the source confirmed the board, or null while it is an unconfirmed
     *     picture
     * @param lookFailure why the last look failed, or null after one that answered
     */
    record Freshness(
            java.time.@org.jspecify.annotations.Nullable Instant confirmedAt,
            org.fuin.porelo.planner.app.answers.@org.jspecify.annotations.Nullable LookFailure
                    lookFailure) {

        /**
         * What a store says of a board it answered.
         *
         * @param store the store
         * @param board the board
         * @return its freshness
         */
        static Freshness of(
                final org.fuin.porelo.planner.store.PlanningStore store, final Board board) {
            return new Freshness(
                    store.confirmedAt(board).orElse(null),
                    store.lookFailure().map(Freshness::answer).orElse(null));
        }

        private static org.fuin.porelo.planner.app.answers.LookFailure answer(
                final org.fuin.porelo.planner.store.LookFailure failure) {
            return new org.fuin.porelo.planner.app.answers.LookFailure(
                    switch (failure.kind()) {
                        case RATE_LIMITED ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum
                                        .RATE_LIMITED;
                        case UNREACHABLE ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum
                                        .UNREACHABLE;
                        case REFUSED ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum.REFUSED;
                    },
                    failure.message().length() > MESSAGE
                            ? failure.message().substring(0, MESSAGE)
                            : failure.message(),
                    failure.retryAt() == null ? null : failure.retryAt().toString());
        }
    }

    /** The longest message of a failed look the contract lets through. */
    private static final int MESSAGE = 1000;

    static org.fuin.porelo.planner.app.answers.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness) {
        return workflowOf(board, reasons, tracker, freshness, Installation.Fact.full());
    }

    /** Maps the project's workflow and installation without a plan read. */
    static org.fuin.porelo.planner.app.answers.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness,
            final Installation.Fact installation) {
        final Workflow workflow = board.workflow();
        final WorkRules.Checked checked = WorkRules.check(workflow, board.work());
        final List<org.fuin.porelo.planner.app.answers.WorkRule> work = new ArrayList<>();
        checked.rules().forEach((state, rule) -> work.add(rule(state, rule)));
        return new org.fuin.porelo.planner.app.answers.Workflow(
                board.revision().value(),
                freshness.confirmedAt() == null ? null : freshness.confirmedAt().toString(),
                freshness.lookFailure(),
                tracker(tracker),
                workflow.states().stream()
                        .map(
                                state ->
                                        new State(
                                                state,
                                                State.KindEnum.fromValue(
                                                        kind(workflow, checked, state)),
                                                workflow.measured().contains(state),
                                                workflow.boxes().get(state)))
                        .toList(),
                workflow.phases().stream()
                        .map(phase -> new Phase(phase.name(), phase.states()))
                        .toList(),
                work,
                Stream.concat(board.faults().stream(), checked.faults().stream()).toList(),
                reasons,
                installation(installation));
    }

    /** Maps the port's fact without treating an unreadable installation as a kind. */
    static org.fuin.porelo.planner.app.answers.Installation installation(
            final Installation.Fact fact) {
        return new org.fuin.porelo.planner.app.answers.Installation(
                org.fuin.porelo.planner.app.answers.Installation.KindEnum.fromValue(
                        fact.kind().name()),
                fact.step(),
                fact.command(),
                fact.reason());
    }

    static org.fuin.porelo.planner.app.answers.Board boardOf(
            final TaskHelds.Counts held,
            final Board board,
            final Snapshot snapshot,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final @Nullable String plan,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed) {
        return boardOf(
                held,
                board,
                snapshot,
                reasons,
                tracker,
                freshness,
                pendingSaves,
                plan,
                placed,
                new OpenWork.Counter(board),
                Installation.Fact.full());
    }

    /**
     * Maps a whole board with the open work its counter counts.
     *
     * @param counter the board's counter, which the caller may read on after
     */
    static org.fuin.porelo.planner.app.answers.Board boardOf(
            final TaskHelds.Counts held,
            final Board board,
            final Snapshot snapshot,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final @Nullable String plan,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed,
            final OpenWork.Counter counter,
            final Installation.Fact installation) {
        final Map<String, String> least = StoryRules.leastPriorities(board);
        return board(
                workflowOf(board, reasons, tracker, freshness, installation),
                board,
                reasons,
                board.stories().stream()
                        .map(
                                story ->
                                        story(
                                                held,
                                                placed,
                                                board,
                                                story,
                                                snapshot,
                                                counter,
                                                least.get(story.id())))
                        .toList(),
                board.unlisted().stream().map(WorkViews::unlistedIssue).toList(),
                open(counter.board()),
                StoryRules.of(board).stream().map(WorkViews::ruleBreach).toList(),
                pendingSaves,
                noStory(board, snapshot, counter.minutes(), issue -> true),
                plan);
    }

    /**
     * The board answer of a board's parts mapped: what the board itself carries beside its rows is
     * mapped here, the rows are given.
     */
    static org.fuin.porelo.planner.app.answers.Board board(
            final org.fuin.porelo.planner.app.answers.Workflow workflow,
            final Board board,
            final boolean reasons,
            final List<org.fuin.porelo.planner.app.answers.Story> stories,
            final List<org.fuin.porelo.planner.app.answers.UnlistedIssue> unlisted,
            final org.fuin.porelo.planner.app.answers.OpenWork open,
            final List<RuleBreach> rules,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final List<org.fuin.porelo.planner.app.answers.Issue> noStory,
            final @Nullable String plan) {
        return new org.fuin.porelo.planner.app.answers.Board(
                workflow.revision(),
                workflow.confirmedAt(),
                workflow.lookFailure(),
                workflow.tracker(),
                board.faults().contains(StoreException.VaultLocked.FAULT) ? Boolean.TRUE : null,
                board.names(),
                board.repositoryWarnings().stream().map(WorkViews::repositoryWarning).toList(),
                workflow.states(),
                workflow.phases(),
                workflow.work(),
                workflow.faults(),
                reasons,
                stories,
                unlisted,
                open,
                rules,
                pendingSaves,
                noStory,
                plan,
                workflow.installation());
    }

    /** A breach of the stories' rules as the board answer carries it. */
    static RuleBreach ruleBreach(final StoryRules.Breach breach) {
        return new RuleBreach(
                breach.item(),
                RuleBreach.RuleEnum.fromValue(breach.rule().spelled()),
                breach.words());
    }

    static List<ChangedItem> changed(
            final TaskHelds.Counts counts, final WorkRun work, final List<String> ids) {
        return work.view(
                (board, snapshot) -> {
                    final OpenWork.Counter counter = new OpenWork.Counter(board);
                    final Map<String, String> least = StoryRules.leastPriorities(board);
                    final List<ChangedItem> items = new ArrayList<>();
                    final BoardIndex index = BoardIndex.of(board);
                    for (final String id : ids) {
                        final List<Issue> issues = index.issues(id);
                        final List<Story> stories = index.storiesById(id);
                        final List<UnlistedIssue> unlisted =
                                board.unlisted().stream().filter(u -> u.id().equals(id)).toList();
                        final int held = issues.size() + stories.size() + unlisted.size();
                        if (held != 1) {
                            items.add(new ChangedItem(id, true, null, null, null));
                        } else if (!issues.isEmpty()) {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            issue(board, issues.getFirst(), snapshot),
                                            null,
                                            null));
                        } else if (!stories.isEmpty()) {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            null,
                                            story(
                                                    counts,
                                                    List.of(),
                                                    board,
                                                    stories.getFirst(),
                                                    snapshot,
                                                    counter,
                                                    least.get(id)),
                                            null));
                        } else {
                            items.add(
                                    new ChangedItem(
                                            id,
                                            false,
                                            null,
                                            null,
                                            unlistedIssue(unlisted.getFirst())));
                        }
                    }
                    return items;
                });
    }

    static org.fuin.porelo.planner.app.answers.UnlistedIssue unlistedIssue(
            final UnlistedIssue issue) {
        return new org.fuin.porelo.planner.app.answers.UnlistedIssue(
                issue.version().value(),
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.kind() == UnlistedIssue.Kind.STORY ? "story" : "issue",
                issue.link(),
                issue.author(),
                issue.authorAssociation() == null
                        ? null
                        : org.fuin.porelo.planner.app.answers.UnlistedIssue.AuthorAssociationEnum
                                .fromValue(issue.authorAssociation()));
    }

    static StoryReply storyDetail(
            final TaskHelds.Counts held,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed,
            final Board board,
            final Snapshot snapshot,
            final String checked,
            final String format) {
        final Story story = found(board, checked);
        final OpenWork.Counter counter = new OpenWork.Counter(board);
        return new StoryReply(
                board.revision().value(),
                new StoryDetail(
                        story.version().value(),
                        story.id(),
                        story.title(),
                        story.state(),
                        closedAt(story),
                        story.priority(),
                        StoryRules.leastPriorities(board).get(story.id()),
                        story.size(),
                        story.labels(),
                        story.link(),
                        issues(board, story, snapshot, counter.minutes()),
                        WorkAnswers.grouped(
                                WorkAnswers.grouped(
                                        WorkAnswers.work(
                                                board, snapshot.runs().get(story.id()), held),
                                        snapshot.runs().get(story.id()),
                                        placed),
                                snapshot.runs().get(story.id()),
                                placed),
                        storyOpen(counter.story(story)),
                        WorkAnswers.warnings(
                                story.warnings(),
                                StoryRules.leastPriorities(board).get(story.id())),
                        story.description(),
                        format));
    }

    static List<org.fuin.porelo.planner.app.answers.Issue> noStory(
            final Board board,
            final Snapshot snapshot,
            final Map<String, Double> minutes,
            final java.util.function.Predicate<Issue> selected) {
        final Set<String> assigned = StoryRules.inStories(board);
        return board.issues().stream()
                .filter(issue -> !assigned.contains(issue.id()) && selected.test(issue))
                // A stable state sort keeps the store's priority and rank within each state.
                .sorted(Comparator.comparingInt(issue -> place(board, issue.state())))
                .map(issue -> WorkAnswers.issue(board, issue, snapshot, minutes))
                .toList();
    }

    static int place(final Board board, final String state) {
        final int place = board.workflow().states().indexOf(state);
        return place < 0 ? Integer.MAX_VALUE : place;
    }

    static @Nullable String whatMustBeTrue(final String text) {
        final Matcher lead = WHAT_MUST_BE_TRUE.matcher(text);
        if (lead.find()) {
            return lead.group(1).strip();
        }
        try {
            return BodySections.read(text)
                    .section(BodySections.WHAT_MUST_BE_TRUE_SECTION)
                    .orElse(null);
        } catch (final IllegalArgumentException e) {
            // A text longer than any body a tracker holds has no section to read.
            return null;
        }
    }

    static IssueReply issueDetail(
            final Board board, final Snapshot snapshot, final String checked, final String format) {
        final Issue issue =
                board.issue(checked).orElseThrow(() -> new StoreException.NoSuchIssue(checked));
        final org.fuin.porelo.planner.app.answers.Issue view = issue(board, issue, snapshot);
        return new IssueReply(
                board.revision().value(),
                new IssueDetail(
                        issue.version().value(),
                        issue.id(),
                        issue.repository(),
                        issue.title(),
                        issue.state(),
                        view.stateSince(),
                        issue.size(),
                        issue.priority(),
                        issue.labels(),
                        view.minutesLeft(),
                        issue.blockedBy(),
                        view.waitsOn(),
                        issue.parent(),
                        issue.link(),
                        view.worker(),
                        view.rounds(),
                        view.roundsMost(),
                        view.atWork(),
                        view.needsYou(),
                        view.readingStopped(),
                        view.noRunHere(),
                        IssueDetail.AttentionEnum.fromValue(view.attention().getValue()),
                        view.findings(),
                        view.warnings(),
                        issue.text(),
                        format,
                        board.issues().stream()
                                .filter(other -> issue.id().equals(other.parent()))
                                .map(Issue::id)
                                .toList(),
                        whatMustBeTrue(issue.text())));
    }

    static Story found(final Board board, final String id) {
        return board.story(id).orElseThrow(() -> new StoreException.NoSuchStory(id));
    }

    static String kind(
            final Workflow workflow, final WorkRules.Checked checked, final String state) {
        if (workflow.closed().contains(state)) {
            return "CLOSED";
        }
        return checked.rules().containsKey(state) ? "WORKING" : "WAITING";
    }

    static org.fuin.porelo.planner.app.answers.WorkRule rule(
            final String state, final WorkRule rule) {
        return new org.fuin.porelo.planner.app.answers.WorkRule(
                state,
                rule.from(),
                rule.done(),
                rule.then(),
                rule.blocked(),
                org.fuin.porelo.planner.app.answers.WorkRule.PerEnum.fromValue(
                        rule.per().name().toLowerCase(Locale.ROOT)),
                rule.modes(),
                rule.order(),
                rule.models());
    }

    static org.fuin.porelo.planner.app.answers.Story story(
            final TaskHelds.Counts held,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed,
            final Board board,
            final Story story,
            final Snapshot snapshot,
            final OpenWork.Counter counter,
            final @Nullable String leastPriority) {
        return story(
                held,
                placed,
                board,
                story,
                snapshot,
                counter.minutes(),
                counter.story(story),
                leastPriority);
    }

    /**
     * Answers a story with its open work and its issues' minutes counted by the caller.
     *
     * @param minutes the minutes left of the story's issues at least, by id
     * @param open the story's open work, or null where it cannot be counted
     */
    static org.fuin.porelo.planner.app.answers.Story story(
            final TaskHelds.Counts held,
            final List<org.fuin.porelo.planner.core.plan.Placement> placed,
            final Board board,
            final Story story,
            final Snapshot snapshot,
            final Map<String, Double> minutes,
            final @Nullable OpenWork open,
            final @Nullable String leastPriority) {
        return new org.fuin.porelo.planner.app.answers.Story(
                story.version().value(),
                story.id(),
                story.title(),
                story.state(),
                closedAt(story),
                story.priority(),
                leastPriority,
                story.size(),
                story.labels(),
                story.link(),
                issues(board, story, snapshot, minutes),
                WorkAnswers.work(board, snapshot.runs().get(story.id()), held),
                storyOpen(open),
                WorkAnswers.warnings(story.warnings(), leastPriority));
    }

    static @Nullable String closedAt(final Story story) {
        final java.time.Instant at = story.closedAt();
        return at == null ? null : at.toString();
    }

    static org.fuin.porelo.planner.app.answers.@Nullable OpenWork storyOpen(
            final @Nullable OpenWork open) {
        return open == null ? null : open(open);
    }

    static org.fuin.porelo.planner.app.answers.OpenWork open(final OpenWork open) {
        return new org.fuin.porelo.planner.app.answers.OpenWork(
                open.states().stream().map(WorkViews::count).toList(),
                open.blocked(),
                open.sizes().stream().map(WorkViews::count).toList(),
                open.unsized(),
                open.left(),
                WorkAnswers.decimal(open.minutes()),
                open.unestimated(),
                open.review());
    }

    static OpenCount count(final OpenWork.Count count) {
        return new OpenCount(count.name(), count.issues());
    }

    static List<org.fuin.porelo.planner.app.answers.Issue> issues(
            final Board board,
            final Story story,
            final Snapshot snapshot,
            final Map<String, Double> minutes) {
        final List<org.fuin.porelo.planner.app.answers.Issue> issues = new ArrayList<>();
        final BoardIndex index = BoardIndex.of(board);
        for (final String id : story.issues()) {
            // An id on two issues shows each, warned, so neither is hidden.
            index.issues(id)
                    .forEach(
                            issue ->
                                    issues.add(WorkAnswers.issue(board, issue, snapshot, minutes)));
        }
        for (final String id : below(index, story)) {
            index.issues(id)
                    .forEach(
                            issue ->
                                    issues.add(WorkAnswers.issue(board, issue, snapshot, minutes)));
        }
        return issues;
    }

    /** The sub-issues below a story's issues, as {@link StoryRules#below} finds them. */
    static Set<String> below(final BoardIndex index, final Story story) {
        return StoryRules.below(index, story);
    }

    static org.fuin.porelo.planner.app.answers.Issue issue(
            final Board board, final Issue issue, final Snapshot snapshot) {
        return WorkAnswers.issue(board, issue, snapshot);
    }

    static org.fuin.porelo.planner.app.answers.RepositoryWarning repositoryWarning(
            final RepositoryWarning warning) {
        final org.fuin.porelo.planner.store.@Nullable Correction correction = warning.correction();
        return new org.fuin.porelo.planner.app.answers.RepositoryWarning(
                warning.repository(),
                warning.kind(),
                warning.missing(),
                warning.defaults(),
                warning.differing(),
                correction == null
                        ? null
                        : new org.fuin.porelo.planner.app.answers.Correction(
                                correction.kind(), correction.choices()));
    }
}
