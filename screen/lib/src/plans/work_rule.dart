import 'dart:convert';

import 'package:flutter/foundation.dart' show immutable;
import 'package:porelo_contracts_planner/planner.dart' show WorkRule, WorkRuleResult, WorkRules;

/// What the screen asks of a project's work rules.
extension WorkRulesView on WorkRules {
  /// The rule of the working state [state]; null where the project has no sound one.
  WorkRule? of(String? state) => rules.where((rule) => rule.state == state).firstOrNull;

  /// The rule by which a story standing in [state] is analyzed; null where none is.
  WorkRule? analysisFrom(String state) =>
      rules.where((rule) => rule.result == WorkRuleResult.analysis && rule.from.contains(state)).firstOrNull;
}

/// What the screen asks of one work rule.
extension WorkRuleView on WorkRule {
  /// Whether a start by the rule makes an analysis in place of tasks.
  bool get analyzes => result == WorkRuleResult.analysis || result == WorkRuleResult.estimate;

  /// The rule in one text: two rules are the same exactly when their texts are equal.
  String get basis => jsonEncode(toJson());
}

/// What the last read of a project's work rules brought: the rules, or why there are none.
@immutable
class WorkRulesRead {
  /// Takes the [rules] the planner answered.
  const WorkRulesRead(WorkRules this.rules) : unread = null;

  /// Stands for rules that could not be read, for the reason [unread]: no rule of them is known.
  const WorkRulesRead.unread(String this.unread) : rules = null;

  /// The sound rules and what the planner found wrong reading them; null where they could not be read.
  final WorkRules? rules;

  /// Why the rules could not be read, in words for the person; null for rules the planner answered.
  final String? unread;

  String? get _basis => rules == null ? null : jsonEncode(rules);

  @override
  bool operator ==(Object other) => other is WorkRulesRead && other.unread == unread && other._basis == _basis;

  @override
  int get hashCode => Object.hash(unread, _basis);
}
