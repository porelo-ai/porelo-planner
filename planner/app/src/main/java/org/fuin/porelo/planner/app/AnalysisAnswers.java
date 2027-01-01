package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.function.Function;
import org.fuin.porelo.contracts.planner.Analysis;
import org.fuin.porelo.contracts.planner.AnalysisAcceptStep;
import org.fuin.porelo.contracts.planner.AnalysisAccepting;
import org.fuin.porelo.contracts.planner.AnalysisAgent;
import org.fuin.porelo.contracts.planner.AnalysisBetween;
import org.fuin.porelo.contracts.planner.AnalysisChange;
import org.fuin.porelo.contracts.planner.AnalysisChoice;
import org.fuin.porelo.contracts.planner.AnalysisMade;
import org.fuin.porelo.contracts.planner.AnalysisOverwrite;
import org.fuin.porelo.contracts.planner.AnalysisPoint;
import org.fuin.porelo.contracts.planner.AnalysisQuestion;
import org.fuin.porelo.contracts.planner.AnalysisQuestionAnswer;
import org.fuin.porelo.contracts.planner.AnalysisRelease;
import org.fuin.porelo.contracts.planner.AnalysisStarted;
import org.fuin.porelo.contracts.planner.AnalysisTask;
import org.fuin.porelo.contracts.planner.OpenAnalysis;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AnalysisView;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.Made;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.core.TaskProtection;
import org.jspecify.annotations.Nullable;

/** The analysis module's views as the description answers them. */
final class AnalysisAnswers {

    private AnalysisAnswers() {}

    static AnalysisMade made(final Made made, final AnalysisRelease release) {
        return new AnalysisMade(
                made.id(),
                made.chat(),
                made.agents().stream().map(agent -> agent(agent, null)).toList(),
                release);
    }

    static AnalysisStarted started(
            final AnalysisView view, final Function<Task, TaskProtection> protections) {
        return new AnalysisStarted(
                view.id(), view.agents().stream().map(agent -> agent(agent, protections)).toList());
    }

    static Analysis analysis(
            final AnalysisView view,
            final AnalysisRelease release,
            final @Nullable String movesTo,
            final List<String> notAnalyzed,
            final List<IssueWrites.Difference> differences,
            final Function<Task, TaskProtection> protections) {
        final Event.@Nullable Bound stopped = view.stoppedBy();
        return new Analysis(
                view.id(),
                view.stories().stream().map(Story::id).toList(),
                view.chat(),
                view.revision(),
                view.state().name(),
                stopped == null || view.state() != AnalysisView.State.STOPPED
                        ? null
                        : stopped == Event.Bound.END_TIME ? "TIME" : "USAGE",
                view.end() == null ? null : view.end().toString(),
                AnswerValues.whole(view.hours()),
                view.bound(),
                view.usage(),
                release,
                view.agents().stream().map(agent -> agent(agent, protections)).toList(),
                view.points().stream().map(AnalysisAnswers::point).toList(),
                view.questions().stream().map(AnalysisAnswers::question).toList(),
                view.between().stream().map(AnalysisAnswers::between).toList(),
                view.changes().stream()
                        .map(change -> new AnalysisChange(change.revision(), change.line()))
                        .toList(),
                view.waiting(),
                view.standing() == null ? null : view.standing().name(),
                accepting(view.accepting()),
                movesTo,
                view.endable(),
                differences.stream().map(AnalysisAnswers::overwrite).toList(),
                notAnalyzed);
    }

    /** A changed part the acceptance would write over; a section's texts are not repeated. */
    private static AnalysisOverwrite overwrite(final IssueWrites.Difference difference) {
        return new AnalysisOverwrite(
                difference.key(),
                difference.issue(),
                difference.part().name(),
                difference.nowShown(),
                difference.writesShown());
    }

    /** How far an acceptance is, or null while none runs. */
    private static @Nullable AnalysisAccepting accepting(
            final AnalysisView.@Nullable Accepting accepting) {
        return accepting == null
                ? null
                : new AnalysisAccepting(
                        accepting.steps().stream()
                                .map(
                                        step ->
                                                new AnalysisAcceptStep(
                                                        step.name().name(),
                                                        AnswerValues.whole(step.points()),
                                                        AnswerValues.whole(step.issues()),
                                                        AnswerValues.whole(step.newIssues()),
                                                        step.to()))
                                .toList(),
                        accepting.at().name());
    }

