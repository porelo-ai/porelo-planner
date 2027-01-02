package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.fuin.porelo.planner.app.mock.MockController;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** The window builds against the contract; the planner must serve exactly what it says. */
class ApiMatchesDescriptionTest {

    /** The package the answer records are generated into from the description. */
    private static final String GENERATED = "org.fuin.porelo.contracts.planner";

    /** Each schema's record: an answer's generated one, a body's read by hand. */
    private static final Map<String, Class<?>> SCHEMAS =
            Map.ofEntries(
                    Map.entry("Health", org.fuin.porelo.contracts.planner.Health.class),
                    Map.entry("Analysis", org.fuin.porelo.contracts.planner.Analysis.class),
                    Map.entry(
                            "AnalysisAnswered",
                            org.fuin.porelo.contracts.planner.AnalysisAnswered.class),
                    Map.entry("AnalysisMade", org.fuin.porelo.contracts.planner.AnalysisMade.class),
                    Map.entry(
                            "AnalysisStarted",
                            org.fuin.porelo.contracts.planner.AnalysisStarted.class),
                    Map.entry(
                            "AnalysisAgent", org.fuin.porelo.contracts.planner.AnalysisAgent.class),
                    Map.entry(
                            "AnalysisRelease",
                            org.fuin.porelo.contracts.planner.AnalysisRelease.class),
                    Map.entry(
                            "AnalysisOverwrite",
                            org.fuin.porelo.contracts.planner.AnalysisOverwrite.class),
                    Map.entry(
                            "AnalysisPoint", org.fuin.porelo.contracts.planner.AnalysisPoint.class),
                    Map.entry(
                            "AnalysisQuestion",
                            org.fuin.porelo.contracts.planner.AnalysisQuestion.class),
                    Map.entry(
                            "AnalysisBetween",
                            org.fuin.porelo.contracts.planner.AnalysisBetween.class),
                    Map.entry("AnalysisTask", org.fuin.porelo.contracts.planner.AnalysisTask.class),
                    Map.entry(
                            "AnalysisQuestionAnswer",
                            org.fuin.porelo.contracts.planner.AnalysisQuestionAnswer.class),
                    Map.entry(
                            "AnalysisChange",
                            org.fuin.porelo.contracts.planner.AnalysisChange.class),
                    Map.entry(
                            "AnalysisChoice",
                            org.fuin.porelo.contracts.planner.AnalysisChoice.class),
                    Map.entry(
                            "AnalysisProblem",
                            org.fuin.porelo.contracts.planner.AnalysisProblem.class),
                    Map.entry(
                            "AnalysisProblemParameters",
                            org.fuin.porelo.contracts.planner.AnalysisProblemParameters.class),
                    Map.entry("Plan", org.fuin.porelo.contracts.planner.Plan.class),
                    Map.entry(
                            "PlanCalibration",
                            org.fuin.porelo.contracts.planner.PlanCalibration.class),
                    Map.entry("PlanList", org.fuin.porelo.contracts.planner.PlanList.class),
                    Map.entry("PlanListed", org.fuin.porelo.contracts.planner.PlanListed.class),
                    Map.entry(
                            "PlanCandidates",
                            org.fuin.porelo.contracts.planner.PlanCandidates.class),
                    Map.entry(
                            "PlanCandidate", org.fuin.porelo.contracts.planner.PlanCandidate.class),
                    Map.entry(
                            "PlanCandidateReason",
                            org.fuin.porelo.contracts.planner.PlanCandidateReason.class),
                    Map.entry("PlanDraft", org.fuin.porelo.contracts.planner.PlanDraft.class),
                    Map.entry(
                            "PlanDraftModes",
                            org.fuin.porelo.contracts.planner.PlanDraftModes.class),
                    Map.entry(
                            "PlanDraftIssue",
                            org.fuin.porelo.contracts.planner.PlanDraftIssue.class),
                    Map.entry(
                            "PlanDraftCheck",
                            org.fuin.porelo.contracts.planner.PlanDraftCheck.class),
                    Map.entry(
                            "PlanDraftRelease",
                            org.fuin.porelo.contracts.planner.PlanDraftRelease.class),
                    Map.entry("PlanReleased", org.fuin.porelo.contracts.planner.PlanReleased.class),
                    Map.entry("PlanOrder", org.fuin.porelo.contracts.planner.PlanOrder.class),
                    Map.entry("PlanBounds", org.fuin.porelo.contracts.planner.PlanBounds.class),
                    Map.entry(
                            "PlanStoryBound",
                            org.fuin.porelo.contracts.planner.PlanStoryBound.class),
                    Map.entry("PlanSplit", org.fuin.porelo.contracts.planner.PlanSplit.class),
                    Map.entry(
                            "PlanSplitResult",
                            org.fuin.porelo.contracts.planner.PlanSplitResult.class),
                    Map.entry(
                            "PlanStoryUsed", org.fuin.porelo.contracts.planner.PlanStoryUsed.class),
                    Map.entry("PlanStory", org.fuin.porelo.contracts.planner.PlanStory.class),
                    Map.entry("PlanBaseline", org.fuin.porelo.contracts.planner.PlanBaseline.class),
                    Map.entry("PlanReason", org.fuin.porelo.contracts.planner.PlanReason.class),
                    Map.entry("PlanDone", org.fuin.porelo.contracts.planner.PlanDone.class),
                    Map.entry(
                            "PlanPlacement", org.fuin.porelo.contracts.planner.PlanPlacement.class),
                    Map.entry(
                            "PlanPlacementTask",
                            org.fuin.porelo.contracts.planner.PlanPlacementTask.class),
                    Map.entry(
                            "PlanPlacements",
                            org.fuin.porelo.contracts.planner.PlanPlacements.class),
                    Map.entry("PlanLane", org.fuin.porelo.contracts.planner.PlanLane.class),
                    Map.entry("PlansList", org.fuin.porelo.contracts.planner.PlansList.class),
                    Map.entry("PlanSummary", org.fuin.porelo.contracts.planner.PlanSummary.class),
                    Map.entry(
                            "PlanSummaryStory",
                            org.fuin.porelo.contracts.planner.PlanSummaryStory.class),
                    Map.entry(
                            "PlanSummaryBounds",
                            org.fuin.porelo.contracts.planner.PlanSummaryBounds.class),
                    Map.entry("PlanPreview", org.fuin.porelo.contracts.planner.PlanPreview.class),
                    Map.entry("PlanMove", org.fuin.porelo.contracts.planner.PlanMove.class),
                    Map.entry("PlanSpot", org.fuin.porelo.contracts.planner.PlanSpot.class),
                    Map.entry("PlanEvents", org.fuin.porelo.contracts.planner.PlanEvents.class),
                    Map.entry("PlanEvent", org.fuin.porelo.contracts.planner.PlanEvent.class),
                    Map.entry("PlanInputs", org.fuin.porelo.contracts.planner.PlanInputs.class),
                    Map.entry(
                            "PlanInputsInForce",
                            org.fuin.porelo.contracts.planner.PlanInputsInForce.class),
                    Map.entry(
                            "PlanRemaining", org.fuin.porelo.contracts.planner.PlanRemaining.class),
                    Map.entry("PlanReadMark", org.fuin.porelo.contracts.planner.PlanReadMark.class),
                    Map.entry("PlanReport", org.fuin.porelo.contracts.planner.PlanReport.class),
                    Map.entry(
                            "PlanReportEntry",
                            org.fuin.porelo.contracts.planner.PlanReportEntry.class),
                    Map.entry("PlanTokens", org.fuin.porelo.contracts.planner.PlanTokens.class),
                    Map.entry("PlanVariant", org.fuin.porelo.contracts.planner.PlanVariant.class),
                    Map.entry("PlanVariants", org.fuin.porelo.contracts.planner.PlanVariants.class),
                    Map.entry(
                            "PlanVariantEnd",
                            org.fuin.porelo.contracts.planner.PlanVariantEnd.class),
                    Map.entry(
                            "PlanVariantEstimate",
                            org.fuin.porelo.contracts.planner.PlanVariantEstimate.class),
                    Map.entry("PlanMaker", org.fuin.porelo.contracts.planner.PlanMaker.class),
                    Map.entry("Workflow", org.fuin.porelo.contracts.planner.Workflow.class),
                    Map.entry("Tracker", org.fuin.porelo.contracts.planner.Tracker.class),
                    Map.entry("LookFailure", org.fuin.porelo.contracts.planner.LookFailure.class),
                    Map.entry("Installation", org.fuin.porelo.contracts.planner.Installation.class),
                    Map.entry("State", org.fuin.porelo.contracts.planner.State.class),
                    Map.entry("Phase", org.fuin.porelo.contracts.planner.Phase.class),
                    Map.entry("WorkRule", org.fuin.porelo.contracts.planner.WorkRule.class),
                    Map.entry("WorkRules", org.fuin.porelo.contracts.planner.WorkRules.class),
                    Map.entry("StoryList", org.fuin.porelo.contracts.planner.StoryList.class),
                    Map.entry("StoryReply", org.fuin.porelo.contracts.planner.StoryReply.class),
                    Map.entry("Story", org.fuin.porelo.contracts.planner.Story.class),
                    Map.entry("StoryDetail", org.fuin.porelo.contracts.planner.StoryDetail.class),
                    Map.entry("IssueList", org.fuin.porelo.contracts.planner.IssueList.class),
                    Map.entry("IssueReply", org.fuin.porelo.contracts.planner.IssueReply.class),
                    Map.entry(
                            "ItemRefreshed", org.fuin.porelo.contracts.planner.ItemRefreshed.class),
                    Map.entry("Issue", org.fuin.porelo.contracts.planner.Issue.class),
                    Map.entry(
                            "FinishedStory", org.fuin.porelo.contracts.planner.FinishedStory.class),
                    Map.entry("Wait", org.fuin.porelo.contracts.planner.Wait.class),
                    Map.entry("IssueDetail", org.fuin.porelo.contracts.planner.IssueDetail.class),
                    Map.entry("ItemWarning", org.fuin.porelo.contracts.planner.ItemWarning.class),
                    Map.entry("Correction", org.fuin.porelo.contracts.planner.Correction.class),
                    Map.entry(
                            "RepositoryWarning",
                            org.fuin.porelo.contracts.planner.RepositoryWarning.class),
                    Map.entry("LabelCall", org.fuin.porelo.contracts.planner.LabelCall.class),
                    Map.entry(
                            "CorrectionPreview",
                            org.fuin.porelo.contracts.planner.CorrectionPreview.class),
                    Map.entry(
                            "CorrectionSaved",
                            org.fuin.porelo.contracts.planner.CorrectionSaved.class),
                    Map.entry("HeldIssue", org.fuin.porelo.contracts.planner.HeldIssue.class),
                    Map.entry("Attachment", org.fuin.porelo.contracts.planner.Attachment.class),
                    Map.entry(
                            "AttachmentLimits",
                            org.fuin.porelo.contracts.planner.AttachmentLimits.class),
                    Map.entry(
                            "AttachmentRemoved",
                            org.fuin.porelo.contracts.planner.AttachmentRemoved.class),
                    Map.entry(
                            "AttachmentSaved",
                            org.fuin.porelo.contracts.planner.AttachmentSaved.class),
                    Map.entry("Board", org.fuin.porelo.contracts.planner.Board.class),
                    Map.entry("BoardDelta", org.fuin.porelo.contracts.planner.BoardDelta.class),
                    Map.entry("HeldSave", org.fuin.porelo.contracts.planner.HeldSave.class),
                    Map.entry("HeldSaveList", org.fuin.porelo.contracts.planner.HeldSaveList.class),
                    Map.entry("HeldChange", org.fuin.porelo.contracts.planner.HeldChange.class),
                    Map.entry("HeldOutcome", org.fuin.porelo.contracts.planner.HeldOutcome.class),
                    Map.entry("HeldTry", org.fuin.porelo.contracts.planner.HeldTry.class),
                    Map.entry("HeldAnswer", org.fuin.porelo.contracts.planner.HeldAnswer.class),
                    Map.entry("HeldCommand", org.fuin.porelo.contracts.planner.HeldCommand.class),
                    Map.entry("HeldCreate", org.fuin.porelo.contracts.planner.HeldCreate.class),
                    Map.entry("HeldStanding", org.fuin.porelo.contracts.planner.HeldStanding.class),
                    Map.entry(
                            "UnlistedIssue", org.fuin.porelo.contracts.planner.UnlistedIssue.class),
                    Map.entry("RuleBreach", org.fuin.porelo.contracts.planner.RuleBreach.class),
                    Map.entry("Outline", org.fuin.porelo.contracts.planner.Outline.class),
                    Map.entry("OutlineStory", org.fuin.porelo.contracts.planner.OutlineStory.class),
                    Map.entry("OutlineIssue", org.fuin.porelo.contracts.planner.OutlineIssue.class),
                    Map.entry("IssueParts", org.fuin.porelo.contracts.planner.IssueParts.class),
                    Map.entry("TextParts", org.fuin.porelo.contracts.planner.TextParts.class),
                    Map.entry("Breaches", org.fuin.porelo.contracts.planner.Breaches.class),
                    Map.entry("QueryAnswer", org.fuin.porelo.contracts.planner.QueryAnswer.class),
                    Map.entry(
                            "PlanQueryAnswer",
                            org.fuin.porelo.contracts.planner.PlanQueryAnswer.class),
                    Map.entry("QueryColumn", org.fuin.porelo.contracts.planner.QueryColumn.class),
                    Map.entry("Breach", org.fuin.porelo.contracts.planner.Breach.class),
                    Map.entry("SearchAnswer", org.fuin.porelo.contracts.planner.SearchAnswer.class),
                    Map.entry("SearchMatch", org.fuin.porelo.contracts.planner.SearchMatch.class),
                    Map.entry("BatchSaved", org.fuin.porelo.contracts.planner.BatchSaved.class),
                    Map.entry("ItemResult", org.fuin.porelo.contracts.planner.ItemResult.class),
                    Map.entry("Problem", org.fuin.porelo.contracts.planner.Problem.class),
                    Map.entry(
                            "TrackerProblem",
                            org.fuin.porelo.contracts.planner.TrackerProblem.class),
                    Map.entry(
                            "TrackerProblemParameters",
                            org.fuin.porelo.contracts.planner.TrackerProblemParameters.class),
                    Map.entry("PlanProblem", org.fuin.porelo.contracts.planner.PlanProblem.class),
                    Map.entry(
                            "PlanProblemParameters",
                            org.fuin.porelo.contracts.planner.PlanProblemParameters.class),
                    Map.entry("ChangedItem", org.fuin.porelo.contracts.planner.ChangedItem.class),
                    Map.entry("Refreshed", org.fuin.porelo.contracts.planner.Refreshed.class),
                    Map.entry("SaveQueued", org.fuin.porelo.contracts.planner.SaveQueued.class),
                    Map.entry("QueuedItem", org.fuin.porelo.contracts.planner.QueuedItem.class),
                    Map.entry("MovesQueued", org.fuin.porelo.contracts.planner.MovesQueued.class),
                    Map.entry("MoveQueued", org.fuin.porelo.contracts.planner.MoveQueued.class),
                    Map.entry("SaveState", org.fuin.porelo.contracts.planner.SaveState.class),
                    Map.entry("PendingSave", org.fuin.porelo.contracts.planner.PendingSave.class),
                    Map.entry(
                            "MovesOverWork", org.fuin.porelo.contracts.planner.MovesOverWork.class),
                    Map.entry("RunAtWork", org.fuin.porelo.contracts.planner.RunAtWork.class),
                    Map.entry("MovePreview", org.fuin.porelo.contracts.planner.MovePreview.class),
                    Map.entry("Target", org.fuin.porelo.contracts.planner.Target.class),
                    Map.entry("MovedIssue", org.fuin.porelo.contracts.planner.MovedIssue.class),
                    Map.entry("MovedStory", org.fuin.porelo.contracts.planner.MovedStory.class),
                    Map.entry("MoveWarning", org.fuin.porelo.contracts.planner.MoveWarning.class),
                    Map.entry("IssueAdded", org.fuin.porelo.contracts.planner.IssueAdded.class),
                    Map.entry("StoryAdded", org.fuin.porelo.contracts.planner.StoryAdded.class),
                    Map.entry("EditSaved", org.fuin.porelo.contracts.planner.EditSaved.class),
                    Map.entry("WorkerSaved", org.fuin.porelo.contracts.planner.WorkerSaved.class),
                    Map.entry(
                            "PrioritySaved", org.fuin.porelo.contracts.planner.PrioritySaved.class),
                    Map.entry(
                            "AnalysisAcceptStep",
                            org.fuin.porelo.contracts.planner.AnalysisAcceptStep.class),
                    Map.entry(
                            "AnalysisAccepting",
                            org.fuin.porelo.contracts.planner.AnalysisAccepting.class),
                    Map.entry("OpenAnalysis", org.fuin.porelo.contracts.planner.OpenAnalysis.class),
                    Map.entry("AnalysisNeed", org.fuin.porelo.contracts.planner.AnalysisNeed.class),
                    Map.entry(
                            "ProposedAnalysis",
                            org.fuin.porelo.contracts.planner.ProposedAnalysis.class),
                    Map.entry(
                            "ProposedAnalysisAgent",
                            org.fuin.porelo.contracts.planner.ProposedAnalysisAgent.class),
                    Map.entry(
                            "StoryWorkProposal",
                            org.fuin.porelo.contracts.planner.StoryWorkProposal.class),
                    Map.entry(
                            "StoryWorkOrder",
                            org.fuin.porelo.contracts.planner.StoryWorkOrder.class),
                    Map.entry("StartedTask", org.fuin.porelo.contracts.planner.StartedTask.class),
                    Map.entry("HeldGroup", org.fuin.porelo.contracts.planner.HeldGroup.class),
                    Map.entry(
                            "PlanHeldReason",
                            org.fuin.porelo.contracts.planner.PlanHeldReason.class),
                    Map.entry("StartsHold", org.fuin.porelo.contracts.planner.StartsHold.class),
                    Map.entry(
                            "PlanWorkGroup", org.fuin.porelo.contracts.planner.PlanWorkGroup.class),
                    Map.entry(
                            "AssistantStarted",
                            org.fuin.porelo.contracts.planner.AssistantStarted.class),
                    Map.entry(
                            "AssistantStart",
                            org.fuin.porelo.contracts.planner.AssistantStart.class),
                    Map.entry(
                            "PlanRepositoryWork",
                            org.fuin.porelo.contracts.planner.PlanRepositoryWork.class),
                    Map.entry("PlanWorker", org.fuin.porelo.contracts.planner.PlanWorker.class),
                    Map.entry("TaskRole", org.fuin.porelo.contracts.planner.TaskRole.class),
                    Map.entry("PlanOffer", org.fuin.porelo.contracts.planner.PlanOffer.class),
                    Map.entry(
                            "IssueReadingRounds",
                            org.fuin.porelo.contracts.planner.IssueReadingRounds.class),
                    Map.entry(
                            "PlanningStartTask",
                            org.fuin.porelo.contracts.planner.PlanningStartTask.class),
                    Map.entry("GivenFile", org.fuin.porelo.contracts.planner.GivenFile.class),
                    Map.entry(
                            "PlanningStartParameters",
                            org.fuin.porelo.contracts.planner.PlanningStartParameters.class),
                    Map.entry("RunPlace", org.fuin.porelo.contracts.planner.RunPlace.class),
                    Map.entry("GatePush", org.fuin.porelo.contracts.planner.GatePush.class),
                    Map.entry("TaskEnded", org.fuin.porelo.contracts.planner.TaskEnded.class),
                    Map.entry("Landing", org.fuin.porelo.contracts.planner.Landing.class),
                    Map.entry("TaskRefusal", org.fuin.porelo.contracts.planner.TaskRefusal.class),
                    Map.entry(
                            "StoryWorkReply",
                            org.fuin.porelo.contracts.planner.StoryWorkReply.class),
                    Map.entry(
                            "TaskEventReply",
                            org.fuin.porelo.contracts.planner.TaskEventReply.class),
                    Map.entry("ReadingReply", org.fuin.porelo.contracts.planner.ReadingReply.class),
                    Map.entry(
                            "PlanOverBound", org.fuin.porelo.contracts.planner.PlanOverBound.class),
                    Map.entry(
                            "PlanBoundReached",
                            org.fuin.porelo.contracts.planner.PlanBoundReached.class),
                    Map.entry(
                            "ProjectWorkReply",
                            org.fuin.porelo.contracts.planner.ProjectWorkReply.class),
                    Map.entry("PlanStock", org.fuin.porelo.contracts.planner.PlanStock.class),
                    Map.entry(
                            "ReleaseRepository",
                            org.fuin.porelo.contracts.planner.ReleaseRepository.class),
                    Map.entry(
                            "ProjectWorkRun",
                            org.fuin.porelo.contracts.planner.ProjectWorkRun.class),
                    Map.entry(
                            "ProjectWorkTask",
                            org.fuin.porelo.contracts.planner.ProjectWorkTask.class),
                    Map.entry(
                            "ProjectWorkNeed",
                            org.fuin.porelo.contracts.planner.ProjectWorkNeed.class),
                    Map.entry("PlanWork", org.fuin.porelo.contracts.planner.PlanWork.class),
                    Map.entry("StoryWork", org.fuin.porelo.contracts.planner.StoryWork.class),
                    Map.entry("IssueWork", org.fuin.porelo.contracts.planner.IssueWork.class),
                    Map.entry(
                            "IssueAnswered", org.fuin.porelo.contracts.planner.IssueAnswered.class),
                    Map.entry(
                            "IssueReported", org.fuin.porelo.contracts.planner.IssueReported.class),
                    Map.entry("TaskReported", org.fuin.porelo.contracts.planner.TaskReported.class),
                    Map.entry("NeedAnswered", org.fuin.porelo.contracts.planner.NeedAnswered.class),
                    Map.entry(
                            "PlanRunningWork",
                            org.fuin.porelo.contracts.planner.PlanRunningWork.class),
                    Map.entry("PlanWorkNeed", org.fuin.porelo.contracts.planner.PlanWorkNeed.class),
                    Map.entry("PlanWatch", org.fuin.porelo.contracts.planner.PlanWatch.class),
                    Map.entry("WatchFinding", org.fuin.porelo.contracts.planner.WatchFinding.class),
                    Map.entry("WatchedTask", org.fuin.porelo.contracts.planner.WatchedTask.class),
                    Map.entry("PlanDeputy", org.fuin.porelo.contracts.planner.PlanDeputy.class),
                    Map.entry(
                            "PlanDeputyAct", org.fuin.porelo.contracts.planner.PlanDeputyAct.class),
                    Map.entry(
                            "PlanDeputyRun", org.fuin.porelo.contracts.planner.PlanDeputyRun.class),
                    Map.entry(
                            "PlanDeputySwitch",
                            org.fuin.porelo.contracts.planner.PlanDeputySwitch.class),
                    Map.entry("NeedVersions", org.fuin.porelo.contracts.planner.NeedVersions.class),
                    Map.entry(
                            "IssueWorkReply",
                            org.fuin.porelo.contracts.planner.IssueWorkReply.class),
                    Map.entry("WorkFrame", org.fuin.porelo.contracts.planner.WorkFrame.class),
                    Map.entry("PlanWorkTask", org.fuin.porelo.contracts.planner.PlanWorkTask.class),
                    Map.entry(
                            "PlanWorkIssue", org.fuin.porelo.contracts.planner.PlanWorkIssue.class),
                    Map.entry("Finding", org.fuin.porelo.contracts.planner.Finding.class),
                    Map.entry("ProjectRow", org.fuin.porelo.contracts.planner.ProjectRow.class),
                    Map.entry("Level", org.fuin.porelo.contracts.planner.Level.class),
                    Map.entry("Idea", NewIdeas.Idea.class),
                    Map.entry("IdeaStory", NewIdeas.Story.class));

