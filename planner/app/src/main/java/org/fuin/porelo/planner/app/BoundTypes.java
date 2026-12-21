package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.fuin.porelo.planner.app.answers.Breach;
import org.fuin.porelo.planner.app.answers.Breaches;
import org.fuin.porelo.planner.app.answers.IssueParts;
import org.fuin.porelo.planner.app.answers.ItemResult;
import org.fuin.porelo.planner.app.answers.Outline;
import org.fuin.porelo.planner.app.answers.OutlineIssue;
import org.fuin.porelo.planner.app.answers.OutlineStory;
import org.fuin.porelo.planner.app.answers.PlanQueryAnswer;
import org.fuin.porelo.planner.app.answers.QueryAnswer;
import org.fuin.porelo.planner.app.answers.QueryColumn;
import org.fuin.porelo.planner.app.answers.ReadingReply;
import org.fuin.porelo.planner.app.answers.SearchAnswer;
import org.fuin.porelo.planner.app.answers.SearchMatch;
import org.fuin.porelo.planner.app.answers.TaskEventReply;
import org.fuin.porelo.planner.app.answers.TextParts;
import org.fuin.porelo.planner.app.answers.TrackerProblem;
import org.fuin.porelo.planner.app.answers.TrackerProblemParameters;
import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * Every type the planner writes or reads by reflection, which a native image keeps only for the
 * types named: one list for the image's hints and for the executable's own check of them.
 */
final class BoundTypes {