    private static AnalysisAgent agent(
            final AnalysisView.AgentView view, final Function<Task, TaskProtection> protections) {
        final Task task = view.task();
        final TaskProtection protection =
                task == null ? TaskProtection.UNKNOWN : protections.apply(task);
        return agent(view.agent(), view.task()).toBuilder()
                .live(view.live().name())
                .results(view.results())
                .resultRevision(view.resultRevision())
                .refused(view.refused())
                .found(view.found())
                .weaker(protection.weaker())
                .runtime(protection.runtime())
                .lacks(protection.lacks())
                .build();
    }

    private static AnalysisAgent agent(final Agent agent, final @Nullable Task task) {
        return AnalysisAgent.builder()
                .name(agent.name())
                .kind(agent.kind().name())
                .repositories(agent.repositories())
                .wholeProject(agent.wholeProject())
                .role(agent.role())
                .model(agent.model())
                .task(task(task))
                .live(AnalysisAgent.LiveWords.WAITING)
                .results(0)
                .resultRevision(0)
                .refused(List.of())
                .found(null)
                .build();
    }

    /** An open analysis, as the list of projects names it. */
    static OpenAnalysis open(final Open open) {
        return new OpenAnalysis(
                open.id(),
                open.stories(),
                open.standing().name(),
                open.tasks().stream()
                        .map(task -> new AnalysisTask(task.machine(), task.project(), task.name()))
                        .toList(),
                open.extension());
    }

    private static @Nullable AnalysisTask task(final @Nullable Task task) {
        return task == null ? null : new AnalysisTask(task.machine(), task.project(), task.name());
    }

    private static AnalysisPoint point(final AnalysisView.PointView view) {
        final Result.Point point = view.point();
        final String standing = view.standing().name();
        return switch (point) {
            case Result.IssueAnalysis analysis ->
                    new AnalysisPoint(
                            view.key(),
                            point.id(),
                            view.agent(),
                            task(view.task()),
                            AnalysisPoint.KindWords.ISSUE,
                            standing,
                            view.reason(),
                            AnswerValues.whole(view.revision()),
                            view.filed(),
                            analysis.issue(),
                            null,
                            analysis.plan(),
                            analysis.size(),
                            AnswerValues.whole(analysis.estimate()),
                            analysis.toCheck(),
                            analysis.acceptance(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null);
            case Result.Finding finding ->
                    new AnalysisPoint(
                            view.key(),
                            point.id(),
                            view.agent(),
                            task(view.task()),
                            AnalysisPoint.KindWords.FINDING,
                            standing,
                            view.reason(),
                            AnswerValues.whole(view.revision()),
                            view.filed(),
                            null,
                            finding.issues(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            finding.kind().name(),
                            finding.blocks(),
                            finding.text(),
                            null,
                            null,
                            null,
                            null,
                            null);
            case Result.Proposal proposal ->
                    new AnalysisPoint(
                            view.key(),
                            point.id(),
                            view.agent(),
                            task(view.task()),
                            AnalysisPoint.KindWords.PROPOSAL,
                            standing,
                            view.reason(),
                            AnswerValues.whole(view.revision()),
                            view.filed(),
                            proposal.issue(),
                            null,
                            null,
                            proposal.size() == null ? null : proposal.size(),
                            AnswerValues.whole(proposal.estimate()),
                            null,
                            null,
                            null,
                            null,
                            proposal.text(),
                            proposal.kind().name(),
                            proposal.story(),
                            proposal.repository(),
                            proposal.title(),
                            proposal.blocker());
        };
    }

    private static AnalysisQuestion question(final AnalysisView.QuestionView view) {
        final Result.Question question = view.question();
        final @Nullable QuestionAnswer answer = view.answer();
        return new AnalysisQuestion(
                view.key(),
                view.agent(),
                task(view.task()),
                question.text(),
                question.example(),
                question.issues(),
                question.finding(),
                question.choices().stream()
                        .map(
                                choice ->
                                        new AnalysisChoice(
                                                choice.id(),
                                                choice.text(),
                                                choice.line(),
                                                choice.recommended()))
                        .toList(),
                view.standing().name(),
                answer == null
                        ? null
                        : new AnalysisQuestionAnswer(
                                answer.question(), answer.choice(), answer.words()));
    }

    private static AnalysisBetween between(final AnalysisView.BetweenView view) {
        return new AnalysisBetween(
                view.key(),
                view.from(),
                task(view.fromTask()),
                view.to(),
                task(view.toTask()),
                view.text());
    }
}
