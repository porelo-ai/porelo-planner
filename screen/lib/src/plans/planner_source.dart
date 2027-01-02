import 'package:flutter/foundation.dart' show ValueListenable, ValueNotifier, immutable;
import 'package:porelo_contracts_planner/planner.dart'
    show
        AssistantStart,
        AssistantStarted,
        IssueWorkReply,
        Landing,
        Move,
        Moves,
        Plan,
        PlanCandidates,
        PlanDraft,
        PlanDraftIssue,
        PlanEvents,
        PlanInputs,
        PlanInputsRequest,
        PlanPreview,
        PlanReadMark,
        PlanReleased,
        PlanReport,
        PlanVariant,
        PlansList,
        ProjectWorkReply,
        ReadingReply,
        RunAtWork,
        StoryWorkOrder,
        StoryWorkProposal,
        StoryWorkReply,
        StoryWorkRequest,
        TaskEventKind,
        TaskRefusal;

import '../shared/client.dart';
import 'plan_durations.dart';
import 'plan_read.dart';
import 'run_models.dart';
import 'work_rule.dart';
import 'work_models.dart';

/// The story without issues an assistant is started for, by its [id], and its version on the board as [seen].
typedef AssistantStory = ({String id, Map<String, String> seen});

/// The runs and the plans one provider keeps: what works on a project's stories, and what a plan holds for them.
///
/// A refusal arrives as a [PlanningRefusal], a call the provider does not offer as a [PlanningUnsupported].
abstract interface class PlannerSource {
  /// The provider's name for a person, shown beside its answers.
  String get label;

  /// The runs of [project] as the provider told them last, joined to its board by their revision; null before it told
  /// any and where an answer of its did not follow. It tells its listeners of each change.
  ValueListenable<WorkRead?> watchWork(String project);

  /// The work rules of [project] as the provider answered them last, with their faults; null while they are not known.
  /// They are read when the runs told name another digest of them than that of the last read, and it tells its listeners
  /// of each change.
  ValueListenable<WorkRulesRead?> watchRules(String project);

  /// Reads the proposed tasks and participants for a working state; with [issues], for those of the story's issues
  /// alone.
  Future<StoryWorkProposal> proposeStoryWork(String project, String story, String to, {List<String>? issues});

  /// Hands the checked order to the planner, which records the run, starts the tasks itself and answers each start in
  /// the order's `starts`.
  Future<StoryWorkOrder> startStoryWork(StoryWorkRequest request);

  /// Reads the lines [project]'s `project.yml` still lacks for the person's assistant, none where it lacks nothing. A
  /// file that cannot be read is a refusal, never an empty answer.
  Future<AssistantStart> getAssistantStart(String project);

  /// Offers the person's assistant for [project] with [words], the person's first words.
  ///
  /// The offer belongs to no story: the planner records no run for it. The planner starts it with [agent] and [model],
  /// which come together, or its work rules' first where both are null, and answers what became of the start. A project
  /// whose file does not let it write to the board is refused as `ProjectFileLacks` with the lines it lacks. With
  /// [story] the planner first moves that story, which has no issue, into its pre-analysis and starts the assistant for
  /// it; a refused move starts nothing.
  Future<AssistantStarted> startAssistant(
    String project,
    String words, {
    String? agent,
    String? model,
    AssistantStory? story,
    String? requestKey,
  });

  /// Reads current work and any ended outcome for a story.
  Future<StoryWorkReply> getStoryWork(String project, String story);

  /// The runs with a task at work over [moves]: over a story the batch moves, or an issue it moves or carries along;
  /// empty where none works there. Writes nothing.
  Future<List<RunAtWork>> movesOverWork(String project, List<Move> moves);

  /// Stops the story's work without changing its planning state; with [run], only while that run stands, and with the
  /// [tasks] and [offers] the person was shown, only while it has no others. With [move], the batch saved right after,
  /// nothing is stopped when the planner would refuse that batch. The planner ends the tasks itself.
  Future<StoryWorkReply> stopStoryWork(
    String project,
    String story, {
    String? run,
    List<String>? tasks,
    List<String>? offers,
    Moves? move,
  });

