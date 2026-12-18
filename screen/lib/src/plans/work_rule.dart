import 'dart:convert';

import 'package:flutter/foundation.dart' show immutable, listEquals;

import '../shared/reading.dart';

/// Signed work settings for a working state.
class WorkRule {
  /// Reads the fields reported by the daemon.
  WorkRule.from(Map<String, dynamic> map)
    : basis = recordBasis(map),
      state = readText(map, 'state'),
      from = readStrings(map['from']),
      done = readText(map, 'done'),
      then = map['then'] is String ? map['then'] as String : null,
      blocked = map['blocked'] is String ? map['blocked'] as String : null,
      per = readText(map, 'per'),
      modes = readStrings(map['modes']),
      order = readText(map, 'order'),
      models = {
        if (map['models'] case final Map<String, dynamic> models)
          for (final entry in models.entries)
            if (entry.value case final String model) entry.key: model,
      };

  /// The state, done, per, order reported by the daemon.
  final String state, done, per, order;

  /// The then, blocked reported by the daemon.
  final String? then, blocked;

  /// The from, modes reported by the daemon.
  final List<String> from, modes;

  /// Each agent's model, in the rule's order of preference.
  final Map<String, String> models;

  /// The rule as the planner sent it, in one text: two rules are the same exactly when their texts are equal.
  final String basis;
}

/// The project's work rules as the planner read them from its files: the sound ones and what it found wrong.
@immutable
class WorkRules {
  /// Takes the sound [rules] and the [faults] found reading them.
  const WorkRules(this.rules, {this.faults = const []}) : unread = null;

  /// Stands for rules that could not be read, for the reason [unread]: no rule of them is known.
  const WorkRules.unread(String this.unread) : rules = const [], faults = const [];

  /// Reads the planner's [answer]; one that names its rules or its faults in another form is no answer.
  factory WorkRules.from(Map<String, dynamic> answer) {
    final (rules, faults) = (answer['rules'], answer['faults']);
    if (!mapsReported(rules) || faults is! List || faults.any((fault) => fault is! String)) {
      throw const FormatException('the work rules are named in another form');
    }
    return WorkRules(
      List.unmodifiable(readRecords(rules, WorkRule.from)),
      faults: List.unmodifiable(readStrings(faults)),
    );
  }

  /// The sound rules, in the order of the project's file.
  final List<WorkRule> rules;

  /// What the planner found wrong reading the rules, in its words.
  final List<String> faults;

  /// Why the rules could not be read, in words for the person; null for rules the planner answered.
  final String? unread;

  /// The rule of the working state [state]; null where the project has no sound one.
  WorkRule? of(String? state) => rules.where((rule) => rule.state == state).firstOrNull;

  @override
  bool operator ==(Object other) =>
      other is WorkRules &&
      other.unread == unread &&
      listEquals([for (final rule in rules) rule.basis], [for (final rule in other.rules) rule.basis]) &&
      listEquals(faults, other.faults);

  @override
  int get hashCode => Object.hash(unread, Object.hashAll(rules.map((rule) => rule.basis)), Object.hashAll(faults));
}

/// [map] in one text, for telling whether two answers of the planner are equal; a value JSON has no form for is
/// written as its own text.
String recordBasis(Map<String, dynamic> map) => jsonEncode(map, toEncodable: (value) => '$value');
