package org.fuin.porelo.planner.app;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.ChangedItem;
import org.fuin.porelo.contracts.planner.IssueDetail;
import org.fuin.porelo.contracts.planner.IssueReply;
import org.fuin.porelo.contracts.planner.StoryDetail;
import org.fuin.porelo.contracts.planner.StoryReply;
import org.fuin.porelo.planner.core.MinutesLeft;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;

/**
 * Maps the stories and issues of a board to the contract records, from what the tracker holds
 * alone: what the planner's runs know of them is answered beside the board, never with it.
 */
final class BoardViews {

    static final Pattern WHAT_MUST_BE_TRUE =
            Pattern.compile(
                    "(?m)^\\*\\*What must be true\\.\\*\\*[ \\t]*(.+(?:\\r?\\n(?!\\s*\\n).+)*)");

    private BoardViews() {}

    static List<ChangedItem> changed(final Board board, final List<String> ids) {
        final Map<String, Double> minutes = MinutesLeft.of(board);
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
                        new ChangedItem(id, false, issue(issues.getFirst(), minutes), null, null));
            } else if (!stories.isEmpty()) {
                items.add(
                        new ChangedItem(
                                id,
                                false,
                                null,
                                // A refusal names the item for its version; the row tells its
                                // start.
                                story(board, stories.getFirst(), minutes, least.get(id), null),
                                null));
            } else {
                items.add(
                        new ChangedItem(id, false, null, null, unlistedIssue(unlisted.getFirst())));
            }
        }
        return items;
    }

    static org.fuin.porelo.contracts.planner.UnlistedIssue unlistedIssue(
            final UnlistedIssue issue) {
        return new org.fuin.porelo.contracts.planner.UnlistedIssue(
                issue.version().value(),
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.kind() == UnlistedIssue.Kind.STORY ? "story" : "issue",
                issue.link().toString(),
                issue.author(),
                issue.authorAssociation() == null ? null : issue.authorAssociation());
    }

    static int place(final Board board, final String state) {
        final int place = board.workflow().states().indexOf(state);
        return place < 0 ? Integer.MAX_VALUE : place;
    }

    static StoryReply storyDetail(final Board board, final String checked, final String format) {
        final Story story = found(board, checked);
        return new StoryReply(
                board.revision().value(),
                new StoryDetail(
                        story.version().value(),
                        story.id(),
                        story.shortName(),
                        story.title(),
                        story.state(),
                        closedAt(story),
                        story.priority(),
                        StoryRules.leastPriorities(board).get(story.id()),
                        story.size(),
                        story.labels(),
                        AnswerValues.text(story.link()),
                        issues(board, story, MinutesLeft.of(board)),
                        warnings(
                                story.warnings(),
                                StoryRules.leastPriorities(board).get(story.id())),
                        story.description(),
                        format,
                        AttachmentViews.of(board, story.description())));
    }

    static List<org.fuin.porelo.contracts.planner.Issue> noStory(
            final Board board,
            final Map<String, Double> minutes,
            final java.util.function.Predicate<Issue> selected) {
        final Set<String> assigned = StoryRules.inStories(board);
        return board.issues().stream()
                .filter(issue -> !assigned.contains(issue.id()) && selected.test(issue))
                // A stable state sort keeps the store's priority and rank within each state.
                .sorted(Comparator.comparingInt(issue -> place(board, issue.state())))
                .map(issue -> issue(issue, minutes))
                .toList();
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

    static IssueReply issueDetail(final Board board, final String checked, final String format) {
        final Issue issue =
                board.issue(checked).orElseThrow(() -> new StoreException.NoSuchIssue(checked));
        final org.fuin.porelo.contracts.planner.Issue view = issue(issue, MinutesLeft.of(board));
        return new IssueReply(
                board.revision().value(),
                new IssueDetail(
                        issue.version().value(),
                        issue.id(),
                        issue.shortName(),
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
                        AnswerValues.text(issue.link()),
                        view.worker(),
                        view.warnings(),
                        issue.text(),
                        format,
                        board.issues().stream()
                                .filter(other -> issue.id().equals(other.parent()))
                                .map(Issue::id)
                                .toList(),
                        whatMustBeTrue(issue.text()),
                        AttachmentViews.of(board, issue.text())));
    }

    static Story found(final Board board, final String id) {
        return board.story(id).orElseThrow(() -> new StoreException.NoSuchStory(id));
    }

    /**
     * Answers a story with its issues' minutes left told by the caller.
     *
     * @param minutes the minutes left of the story's issues at least, by id
     * @param preAnalysis what became of the start of its pre-analysis, or null for none
     */
    static org.fuin.porelo.contracts.planner.Story story(
            final Board board,
            final Story story,
            final Map<String, Double> minutes,
            final @Nullable String leastPriority,
            final @Nullable PreAnalysisStart preAnalysis) {
        return new org.fuin.porelo.contracts.planner.Story(
                story.version().value(),
                story.id(),
                story.sortKey(),
                story.shortName(),
                story.title(),
                story.state(),
                closedAt(story),
                story.priority(),
                leastPriority,
                story.size(),
                story.labels(),
                AnswerValues.text(story.link()),
                issues(board, story, minutes),
                warnings(
                        preAnalysis == null
                                ? story.warnings()
                                : java.util.stream.Stream.concat(
                                                story.warnings().stream(),
                                                preAnalysis.warnings().stream())
                                        .toList(),
                        leastPriority),
                preAnalysis == null ? null : preAnalysis.task());
    }

    static @Nullable String closedAt(final Story story) {
        final java.time.Instant at = story.closedAt();
        return at == null ? null : at.toString();
    }

    static List<org.fuin.porelo.contracts.planner.Issue> issues(
            final Board board, final Story story, final Map<String, Double> minutes) {
        final List<org.fuin.porelo.contracts.planner.Issue> issues = new ArrayList<>();
        final BoardIndex index = BoardIndex.of(board);
        for (final String id : story.issues()) {
            // An id on two issues shows each, warned, so neither is hidden.
            index.issues(id).forEach(issue -> issues.add(issue(issue, minutes)));
        }
        for (final String id : below(index, story)) {
            index.issues(id).forEach(issue -> issues.add(issue(issue, minutes)));
        }
        return issues;
    }

    /** The sub-issues below a story's issues, as {@link StoryRules#below} finds them. */
    static Set<String> below(final BoardIndex index, final Story story) {
        return StoryRules.below(index, story);
    }

    /**
     * Answers an issue as the board shows it, with its minutes left read from those given.
     *
     * @param issue the issue
     * @param minutes each issue's minutes left, as {@link MinutesLeft#of(Board)} answers
     * @return the issue's answer
     */
    static org.fuin.porelo.contracts.planner.Issue issue(
            final Issue issue, final Map<String, Double> minutes) {
        return new org.fuin.porelo.contracts.planner.Issue(
                issue.version().value(),
                issue.id(),
                issue.sortKey(),
                issue.shortName(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.stateSince() == null ? null : issue.stateSince().toString(),
                issue.size(),
                issue.priority(),
                issue.labels(),
                number(decimal(minutes.get(issue.id()))),
                issue.blockedBy(),
                waits(issue),
                issue.parent(),
                AnswerValues.text(issue.link()),
                issue.worker().name(),
                warnings(issue.warnings()));
    }

    /**
     * Answers an item's warnings as the board shows them, each saying whether it holds the item
     * back.
     *
     * @param warnings the store's warnings on the item
     * @return them, in order
     */
    static List<org.fuin.porelo.contracts.planner.ItemWarning> warnings(
            final List<org.fuin.porelo.planner.store.Warning> warnings) {
        return warnings(warnings, null);
    }

    /**
     * Answers a story's warnings, a correction of its priority offering no choice below the least
     * priority its open issues allow.
     *
     * @param warnings the store's warnings on the story
     * @param least the lowest priority the story may be set to, or null for none
     * @return them, in order
     */
    static List<org.fuin.porelo.contracts.planner.ItemWarning> warnings(
            final List<org.fuin.porelo.planner.store.Warning> warnings,
            final @Nullable String least) {
        return warnings.stream()
                .map(
                        warning ->
                                new org.fuin.porelo.contracts.planner.ItemWarning(
                                        warning.kind(),
                                        warning.text(),
                                        warning.holdsWork(),
                                        warning.holdsChange(),
                                        correction(warning.correction(), least)))
                .toList();
    }

    private static org.fuin.porelo.contracts.planner.@Nullable Correction correction(
            final org.fuin.porelo.planner.store.@Nullable Correction correction,
            final @Nullable String least) {
        if (correction == null) {
            return null;
        }
        final java.util.OptionalInt floor = org.fuin.porelo.planner.core.StoryRules.rank(least);
        final boolean narrow =
                floor.isPresent()
                        && org.fuin.porelo.planner.store.Correction.PRIORITY.equals(
                                correction.kind());
        return new org.fuin.porelo.contracts.planner.Correction(
                correction.kind(),
                narrow
                        ? correction.choices().stream()
                                .filter(
                                        choice ->
                                                org.fuin.porelo.planner.core.StoryRules.rank(choice)
                                                                .orElse(0)
                                                        <= floor.getAsInt())
                                .toList()
                        : correction.choices());
    }

    /**
     * What an issue waits on outside the board, as the answer carries it.
     *
     * @param issue the issue
     * @return its waits, in the store's order
     */
    static List<org.fuin.porelo.contracts.planner.Wait> waits(final Issue issue) {
        return issue.waitsOn().stream()
                .map(
                        wait ->
                                new org.fuin.porelo.contracts.planner.Wait(
                                        wait.reference(),
                                        wait.done(),
                                        AnswerValues.text(wait.link())))
                .toList();
    }

    /**
     * Minutes as the answer carries them, rounded to one decimal, or null.
     *
     * @param minutes the minutes, or null
     * @return the number, or null
     */
    private static @Nullable Double number(final @Nullable BigDecimal decimal) {
        return decimal == null ? null : decimal.doubleValue();
    }

    static @Nullable BigDecimal decimal(final @Nullable Double minutes) {
        return minutes == null
                ? null
                : BigDecimal.valueOf(minutes).setScale(1, RoundingMode.HALF_UP);
    }
}