  /// Has the run of [story] save again the task's end the held save [save] keeps, which the store refused before it
  /// wrote; refused as `SaveOfRun` when the run keeps no such save.
  Future<StoryWorkReply> resaveWork(String project, String story, String save);

  /// Reads one issue's work with its last findings.
  Future<IssueWorkReply> getPlanningIssue(String project, String issue);

  /// Sends a decision for one stopped reading round, bound to the versions [seen]; only a rework takes [rework], and
  /// without it the planner takes the Reworking rule's first mode and model.
  Future<ReadingReply> resolveIssueReading(
    String project,
    String story,
    String issue,
    int round,
    String choice,
    Map<String, String> seen, {
    String? comment,
    PlanningRework? rework,
  });

  /// The plan of [project] the screen shows, as last computed, with its placements: the plan [plan] where one is named,
  /// else of the plans the planner lists the newest running one, else the newest. A project without a plan, and a plan
  /// named that the project does not hold, are refused as `NoPlan`.
  Future<PlanRead> readPlan(String project, {String? plan});

  /// One page of the events of the plan [plan] of [project] from the revision [since], 1 and on; a revision the
  /// planner no longer keeps is refused as `RevisionGone` with the oldest kept revision in its `oldest` parameter.
  Future<PlanEvents> readPlanEvents(String project, String plan, {required int since});

  /// One page of what happened under the plan [plan] of [project], running or ended, from the revision [since]; without
  /// one from after what the person marked as read, or from the plan's start. A revision the planner no longer keeps is
  /// refused as `RevisionGone` with the oldest kept revision in its `oldest` parameter.
  Future<PlanReport> readPlanReport(String project, String plan, {int? since});

  /// Marks the plan [plan] of [project] as read by the person up to [revision], and answers the mark as it then stands:
  /// it moves only forward. A revision the plan does not have is refused as `InvalidInput`.
  Future<PlanReadMark> markPlanRead(String project, String plan, int revision);

  /// The 80th percentile of the minutes finished issues of each size took, per repository and for the project, as
  /// the planner's view `durations` answers them; empty where the planner measured none.
  Future<PlanDurations> readDurations(String project);

  /// Gives the running plan [plan] of [project] the person's [name], on the plan's revision [seen] the person saw;
  /// answers the plan without its placements. A stale [seen] is refused as `PlanChanged`, a name outside its rules as
  /// `InvalidInput`, a plan that no longer runs as `NoPlan`.
  Future<Plan> renamePlan(String project, String plan, String name, int seen);

  /// Switches the deputy of the running plan [plan] of [project] to [on], and answers the plan without its placements;
  /// the value it has already changes nothing. A project without a deputy's role is refused as `InvalidSettings`, a plan
  /// that does not run as `NoPlan`.
  Future<Plan> switchDeputy(String project, String plan, {required bool on});

  /// Ends the running plan [plan] of [project], seen at its revision [seen], as the person decides, and answers the
  /// plan as it then stands. A stale [seen] is refused as `PlanChanged`, a plan that no longer runs as `NoPlan`.
  Future<Plan> endPlan(String project, String plan, int seen);

  /// Sets the order of the running plan [plan] of [project] to [issues], each named by its group (`<story>:<issue>`,
  /// or `<issue>` for an issue of no story; a sub-issue's step goes with its issue and is not named), on the plan's
  /// revision [seen]; the plan is placed anew, which a read then answers. A stale [seen] is refused as `PlanChanged`.
  /// An issue the plan holds and [issues] leaves out is taken out of the plan by the mock; the planner keeps it and
  /// places it after the issues [issues] names.
  Future<void> orderPlan(String project, String plan, List<String> issues, int seen);

  /// Sets the inputs of the running plan [plan] of [project] that [inputs] names, each other one staying as it is, on
  /// the plan's revision it was seen at; the planner places the plan anew, which a read then answers. A stale one is
  /// refused as `PlanChanged`, sub-agents above [planMostSubAgents] or a lane the plan does not know as `InvalidInput`.
  Future<void> setPlanInputs(String project, String plan, PlanInputsRequest inputs);

