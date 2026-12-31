import 'package:material_ui/material_ui.dart';

/// A page kept mounted, with its scroll and folds, under the page laid over it.
///
/// While [hidden] it is neither painted nor reached by the keyboard. Shown again, it gives the focus back to the element
/// that had it when it was hidden, where that element is still there.
class KeptUnder extends StatefulWidget {
  /// Takes whether the page is hidden now, and the page.
  const KeptUnder({required this.hidden, required this.child, super.key});

  /// Whether another page lies over this one.
  final bool hidden;

  /// The page.
  final Widget child;

  @override
  State<KeptUnder> createState() => _KeptUnderState();
}

class _KeptUnderState extends State<KeptUnder> {
  final FocusNode _page = FocusNode(debugLabel: 'KeptUnder', canRequestFocus: false, skipTraversal: true);
  FocusNode? _focused;

  @override
  void didUpdateWidget(KeptUnder old) {
    super.didUpdateWidget(old);
    if (widget.hidden && !old.hidden) {
      final focused = FocusManager.instance.primaryFocus;
      // Noted before the page loses the focus, since nothing gives it back by itself.
      _focused = focused != null && focused.ancestors.contains(_page) ? focused : null;
    } else if (!widget.hidden && old.hidden) {
      final focused = _focused;
      _focused = null;
      if (focused != null) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && focused.ancestors.contains(_page)) focused.requestFocus();
        });
      }
    }
  }

  @override
  void dispose() {
    _page.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Offstage(
    offstage: widget.hidden,
    child: Focus(
      focusNode: _page,
      includeSemantics: false,
      canRequestFocus: false,
      skipTraversal: true,
      descendantsAreFocusable: !widget.hidden,
      child: widget.child,
    ),
  );
}
