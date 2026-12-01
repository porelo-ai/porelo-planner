import 'package:fake_async/fake_async.dart';

/// Lets everything that is ready run, as awaiting a few turns does, without letting any timer's time pass.
void turns(FakeAsync async) {
  for (var turn = 0; turn < 10; turn++) {
    async.flushMicrotasks();
    async.elapse(Duration.zero);
  }
}