  /// The running plan [plan] of [project] as [inputs] would place it now, each input left out standing as it is, on the
  /// plan's revision [seen]; nothing is changed. A stale [seen] is refused as `PlanChanged`, a plan that no longer runs
  /// as `NoPlan`, and an issue, a story or a lane the plan does not know, or sub-agents above [planMostSubAgents], as
  /// `InvalidInput`.
  Future<PlanPreview> previewPlan(String project, String plan, PlanInputs inputs, int seen);

  /// Every variant the person kept of the plan [plan] of [project], ordered by name; empty for an ended plan. A draft
  /// and a plan the project does not hold are refused as `NoPlan`.
  Future<List<PlanVariant>> readVariants(String project, String plan);

  /// Keeps the present inputs of the running plan [plan] of [project] as the variant [name], on the plan's revision
  /// [seen]; a variant kept under that name is replaced. A stale [seen] is refused as `PlanChanged`, a plan that no
  /// longer runs as `NoPlan`, a name outside its rules as `InvalidInput`, one variant too many as `VariantLimit` and one
  /// too large as `VariantTooLarge`.
  Future<PlanVariant> keepVariant(String project, String plan, String name, int seen);

  /// Removes the variant [name] of the running plan [plan] of [project]; one the plan does not hold is refused as
  /// `NoVariant`, a plan that no longer runs as `NoPlan`.
  Future<void> removeVariant(String project, String plan, String name);

  /// Makes the inputs of the variant [name] those of the running plan [plan] of [project], on the plan's revision
  /// [seen]; the plan is placed anew, which a read then answers, and the variant stays. Refused as [removeVariant] and
  /// [setPlanInputs] are, and as `InvalidInput` where the variant's end is over and not the plan's.
  Future<void> takeVariant(String project, String plan, String name, int seen);

  /// Makes a new draft of [project] of [issues], in the person's order, under an id the planner makes, and answers it
  /// with its open checks; [issues] may be empty. An issue named twice is refused as `InvalidSettings`.
  Future<PlanDraft> createDraft(String project, List<PlanDraftIssue> issues);

  /// The draft [plan] of [project] with its open checks. A plan the project does not hold, one that is no draft and a
  /// deleted draft are refused as `NoPlan`.
  Future<PlanDraft> readDraft(String project, String plan);

  /// Makes [issues] the issues of the draft [plan] of [project], in the person's order, and [modes] the work mode chosen
  /// for each story and issue of no story, by its id, on the draft's revision [seen], and answers the draft with its
  /// open checks. A run [modes] leaves out has no choice. A stale [seen] is refused as `PlanChanged`, an issue named
  /// twice or a mode the run's rule does not offer as `InvalidSettings`, a draft that is gone as `NoPlan`.
  Future<PlanDraft> putDraft(
    String project,
    String plan,
    List<PlanDraftIssue> issues,
    int seen, {
    Map<String, String> modes = const {},
  });

  /// Deletes the draft [plan] of [project] seen at its revision [seen]; nothing on the board changes. A stale [seen] is
  /// refused as `PlanChanged`, a draft that is gone as `NoPlan`.
  Future<void> deleteDraft(String project, String plan, int seen);

  /// What a draft of [project] could hold: of each issue of the board whether a draft can release it, and if not, why,
  /// judged by the rules a draft's issues are checked by. With [text], 1 to 1000 characters, only the issues in which
  /// every part of it is found, anywhere in the story's number and title and the issue's number, title and text. The
  /// answer names the board's revision it was judged on.
  Future<PlanCandidates> readPlanCandidates(String project, {String? text});

  /// Every plan the planner of this machine keeps, of every project it plans here: running, drafted and ended, each
  /// once with its figures. Without the Matrix homeserver it is refused as `PlansNeedHomeserver`.
  Future<PlansList> readPlans();

