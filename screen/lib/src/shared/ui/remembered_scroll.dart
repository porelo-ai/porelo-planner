import 'package:material_ui/material_ui.dart';

/// A scroll that starts where its column was left, read when it attaches, so a column built again keeps its place.
class RememberedScroll extends ScrollController {
  RememberedScroll(this._offset) : super(keepScrollOffset: false);

  final double Function() _offset;

  @override
  double get initialScrollOffset => _offset();
}
