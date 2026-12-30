import 'dart:convert';

import 'package:porelo_contracts_planner/planner.dart' show TaskRefusal;

import '../client.dart';
import '../directory_path.dart';
import '../planning_load.dart';
import '../reading.dart';

/// Reading and checking what travels between the screen and the planner: the forms of its names and a refusal's
/// body. Everything here is pure, and a failure is a
/// [PlanningRefusal] the screen can show.
abstract final class PlanningJson {
  static const _prefix = 'urn:porelo-planner:';

  static final _refusalName = RegExp(r'^[A-Z][A-Za-z]{1,63}$');
  static const _echo = 200;
  static const _parameters = 16;
  static const _key = 64;
  static final projectName = RegExp(r'^[a-z0-9][a-z0-9._-]{0,99}$');

  /// A story's or an issue's id: a name its tracker gives, of which the description bounds the characters and the
  /// length alone.
  static final itemId = RegExp(r'^(?!.*\.\.)[A-Za-z0-9][A-Za-z0-9._#-]{0,127}$');
  static final saveId = RegExp(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$');

  /// A save's id, or the key its caller gave it.
  static final saveName = RegExp(r'^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$');

  static final digestHex = RegExp(r'^[0-9a-f]{64}$');

  /// An item's version as the planner names it: a Git blob id or a SHA-256, in lower-case hexadecimal.
  static final versionId = RegExp(r'^([0-9a-f]{40}|[0-9a-f]{64})$');

  /// The versions seen, each id checked as an issue's or a story's and each version as the planner names one.
  static Map<String, String> seenOf(Map<String, String> seen) => {
    for (final entry in seen.entries) checked('item', entry.key, itemId): checked('version', entry.value, versionId),
  };

  /// [label] as a refusal may name it: a label name the tracker could hold, or empty.
  static String labelShown(String label) => _labelName.hasMatch(label) ? label : '';

  static final _labelName = RegExp(
    r'^[^\x00-\x1f\x7f-\x9f\xad\u034f\u061c\u180e\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u206f\ufeff\u2028\u2029\u{e0000}-\u{e007f}]{1,1000}$',
    unicode: true,
  );

  /// A proposal for chosen issues is kept apart from the story's own, so one never stands for the other.
  static String chosen(List<String>? issues) => issues == null ? '' : issues.join(' ');

  /// The read a BoardLoading answer names, or null where it names no start.
  static PlanningLoad? loadOf(PlanningRefusal refusal) {
    final parameters = refusal.parameters;
    final since = parameters['since'] is String ? DateTime.tryParse(parameters['since'] as String) : null;
    if (since == null) return null;
    int? count(Object? value) => value is int && value >= 0 ? value : null;
    final from = parameters['from'];
    return PlanningLoad(
      since: since,
      read: count(parameters['read']),
      total: count(parameters['total']),
      place: from is String && from.isNotEmpty && from.length <= 40 ? from : null,
    );
  }

  static bool sameLoad(PlanningLoad load, PlanningLoad? other) =>
      other != null && load.since == other.since && load.read == other.read && load.total == other.total;

  /// The wait a BoardLoading answer's Retry-After names, at least a second and at most [_mostRetry].
  static Duration retryAfter(PlanningRefusal refusal) {
    final seconds = refusal.parameters[retryAfterKey];
    if (seconds is! int || seconds < 1) return const Duration(seconds: 1);
    final wait = Duration(seconds: seconds);
    return wait < _mostRetry ? wait : _mostRetry;
  }

  /// The longest wait a Retry-After is followed for; the stream tells a read more often than that.
  static const _mostRetry = Duration(seconds: 10);

  /// The key a refusal's Retry-After is kept under among its parameters, one the planner's parameters never use.
  static const retryAfterKey = '_retryAfter';

  /// The key that marks, among a refusal's parameters, a call that never went out; the planner's never use it.
  static const unsentKey = '_unsent';

  static String checked(String what, String value, RegExp pattern) {
    if (!pattern.hasMatch(value)) {
      throw PlanningRefusal('InvalidName', {what: value}, 'the $what name is not a valid name');
    }
    return value;
  }

  static PlanningRefusal? problem(Map<String, dynamic>? json) {
    final type = json?['type'];
    if (json == null || type is! String || !type.startsWith(_prefix)) {
      return null;
    }
    final name = type.substring(_prefix.length);
    if (!_refusalName.hasMatch(name)) return null;
    final parameters = <String, dynamic>{};
    if (json['parameters'] case final Map<String, dynamic> sent) {
      for (final entry in sent.entries) {
        if (entry.key.length > _key || parameters.length == _parameters) continue;
        final value = entry.value;
        if (entry.key == 'directory') {
          // A directory is kept whole or not at all: a shortened path would name another one.
          if (value is String && planningDirectory(value)) parameters['directory'] = value;
        } else if (entry.key == 'projectFileLines' && value is List<Object?>) {
          // Lines the person copies are kept whole or not at all: a shortened one would break the project's file.
          if (value.length <= 200 && value.every((line) => line is String && planningCopyable(line))) {
            parameters['projectFileLines'] = List<String>.unmodifiable(value.cast<String>());
          }
        } else if (entry.key == 'checks' && value is List<Object?>) {
          // A draft not ready names each open check, as getDraft names it; only the members a check has are kept.
          parameters['checks'] = List<Map<String, dynamic>>.unmodifiable([
            for (final check in value.take(3000))
              if (check is Map<String, dynamic>)
                <String, dynamic>{
                  for (final key in const ['kind', 'issue', 'names'])
                    if (check[key] case final String text) key: bounded(text),
                  if (check['settles'] case final List<Object?> settles)
                    'settles': [
                      for (final settle in settles.take(3))
                        if (settle is String) bounded(settle),
                    ],
                },
          ]);
        } else if (entry.key == 'refusal' && value is Map<String, dynamic>) {
          if (_taskRefusal(value) case final refused?) parameters['refusal'] = refused;
        } else if (value is String) {
          parameters[entry.key] = bounded(value);
        } else if (value is int && value >= 0 && value <= 2147483647) {
          parameters[entry.key] = value;
        } else if (value is List && value.every((item) => item is String)) {
          parameters[entry.key] = List<String>.unmodifiable(value.take(200).cast<String>().map(bounded));
        }
      }
    }
    final detail = json['detail'] is String ? bounded(json['detail'] as String) : '';
    return PlanningRefusal(name, Map.unmodifiable(parameters), detail, name == 'NotOffered');
  }

  /// Porelo's refusal of a start as a problem of the planner carries it, or null where it names none.
  static TaskRefusal? _taskRefusal(Map<String, dynamic> json) {
    final (name, detail, parameters) = (json['name'], json['detail'], json['parameters']);
    if (name is! String || !_refusalName.hasMatch(name)) return null;
    return TaskRefusal(
      name: name,
      detail: detail is String ? bounded(detail) : '',
      parameters: {
        if (parameters is Map<String, dynamic>)
          for (final each in parameters.entries.take(_parameters))
            if (each.key.length <= _key && each.value is String) each.key: bounded(each.value as String),
      },
    );
  }

  static Map<String, dynamic>? object(List<int> bytes) {
    try {
      final json = jsonDecode(utf8.decode(bytes));
      return json is Map<String, dynamic> ? json : null;
    } on FormatException {
      return null;
    }
  }

  static String text(List<int> bytes) =>
      utf8.decode(bytes.take(_echo).toList(), allowMalformed: true).replaceAll(RegExp(r'[\x00-\x1f\x7f]'), ' ');

  static String bounded(String text) => text.length <= 1000 ? text : '${text.substring(0, 1000)}...';

  // A problem's name as the planner names a refusal: a plain name, never words.
  static final problemName = RegExp(r'^[A-Z][A-Za-z0-9]{0,63}$');
}
