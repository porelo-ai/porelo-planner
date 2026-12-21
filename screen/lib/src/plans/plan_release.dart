import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:porelo_block/porelo_block.dart' show BlockRelease;

import '../shared/reading.dart';

/// The most tasks one release may name: Porelo holds at most this many unused keys for one request.
const releaseTasksMost = 1000;

/// The most characters, counted as code points, the words for the work may have.
const releaseWorkMost = 300;

/// The most repositories the sentence names; more are a number, with every name below it.
const releaseNamedMost = 5;

/// The characters the window refuses in the words for the work, beside those [planningShown] takes out of a line:
/// every format, surrogate, private-use and unassigned character (Cf, Cs, Co, Cn), as the window refuses them.
final _refused = RegExp(r'[\p{Cf}\p{Cs}\p{Co}\p{Cn}]', unicode: true);

/// [text] without the characters the window refuses in the signed words, taken out once.
String releaseClean(String text) => planningShown(text, multiline: false).replaceAll(_refused, '');

/// [name] as the screen draws it: each hyphen a non-breaking one, so a repository's or an issue's name such as
/// `porelo-planner#12` never breaks inside; what is signed keeps the plain hyphen.
String releaseUnbroken(String name) => name.replaceAll('-', '\u2011');

/// The words after `Work on` for a story: `story “CCNG 7”`.
String storyWorkWords(String title) => 'story “${releaseClean(title)}”';

/// The words after `Work on` for one issue alone: `issue #12 “Fix the button”`.
String issueWorkWords(String id, String title) => 'issue ${releaseClean(id)} “${releaseClean(title)}”';

/// What the person releases with one press: which work may start at most how many tasks, until when and where.
@immutable
class PlanRelease {
  /// Takes the values of the sentence; [repositories] are sorted by character code, each once.
  PlanRelease({
    required this.work,
    required Iterable<String> repositories,
    required this.wholeProject,
    required this.tasks,
    required this.until,
  }) : repositories = List.unmodifiable(repositories.toSet().toList()..sort());

  /// The words after `Work on`, such as `story “CCNG 7”`; empty for a start pressed for one offer.
  final String work;

  /// The repositories its tasks may reach, sorted by character code, each once.
  final List<String> repositories;

  /// Whether a task may also read every repository of the project.
  final bool wholeProject;

  /// The most tasks it may start.
  final int tasks;

  /// The end of the release.
  final DateTime until;

  /// Why the window would refuse the words, or null where it takes them.
  String? get workProblem => work.runes.length > releaseWorkMost
      ? 'The words for the work are longer than $releaseWorkMost characters, so nothing can be released.'
      : null;

  /// The one sentence that says what is released; [more] says it of tasks beyond those started, [drawn] with its
  /// names as the screen draws them.
  String sentence({bool more = false, String? endShown, bool drawn = false}) =>
      [for (final (text, _) in parts(more: more, endShown: endShown, drawn: drawn)) text].join();

  /// The sentence in parts, each with whether it is one of its values, which stand out; [endShown] and [tasksShown]
  /// stand for the end and the number where they are still to be asked, and [drawn] gives the names as
  /// [releaseUnbroken] draws them.
  List<(String, bool)> parts({bool more = false, String? endShown, String? tasksShown, bool drawn = false}) => [
    ('Work on ${drawn ? releaseUnbroken(work) : work} may start at most ', false),
    (tasksShown ?? '$tasks ${more ? 'more ' : ''}task${tasks == 1 ? '' : 's'}', true),
    (' until ', false),
    (endShown ?? planEndWords(until), true),
    ...releasePlaceParts(drawn ? repositories.map(releaseUnbroken).toList() : repositories, wholeProject),
  ];

  /// The names that stand below the sentence, where it gives their number alone; empty where it names them.
  List<String> get namesBelow => repositories.length > releaseNamedMost ? repositories : const [];

  /// The release as the window signs it, for the stock [purpose].
  BlockRelease toBlock(String purpose) => BlockRelease(
    work: work,
    purpose: purpose,
    repositories: repositories,
    wholeProject: wholeProject,
    tasks: tasks,
    until: until,
  );

  @override
  bool operator ==(Object other) =>
      other is PlanRelease &&
      other.work == work &&
      listEquals(other.repositories, repositories) &&
      other.wholeProject == wholeProject &&
      other.tasks == tasks &&
      other.until == until;

  @override
  int get hashCode => Object.hash(work, Object.hashAll(repositories), wholeProject, tasks, until);
}

/// The end of the sentence from the repositories on, in parts as [PlanRelease.parts] gives them: `, in porelo and
/// porelo-planner.`, with the whole project and with more than [releaseNamedMost] as a number followed by a colon.
List<(String, bool)> releasePlaceParts(List<String> repositories, bool wholeProject) {
  const whole = ', and may read the whole project';
  if (repositories.isEmpty) return [(wholeProject ? '$whole.' : '.', false)];
  if (repositories.length > releaseNamedMost) {
    return [(', in ', false), ('${repositories.length} repositories', true), ('${wholeProject ? whole : ''}:', false)];
  }
  return [
    (', in ', false),
    for (final (index, name) in repositories.indexed) ...[
      if (index > 0) (index == repositories.length - 1 ? ' and ' : ', ', false),
      (name, true),
    ],
    ('${wholeProject ? whole : ''}.', false),
  ];
}

/// The parts of the proposed number of tasks: the first tasks, those of issues held back, and the readings and
/// reworks.
@immutable
class ReleaseProposal {
  /// Takes the parts.
  const ReleaseProposal({required this.first, required this.held, required this.readings});

  /// Proposes for [first] first tasks and [held] issues held back, each of [rounds] (one entry per open issue an
  /// agent works, held back ones included) taking one reading and, for each further round, a rework and a reading.
  factory ReleaseProposal.of({required int first, required int held, required Iterable<int> rounds}) =>
      ReleaseProposal(first: first, held: held, readings: rounds.fold(0, (sum, each) => sum + 1 + 2 * each));

  /// The first tasks.
  final int first;

  /// The first tasks of issues held back.
  final int held;

  /// The readings and reworks.
  final int readings;

  /// The number proposed, never more than one release may name.
  int get tasks => min(first + held + readings, releaseTasksMost);

  /// The line under the field.
  String get words => [
    'Proposed: $first first task${first == 1 ? '' : 's'}',
    if (held > 0) '$held held back',
    '$readings for readings and rework',
  ].join(' + ');
}

/// The number [text] writes, or null where it is not a whole number from 1 to [releaseTasksMost].
int? releaseTasksFrom(String text) {
  final value = int.tryParse(text.trim());
  return value != null && value >= 1 && value <= releaseTasksMost ? value : null;
}
