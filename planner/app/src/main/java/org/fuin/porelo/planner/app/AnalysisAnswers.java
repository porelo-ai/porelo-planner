package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.AnalysisView;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.Made;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.analysis.Task;
import org.fuin.porelo.planner.app.answers.Analysis;
import org.fuin.porelo.planner.app.answers.AnalysisAgent;
import org.fuin.porelo.planner.app.answers.AnalysisBetween;
import org.fuin.porelo.planner.app.answers.AnalysisChangesInner;
import org.fuin.porelo.planner.app.answers.AnalysisMade;
import org.fuin.porelo.planner.app.answers.AnalysisPoint;
import org.fuin.porelo.planner.app.answers.AnalysisQuestion;
import org.fuin.porelo.planner.app.answers.AnalysisQuestionAnswer;
import org.fuin.porelo.planner.app.answers.AnalysisQuestionChoicesInner;
import org.fuin.porelo.planner.app.answers.AnalysisRelease;
import org.fuin.porelo.planner.app.answers.AnalysisStarted;
import org.fuin.porelo.planner.app.answers.AnalysisTask;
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

    static AnalysisStarted started(final AnalysisView view) {
        return new AnalysisStarted(
                view.id(), view.agents().stream().map(AnalysisAnswers::agent).toList());
    }

    static Analysis analysis(final AnalysisView view, final AnalysisRelease release) {
        final Event.@Nullable Bound stopped = view.stoppedBy();
        return new Analysis(
                view.id(),
                view.stories().stream().map(Story::id).toList(),
                view.chat(),
                view.revision(),
                Analysis.StateEnum.fromValue(view.state().name()),
                stopped == null || view.state() != AnalysisView.State.STOPPED
                        ? null
                        : Analysis.StoppedByEnum.fromValue(
                                stopped == Event.Bound.END_TIME ? "TIME" : "USAGE"),
                view.end() == null ? null : view.end().toString(),
                view.hours(),
                view.bound(),
                view.usage(),
                release,
                view.agents().stream().map(AnalysisAnswers::agent).toList(),
                view.points().stream().map(AnalysisAnswers::point).toList(),
                view.questions().stream().map(AnalysisAnswers::question).toList(),
                view.between().stream().map(AnalysisAnswers::between).toList(),
                view.changes().stream()
                        .map(change -> new AnalysisChangesInner(change.revision(), change.line()))
                        .toList(),
                view.waiting());
    }

    private static AnalysisAgent agent(final AnalysisView.AgentView view) {
        final AnalysisAgent made = agent(view.agent(), view.task());
        return new AnalysisAgent(
                made.name(),
                made.kind(),
                made.repositories(),
                made.wholeProject(),
                made.role(),
                made.model(),
                made.task(),
                AnalysisAgent.LiveEnum.fromValue(view.live().name()),
                view.results(),
                view.resultRevision(),
                view.refused(),
                view.found() == null ? null : AnalysisAgent.FoundEnum.fromValue(view.found()));
    }

    private static AnalysisAgent agent(final Agent agent, final @Nullable Task task) {
        return new AnalysisAgent(
                agent.name(),
                AnalysisAgent.KindEnum.fromValue(agent.kind().name()),
                agent.repositories(),
                agent.wholeProject(),
                agent.role(),
                agent.model(),
                task(task),
                AnalysisAgent.LiveEnum.WAITING,
                0,
                0,
                List.of(),
                null);
    }

    private static @Nullable AnalysisTask task(final @Nullable Task task) {
        return task == null ? null : new AnalysisTask(task.machine(), task.project(), task.name());
    }

    private static AnalysisPoint point(final AnalysisView.PointView view) {
        final Result.Point point = view.point();
        final AnalysisPoint.StandingEnum standing =
                AnalysisPoint.StandingEnum.fromValue(view.standing().name());
        return switch (point) {
            case Result.IssueAnalysis analysis ->
                    new AnalysisPoint(
                            view.key(),
                            point.id(),
                            view.agent(),
                            task(view.task()),
                            AnalysisPoint.KindEnum.ISSUE,
                            standing,
                            view.reason(),
                            view.revision(),
                            view.filed(),
                            analysis.issue(),
                            null,
                            analysis.plan(),
                            AnalysisPoint.SizeEnum.fromValue(analysis.size()),
                            analysis.estimate(),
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
                            AnalysisPoint.KindEnum.FINDING,
                            standing,
                            view.reason(),
                            view.revision(),
                            view.filed(),
                            null,
                            finding.issues(),
                            null,
                            null,
                            null,
                            null,
                            null,
                            AnalysisPoint.FindingKindEnum.fromValue(finding.kind().name()),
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
                            AnalysisPoint.KindEnum.PROPOSAL,
                            standing,
                            view.reason(),
                            view.revision(),
                            view.filed(),
                            proposal.issue(),
                            null,
                            null,
                            proposal.size() == null
                                    ? null
                                    : AnalysisPoint.SizeEnum.fromValue(proposal.size()),
                            proposal.estimate(),
                            null,
                            null,
                            null,
                            null,
                            proposal.text(),
                            AnalysisPoint.ProposalKindEnum.fromValue(proposal.kind().name()),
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
                                        new AnalysisQuestionChoicesInner(
                                                choice.id(),
                                                choice.text(),
                                                choice.line(),
                                                choice.recommended()))
                        .toList(),
                AnalysisQuestion.StandingEnum.fromValue(view.standing().name()),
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
