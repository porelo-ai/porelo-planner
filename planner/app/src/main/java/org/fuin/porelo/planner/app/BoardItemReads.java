package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.IssueList;
import org.fuin.porelo.planner.app.answers.IssueReply;
import org.fuin.porelo.planner.app.answers.ItemRefreshed;
import org.fuin.porelo.planner.app.answers.StoryReply;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.MinutesLeft;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.springframework.stereotype.Service;

/** Reads the stories and issues of a project's held board without HTTP. */
@Service
public class BoardItemReads {

    private final BoardProjects projects;

    /**
     * Makes the reads.
     *
     * @param projects the projects the planner plans
     */
    public BoardItemReads(final BoardProjects projects) {
        this.projects = projects;
    }

    /** The stories and their board for HTTP pagination against the same revision. */
    public record Stories(
            Board board,
            List<org.fuin.porelo.planner.store.Story> stories,
            java.util.function.Function<
                            org.fuin.porelo.planner.store.Story,
                            org.fuin.porelo.planner.app.answers.Story>
                    mapped) {}

    /** The unassigned issues and their board for HTTP pagination. */
    public record Issues(Board board, List<org.fuin.porelo.planner.app.answers.Issue> issues) {}

    /** Answers the workflow and the store's supported features. */
    public org.fuin.porelo.planner.app.answers.Workflow workflow(final String project) {
        final PlanningStore store = projects.store(project);
        final Board board = store.board();
        return BoardAnswers.workflowOf(
                board,
                store.keepsReasons(),
                store.tracker(),
                BoardAnswers.Freshness.of(store, board));
    }

    /**
     * Reads the store's release selection without involving live work or a store's format.
     *
     * @param project the checked project name
     * @param after the excluded UTC day
     * @return the completed stories in release order
     */
    public List<org.fuin.porelo.planner.app.answers.FinishedStory> finishedStories(
            final String project, final java.time.LocalDate after) {
        final List<org.fuin.porelo.planner.store.FinishedStory> stories;
        try {
            stories = projects.store(project).finishedStories(after);
        } catch (final UnsupportedOperationException unsupported) {
            throw WorkRefusal.notOffered(
                    project, "This store cannot provide every completed story's close time.");
        }
        return stories.stream()
                .map(
                        story ->
                                new org.fuin.porelo.planner.app.answers.FinishedStory(
                                        story.id(),
                                        story.title(),
                                        story.link(),
                                        story.closedAt().toString()))
                .toList();
    }

    /** Reads the selected stories from one board. */
    public Stories stories(final String project, final AgentReads.Filters filters) {
        final Board board = projects.store(project).board();
        final Map<String, Double> minutes = MinutesLeft.of(board);
        final Map<String, String> least = StoryRules.leastPriorities(board);
        // Only the stories a page takes are mapped, never the whole list.
        return new Stories(
                board,
                board.stories().stream().filter(story -> filters.matches(board, story)).toList(),
                story -> BoardViews.story(board, story, minutes, least.get(story.id())));
    }

    /** Reads a story's details. */
    public StoryReply story(final String project, final String story) {
        final BoardProjects.Given given = projects.given(project);
        final String format = given.store().textFormat().name();
        return BoardViews.storyDetail(given.saves().boardOf(story), story, format);
    }

    /** Reads exactly the issues of one story. */
    public IssueList storyIssues(final String project, final String story) {
        final Board board = projects.given(project).saves().boardOf(story);
        return new IssueList(
                board.revision().value(),
                BoardViews.issues(board, BoardViews.found(board, story), MinutesLeft.of(board)),
                null);
    }

    /** Reads selected issues that belong to no story. */
    public Issues issues(final String project, final AgentReads.Filters filters) {
        final Board board = projects.store(project).board();
        return new Issues(
                board, BoardViews.noStory(board, MinutesLeft.of(board), filters::matches));
    }

    /** Reads an issue's details. */
    public IssueReply issue(final String project, final String issue) {
        final PlanningStore store = projects.store(project);
        return BoardViews.issueDetail(store.board(), issue, store.textFormat().name());
    }

    /**
     * Reads an item as {@link #story} or {@link #issue} does, after its refresh from the tracker.
     *
     * @param project the project's name
     * @param item the story's or the issue's id
     * @return the item as the board holds it now
     */
    public ItemRefreshed refreshed(final String project, final String item) {
        final PlanningStore store = projects.store(project);
        final String format = store.textFormat().name();
        final Board board = store.board();
        if (board.story(item).isPresent()) {
            return new ItemRefreshed(
                    board.revision().value(),
                    BoardViews.storyDetail(board, item, format).story(),
                    null);
        }
        return new ItemRefreshed(
                board.revision().value(),
                null,
                BoardViews.issueDetail(board, item, format).issue());
    }
}
