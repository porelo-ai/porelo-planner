import 'package:porelo_block/porelo_block.dart' show BlockRelease;

import '../plans/plan_keys.dart';

/// One call of [FakeKeyCertifier.certify].
typedef CertifyCall = ({
  String machine,
  String project,
  String purpose,
  int count,
  DateTime until,
  BlockRelease release,
});

/// A stand-in for the window's certify that keeps each call, for tests and rehearsals of the screen.
class FakeKeyCertifier implements KeyCertifier {
  /// Every call, in the order it was made.
  final calls = <CertifyCall>[];

  /// Called at each certify, while the person is asked; null for nothing.
  void Function()? asked;

  /// What the next calls fail with, or null to make them succeed.
  Object? refuses;

  /// What [latestReleaseEnd] answers; far ahead by default, so an end is never refused for it unless a test says so.
  DateTime? latestEnd = DateTime.utc(9999);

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
    calls.add((machine: machine, project: project, purpose: purpose, count: count, until: until, release: release));
    asked?.call();
    if (refuses case final error?) throw error;
    for (var done = 1; done <= count; done++) {
      progress?.call(done, count);
    }
    return KeysCertified(made: count, count: count, validBefore: until);
  }

  @override
  DateTime? latestReleaseEnd() => latestEnd;
}
