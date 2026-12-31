import 'package:flutter/widgets.dart';

/// Where the screen stands: on a story or one of its issues, or on the page they are opened from, on the provider that
/// supplied it. Each side adds what its own pages need to be found again.
@immutable
abstract class PlanningPlace {
  /// Takes what every place may name.
  const PlanningPlace({this.project, this.source, this.story, this.issue});

  /// The project's name.
  final String? project;

  /// The provider's name supplying a story or issue.
  final String? source;

  /// The story opened, or null for the page it is opened from.
  final String? story;

  /// The issue opened under [story], or null for the story itself.
  final String? issue;

  /// The place as its block's own text, which the window keeps and never reads.
  String get written;

  /// This page with [story], or [issue] of it, of [project] opened from it; both null is the page itself, to which the
  /// way back returns.
  PlanningPlace to({String? project, String? source, String? story, String? issue});
}

/// What the window does for the screen: where it stands, how it moves and what it opens.
///
/// It notifies its listeners when [place] changes.
abstract interface class PlanningHost implements Listenable {
  /// Where the screen stands now.
  PlanningPlace get place;

  /// Moves the screen to [place], kept in the window's history.
  void go(PlanningPlace place);

  /// Opens a web address in the person's browser.
  Future<void> openLink(Uri address);

  /// Opens Needs you, where a stopped reading is decided.
  void openNeedsYou();
}

/// What a window may also do for the screen: put the person's forge token into the vault of the machine whose
/// planner refused the board for it.
///
/// Optional: the screen finds it by `host is PlanningForgeAccess` and offers nothing to a host without it.
abstract interface class PlanningForgeAccess {
  /// Puts the person's token for [address], a forge's https origin, into the vault of [provider], the machine whose
  /// planner refused with `NoForgeAccess`, asking the person for it where none is kept there.
  ///
  /// Answers whether a token now stands there; the screen reads the board again only after `true`.
  Future<bool> handOnForgeToken({required String provider, required String address});
}

/// What a window may also do for the screen: open its own page of the machine whose planner holds a plan, where the
/// person lifts a hold of the account's starts, or that page's entry of the machine's installation, where the person
/// installs a feature such as the Matrix homeserver.
///
/// Optional: the screen finds it by `host is PlanningMachinePage` and offers no way there to a host without it.
abstract interface class PlanningMachinePage {
  /// The [openMachinePage] section of the machine's Installation entry.
  static const installation = 'installation';

  /// Opens the window's page of [provider], the machine whose planner the screen shows; answers whether the window
  /// lists that machine and opened its page.
  ///
  /// [section] names the entry of that page to open: null opens the page as it opens, [installation] its
  /// Installation entry.
  bool openMachinePage({required String provider, String? section});
}

/// What a window may also do for the screen: open an analysis on the pages it belongs to, wherever the screen stands.
///
/// Optional: the screen finds it by `host is PlanningAnalyses` and opens an analysis over its own page without it.
abstract interface class PlanningAnalyses {
  /// Opens [analysis] of [project], supplied by [source]: at its [plan] where it belongs to that plan's draft, else on
  /// the board.
  void openAnalysis({required String project, required String analysis, String? source, String? plan});
}

/// What a window may also do for the screen: open a project's chat in the person's own client.
///
/// Optional: the screen finds it by `host is PlanningConversation` and shows no chat to a host without it.
abstract interface class PlanningConversation {
  /// Opens [conversation], a chat of [project] by its name there, on [provider], the machine whose planner holds the
  /// plan. Ends once the client was started, or the person left what the window asked or told; which of these it was is
  /// not said. Throws only where the call is wrong; a `PlanningRefusal` says why in words for the person.
  Future<void> openConversation({required String provider, required String project, required String conversation});
}

/// What a window may also do for the screen: show a task's live console in its side panel beside the block's page.
///
/// Optional: the screen finds it by `host is PlanningConsole` and offers no console to a host without it, nor while
/// [canShowConsole] is false. A task is named by the machine whose planner started it, its project on Porelo and its
/// name.
abstract interface class PlanningConsole {
  /// Whether the window can show a task's console beside the page at all.
  bool get canShowConsole;

  /// Shows the console of [agent]'s task on [provider], the machine whose planner started it; returns at once, and the
  /// window says itself why one did not open. Throws a `PlanningRefusal` where the window does not list that machine.
  void showConsole({required String provider, required String project, required String task, required String agent});

  /// Closes the panel where it shows this task's console, and does nothing otherwise.
  void closeConsole({required String provider, required String project, required String task});
}

/// What a window may also do for the screen: ask the person for a file of this computer.
///
/// Optional: the screen finds it by `host is PlanningFiles` and offers no way to add or save a file to a host without
/// it. A `PlanningUnsupported` says that this window cannot ask at all; a `PlanningRefusal` why it did not ask now.
abstract interface class PlanningFiles {
  /// Asks for a file to open; its absolute path, or null where the person chose none or left the page meanwhile.
  Future<String?> chooseFile();

  /// Asks where a new file called [suggestedName] goes, a name `whyNotFileName` takes; the absolute path chosen, or
  /// null as [chooseFile] answers it. The window asked already whether to replace a file that stands there.
  Future<String?> chooseSaveLocation(String suggestedName);
}

/// What a window may also do for the screen: open the Porelo-Vault of the machine whose planner said it is locked.
///
/// Optional: the screen finds it by `host is PlanningVaultUnlock` and offers no unlock to a host without it. The
/// screen asks the planner nothing after an unlock: the planner notices it by itself and reads the board again.
abstract interface class PlanningVaultUnlock {
  /// Opens the window's unlock of the Porelo-Vault on [provider], the machine whose planner said its vault is locked.
  ///
  /// Answers whether the vault is open now; the screen then shows that the planner reads the board again.
  Future<bool> unlockVault({required String provider});
}
