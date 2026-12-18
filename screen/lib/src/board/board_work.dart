import 'board_models.dart';

/// What works the stories of a board, as far as the board's own moves must know it; [NoBoardWork] where nothing does.
///
/// The board knows no run in it: it asks before a move into a working state, and says when a save ended the work.
abstract interface class BoardWork {
  /// Whether [issue] is worked now, or cannot be said not to be, so no person moves it into a working state beside it.
  bool holds(BoardIssue issue);

  /// Whether this window started work on [story] that the planner does not report yet.
  bool startPending(String story);

  /// A save of the board stops the work on [story].
  void stopping(String story);

  /// The board goes to another source, whose stories this does not work.
  void leave();
}

/// No work beside the board: nothing holds an issue, and no save stops anything.
class NoBoardWork implements BoardWork {
  /// Always the same.
  const NoBoardWork();

  @override
  bool holds(BoardIssue issue) => false;

  @override
  bool startPending(String story) => false;

  @override
  void stopping(String story) {}

  @override
  void leave() {}
}