    /** Every controller of the planner, found as Spring finds them, so none escapes the check. */
    private static Set<Class<?>> controllers() throws ClassNotFoundException {
        final ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        final Set<Class<?>> found = new HashSet<>();
        for (final BeanDefinition bean :
                scanner.findCandidateComponents(PlannerApplication.class.getPackageName())) {
            found.add(Class.forName(bean.getBeanClassName()));
        }
        return found;
    }

    private static JsonNode description;

    /** The pattern the description gives a held change's field, read from it. */
    static final java.util.regex.Pattern HELD_FIELD = heldField();

    private static java.util.regex.Pattern heldField() {
        try (InputStream in =
                ApiMatchesDescriptionTest.class.getResourceAsStream(
                        "/" + DescriptionController.RESOURCE)) {
            return java.util.regex.Pattern.compile(
                    new ObjectMapper()
                            .readTree(in)
                            .get("components")
                            .get("schemas")
                            .get("HeldChange")
                            .get("properties")
                            .get("field")
                            .get("pattern")
                            .asText());
        } catch (final java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aHeldChangeNamesAStorysSectionByItsHeadingAndNoOtherFieldWithAHash() {
        // Harm: a held section edit answered with a field its own schema refuses.
        assertThat(HELD_FIELD.asMatchPredicate())
                .accepts("plan", "whatMustBeTrue", "section:The shape", "section:Why 2?")
                .rejects("section:", "section:A#B", "section:A\nB", "Section:x", "1st");
    }

    @BeforeAll
    static void read() throws Exception {
        try (InputStream in =
                ApiMatchesDescriptionTest.class.getResourceAsStream(
                        "/" + DescriptionController.RESOURCE)) {
            assertThat(in).as("the description on the class path").isNotNull();
            description = new ObjectMapper().readTree(in);
        }
    }

    /** Guards the parameters, answer members and refusals consumed by generated tools. */
    @Test
    void pagedReadsDescribeTheirContinuationFiltersAndBoardChangeRefusal() {
        // Harm: generated tools cannot reach the rest of the board or recognize a stale page.
        for (final String path : List.of("stories", "outline", "issues", "search")) {
            final JsonNode operation =
                    description.path("paths").path("/projects/{project}/" + path).path("get");
            final List<String> parameters = new ArrayList<>();
            operation
                    .path("parameters")
                    .forEach(
                            parameter ->
                                    parameters.add(
                                            parameter.has("$ref")
                                                    ? parameter.path("$ref").asText()
                                                    : parameter.path("name").asText()));
            assertThat(parameters)
                    .as("%s can request another bounded page", path)
                    .contains(
                            "#/components/parameters/Parameters.PageLimit",
                            "#/components/parameters/Parameters.PageAfter");
            if (!path.equals("search")) {
                assertThat(parameters)
                        .as("%s exposes repeated selection filters", path)
                        .contains(
                                "#/components/parameters/Parameters.ReadState",
                                "#/components/parameters/Parameters.ReadRepository");
            }
            if (path.equals("stories") || path.equals("outline")) {
                assertThat(parameters)
                        .as("%s selects by priority", path)
                        .contains("#/components/parameters/Parameters.ReadPriority");
            }
            assertThat(operation.at("/responses/422/description").asText())
                    .as("%s cannot return oversized metadata", path)
                    .contains("PageTooLarge");
            assertThat(operation.at("/responses/409/description").asText())
                    .as("%s describes both board changes and existing directory refusals", path)
                    .contains("PageChanged", "ItemsDirectoryRefused");
            for (final String status : List.of("422", "409")) {
                assertThat(
                                operation
                                        .at(
                                                "/responses/"
                                                        + status
                                                        + "/content/application~1problem+json/schema/$ref")
                                        .asText())
                        .as("%s answers %s as the tracker's problem", path, status)
                        .isEqualTo("#/components/schemas/TrackerProblem");
            }
        }
        for (final String schema : List.of("StoryList", "Outline", "IssueList", "SearchAnswer")) {
            final Set<String> required = new HashSet<>();
            description
                    .path("components")
                    .path("schemas")
                    .path(schema)
                    .path("required")
                    .forEach(member -> required.add(member.asText()));
            assertThat(required)
                    .as("%s always answers a continuation, null at the end", schema)
                    .contains("next");
        }
    }

    @Test
    void everyOperationIsServedAndEveryServedPathIsDescribedWithItsAnswer() throws Exception {
        // An undocumented or missing operation breaks the window's calls.
        final Map<String, String> described = new TreeMap<>();
        description
                .get("paths")
                .properties()
                .forEach(
                        path ->
                                path.getValue()
                                        .properties()
                                        .forEach(
                                                operation -> {
                                                    if (Set.of("get", "put", "post", "delete")
                                                            .contains(operation.getKey())) {
                                                        described.put(
                                                                operation.getKey().toUpperCase()
                                                                        + " "
                                                                        + path.getKey(),
                                                                answer(operation.getValue()));
                                                    }
                                                }));
        final Map<String, String> served = new TreeMap<>();
        final Set<Class<?>> controllers = controllers();
        assertThat(controllers)
                .as("the controllers found")
                .contains(BoardController.class, HealthController.class, MockController.class);
        for (final Class<?> controller : controllers) {
            for (final Method method : controller.getDeclaredMethods()) {
                final GetMapping get = method.getAnnotation(GetMapping.class);
                final PutMapping put = method.getAnnotation(PutMapping.class);
                final PostMapping post = method.getAnnotation(PostMapping.class);
                final DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
                if (get != null) {
                    served.put(
                            "GET " + path(get.value(), get.path()),
                            schemaOf(method.getGenericReturnType()));
                }
                if (put != null) {
                    served.put(
                            "PUT " + path(put.value(), put.path()),
                            schemaOf(method.getGenericReturnType()));
                }
                if (post != null) {
                    served.put(
                            "POST " + path(post.value(), post.path()),
                            schemaOf(method.getGenericReturnType()));
                }
                if (delete != null) {
                    served.put(
                            "DELETE " + path(delete.value(), delete.path()),
                            schemaOf(method.getGenericReturnType()));
                }
            }
        }
        assertThat(described)
                .as("the description's operations and their answers, against the controllers'")
                .isNotEmpty()
                .containsKeys(
                        "GET /health",
                        "GET /projects",
                        "POST /projects/{project}/stories/{story}/proposal",
                        "POST /projects/{project}/stories/{story}/work",
                        "POST /projects/{project}/stories",
                        "GET /projects/{project}/issues",
                        "PUT /projects/{project}/issues/{issue}/fields",
                        "PUT /projects/{project}/stories/{story}/issues",
                        "PUT /projects/{project}/issues/{issue}/blockedBy",
                        "PUT /projects/{project}/issues/{issue}/text",
                        "PUT /projects/{project}/stories/{story}/text",
                        "POST /projects/{project}/issues/{issue}/comments",
                        "POST /projects/{project}/items",
                        "POST /projects/{project}/states",
                        "POST /projects/{project}/changes",
                        "PUT /projects/{project}/fields")
                .isEqualTo(served);
    }

    @Test
    void aStartOrderNamesNoMemberForAPartThePlannerNeverHandsOnAndTakesNoOther() {
        // Harm: a member that would be handed to Start unread, such as credentials, a clearance or
        // an upstream, or a role word Start no longer takes, reaches Porelo with the order.
        final JsonNode order = description.at("/components/schemas/PlanningStartTask");
        final Set<String> members = new TreeSet<>();
        order.path("properties").fieldNames().forEachRemaining(members::add);
        assertThat(members)
                .as("the start order's members")
                .isNotEmpty()
                .doesNotContain("credentials", "clearance", "upstream", "runRole", "reads");
        assertThat(closed(order)).as("the start order takes no other member").isTrue();
    }

    @Test
    void anOrdersAnswerIsClosedAndNamesEveryOfferByItsUuid() {
        // Harm: a window built against the description takes any text for an offer's id, or a
        // member the planner never answers, and binds a start to it.
        for (final String schema : List.of("StoryWorkOrder", "StartedTask", "PlanningStartTask")) {
            assertThat(closed(description.at("/components/schemas/" + schema)))
                    .as("%s takes no other member", schema)
                    .isTrue();
        }
        for (final String member :
                List.of(
                        "StartedTask/properties/offer",
                        "StartedTask/properties/key",
                        "PlanningStartTask/properties/offer")) {
            assertThat(description.at("/components/schemas/" + member + "/format").asText())
                    .as("%s is an offer's UUID", member)
                    .isEqualTo("uuid");
        }
    }

    @Test
    void everyAnswerRecordHasExactlyTheFieldsOfItsSchema() {
        // Missing or unexpectedly required fields can silently change the window's decisions.
        final JsonNode schemas = description.get("components").get("schemas");
        final List<Map.Entry<String, Class<?>>> records = new ArrayList<>(SCHEMAS.entrySet());
        // The contract's own records are made from the same file.
        records.removeIf(entry -> entry.getValue().getPackageName().equals(GENERATED));
        for (final Map.Entry<String, Class<?>> entry : records) {
            final JsonNode schema = schemas.get(entry.getKey());
            assertThat(schema).as("schema %s in the description", entry.getKey()).isNotNull();
            final Set<String> properties = new TreeSet<>();
            final Set<String> required = new TreeSet<>();
            fields(schemas, schema, properties, required);
            final RecordComponent[] components = entry.getValue().getRecordComponents();
            assertThat(names(components))
                    .as("the fields of %s against its schema", entry.getValue().getSimpleName())
                    .isNotEmpty()
                    .isEqualTo(properties);
            final Set<String> always = new TreeSet<>();
            for (final RecordComponent component : components) {
                final JsonInclude own = component.getAccessor().getAnnotation(JsonInclude.class);
                final JsonInclude include =
                        own != null ? own : entry.getValue().getAnnotation(JsonInclude.class);
                final boolean leftOut =
                        include != null && include.value() == JsonInclude.Include.NON_NULL;
                if (!leftOut
                        && !AnswerRecordsTest.SENT_THOUGH_OPTIONAL.contains(
                                entry.getKey() + "." + AnswerRecordsTest.wireName(component))) {
                    always.add(AnswerRecordsTest.wireName(component));
                }
            }
            assertThat(always)
                    .as(
                            "the fields %s always writes, against those its schema requires",
                            entry.getValue().getSimpleName())
                    .isEqualTo(required);
        }
    }

    @Test
    void theDescriptionAndTheDocumentNameTheBodyBoundTheFilterKeeps() throws Exception {
        // Harm: the window or a reader told of a bound the planner no longer keeps.
        final List<String> bounds = List.of("larger than " + AccessFilter.MOST_BODY + " bytes");
        assertThat(description.at("/info/description").asText().replaceAll("\\s+", " "))
                .as("the description's own words")
                .contains(bounds);
        final Map<String, String> refused = new TreeMap<>();
        description
                .get("paths")
                .properties()
                .forEach(
                        path ->
                                path.getValue()
                                        .properties()
                                        .forEach(
                                                method -> {
                                                    if (method.getValue().has("responses")) {
                                                        refused.put(
                                                                method.getKey()
                                                                        + " "
                                                                        + path.getKey(),
                                                                method.getValue()
                                                                        .at(
                                                                                "/responses/401/description")
                                                                        .asText()
                                                                        .replaceAll("\\s+", " "));
                                                    }
                                                }));
        // The one call without a signature, which no 401 refuses.
        assertThat(refused.remove("get /run")).as("the refused call of GET /run").isEmpty();
        assertThat(refused)
                .as("each operation's refused call")
                .isNotEmpty()
                .allSatisfy((operation, words) -> assertThat(words).contains(bounds));
        assertThat(
                        java.nio.file.Files.readString(
                                        java.nio.file.Path.of("../../doc/how-it-works.md"))
                                .replaceAll("\\s+", " "))
                .as("the planner's document")
                .contains(bounds);
    }

    @Test
    void aKeyIsTakenByExactlyTheOperationsWhoseEveryBodyNamesIt() {
        // Harm: a caller's key that the description names and the planner passes by is no key at
        // all: the save sent again is written twice.
        final JsonNode schemas = description.get("components").get("schemas");
        final Set<String> described = new TreeSet<>();
        final Set<String> taken = new TreeSet<>();
        description
                .get("paths")
                .properties()
                .forEach(
                        path ->
                                path.getValue()
                                        .properties()
                                        .forEach(
                                                method -> {
                                                    final String operation =
                                                            method.getKey()
                                                                            .toUpperCase(
                                                                                    java.util.Locale
                                                                                            .ROOT)
                                                                    + " "
                                                                    + path.getKey()
                                                                            .replace(
                                                                                    "/projects/{project}",
                                                                                    "");
                                                    if (KeyedSaves.OPERATIONS.stream()
                                                            .anyMatch(
                                                                    each ->
                                                                            each.matcher(operation)
                                                                                    .matches())) {
                                                        taken.add(operation);
                                                    }
                                                    final JsonNode body =
                                                            method.getValue().path("requestBody");
                                                    if (body.isMissingNode()) {
                                                        return;
                                                    }
                                                    final List<JsonNode> bodies = new ArrayList<>();
                                                    body.get("content")
                                                            .forEach(
                                                                    each ->
                                                                            bodies(
                                                                                    schemas,
                                                                                    each.get(
                                                                                            "schema"),
                                                                                    bodies));
                                                    final long keyed =
                                                            bodies.stream()
                                                                    .filter(
                                                                            each ->
                                                                                    each.path(
                                                                                                    "properties")
                                                                                            .has(
                                                                                                    KeyedSaves
                                                                                                            .MEMBER))
                                                                    .count();
                                                    assertThat(keyed)
                                                            .as(
                                                                    "the bodies of %s with a key",
                                                                    operation)
                                                            .isIn(0L, (long) bodies.size());
                                                    if (keyed > 0) {
                                                        described.add(operation);
                                                    }
                                                }));
        assertThat(described).as("the operations that take a key").hasSize(17).isEqualTo(taken);
    }

    /** Every form a body may have, each variant on its own. */
    private static void bodies(
            final JsonNode schemas, final JsonNode schema, final List<JsonNode> into) {
        if (schema.has("$ref")) {
            final String ref = schema.get("$ref").asText();
            bodies(schemas, schemas.get(ref.substring(ref.lastIndexOf('/') + 1)), into);
        } else if (schema.has("oneOf") || schema.has("anyOf")) {
            schema.path("oneOf").forEach(each -> bodies(schemas, each, into));
            schema.path("anyOf").forEach(each -> bodies(schemas, each, into));
        } else {
            into.add(schema);
        }
    }

    @Test
    void theTextEditsTakeExactlyTheMembersTheirSchemasName() {
        // A member the description names but the planner refuses, or one it takes unnamed, makes
        // the window's edit fail or write a part nobody described.
        final JsonNode schemas = description.get("components").get("schemas");
        final Map<String, Set<String>> taken =
                Map.of(
                        "IssueTextRequest", EditRequests.ISSUE_PARTS.keySet(),
                        "StoryTextRequest", EditRequests.STORY_PARTS.keySet());
        taken.forEach(
                (schema, parts) -> {
                    final Set<String> members = new TreeSet<>(parts);
                    members.add("title");
                    members.add("seen");
                    members.add("labels");
                    members.add("sections");
                    members.add("confirm");
                    if (schema.equals("IssueTextRequest")) {
                        members.add("paragraphs");
                    }
                    final Set<String> described = new TreeSet<>();
                    schemas.get(schema)
                            .get("properties")
                            .properties()
                            .forEach(member -> described.add(member.getKey()));
                    described.remove(KeyedSaves.MEMBER);
                    assertThat(described)
                            .as("the members of %s against those the planner reads", schema)
                            .contains("title", "seen", "labels")
                            .isEqualTo(members);
                });
    }

    @Test
    void aTextEditsMemberTakesNullExactlyWhereItsPartMayBeRemoved() {
        // Harm: a description that offers null for a part never removed has a caller send a
        // removal the planner refuses, and one that hides it leaves a part nobody can remove.
        final JsonNode schemas = description.get("components").get("schemas");
        Map.of(
                        "IssueTextRequest", EditRequests.ISSUE_PARTS,
                        "StoryTextRequest", EditRequests.STORY_PARTS)
                .forEach(
                        (schema, parts) -> {
                            assertThat(parts).as("the parts of %s", schema).isNotEmpty();
                            parts.forEach(
                                    (member, part) -> {
                                        assertThat(
                                                        types(
                                                                schemas.get(schema)
                                                                        .get("properties")
                                                                        .path(member)))
                                                .as("the types %s.%s takes", schema, member)
                                                .isEqualTo(
                                                        part.removable()
                                                                ? Set.of("null", "string")
                                                                : Set.of("string"));
                                    });
                        });
    }

    @Test
    void aStorysTextRequestTakesWhatItCoversAndWhatMustBeTrueAsTextOnly() {
        // Harm: a story's goal offered as removable, or missing from the description, has callers
        // send what the planner refuses or never write what the story is judged by.
        final JsonNode properties =
                description
                        .get("components")
                        .get("schemas")
                        .get("StoryTextRequest")
                        .get("properties");
        for (final String member : List.of("covers", "whatMustBeTrue")) {
            assertThat(EditRequests.STORY_PARTS)
                    .as("the parts of a story text")
                    .containsKey(member);
            assertThat(properties.path(member).path("type").asText())
                    .as("the type of %s", member)
                    .isEqualTo("string");
        }
    }

    @Test
    void everySchemaAnOperationAnswersIsAGeneratedRecord() {
        // A hand-written answer record slipping back in drifts from the description unseen.
        final JsonNode schemas = description.get("components").get("schemas");
        final Set<String> answered = answered(description);
        assertThat(answered)
                .as("the schemas the operations answer, nested ones too")
                .contains(
                        "Health",
                        "Board",
                        "BoardDelta",
                        "Issue",
                        "PlanWork",
                        "TaskEnded",
                        "Landing");
        for (final String schema : answered) {
            if (!schemas.path(schema).has("properties") && !schemas.path(schema).has("allOf")) {
                continue;
            }
            final Class<?> record = SCHEMAS.get(schema);
            assertThat(record == null ? "none" : record.getPackageName())
                    .as("the package of the record answering %s", schema)
                    .isEqualTo(GENERATED);
        }
    }

    /** The stream's patches retain omitted members and can clear present ones. */
    @Test
    void boardChangesDescribeEveryReplacementAndItsPredecessor() {
        // Harm: a generated patch silently loses a board member or its connection baseline.
        final JsonNode board = description.at("/components/schemas/Board");
        final JsonNode delta = description.at("/components/schemas/BoardDelta");
        final Set<String> boardMembers = new TreeSet<>();
        board.path("properties").fieldNames().forEachRemaining(boardMembers::add);
        // A change of what the tracker takes as files sends the board whole.
        boardMembers.remove("attachments");
        final Set<String> deltaMembers = new TreeSet<>();
        delta.path("properties").fieldNames().forEachRemaining(deltaMembers::add);
        assertThat(deltaMembers).as("every board member can change").containsAll(boardMembers);
        assertThat(deltaMembers)
                .as("the patch baseline, removals and orders")
                .contains(
                        "frame",
                        "after",
                        "before",
                        "removedStories",
                        "removedIssues",
                        "storyOrder",
                        "noStoryOrder");
        assertThat(board.at("/properties/noStory/items/$ref").asText())
                .as("the unassigned issue form")
                .isEqualTo("#/components/schemas/Issue");
        final Set<String> required = new TreeSet<>();
        delta.path("required").forEach(field -> required.add(field.asText()));
        assertThat(required)
                .as("only the patch envelope and upsert lists are always sent")
                .containsExactlyInAnyOrder(
                        "frame",
                        "after",
                        "before",
                        "revision",
                        "stories",
                        "removedStories",
                        "noStory",
                        "removedIssues");
    }

    /**
     * The schemas the operations of a description answer with success, nested ones too.
     *
     * @param description the description
     * @return the schemas' names
     */
    static Set<String> answered(final JsonNode description) {
        final JsonNode schemas = description.get("components").get("schemas");
        final Set<String> answered = new TreeSet<>();
        description
                .get("paths")
                .forEach(
                        path ->
                                path.forEach(
                                        operation ->
                                                operation
                                                        .path("responses")
                                                        .properties()
                                                        .forEach(
                                                                response -> {
                                                                    if (response.getKey()
                                                                            .startsWith("2")) {
                                                                        reached(
                                                                                schemas,
                                                                                response.getValue(),
                                                                                answered);
                                                                    }
                                                                })));
        // The events stream names its data in words only.
        for (final String data : List.of("Board", "BoardDelta", "WorkFrame")) {
            reached(
                    schemas,
                    new ObjectMapper()
                            .createObjectNode()
                            .put("$ref", "#/components/schemas/" + data),
                    answered);
        }
        return answered;
    }

    /** Collects every schema a part of the description refers to, however deep. */
    private static void reached(
            final JsonNode schemas, final JsonNode part, final Set<String> found) {
        if (part.isObject() && part.has("$ref")) {
            final String ref = part.get("$ref").asText();
            if (ref.startsWith("#/components/schemas/")) {
                final String name = ref.replace("#/components/schemas/", "");
                if (found.add(name)) {
                    reached(schemas, schemas.get(name), found);
                }
            }
            return;
        }
        part.forEach(child -> reached(schemas, child, found));
    }

    @Test
    void theHealthPatternsAreTheFormsThePlannerChecks() {
        // A description that lets the window accept a version or commit the planner refuses, or
        // the reverse.
        final JsonNode health = description.at("/components/schemas/Health/properties");
        assertThat(health.at("/version/pattern").asText())
                .as("the description's version pattern against PlannerBuild's")
                .isEqualTo("^" + PlannerBuild.VERSION.pattern() + "$");
        assertThat(health.at("/commit/pattern").asText())
                .as("the description's commit pattern against PlannerBuild's")
                .isEqualTo("^" + PlannerBuild.COMMIT.pattern() + "$");
    }

    @Test
    void theLabelNamePatternRefusesEveryCharacterTheStoresLabelRuleRefuses() {
        // Harm: the window takes a label name that hides or turns text, which the planner refuses
        // or a person reads as another label.
        final String ecma = description.at("/components/schemas/LabelName/pattern").asText();
        // Read without the u flag, a tag character stands as its surrogate pair; Java matches by
        // code points, so each pair is read as the range of code points it encodes.
        final java.util.regex.Matcher pairs =
                java.util.regex.Pattern.compile(
                                "\\\\u(D[89AB][0-9A-F]{2})\\[\\\\u(D[C-F][0-9A-F]{2})-\\\\u(D[C-F][0-9A-F]{2})\\]",
                                java.util.regex.Pattern.CASE_INSENSITIVE)
                        .matcher(ecma);
        final StringBuilder read = new StringBuilder();
        while (pairs.find()) {
            final char high = (char) Integer.parseInt(pairs.group(1), 16);
            pairs.appendReplacement(
                    read,
                    java.util.regex.Matcher.quoteReplacement(
                            String.format(
                                    "[\\x{%X}-\\x{%X}]",
                                    Character.toCodePoint(
                                            high, (char) Integer.parseInt(pairs.group(2), 16)),
                                    Character.toCodePoint(
                                            high, (char) Integer.parseInt(pairs.group(3), 16)))));
        }
        pairs.appendTail(read);
        final java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(read.toString());
        for (final int hidden :
                List.of(
                        0x0000, 0x001F, 0x007F, 0x0085, 0x009F, 0x00AD, 0x034F, 0x061C, 0x180E,
                        0x200B, 0x200F, 0x202A, 0x202E, 0x2060, 0x2064, 0x2066, 0x206F, 0xFEFF,
                        0x2028, 0x2029, 0xE0000, 0xE0001, 0xE0041, 0xE007F)) {
            final String name = "a" + Character.toString(hidden) + "b";
            assertThat(pattern.matcher(name).matches()).as("U+%04X", hidden).isFalse();
            assertThat(org.fuin.porelo.planner.store.TopicLabels.wellFormed(name))
                    .as("U+%04X by the store's rule", hidden)
                    .isFalse();
        }
        for (final String name :
                List.of("needs-design", "Größe 🙂", "a" + Character.toString(0xE0080))) {
            assertThat(pattern.matcher(name).matches()).as(name).isTrue();
            assertThat(org.fuin.porelo.planner.store.TopicLabels.wellFormed(name))
                    .as("%s by the store's rule", name)
                    .isTrue();
        }
    }

    @Test
    void theIdPatternsTakeTheIdsThePlannerTakes() {
        // Harm: the window refusing an item the planner serves, or sending one the planner refuses.
        final java.util.regex.Pattern story =
                java.util.regex.Pattern.compile(
                        description.at("/components/schemas/StoryId/pattern").asText());
        final java.util.regex.Pattern issue =
                java.util.regex.Pattern.compile(
                        description.at("/components/schemas/IssueId/pattern").asText());
        for (final String id :
                List.of(
                        "ST1",
                        "ST12345",
                        "XY03", // not-a-citation: an id's shape
                        "XY03.1", // not-a-citation: an id's shape
                        "porelo-planner#1",
                        "porelo-ai.github.io#123456789",
                        "repo#0",
                        "repo#01",
                        "repo#1234567890",
                        "Repo#1",
                        "a/b#1",
                        "a..b#1",
                        "repo#1#2",
                        "repo #1",
                        "#1",
                        "a".repeat(100) + "#1",
                        "a".repeat(101) + "#1")) {
            assertThat(story.matcher(id).matches())
                    .as("the description's StoryId against Ids.story for '%s'", id)
                    .isEqualTo(takes(() -> org.fuin.porelo.planner.store.Ids.story(id)));
            assertThat(issue.matcher(id).matches())
                    .as("the description's IssueId against Ids.issue for '%s'", id)
                    .isEqualTo(takes(() -> org.fuin.porelo.planner.store.Ids.issue(id)));
        }
    }

    @Test
    void noStoryOrIssueIsDescribedWithAnOldIdBesideItsReference() {
        // Harm: the window shows or sends an old id that names no item, since old ids are matched
        // to nothing.
        final List<String> named = new ArrayList<>();
        description
                .at("/components/schemas")
                .properties()
                .forEach(
                        schema -> {
                            if (schema.getValue().at("/properties").has("alias")) {
                                named.add(schema.getKey());
                            }
                        });
        assertThat(named).as("the schemas describing an alias").isEmpty();
        assertThat(description.at("/components/schemas").has("StoryAlias"))
                .as("a story alias described")
                .isFalse();
    }

    @Test
    void aGivenFilesNameIsTheNameThePlannerGivesAnIssuesText() {
        // Harm: the window refuses a stage's start over a tracker's issue, or takes a name with a
        // '#' or a path for a file Porelo mounts.
        final java.util.regex.Pattern name =
                java.util.regex.Pattern.compile(
                        description
                                .at("/components/schemas/GivenFile/properties/name/pattern")
                                .asText());
        for (final String issue :
                List.of(
                        "XY12", // not-a-citation: an id's shape
                        "XY12.1", // not-a-citation: an id's shape
                        "porelo-planner#12",
                        "a.b_c-d#1",
                        "NOMBA-123456",
                        "Ends-in-a-dot.")) {
            assertThat(
                            name.matcher(
                                            org.fuin.porelo.planner.core.StageOrder.given(
                                                    issue, java.util.Set.of()))
                                    .matches())
                    .as("the given file of %s", issue)
                    .isTrue();
        }
        for (final String refused :
                List.of(
                        "porelo-planner#12.md",
                        "a..b-1.md",
                        "../x-1.md",
                        "x/y-1.md",
                        "-porelo-planner.md")) {
            assertThat(name.matcher(refused).matches()).as("the name '%s'", refused).isFalse();
        }
    }

    @Test
    void theStartParametersTakeTheShapeTheWindowTakes() {
        // Harm: the description lets through parameters the window refuses, so a Start is refused
        // where the contract promised it, or one the window takes is refused here.
        final JsonNode parameters = description.at("/components/schemas/PlanningStartParameters");
        final java.util.regex.Pattern issue =
                java.util.regex.Pattern.compile(
                        followed(parameters.at("/properties/ISSUE/items"))
                                .path("pattern")
                                .asText());
        final java.util.regex.Pattern phase =
                java.util.regex.Pattern.compile(
                        followed(parameters.at("/properties/PHASE/items"))
                                .path("pattern")
                                .asText());
        assertThat(closed(parameters)).as("a parameter beside ISSUE and PHASE is refused").isTrue();
        assertThat(parameters.at("/required").toString())
                .as("both names are always given")
                .isEqualTo("[\"ISSUE\",\"PHASE\"]");
        assertThat(parameters.at("/properties/ISSUE/minItems").asInt())
                .as("at least one issue")
                .isEqualTo(1);
        assertThat(parameters.at("/properties/ISSUE/maxItems").asInt())
                .as("as many issues as Start takes values of a list")
                .isEqualTo(org.fuin.porelo.planner.core.StartParameters.MOST_ISSUES);
        assertThat(parameters.at("/properties/ISSUE/uniqueItems").asBoolean(false))
                .as("each issue once, as the planner and the window both hold")
                .isTrue();
        assertThat(parameters.at("/properties/PHASE/minItems").asInt())
                .as("exactly one phase")
                .isEqualTo(1);
        assertThat(parameters.at("/properties/PHASE/maxItems").asInt())
                .as("exactly one phase")
                .isEqualTo(1);
        assertThat(issue.matcher("porelo-ai/porelo-x#3").matches())
                .as("an owner's reference is taken")
                .isTrue();
        for (final String refused :
                List.of(
                        "a..b/porelo-x#3",
                        "a../porelo-x#3",
                        "porelo-ai/a..b#3",
                        "porelo-ai/porelo-x #3",
                        "porelo-ai/porelo-x\n#3")) {
            assertThat(issue.matcher(refused).matches())
                    .as("the issue '%s' is refused", refused)
                    .isFalse();
        }
        assertThat(phase.matcher("Analysis").matches()).as("a phase's name is taken").isTrue();
        for (final String refused : List.of(" ", "   ", "Analysis\nx")) {
            assertThat(phase.matcher(refused).matches())
                    .as("the phase '%s' is refused", refused)
                    .isFalse();
        }
    }

    @Test
    void aStartOrderAlwaysNamesTheScreeningSwitchAndHasNoWorkMember() {
        // Harm: a start without the switch leaves screening to Porelo's default, and a `work`
        // member the window no longer takes is refused by it.
        final JsonNode order = description.at("/components/schemas/PlanningStartTask");
        final Set<String> required = new TreeSet<>();
        order.path("required").forEach(name -> required.add(name.asText()));
        assertThat(required).as("the switch is required").contains("screenGiven");
        assertThat(order.at("/properties/screenGiven/type").asText())
                .as("a boolean")
                .isEqualTo("boolean");
        assertThat(order.path("properties").has("work"))
                .as("the order names no work member")
                .isFalse();
        assertThat(description.at("/components/schemas").has("TrackedWork"))
                .as("no tracked work is described")
                .isFalse();
    }

    private static boolean takes(final Runnable check) {
        try {
            check.run();
            return true;
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    @Test
    void theTextFormatPatternIsTheOneTheStoreChecks() {
        // A format the store gives that the description refuses breaks the window's reading of
        // every story and issue.
        assertThat(description.at("/components/schemas/TextFormat/pattern").asText())
                .as("the description's text format pattern against TextFormat's")
                .isEqualTo("^" + org.fuin.porelo.planner.store.TextFormat.NAME.pattern() + "$");
    }

    @Test
    void bothWorkOperationsDescribeTheirBodiesAndEveryRefusal() {
        // A refusal omitted from the contract can be treated as a successful decision by a client.
        for (final String suffix : List.of("proposal", "work")) {
            final JsonNode operation =
                    description
                            .get("paths")
                            .get("/projects/{project}/stories/{story}/" + suffix)
                            .get("post");
            assertThat(operation.at("/requestBody/required").asBoolean())
                    .as("both operations need a decision body")
                    .isTrue();
            assertThat(operation.at("/requestBody/content/application~1json/schema/$ref").asText())
                    .as("the body read by %s", suffix)
                    .isEqualTo(
                            "#/components/schemas/"
                                    + (suffix.equals("proposal")
                                            ? "StoryWorkProposalRequest"
                                            : "StoryWorkRequest"));
            final Set<String> statuses = new TreeSet<>();
            operation.get("responses").fieldNames().forEachRemaining(statuses::add);
            assertThat(statuses)
                    .as("documented answers for %s", suffix)
                    .isEqualTo(
                            suffix.equals("proposal")
                                    ? Set.of(
                                            "200", "400", "401", "403", "404", "409", "502", "503",
                                            "504")
                                    // A start's findings are written as a text edit is, refused
                                    // as one (422) before its order.
                                    : Set.of(
                                            "200", "400", "401", "403", "404", "409", "422", "502",
                                            "503", "504"));
        }
        final JsonNode tasks =
                description.at("/components/schemas/PlanProblemParameters/properties/tasks");
        assertThat(types(tasks))
                .as("running task names are an array rather than a string")
                .containsExactly("array");
        assertThat(types(tasks.path("items")))
                .as("each running task has a string name")
                .containsExactly("string");
    }

    @Test
    void theResultFormatDescribesExactlyTheMembersThePlannerReads() {
        // A member missing from the format lets a task write a result the planner reads otherwise.
        final JsonNode schemas = description.path("components").path("schemas");
        for (final Map.Entry<String, Class<?>> format :
                Map.<String, Class<?>>of(
                                "StageResultFile",
                                org.fuin.porelo.planner.core.HandedResults.File.class,
                                "StageResultIssue",
                                org.fuin.porelo.planner.core.HandedResults.Entry.class)
                        .entrySet()) {
            final Set<String> properties = new TreeSet<>();
            schemas.path(format.getKey())
                    .path("properties")
                    .fieldNames()
                    .forEachRemaining(properties::add);
            assertThat(properties)
                    .as("%s has exactly the members the planner reads", format.getKey())
                    .isEqualTo(names(format.getValue().getRecordComponents()));
        }
        final Set<String> required = new TreeSet<>();
        schemas.at("/StageResultIssue/required").forEach(field -> required.add(field.asText()));
        assertThat(required).as("the members every kind of result needs").isEqualTo(Set.of("id"));
    }

    @Test
    void taskReportsRequireAMachineAndWorkTasksKeepAnExplicitNullableMachine() {
        // Prevents missing machine routing and confusing an unknown machine with a name.
        final JsonNode schemas = description.path("components").path("schemas");
        for (final String name : List.of("TaskEventRequest", "PlanWorkTask")) {
            final JsonNode schema = schemas.path(name);
            final Set<String> required = new TreeSet<>();
            schema.path("required").forEach(field -> required.add(field.asText()));
            assertThat(required)
                    .as("%s always carries the machine field", name)
                    .contains("machine");
            final JsonNode machine = schema.path("properties").path("machine");
            assertThat(machine.path("minLength").asInt())
                    .as("%s excludes an empty machine name", name)
                    .isEqualTo(1);
            assertThat(machine.path("maxLength").asInt())
                    .as("%s bounds the machine name in characters", name)
                    .isEqualTo(128);
            final var pattern = java.util.regex.Pattern.compile(machine.path("pattern").asText());
            for (final String valid :
                    List.of("WSL Ubuntu Äpfel", "😀".repeat(128), " ", "../machine")) {
                assertThat(pattern.matcher(valid).find())
                        .as("%s permits a verbatim display name", name)
                        .isTrue();
            }
            for (final String invalid :
                    List.of(
                            "line\nbreak",
                            "line\rbreak",
                            "tab\tname",
                            "nul\u0000name",
                            "delete\u007fname",
                            "control\u0085name",
                            "line\u2028break",
                            "paragraph\u2029break",
                            "trailing\n",
                            "trailing\r",
                            "trailing\u2028",
                            "trailing\u2029")) {
                assertThat(pattern.matcher(invalid).find())
                        .as("%s excludes controls and line breaks", name)
                        .isFalse();
            }
        }
        assertThat(schemas.at("/TaskEventRequest/properties/machine/type").asText())
                .as("reports require a string machine name")
                .isEqualTo("string");
        assertThat(types(schemas.at("/PlanWorkTask/properties/machine")))
                .as("a work task always answers either a machine name or null")
                .containsExactlyInAnyOrder("string", "null");
    }

    @Test
    void lifecycleBodiesAndAllNamedRefusalsArePartOfTheContract() {
        // Prevents a window from treating an unknown report or lost record as permission to start
        // work.
        for (final String path :
                List.of(
                        "/projects/{project}/tasks/{task}/events",
                        "/projects/{project}/issues/{issue}/reading")) {
            final JsonNode operation = description.path("paths").path(path).path("post");
            final Set<String> statuses = new TreeSet<>();
            operation.path("responses").fieldNames().forEachRemaining(statuses::add);
            assertThat(statuses)
                    .as("every lifecycle refusal at %s is documented", path)
                    .containsExactlyInAnyOrder(
                            "200", "400", "401", "403", "404", "409", "422", "501", "502", "503",
                            "504");
        }
        final JsonNode stop =
                description
                        .path("paths")
                        .path("/projects/{project}/stories/{story}/work/stop")
                        .path("post");
        assertThat(stop.at("/requestBody/required").asBoolean())
                .as("stop takes an empty body still")
                .isFalse();
        assertThat(stop.at("/requestBody/content/application~1json/schema/$ref").asText())
                .as("stop's body names at most the run")
                .isEqualTo("#/components/schemas/StopRequest");
        final JsonNode event = description.path("components").path("schemas").path("TaskEnded");
        assertThat(event.path("required").toString())
                .as("all of Porelo's facts are required")
                .contains("at", "finished", "why", "answer", "unpushed")
                .doesNotContain("outcome");
    }

    @Test
    void theDescribedOutcomesAndReasonsAreExactlyThoseThePlannerTakesAndRaises() {
        // A window built against the description would send an outcome the planner refuses, so a
        // blocked end is never told, or refuse an answer raising a reason the description lacks.
        final JsonNode schemas = description.path("components").path("schemas");
        final Set<String> outcomes = taken(schemas.at("/TaskEnded/properties/outcome"));
        final Set<String> declared = new TreeSet<>();
        Arrays.stream(WorkEnds.Declared.values()).forEach(d -> declared.add(d.name()));
        assertThat(outcomes).as("the outcomes a task may declare").isEqualTo(declared);
        final Set<String> raised = new TreeSet<>();
        Arrays.stream(WorkEnds.Reason.values()).forEach(reason -> raised.add(reason.name()));
        for (final String reasons :
                List.of("/PlanWorkIssue/properties/reason", "/IssueWork/properties/attention")) {
            assertThat(answeredWords(schemas.at(reasons)))
                    .as("the reasons described at %s", reasons)
                    .containsAll(raised);
        }
    }

    @Test
    void theDescribedReasonsAStartPassesOverAreExactlyThoseThePlannerTakes() {
        // A window built against the description would offer a Start the planner refuses, or the
        // planner would start work over a reason the description keeps out, such as a block.
        assertThat(taken(description.at("/components/schemas/PassOver/properties/reason")))
                .as("the reasons a Start may pass over")
                .isEqualTo(new TreeSet<>(WorkRun.PASSABLE))
                .contains("FAILED")
                .doesNotContain("BLOCKED");
    }

    @Test
    void theDescribedEventsAndLandingNamesAreExactlyThoseThePlannerTakes() {
        // A window built against the description would send a landing the planner refuses, or
        // the planner would take one the description forbids, and no reader would ever start.
        final JsonNode schemas = description.path("components").path("schemas");
        final Set<String> events = taken(schemas.at("/TaskEventRequest/properties/event"));
        final Set<String> taken = new TreeSet<>();
        Arrays.stream(Event.values()).forEach(event -> taken.add(event.name()));
        assertThat(events).as("the events the window may report").isEqualTo(taken);
        final java.util.regex.Pattern name =
                java.util.regex.Pattern.compile(schemas.at("/RefName/pattern").asText());
        final java.util.regex.Pattern ref =
                java.util.regex.Pattern.compile(
                        schemas.at("/Landing/properties/ref/pattern").asText());
        final java.util.regex.Pattern commit =
                java.util.regex.Pattern.compile(
                        schemas.at("/Landing/properties/commit/pattern").asText());
        final String sha = "0123456789abcdef0123456789abcdef01234567";
        for (final String sample :
                List.of(
                        "main",
                        "feature/a-1",
                        "refs/landed/t/main",
                        "origin/landed/t/main",
                        "x".repeat(255),
                        "x".repeat(256),
                        "fix-ä",
                        "ä".repeat(255),
                        "ä".repeat(256),
                        "a\u2028b",
                        "a\u2029b",
                        "a\u0085b",
                        "a\u2028..b",
                        "a\u2028.lock",
                        "refs/a\u2029..b",
                        "main\n",
                        "a..b",
                        "a b",
                        "a\tb",
                        "a\u007fb",
                        "a~b",
                        "a^b",
                        "a:b",
                        "a?b",
                        "a*b",
                        "a[b",
                        "a\\b",
                        "-a",
                        "/a",
                        "a/",
                        "a.lock",
                        "refs/a..b",
                        "heads/main")) {
            // A described length counts characters (Unicode code points), as JSON Schema does.
            final int length = sample.codePointCount(0, sample.length());
            final boolean described =
                    name.matcher(sample).matches()
                            && length <= schemas.at("/RefName/maxLength").asInt();
            assertThat(described)
                    .as("the description and the planner agree on the name %s", sample)
                    .isEqualTo(WorkInputs.isBranch(sample));
            final boolean describedRef =
                    ref.matcher(sample).matches()
                            && length <= schemas.at("/Landing/properties/ref/maxLength").asInt();
            assertThat(describedRef)
                    .as("the description and the planner agree on the ref %s", sample)
                    .isEqualTo(
                            WorkInputs.isLanding(
                                    new NextStep.Landing("main", sample, "origin/main", sha)));
        }
        for (final String sample :
                List.of(sha, "0123456789abcdef".repeat(4), sha.toUpperCase(), sha + "0", "")) {
            assertThat(commit.matcher(sample).matches())
                    .as("the description and the planner agree on the commit %s", sample)
                    .isEqualTo(
                            WorkInputs.isLanding(
                                    new NextStep.Landing(
                                            "main", "refs/main", "origin/main", sample)));
        }
    }

    private static String answer(final JsonNode operation) {
        final JsonNode schema = operation.at("/responses/200/content/application~1json/schema");
        if (schema.path("type").asText().equals("array")) {
            return "List<"
                    + schema.at("/items/$ref").asText().replace("#/components/schemas/", "")
                    + ">";
        }
        final JsonNode ok = schema.path("$ref");
        return ok.isMissingNode() ? "" : ok.asText().replace("#/components/schemas/", "");
    }

    /** Checks array responses by their element type, so a wrong release row cannot pass. */
    private static String schemaOf(final Type type) {
        if (type instanceof ParameterizedType parameterized
                && parameterized.getRawType() == List.class) {
            return "List<" + schemaOf(parameterized.getActualTypeArguments()[0]) + ">";
        }
        if (type instanceof ParameterizedType parameterized) {
            return schemaOf(parameterized.getRawType());
        }
        if (type instanceof Class<?> raw) {
            return schemaOf(raw);
        }
        throw new IllegalArgumentException("No response schema for " + type);
    }

    @Test
    void writeAnswersDescribeVersionsAsTheSameMapTheNextWriteSees() {
        // Harm: a caller cannot pass the returned versions unchanged to its next write.
        final JsonNode schemas = description.path("components").path("schemas");
        for (final String name :
                List.of(
                        "EditSaved",
                        "BatchSaved",
                        "StoryAdded",
                        "WorkerSaved",
                        "PrioritySaved",
                        "IssueAdded",
                        "CorrectionSaved")) {
            final Set<String> required = new TreeSet<>();
            schemas.path(name).path("required").forEach(field -> required.add(field.asText()));
            assertThat(required).as("%s always returns versions", name).contains("versions");
            assertThat(schemas.path(name).at("/properties/versions/$ref").asText())
                    .as("%s uses the written versions map", name)
                    .isEqualTo("#/components/schemas/WrittenVersions");
        }
        assertThat(schemas.at("/WrittenVersions/additionalProperties/$ref").asText())
                .as("returned versions use the version format seen takes")
                .isEqualTo("#/components/schemas/Version");
        assertThat(schemas.at("/ItemResult/properties/version/$ref").asText())
                .as("an item's version uses the same format")
                .isEqualTo("#/components/schemas/Version");
    }

    private static String path(final String[] value, final String[] path) {
        return value.length > 0 ? value[0] : path[0];
    }

    private static String schemaOf(final Class<?> type) {
        if (type == ResponseEntity.class || type == SseEmitter.class || type == void.class) {
            return "";
        }
        return SCHEMAS.entrySet().stream()
                .filter(entry -> entry.getValue().equals(type))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(type.getSimpleName());
    }

    private static void fields(
            final JsonNode schemas,
            final JsonNode schema,
            final Set<String> properties,
            final Set<String> required) {
        if (schema.has("$ref")) {
            fields(
                    schemas,
                    schemas.get(schema.get("$ref").asText().replace("#/components/schemas/", "")),
                    properties,
                    required);
            return;
        }
        if (schema.has("allOf")) {
            schema.get("allOf").forEach(part -> fields(schemas, part, properties, required));
        }
        if (schema.has("properties")) {
            schema.get("properties").fieldNames().forEachRemaining(properties::add);
        }
        if (schema.has("required")) {
            schema.get("required").forEach(name -> required.add(name.asText()));
        }
    }

    /** The schema a reference leads to, or the schema itself where it stands inline. */
    private static JsonNode followed(final JsonNode schema) {
        return schema.has("$ref")
                ? followed(description.at(schema.get("$ref").asText().substring(1)))
                : schema;
    }

    /** The JSON types a schema allows, by its own type or by those of its choices. */
    private static Set<String> types(final JsonNode schema) {
        final JsonNode followed = followed(schema);
        final Set<String> types = new TreeSet<>();
        final JsonNode type = followed.path("type");
        if (type.isTextual()) {
            types.add(type.asText());
        }
        type.forEach(each -> types.add(each.asText()));
        followed.path("anyOf").forEach(choice -> types.addAll(types(choice)));
        followed.path("oneOf").forEach(choice -> types.addAll(types(choice)));
        return types;
    }

    /** The only values a schema takes. */
    private static Set<String> taken(final JsonNode schema) {
        final Set<String> values = new TreeSet<>();
        followed(schema).path("enum").forEach(value -> values.add(value.asText()));
        return values;
    }

    /** The words an answer's member is described with, named beside its plain type. */
    private static Set<String> answeredWords(final JsonNode schema) {
        final Set<String> words = new TreeSet<>();
        followed(schema).path("x-porelo-words").forEach(word -> words.add(word.asText()));
        return words;
    }

    /** Whether a schema takes no member beside those it names. */
    private static boolean closed(final JsonNode schema) {
        final JsonNode others = followed(schema).path("unevaluatedProperties");
        return others.path("not").isObject() && others.path("not").isEmpty();
    }

    private static Set<String> names(final RecordComponent[] components) {
        final Set<String> names = new TreeSet<>();
        Arrays.stream(components)
                .forEach(component -> names.add(AnswerRecordsTest.wireName(component)));
        return names;
    }
}
