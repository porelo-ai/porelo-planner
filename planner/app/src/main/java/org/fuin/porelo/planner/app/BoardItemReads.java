package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.planner.IssueList;
import org.fuin.porelo.contracts.planner.IssueReply;
import org.fuin.porelo.contracts.planner.ItemRefreshed;
import org.fuin.porelo.contracts.planner.StoryReply;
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

    private final PreAnalyses preAnalyses;

    /**
     * Makes the reads.
     *
     * @param projects the projects the planner plans
     * @param preAnalyses tells what became of the starts of the stories' pre-analyses
     */
    BoardItemReads(final BoardProjects projects, final PreAnalyses preAnalyses) {
        this.projects = projects;
        this.preAnalyses = preAnalyses;
    }

    /** Tells what became of the start of each pre-analysis on a project's board, by story. */
    @FunctionalInterface
    interface PreAnalyses {

        /**
         * Tells them for one board.
         *
         * @param project the project's checked name
         * @param board the board
         * @return what became of each start, by its story's id
         */
        Map<String, PreAnalysisStart> preAnalysisStarts(String project, Board board);
    }

    /** The stories and their board for HTTP pagination against the same revision. */
    public record Stories(
            Board board,
            List<org.fuin.porelo.planner.store.Story> stories,
            java.util.function.Function<
                            org.fuin.porelo.planner.store.Story,
                            org.fuin.porelo.contracts.planner.Story>
                    mapped) {}

    /** The unassigned issues and their board for HTTP pagination. */
    public record Issues(Board board, List<org.fuin.porelo.contracts.planner.Issue> issues) {}

    /** Answers the workflow and the store's supported features. */
    public org.fuin.porelo.contracts.planner.Workflow workflow(final String project) {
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
    public List<org.fuin.porelo.contracts.planner.FinishedStory> finishedStories(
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
                                new org.fuin.porelo.contracts.planner.FinishedStory(
                                        story.id(),
                                        story.title(),
                                        AnswerValues.text(story.link()),
                                        story.closedAt().toString()))
                .toList();
    }

    /** Reads the selected stories from one board. */
    public Stories stories(final String project, final AgentReads.Filters filters) {
        final Board board = projects.store(project).board();
        final Map<String, Double> minutes = MinutesLeft.of(board);
        final Map<String, String> least = StoryRules.leastPriorities(board);
        final Map<String, PreAnalysisStart> starts = preAnalyses.preAnalysisStarts(project, board);
        // Only the stories a page takes are mapped, never the whole list.
        return new Stories(
                board,
                board.stories().stream().filter(story -> filters.matches(board, story)).toList(),
                story ->
                        BoardViews.story(
                                board,
                                story,
                                minutes,
                                least.get(story.id()),
                                starts.get(story.id())));
    }

    /** Reads a story's details. */
    public StoryReply story(final String project, final String story) {
        final BoardProjects.Given given = projects.given(project);
        final String format = given.store().textFormat().name();
        return BoardViews.storyDetail(given.store().board(), story, format);
    }

    /** Reads exactly the issues of one story. */
    public IssueList storyIssues(final String project, final String story) {
        final Board board = projects.store(project).board();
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
