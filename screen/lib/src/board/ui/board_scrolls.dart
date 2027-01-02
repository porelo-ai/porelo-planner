import 'package:flutter/rendering.dart' show RenderSliver, RenderViewport;
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Story;

import '../planning_board.dart';
import '../../shared/ui/remembered_scroll.dart';
import '../../shared/ui/style.dart';

/// The board page's scrolls: the sideways one, each column's own vertical one that keeps its place, and the scroll
/// that brings a card a search found into view.
class BoardScrolls {
  /// Takes the board whose preferences keep the places, the cards each column shows and how they are keyed, and the
  /// page's context and whether it stands.
  BoardScrolls({
    required this.board,
    required this.shownOf,
    required this.unplacedColumns,
    required this.cardKey,
    required this.context,
    required this.mounted,
  });

  /// The board whose preferences keep the places.
  final ProjectBoard board;

  /// The cards of a state the filter keeps.
  final List<Story> Function(String name) shownOf;

  /// The columns after the phases.
  final List<({String state, List<Story> stories})> Function() unplacedColumns;

  /// The key of a story's card.
  final String Function(Story story) cardKey;

  /// The page's own context, whose cards a search looks for.
  final BuildContext Function() context;

  /// Whether the page still stands.
  final bool Function() mounted;

  /// Each phase's own vertical scroll, by phase name, starting where the person left it.
  final Map<String, ScrollController> phaseScrolls = {};

  /// Each column at the board's end for a state no phase shows, by the state's value; a map of its own, so no phase's
  /// name can share a column's scroll.
  final Map<String, ScrollController> unplacedScrolls = {};
  late final horizontal = ScrollController(
    initialScrollOffset: board.preferences.horizontalOffset,
    keepScrollOffset: false,
  )..addListener(_rememberScroll);
  final top = ScrollController();

  void _rememberScroll() {
    if (horizontal.hasClients) board.preferences.horizontalOffset = horizontal.offset;
  }

  /// Brings the board's last column into view.
  void toLastColumn() {
    if (horizontal.hasClients) horizontal.jumpTo(horizontal.position.maxScrollExtent);
  }

  /// The vertical scroll of the column [id], which remembers its offset under [remember]; a folded phase has a
  /// scroll of its own, so its short column never clamps the open one's.
  ScrollController phase(String id, {required String remember, bool folded = false}) =>
      phaseScrolls.putIfAbsent(folded ? '$id folded' : id, () {
        late final ScrollController controller;
        controller = RememberedScroll(() => folded ? 0 : board.preferences.phaseOffsets[remember] ?? 0)
          ..addListener(() {
            if (!folded && controller.hasClients) board.preferences.phaseOffsets[remember] = controller.offset;
          });
        return controller;
      });

  /// The vertical scroll of the column for [state], a state no phase shows, which remembers its offset by the value.
  ScrollController unplaced(String state) => unplacedScrolls.putIfAbsent(state, () {
    late final ScrollController controller;
    controller = RememberedScroll(() => board.preferences.unplacedOffsets[state] ?? 0)
      ..addListener(() {
        if (controller.hasClients) board.preferences.unplacedOffsets[state] = controller.offset;
      });
    return controller;
  });

  /// The key name of the phase at [index]: its name, and for a later phase of a name already shown its index too, so
  /// no two columns share a key or a scroll.
  String phaseId(int index) {
    final name = board.phases[index].name;
    final first = board.phases.indexWhere((phase) => phase.name == name);
    return first == index ? name : '$name #$index';
  }

  /// Searches, and once the frame stands brings the first card holding a found issue into view; only a change of the
  /// search scrolls, so scrolling by hand is not taken back on a redraw.
  void searchFor(String query) {
    board.search(query);
    final found = board.foundIssues;
    if (found.isEmpty) {
      shownFound = null;
      return;
    }
    final generation = ++searches;
    // The first found card in a state that shows its cards; a folded state shows only its heading.
    for (final (at, phase) in board.phases.indexed) {
      final folded = board.preferences.foldedPhases.contains(phase.name);
      final shown = [
        for (final state in board.statesIn(phase))
          if (folded || !board.preferences.foldedStates.contains(state.name)) ...shownOf(state.name),
      ];
      final index = shown.indexWhere((story) => story.issues.any((issue) => found.contains(issue.id)));
      if (index < 0) continue;
      reveal(() => phaseScrolls[folded ? '${phaseId(at)} folded' : phaseId(at)], shown, index, generation);
      return;
    }
    for (final column in unplacedColumns()) {
      final index = column.stories.indexWhere((story) => story.issues.any((issue) => found.contains(issue.id)));
      if (index >= 0) {
        reveal(() => unplacedScrolls[column.state], column.stories, index, generation);
        return;
      }
    }
    shownFound = null;
  }

