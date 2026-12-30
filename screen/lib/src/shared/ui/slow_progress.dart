import 'dart:async';

import 'package:material_ui/material_ui.dart';

/// Shows [child] only once [active] has lasted longer than a moment, so a quick read shows nothing.
class SlowProgress extends StatefulWidget {
  const SlowProgress({required this.active, required this.child, super.key});

  /// Whether the read runs.
  final bool active;

  /// What shows once it runs long.
  final Widget child;

  @override
  State<SlowProgress> createState() => _SlowProgressState();
}

class _SlowProgressState extends State<SlowProgress> {
  /// How long a read runs before its progress shows.
  static const _moment = Duration(seconds: 1);

  Timer? _timer;
  bool _slow = false;

  @override
  void initState() {
    super.initState();
    _follow();
  }

  @override
  void didUpdateWidget(SlowProgress old) {
    super.didUpdateWidget(old);
    if (old.active != widget.active) _follow();
  }

  void _follow() {
    _timer?.cancel();
    _timer = null;
    if (!widget.active) {
      _slow = false;
      return;
    }
    _timer = Timer(_moment, () {
      if (mounted) setState(() => _slow = true);
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => _slow && widget.active ? widget.child : const SizedBox.shrink();
}