  /// Follows the changes of every plan the planner of this machine keeps, made anywhere: [changed] is called as each
  /// connection of the stream begins, since a change may come before it, and after each change; [refused] once, with the refusal, where the planner refuses the stream in a way waiting cannot mend, such as
  /// `PlansNeedHomeserver`, after which nothing is followed. Closing the answer ends it.
  PlansFollowing followPlans(void Function() changed, void Function(Object refusal) refused);

  /// Releases the draft [plan] of [project], seen at its revision [seen], into a running plan of its own, and answers
  /// it with what became of the order of each of its stories and issues of no story; [deputy] says whether it starts with
  /// its deputy, refused as `InvalidSettings` where the project has none. A plan that is no draft and a
  /// draft that is gone are refused as `NoPlan`, a stale [seen] as `PlanChanged`, a draft of no issue as `DraftEmpty`,
  /// a draft with a check open as `DraftNotReady` naming its checks.
  Future<PlanReleased> releasePlan(
    String project,
    String plan,
    int seen, {
    required DateTime end,
    required int tokens,
    required bool deputy,
  });

  /// The running work of [project] at this read.
  Future<ProjectWorkReply> readProjectWork(String project);
}

/// A following of the plans' changes, ended by [close].
abstract interface class PlansFollowing {
  /// Ends the following; nothing is called after it.
  void close();
}

/// Stands where a provider keeps no runs and no plans: each call is a [PlanningUnsupported], so what needs one is left
/// out as for a planner that does not offer it.
class NoPlanner implements PlannerSource {
  /// Stands for one board's lack of a planner; each is its own, so nothing is remembered across boards.
  NoPlanner();

  @override
  String get label => 'no planner';

  @override
  ValueListenable<WorkRead?> watchWork(String project) => _none;

  static final _none = ValueNotifier<WorkRead?>(null);

  @override
  ValueListenable<WorkRulesRead?> watchRules(String project) => _noRules;

  static final _noRules = ValueNotifier<WorkRulesRead?>(null);

  @override
  dynamic noSuchMethod(Invocation invocation) =>
      throw const PlanningUnsupported('This project has no planner that keeps runs and plans.');
}

/// Refuses a report whose landings do not fit its event: only [TaskEventKind.landed] carries them, at least one.
void checkLanded(String event, List<Landing> landed) {
  if (event == TaskEventKind.landed ? landed.isEmpty : landed.isNotEmpty) {
    throw ArgumentError.value(landed, 'landed', 'Only a landed report names where the work landed');
  }
}

/// Refuses a report whose refusal does not fit its event: only [TaskEventKind.refused] carries one, and it names
/// no container, since Porelo started none; every other event names its container.
void checkRefused(String event, String container, TaskRefusal? refusal) {
  final refused = event == TaskEventKind.refused;
  if (refused != (refusal != null)) {
    throw ArgumentError.value(refusal, 'refusal', 'Only a refused report carries the refusal, and it must');
  }
  if (refused != container.isEmpty) {
    throw ArgumentError.value(container, 'container', 'A refused report names no container, every other one does');
  }
  // A refusal beyond the planner's own bounds is refused as the planner answers it, so each caller takes the path a
  // refusal of the planner takes and none sends it.
  if (refusal != null && !refusal.fitsPlanner) {
    throw const PlanningRefusal('InvalidSettings', {}, 'The refusal exceeds the planner\'s own bounds.');
  }
}

/// How a rework runs: one of the Reworking rule's modes, and one of its agents with that agent's model.
@immutable
class PlanningRework {
  /// Takes the mode, the agent and its model.
  const PlanningRework(this.mode, this.agent, this.model);

  /// The mode, the agent and the agent's model.
  final String mode, agent, model;

  /// The three as the planner's reading request names them.
  Map<String, String> get wire => {'mode': mode, 'agent': agent, 'model': model};

  @override
  bool operator ==(Object other) =>
      other is PlanningRework && other.mode == mode && other.agent == agent && other.model == model;

  @override
  int get hashCode => Object.hash(mode, agent, model);
}