  /// Each search's number, so a scroll toward an older search's card stops once a newer search began.
  int searches = 0;

  /// Brings the card at [index] of the column's [stories] into view, the column's scroll found by [scroll], unless it
  /// is the card the search showed last.
  void reveal(ScrollController? Function() scroll, List<Story> stories, int index, int generation) {
    final key = Key(cardKey(stories[index]));
    // The same first card again is left where the person scrolled it.
    if (key == shownFound) return;
    final cards = [for (final story in stories) Key(cardKey(story))];
    WidgetsBinding.instance.addPostFrameCallback((_) => step(scroll, cards, index, generation, 0));
  }

  /// Scrolls the column toward the card at [index] of its [cards], frame by frame, until the card stands in view; a
  /// column builds only the cards near its view, and their heights differ, so one jump rarely lands.
  void step(ScrollController? Function() scroll, List<Key> cards, int index, int generation, int tries) {
    if (!mounted() || generation != searches || tries > 60) return;
    final controller = scroll();
    if (controller == null || !controller.hasClients) return;
    final position = controller.position;
    final viewport = position.context.notificationContext?.findRenderObject();
    if (viewport is! RenderBox || !viewport.hasSize) return;
    // The head and boxes pinned at the column's top cover what scrolls under them, so the view starts below them.
    final pinned = _pinnedIn(viewport);
    final viewTop = viewport.localToGlobal(Offset.zero).dy + pinned;
    final viewHeight = position.viewportDimension - pinned;
    final built = _elementsKeyed(context(), cards.toSet());
    // Each built card with where its top stands in the column's view.
    final shown = [
      for (final (at, key) in cards.indexed)
        if (built[key]?.findRenderObject() case final RenderBox box when box.hasSize && box.attached)
          (at, box.localToGlobal(Offset.zero).dy - viewTop, box.size.height),
    ];
    final double target;
    var above = Space.normal;
    final hit = shown.where((card) => card.$1 == index).firstOrNull;
    if (hit != null) {
      // A card taller than the view stands in it once its top does.
      final fits = hit.$2 + hit.$3 <= viewHeight || hit.$3 > viewHeight && hit.$2 <= Space.normal;
      if (hit.$2 > -0.5 && fits) {
        shownFound = cards[index];
        return;
      }
      target = hit.$2;
      // The gap above gives way to a card that fills the view.
      above = (viewHeight - hit.$3).clamp(0, Space.normal).toDouble();
    } else if (shown.isEmpty) {
      target = viewHeight;
    } else {
      final mean = shown.fold<double>(0, (sum, card) => sum + card.$3) / shown.length;
      // From the nearest built card on the card's side, so the step always goes toward it.
      final (at, top, height) = index > shown.last.$1 ? shown.last : shown.first;
      target = index > at ? top + height + (index - at - 1) * mean : top - (at - index) * mean;
    }
    final next = (position.pixels + target - above).clamp(position.minScrollExtent, position.maxScrollExtent);
    if (next == position.pixels) return;
    controller.jumpTo(next);
    WidgetsBinding.instance.addPostFrameCallback((_) => step(scroll, cards, index, generation, tries + 1));
    WidgetsBinding.instance.scheduleFrame();
  }

  /// The card the search last brought into view, so a further key finding it again does not scroll; set only once it
  /// stands in view, so a search that a newer one cut short is taken up again.
  Key? shownFound;

  /// The height that stays pinned at the top of the column drawn under [root].
  static double _pinnedIn(RenderObject root) {
    var height = 0.0;
    void visit(RenderObject child) => switch (child) {
      RenderSliver(:final geometry) => height += geometry?.maxScrollObstructionExtent ?? 0,
      RenderViewport() => child.visitChildren(visit),
      _ when height == 0 => child.visitChildren(visit),
      _ => null,
    };
    visit(root);
    return height;
  }

  /// The elements under [root] whose widgets carry one of [keys].
  static Map<Key, BuildContext> _elementsKeyed(BuildContext root, Set<Key> keys) {
    final found = <Key, BuildContext>{};
    void visit(Element element) {
      final key = element.widget.key;
      if (key != null && keys.contains(key)) {
        found.putIfAbsent(key, () => element);
      } else {
        element.visitChildElements(visit);
      }
    }

    root.visitChildElements(visit);
    return found;
  }

  /// Releases every scroll.
  void dispose() {
    for (final controller in [...phaseScrolls.values, ...unplacedScrolls.values]) {
      controller.dispose();
    }
    horizontal.dispose();
    top.dispose();
  }
}