    /**
     * The work record and the outbox on disk, and the event and agent answers, as JSON. Each part
     * has its own check line so a field dropped from a nested answer changes its count too.
     */
    static final List<Class<?>> OWN =
            List.of(
                    WorkRecord.Document.class,
                    // Named, since the hints do not follow a map within a map.
                    org.fuin.porelo.planner.core.work.MovesRead.Asked.class,
                    CommandOutbox.Document.class,
                    KeptKeys.Kept.class,
                    KeptKeys.Gone.class,
                    TaskEventReply.class,
                    ReadingReply.class,
                    org.fuin.porelo.planner.app.answers.StoryList.class,
                    org.fuin.porelo.planner.app.answers.IssueList.class,
                    Outline.class,
                    OutlineStory.class,
                    OutlineIssue.class,
                    IssueParts.class,
                    TextParts.class,
                    Breaches.class,
                    Breach.class,
                    QueryAnswer.class,
                    PlanQueryAnswer.class,
                    org.fuin.porelo.planner.app.answers.FinishedStory.class,
                    QueryColumn.class,
                    SearchAnswer.class,
                    SearchMatch.class,
                    BatchSaved.class,
                    ItemResult.class,
                    org.fuin.porelo.planner.app.answers.MovesQueued.class,
                    org.fuin.porelo.planner.app.answers.MoveQueued.class,
                    org.fuin.porelo.planner.app.answers.SaveState.class,
                    org.fuin.porelo.planner.app.answers.HeldSave.class,
                    org.fuin.porelo.planner.app.answers.HeldSaveList.class,
                    org.fuin.porelo.planner.app.answers.SaveQueued.class,
                    org.fuin.porelo.planner.app.answers.QueuedItem.class,
                    TrackerProblem.class,
                    TrackerProblemParameters.class,
                    org.fuin.porelo.planner.app.answers.EditSaved.class,
                    org.fuin.porelo.planner.app.answers.StoryAdded.class,
                    org.fuin.porelo.planner.app.answers.WorkerSaved.class,
                    org.fuin.porelo.planner.app.answers.WorkRules.class,
                    org.fuin.porelo.planner.app.answers.PrioritySaved.class,
                    org.fuin.porelo.planner.app.answers.IssueAdded.class,
                    org.fuin.porelo.planner.app.answers.CorrectionSaved.class,
                    org.fuin.porelo.planner.app.answers.ItemRefreshed.class,
                    org.fuin.porelo.planner.app.answers.Board.class,
                    org.fuin.porelo.planner.app.answers.Installation.class,
                    org.fuin.porelo.planner.app.answers.BoardDelta.class,
                    org.fuin.porelo.planner.app.answers.WorkFrame.class,
                    org.fuin.porelo.planner.app.answers.IssueWorkReply.class,
                    org.fuin.porelo.planner.app.answers.ProjectWorkReply.class,
                    org.fuin.porelo.planner.app.answers.ReleaseRepository.class,
                    org.fuin.porelo.planner.app.answers.ProjectRow.class,
                    org.fuin.porelo.planner.app.answers.Plan.class,
                    org.fuin.porelo.planner.app.answers.Analysis.class,
                    org.fuin.porelo.planner.app.answers.AnalysisMade.class,
                    org.fuin.porelo.planner.app.answers.AnalysisStarted.class,
                    org.fuin.porelo.planner.app.answers.AnalysisRelease.class,
                    org.fuin.porelo.planner.app.answers.AnalysisAgent.class,
                    org.fuin.porelo.planner.app.answers.AnalysisTask.class,
                    org.fuin.porelo.planner.app.answers.AnalysisPoint.class,
                    org.fuin.porelo.planner.app.answers.AnalysisQuestion.class,
                    org.fuin.porelo.planner.app.answers.AnalysisQuestionChoicesInner.class,
                    org.fuin.porelo.planner.app.answers.AnalysisQuestionAnswer.class,
                    org.fuin.porelo.planner.app.answers.AnalysisBetween.class,
                    org.fuin.porelo.planner.app.answers.AnalysisChangesInner.class,
                    org.fuin.porelo.planner.app.answers.AnalysisProblem.class,
                    org.fuin.porelo.planner.app.answers.AnalysisProblemParameters.class,
                    org.fuin.porelo.planner.app.answers.PlanCalibration.class,
                    org.fuin.porelo.planner.app.answers.PlanList.class,
                    org.fuin.porelo.planner.app.answers.PlanListed.class,
                    org.fuin.porelo.planner.app.answers.PlanBounds.class,
                    org.fuin.porelo.planner.app.answers.PlanStoryBound.class,
                    org.fuin.porelo.planner.app.answers.PlanStory.class,
                    org.fuin.porelo.planner.app.answers.PlanBaseline.class,
                    org.fuin.porelo.planner.app.answers.PlanReason.class,
                    org.fuin.porelo.planner.app.answers.PlanPlacement.class,
                    org.fuin.porelo.planner.app.answers.PlanLane.class,
                    org.fuin.porelo.planner.app.answers.PlansList.class,
                    org.fuin.porelo.planner.app.answers.PlanSummary.class,
                    org.fuin.porelo.planner.app.answers.PlanSummaryStory.class,
                    org.fuin.porelo.planner.app.answers.PlanSummaryBounds.class,
                    org.fuin.porelo.planner.app.answers.PlanPlacements.class,
                    org.fuin.porelo.planner.app.answers.PlanPreview.class,
                    org.fuin.porelo.planner.app.answers.PlanMove.class,
                    org.fuin.porelo.planner.app.answers.PlanSpot.class,
                    org.fuin.porelo.planner.app.answers.PlanEvents.class,
                    org.fuin.porelo.planner.app.answers.PlanEvent.class,
                    org.fuin.porelo.planner.app.answers.PlanMaker.class,
                    org.fuin.porelo.planner.app.answers.PlanDraft.class,
                    org.fuin.porelo.planner.app.answers.PlanDraftIssue.class,
                    org.fuin.porelo.planner.app.answers.PlanDraftCheck.class,
                    org.fuin.porelo.planner.app.answers.PlanDraftRelease.class,
                    org.fuin.porelo.planner.app.answers.PlanDraftModes.class,
                    org.fuin.porelo.planner.app.answers.PlanReleased.class,
                    org.fuin.porelo.planner.app.answers.PlanOrder.class);

    private BoundTypes() {}

    /** Registers every bound type, and what its properties name, for binding in the image. */
    static final class Hints implements RuntimeHintsRegistrar {

        @Override
        public void registerHints(final RuntimeHints hints, final @Nullable ClassLoader loader) {
            new BindingReflectionHintsRegistrar()
                    .registerReflectionHints(
                            hints.reflection(), OWN.toArray(java.lang.reflect.Type[]::new));
            // Jackson makes an array of a list's element type, which the image keeps only when
            // named, for each type the binding reached.
            final List<String> bound =
                    hints.reflection()
                            .typeHints()
                            .map(hint -> hint.getType().getName())
                            .filter(name -> name.startsWith("org.fuin.porelo."))
                            .toList();
            for (final String name : bound) {
                hints.reflection()
                        .registerType(
                                org.springframework.util.ClassUtils.resolveClassName(name, loader)
                                        .arrayType());
            }
        }
    }
}
