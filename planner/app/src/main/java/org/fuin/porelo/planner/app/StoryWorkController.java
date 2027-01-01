package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.fuin.porelo.contracts.planner.AssistantStart;
import org.fuin.porelo.contracts.planner.AssistantStarted;
import org.fuin.porelo.contracts.planner.IssueWorkReply;
import org.fuin.porelo.contracts.planner.MovesOverWork;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.contracts.planner.ReadingReply;
import org.fuin.porelo.contracts.planner.StoryWorkOrder;
import org.fuin.porelo.contracts.planner.StoryWorkProposal;
import org.fuin.porelo.contracts.planner.StoryWorkProposalRequest;
import org.fuin.porelo.contracts.planner.StoryWorkReply;
import org.fuin.porelo.contracts.planner.TaskEventReply;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Ids;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the runs' operations as the contract describes them: what is offered and started for a
 * story, the person's assistant or a reading, and what its tasks report.
 */
@RestController
public class StoryWorkController {

    private final BoardService boardService;

    private final WorkService work;

    /**
     * Makes the controller.
     *
     * @param boardService writes the person's findings a start names
     * @param work the runs' use cases
     */
    public StoryWorkController(final BoardService boardService, final WorkService work) {
        this.boardService = boardService;
        this.work = work;
    }

    /**
     * Answers what the project's file lacks for the person's assistant, the newest one's start, and
     * the project's own words for a pre-analysis.
     */
    @GetMapping("/projects/{project}/assistant")
    public AssistantStart getAssistantStart(@PathVariable("project") final String project) {
        final String checked = BoardController.name(project);
        return new AssistantStart(
                work.assistantLines(checked),
                work.lastAssistant(checked),
                work.preAnalysisWords(checked));
    }

    /**
     * Starts the person's assistant, one task over every repository of the project that changes the
     * board by the planner's operations; the start itself saves and announces nothing, but for one
     * asked for a story without issues, which it first moves into its pre-analysis.
     */
    @PostMapping("/projects/{project}/assistant")
    public AssistantStarted startAssistant(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final PlanRequests.AssistantAsked asked =
                PlanRequests.assistant(SentBody.of(request, SentBody.MOST));
        final String story = asked.story();
        final Basis seen = asked.seen();
        return work.startAssistant(
                name,
                asked.words(),
                asked.confirm(),
                asked.agent(),
                asked.model(),
                story == null || seen == null
                        ? null
                        : new WorkService.ForStory(
                                BoardController.storyId(name, story),
                                seen,
                                new PreAnalysisMoves(boardService)));
    }

    /** Answers the project's sound work rules and what could not be read of them. */
    @GetMapping("/projects/{project}/work/rules")
    public org.fuin.porelo.contracts.planner.WorkRules getWorkRules(
            @PathVariable("project") final String project) {
        return work.workRules(BoardController.name(project));
    }

