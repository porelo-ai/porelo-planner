import 'package:porelo_block/porelo_block.dart';

import '../plans/plan_keys.dart';

/// [KeyCertifier] over the window's certify: the machine is named by its id in the window, and the window's steps are
/// followed to the last, which tells how many keys the plan's stock holds.
class BlockKeyCertifier implements KeyCertifier {
  /// Certifies through [host]; a window that sends no step for [silence] has not answered.
  BlockKeyCertifier(this.host, {required this.silence});

  /// The window.
  final BlockHost host;

  /// How long the window may send no step, or no answer for a standing task, before the certify counts as unanswered, so
  /// the person can try again.
  final Duration Function() silence;

  @override
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    required BlockRelease release,
    void Function(int done, int count)? progress,
  }) async {
    BlockCertified? done;
    final steps = host
        .certify(machine, project, purpose, count, until, release: release)
        .timeout(
          silence(),
          onTimeout: (sink) {
            sink.addError(const BlockUnanswered('The window did not answer the certify in time.'));
            sink.close();
          },
        );
    await for (final event in steps) {
      if (event is BlockCertifyProgress) progress?.call(event.done, event.count);
      if (event is BlockCertified) done = event;
    }
    if (done == null) throw const BlockUnanswered('The window ended the certify without saying what it made.');
    return KeysCertified(made: done.made, count: done.count, validBefore: done.validBefore);
  }

  @override
  Future<void> certifyTask({
    required String machine,
    required String project,
    required String task,
    required DateTime until,
  }) => host
      .certifyTask(BlockTask(machine: machine, project: project, name: task), until)
      .timeout(
        silence(),
        onTimeout: () => throw const BlockUnanswered('The window did not answer the certify in time.'),
      );

  @override
  DateTime? latestReleaseEnd() => host.latestReleaseEnd();
}
