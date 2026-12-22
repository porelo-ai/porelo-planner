import 'package:porelo_contracts_planner/planner.dart' show Issue, Move, Moves, RunAtWork;

/// What works the stories of a board, as far as the board's own moves must know it; [NoBoardWork] where nothing does.
///
/// The board reads no run itself: it asks what works on the items of a move before it sends one, and has that stopped
/// once the person confirmed it.
abstract interface class BoardWork {
  /// Whether [issue] is worked now, or cannot be said not to be, so no person moves it into a working state beside it.
  bool holds(Issue issue);

  /// Whether this window started work on [story] that the planner does not report yet.
  bool startPending(String story);

  /// The runs with a task at work over [moves], asked of the planner; empty where none works there. Fails where the
  /// planner cannot tell, and then nothing is known of them.
  Future<List<RunAtWork>> over(List<Move> moves);

  /// Stops [runs] in their order, each only as the person was shown it, for the save of [batch] sent right after, and
  /// tells [stopped] each story whose run ended. The first refusal ends it: what it was not told of still works.
  Future<void> stopFor(List<RunAtWork> runs, Moves batch, void Function(String story) stopped);

  /// A start of [story] this window handed on, which the planner does not report yet, goes no further.
  void stopping(String story);

  /// The story whose run saves the held save [save] again when the person asks; null where none does.
  String? storyResaving(String save);

  /// Has the run of [story] save the held save [save] again.
  Future<void> resave(String story, String save);

  /// The board goes to another source, whose stories this does not work.
  void leave();
}

/// No work beside the board: nothing holds an issue, and no move stops anything.
class NoBoardWork implements BoardWork {
  /// Always the same.
  const NoBoardWork();

  @override
  bool holds(Issue issue) => false;

  @override
  bool startPending(String story) => false;

  @override
  Future<List<RunAtWork>> over(List<Move> moves) async => const [];

  @override
  Future<void> stopFor(List<RunAtWork> runs, Moves batch, void Function(String story) stopped) async {}

  @override
  void stopping(String story) {}

  @override
  String? storyResaving(String save) => null;

  @override
  Future<void> resave(String story, String save) async {}

  @override
  void leave() {}
}