    /** Computes the proposal from one board without starting or recording work. */
    @PostMapping("/projects/{project}/stories/{story}/proposal")
    public StoryWorkProposal proposeStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String id,
            final HttpServletRequest request) {
        final String checked = BoardController.storyId(project, id);
        final StoryWorkProposalRequest body =
                PlanRequests.proposal(SentBody.of(request, SentBody.MOST));
        return work.proposeStoryWork(BoardController.name(project), checked, body);
    }

    /**
     * Answers the validated offers and what became of their starts, leaving board state and
     * revision alone.
     */
    @PostMapping("/projects/{project}/stories/{story}/work")
    public StoryWorkOrder orderStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String id,
            final HttpServletRequest request) {
        final String checked = BoardController.storyId(project, id);
        final SentBody sent = SentBody.of(request, SentBody.MOST);
        return work.orderStoryWork(
                BoardController.name(project),
                checked,
                () -> {
                    final WorkService.StartBody body = PlanRequests.startBody(sent);
                    if (!project.equals(body.request().project())
                            || !checked.equals(body.request().story())) {
                        throw WorkRefusal.invalidSettings();
                    }
                    return body;
                },
                (given, named, issue, seen, edit) ->
                        // The person wrote the findings in the start's own field, which confirms
                        // them.
                        boardService.setText(given.board(), named, issue, seen, edit, true));
    }

    /** Records a report against its saved offer and answers still-valid next Start arguments. */
    @PostMapping("/projects/{project}/tasks/{task}/events")
    public TaskEventReply taskEvent(
            @PathVariable("project") final String project,
            @PathVariable("task") final String task,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        final Report report = PlanRequests.event(SentBody.of(request, 131072));
        WorkInputs.checkedReport(task, report);
        // An end waits for the result Porelo holds, which the planner takes itself first.
        if ((report.event() == Event.ENDED || report.event() == Event.STOPPED)
                && work.resultAwaited(name, report.offer())) {
            throw WorkRefusal.eventConflict(
                    task,
                    report.event().name(),
                    "The planner takes this task's end after it has taken the task's result.");
        }
        return work.taskEvent(name, task, report);
    }

    /** Reads every run of the project at work or asking the person, in one answer. */
    @GetMapping("/projects/{project}/work")
    public ProjectWorkReply getProjectWork(@PathVariable("project") final String project) {
        return work.getProjectWork(BoardController.name(project));
    }

    /** Reads the current run, preserving null when no local record exists. */
    @GetMapping("/projects/{project}/stories/{story}/work")
    public StoryWorkReply getStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story) {
        final String checked = BoardController.storyId(project, story);
        return work.getStoryWork(BoardController.name(project), checked);
    }

    /** Reads what the runs know of one issue, for an issue without work a record of nothing. */
    @GetMapping("/projects/{project}/issues/{issue}/work")
    public IssueWorkReply getIssueWork(
            @PathVariable("project") final String project,
            @PathVariable("issue") final String issue) {
        final String checked = BoardController.checked(project, () -> Ids.issue(issue), "issue");
        return work.getIssueWork(BoardController.name(project), checked);
    }

    /** Answers which runs work on what a batch of moves touches, for the question before it. */
    @PostMapping(
            path = "/projects/{project}/work/moves",
            consumes = {SentBody.JSON, SentBody.JSON_OF_A_KIND})
    public MovesOverWork movesOverWork(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        return work.movesOverWork(name, BoardController.previewed(name, request));
    }

    /**
     * Cancels follow-ups and stops the run's tasks; a stop made for moves is refused as their save
     * would be.
     */
    @PostMapping("/projects/{project}/stories/{story}/work/stop")
    public StoryWorkReply stopStoryWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story,
            final HttpServletRequest request) {
        final String checked = BoardController.storyId(project, story);
        final String name = BoardController.name(project);
        final PlanRequests.Stop asked = PlanRequests.stop(request);
        if (asked.move() == null) {
            return work.stopStoryWork(name, checked, asked.shown(), given -> Set.of());
        }
        final MoveService.Batch batch = BoardController.batch(name, asked.move());
        return work.stopStoryWork(
                name,
                checked,
                asked.shown(),
                given -> boardService.judged(name, given.board(), batch));
    }

    /** Has the story's run save a task's refused end again. */
    @PostMapping("/projects/{project}/stories/{story}/work/resave")
    public StoryWorkReply resaveWork(
            @PathVariable("project") final String project,
            @PathVariable("story") final String story,
            final HttpServletRequest request) {
        final String checked = BoardController.storyId(project, story);
        return work.resaveWork(
                BoardController.name(project),
                checked,
                PlanRequests.save(project, SentBody.of(request, SentBody.MOST)));
    }

    /** Applies a choice to the exact stopped reading the window saw. */
    @PostMapping("/projects/{project}/issues/{issue}/reading")
    public ReadingReply chooseReading(
            @PathVariable("project") final String project,
            @PathVariable("issue") final String issue,
            final HttpServletRequest request) {
        final String checked = BoardController.checked(project, () -> Ids.issue(issue), "issue");
        final PlanRequests.ReadingRequest body =
                PlanRequests.reading(SentBody.of(request, SentBody.MOST));
        BoardController.storyId(project, body.story());
        return work.chooseReading(BoardController.name(project), checked, body);
    }
}
