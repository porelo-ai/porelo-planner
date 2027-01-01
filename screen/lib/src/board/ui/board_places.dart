import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/widgets.dart';
import 'package:porelo_contracts_planner/planner.dart' show Issue, Story;
import 'package:porelo_contracts_planner/planner.dart' as planner show State;

import '../../shared/ui/style.dart';
import '../planning_detail.dart';
import 'actions.dart';

/// Where above the board's columns a place lies.
enum BoardHead {
  /// Under the toolbar, beside what the person added last.
  asked,

  /// Among the board's problems, after what the last action said.
  problems,

  /// The last line before the board waits or shows.
  last,
}

/// How a line of a card is drawn.
enum BoardLineKind {
  /// Small text under the title.
  note,

  /// Plain text; a button where it leads to Needs you.
  text,

  /// A button with a warning mark, leading to Needs you.
  warning,
}

/// One line the other side puts on a story's card.
@immutable
class BoardLine {
  /// A line of [texts], each on a line of its own, that leads to Needs you where [needsYou] says so, or to what it
  /// names by [open].
  const BoardLine(this.texts, {this.kind = BoardLineKind.text, this.needsYou = false, this.key, this.open});

  /// What it says.
  final List<String> texts;

  /// How it is drawn.
  final BoardLineKind kind;

  /// Whether a press on it opens Needs you.
  final bool needsYou;

  /// Names it apart on the board.
  final String? key;

  /// Opens what the line names as it stands when pressed; null where it names nothing to open.
  final VoidCallback? open;

  @override
  bool operator ==(Object other) =>
      other is BoardLine &&
      (other.open == null) == (open == null) &&
      listEquals(other.texts, texts) &&
      other.kind == kind &&
      other.needsYou == needsYou &&
      other.key == key;

  @override
  int get hashCode => Object.hash(Object.hashAll(texts), kind, needsYou, key, open == null);
}

/// The action behind the Start Assistant icon, which shows the start under way too.
class BoardAssistant extends BoardAction {
  /// Takes the action; [look] and [detail] are its start's, null for none.
  const BoardAssistant({
    required super.id,
    required super.label,
    required super.run,
    super.unavailable,
    this.look,
    this.detail,
  });

  /// How the start stands; null where there is none.
  final StartLook? look;

  /// The second line of the icon's hover, or null for none.
  final String? detail;
}

/// The analyses of a board's stories, as its pages offer them: a story's Analyze or Open analysis, the board's choice
/// of stories to analyze, and the page of one analysis.
abstract interface class BoardAnalyses {
  /// The analysis of [story] not yet accepted, by its id, or null for none.
  String? openOf(String story);

  /// Why no analysis can be made now, or null when one can.
  String? get unavailable;

  /// Makes an analysis of [stories], at the versions the board shows, and opens its page over the page shown; a
  /// refusal reaches the caller.
  Future<void> analyze(List<String> stories);

  /// Analyzes [story] alone: through Start work where its state goes on to an analysis, else as [analyze] does.
  Future<void> analyzeStory(BuildContext context, String story);

  /// Opens [analysis]'s page over the page shown, the board or a story, to which its way back returns.
  void open(String analysis);

  /// The page of [analysis], under the board's own way back. An analysis of a plan's draft names the draft by its
  /// [planTitle] and opens the draft's own page with [onViewWholePlan]; both are null for loose stories.
  Widget page(BuildContext context, String analysis, {String? planTitle, VoidCallback? onViewWholePlan});
}

/// The places the board's pages offer to what works its stories: lines and actions on a card, sections on a story's
/// and an issue's page, notes above the columns. Nothing of it is known to the board; [NoPlaces] leaves each empty,
/// and the board is whole without them.
///
/// What fills them says a change through [ProjectBoard.placesChanged].
abstract interface class BoardPlaces {
  /// Whether a story can be started here at all: else no working state takes a drop and no issue offers a start.
  bool get starts;

  /// The notes at [at], none for an empty list.
  List<Widget> head(BuildContext context, BoardHead at);

  /// The action that starts the person's assistant, whose icon stands in the toolbar above the board; null for none.
  BoardAssistant? assistant(BuildContext context);

  /// The lines of [story]'s card under its title.
  List<BoardLine> lines(Story story);

  /// Whether [story] waits on the person, which a folded column still marks.
  bool needsYou(Story story);

  /// The actions of [story]'s menu before the board's own; [open] opens the story's page.
  List<BoardAction> actions(BuildContext Function() context, Story story, {required VoidCallback open});

  /// Starts work on [story], toward [target] or the first working state whose rule takes the story; on [issues] of it
  /// alone where given.
  Future<void> start(BuildContext context, Story story, {planner.State? target, List<String>? issues});

  /// Opens the assistant's start for the pre-analysis of [story], which has no issue yet, or says why none starts.
  Future<void> startPreAnalysis(BuildContext context, Story story);

  /// Whether [issue] stands in a working state that nothing here works, which its row marks.
  bool noRunHere(Issue issue);

  /// Who works [issue] of [story] now, or null when nobody does.
  String? worker(Story story, Issue issue);

  /// The analyses of the board's stories; null where nothing here analyzes them.
  BoardAnalyses? get analyses;

  /// The sections of [story]'s page after its issues.
  List<Widget> storySections(BuildContext context, ItemDetail detail, Story story);

  /// The sections of [issue]'s page after its text.
  List<Widget> issueSections(BuildContext context, ItemDetail detail, Issue issue);

  /// What the details of [issue]'s page say of its work; null for no such row. [story] is the story that holds it.
  List<Widget>? issueWork(BuildContext context, ItemDetail detail, Issue issue, {required String? story});
}

/// Every place empty: the board as it stands on its own.
class NoPlaces implements BoardPlaces {
  /// Always the same.
  const NoPlaces();

  @override
  bool get starts => false;

  @override
  List<Widget> head(BuildContext context, BoardHead at) => const [];

  @override
  BoardAssistant? assistant(BuildContext context) => null;

  @override
  List<BoardLine> lines(Story story) => const [];

  @override
  bool needsYou(Story story) => false;

  @override
  List<BoardAction> actions(BuildContext Function() context, Story story, {required VoidCallback open}) => const [];

  @override
  Future<void> start(BuildContext context, Story story, {planner.State? target, List<String>? issues}) async {}

  @override
  Future<void> startPreAnalysis(BuildContext context, Story story) async {}

  @override
  bool noRunHere(Issue issue) => false;

  @override
  String? worker(Story story, Issue issue) => null;

  @override
  BoardAnalyses? get analyses => null;

  @override
  List<Widget> storySections(BuildContext context, ItemDetail detail, Story story) => const [];

  @override
  List<Widget> issueSections(BuildContext context, ItemDetail detail, Issue issue) => const [];

  @override
  List<Widget>? issueWork(BuildContext context, ItemDetail detail, Issue issue, {required String? story}) => null;
}
