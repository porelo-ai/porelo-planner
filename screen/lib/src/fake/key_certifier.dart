import '../plans/plan_keys.dart';

/// One call of [FakeKeyCertifier.certify].
typedef CertifyCall = ({String machine, String project, String purpose, int count, DateTime until});

/// A stand-in for the window's certify that keeps each call, for tests and rehearsals of the screen.
class FakeKeyCertifier implements KeyCertifier {
  /// Every call, in the order it was made.
  final calls = <CertifyCall>[];

  /// What the next calls fail with, or null to make them succeed.
  Object? refuses;

  @override
  Future<KeysCertified> certify({
    required String machine,
    required String project,
    required String purpose,
    required int count,
    required DateTime until,
    void Function(int done, int count)? progress,
  }) async {
    calls.add((machine: machine, project: project, purpose: purpose, count: count, until: until));
    if (refuses case final error?) throw error;
    for (var done = 1; done <= count; done++) {
      progress?.call(done, count);
    }
    return KeysCertified(made: count, count: count, validBefore: until);
  }
}
