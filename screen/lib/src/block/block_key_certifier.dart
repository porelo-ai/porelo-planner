import 'package:porelo_block/porelo_block.dart';

import '../plan_keys.dart';

/// [KeyCertifier] over the window's certify: the machine is named as the person knows it, and the window's steps are
/// followed to the last, which tells how many keys the plan's stock holds.
class BlockKeyCertifier implements KeyCertifier {
  /// Certifies through [host]; [machineIdOf] finds the id of the machine listed by a name, or null.
  BlockKeyCertifier(this.host, this.machineIdOf);

  /// The window.
  final BlockHost host;

  /// The id of the machine the window lists by [name], or null where it lists none or more than one.
  final String? Function(String name) machineIdOf;

  @override
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    void Function(int done, int count)? progress,
  }) async {
    final id = machineIdOf(machine);
    if (id == null) throw BlockRefusal('NoMachine', 'This window does not know the machine $machine.');
    BlockCertified? done;
    await for (final event in host.certify(id, project, purpose, count, until)) {
      if (event is BlockCertifyProgress) progress?.call(event.done, event.count);
      if (event is BlockCertified) done = event;
    }
    if (done == null) throw const BlockUnanswered('The window ended the certify without saying what it made.');
    return KeysCertified(made: done.made, count: done.count, validBefore: done.validBefore);
  }
}
