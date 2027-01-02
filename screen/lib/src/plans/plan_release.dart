import 'dart:convert';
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

/// The words after `Work on` for a plan: `plan “Round 13”`.
String planWorkWords(String name) => 'plan “${releaseClean(name)}”';

/// The fewest tokens a plan may be released with: about one whole job of an agent.
const releaseTokensLeast = 1000000;

/// The most tokens a plan may be released with: [releaseTasksMost] tasks of 100 million tokens each.
const releaseTokensMost = 100000000000;

/// [value] with a comma between each three digits: `600,000,000`.
String releaseGrouped(int value) => value.toString().replaceAllMapped(RegExp(r'\B(?=(\d{3})+(?!\d))'), (_) => ',');

/// The tokens [text] writes, commas, spaces and underscores taken, or null where they are no whole number from
/// [releaseTokensLeast] to [releaseTokensMost].
int? releaseTokensFrom(String text) {
  final value = int.tryParse(text.trim().replaceAll(RegExp(r'[ ,_]'), ''));
  return value != null && value >= releaseTokensLeast && value <= releaseTokensMost ? value : null;
}

/// [tokens] as the sentence says them: in millions where they are a whole tenth of a million, `600 million` or `1.5
/// million`, else in full, `1,234,567`.
String releaseTokenWords(int tokens) {
  if (tokens % 100000 != 0) return releaseGrouped(tokens);
  final tenths = tokens ~/ 100000;
  final whole = releaseGrouped(tenths ~/ 10);
  return tenths % 10 == 0 ? '$whole million' : '$whole.${tenths % 10} million';
}

/// The words after `Work on` for one issue alone: `issue #12 “Fix the button”`.
String issueWorkWords(String id, String title) => 'issue ${releaseClean(id)} “${releaseClean(title)}”';

/// The words where the planner cannot tell the repositories of a draft's tasks.
const planRepositoriesUnknown =
    'The planner cannot tell which repositories the tasks of this plan reach, so nothing can be released.';

/// A repository's name as the window takes it in a release.
final _releaseRepositoryName = RegExp(r'^(?=.{1,63}$)[a-z0-9]+(?:(?:-+|\.)[a-z0-9]+)*$');

/// The most characters of the value the window signs for one release.
const releaseValueMost = 2048;

String _base64(String text) => base64Url.encode(utf8.encode(text)).replaceAll('=', '');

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
    this.tokens,
    this.left,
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

  /// The most tokens a plan's tasks may use before it starts nothing more, which the planner holds and the window
  /// does not sign; null for the work of a story.
  final int? tokens;

  /// The unused keys the stock holds before the press, of which [tasks] counts those left after it, for the sentence
  /// alone; null where they are not known. The window is not told.
  final int? left;

  /// Why the window would refuse the words, or null where it takes them.
  String? get workProblem => work.runes.length > releaseWorkMost
      ? 'The words for the work are longer than $releaseWorkMost characters, so nothing can be released.'
      : null;

  /// How many tasks a further release adds, or null for a first one and where the keys left do not tell it.
  int? _adds({required bool more}) => switch (left) {
    final left? when more && left < tasks => tasks - left,
    _ => null,
  };

  /// The one sentence that says what is released; [more] says how many tasks the press adds and how many there are
  /// then, or speaks of tasks beyond those started where [left] does not tell that; [drawn] gives its names as the
  /// screen draws them.
  String sentence({bool more = false, String? endShown, bool drawn = false}) =>
      [for (final (text, _) in parts(more: more, endShown: endShown, drawn: drawn)) text].join();

  /// The sentence in parts, each with whether it is one of its values, which stand out; [endShown] and [tasksShown]
  /// stand for the end and the number where they are still to be asked, and [drawn] gives the names as
  /// [releaseUnbroken] draws them.
  List<(String, bool)> parts({bool more = false, String? endShown, String? tasksShown, bool drawn = false}) => [
    if (_adds(more: more) case final adds?) ...[
      ('Agents may start ', false),
      ('$adds more task${adds == 1 ? '' : 's'}', true),
      (', ', false),
      ('$tasks in all', true),
      (', until ', false),
    ] else ...[
      ('Work on ${drawn ? releaseUnbroken(work) : work} may start at most ', false),
      (tasksShown ?? '$tasks ${more ? 'more ' : ''}task${tasks == 1 ? '' : 's'}', true),
      (' until ', false),
    ],
    (endShown ?? planEndWords(until), true),
    if (tokens case final tokens?) ...[
      (' or until ${_adds(more: more) == null ? 'it' : 'the plan'} has used ', false),
      ('${releaseTokenWords(tokens)} tokens', true),
    ],
    ...releasePlaceParts(drawn ? repositories.map(releaseUnbroken).toList() : repositories, wholeProject),
  ];

  /// Why the window would refuse the repositories of the release for the stock [purpose], or null where it takes them.
  String? repositoriesProblem(String purpose) {
    if (repositories.isEmpty && !wholeProject) return 'A release names at least one repository, or the whole project.';
    if (!repositories.every(_releaseRepositoryName.hasMatch)) {
      return 'A repository of a release is named by 1 to 63 of a-z, 0-9, dashes and single dots.';
    }
    final value =
        'v1:${_base64(purpose)}:${_base64(work)}:${wholeProject ? 'project' : 'own'}:${repositories.join(',')}';
    return value.length > releaseValueMost
        ? 'This release is too large to be signed in one go. Release less of it at once.'
        : null;
  }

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
      other.until == until &&
      other.tokens == tokens &&
      other.left == left;

  @override
  int get hashCode => Object.hash(work, Object.hashAll(repositories), wholeProject, tasks, until, tokens, left);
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
  const ReleaseProposal({
    required this.first,
    required this.held,
    required this.readings,
    this.deputy = 0,
    this.assistant = 0,
  });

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

  /// The starts of the plan's deputy, which count while it is switched off too; 0 for work with none.
  final int deputy;

  /// The starts of the plan's assistant; 0 for work with none.
  final int assistant;

  int get _sum => first + held + readings + deputy + assistant;

  /// The number proposed, never more than one release may name.
  int get tasks => min(_sum, releaseTasksMost);

  /// The line under the field, which says so where the number is cut.
  String get words {
    final parts = [
      'Proposed: $first first task${first == 1 ? '' : 's'}',
      if (held > 0) '$held held back',
      if (readings > 0) '$readings for readings and rework',
      if (deputy + assistant > 0)
        '${deputy + assistant} for ${[if (deputy > 0) 'the deputy', if (assistant > 0) 'the assistant'].join(' and ')}',
    ].join(' + ');
    return _sum > releaseTasksMost ? '$parts, cut to $releaseTasksMost' : parts;
  }
}

/// The number [text] writes, or null where it is not a whole number from 1 to [releaseTasksMost].
int? releaseTasksFrom(String text) {
  final value = int.tryParse(text.trim());
  return value != null && value >= 1 && value <= releaseTasksMost ? value : null;
}
