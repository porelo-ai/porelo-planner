import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_planning/src/plans/start_hooks.dart';

/// The starts and tasks of a machine as a test tells them, and what was asked of the window.
class FakeMachineStarts implements MachineStarts {
  @override
  final ValueNotifier<List<BlockStart>?> starts = ValueNotifier(const []);

  @override
  final ValueNotifier<List<BlockTaskRow>?> tasks = ValueNotifier(const []);

  /// The starts stopped, the agents signed in to, and the tasks whose terminal was opened.
  final stopped = <String>[], signedIn = <String>[], opened = <String>[];

  /// How often the vault was unlocked.
  int unlocked = 0;

  /// Holds the answer of a stop until a test completes it.
  Completer<void>? stopGate;

  /// What a stop is refused with.
  Object? stopRefusal;

  /// Why no terminal can be opened.
  String? notOpen;

  /// The agent's name in words handed with the refusal worded last.
  String? agentLabel;

  @override
  Future<void> stop(String id) async {
    stopped.add(id);
    if (stopGate case final gate?) await gate.future;
    if (stopRefusal case final refusal?) throw refusal;
  }

  @override
  String refusedWords(String name, {Map<String, Object?> parameters = const {}, String? detail, String? agentLabel}) {
    this.agentLabel = agentLabel;
    return switch (name) {
      'SignInNeeded' => '$agentLabel is not signed in on this machine, so nothing was started.',
      _ => 'The words of $name.',
    };
  }

  @override
  Future<bool> signIn(String agent, {String? label}) async {
    signedIn.add(agent);
    return true;
  }

  @override
  Future<bool> unlockVault() async {
    unlocked++;
    return true;
  }

  @override
  String? whyNotOpen(BlockTask task) => notOpen;

  @override
  void openTerminal(BlockTask task) => opened.add(task.name);
}
