import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

/// The sides of `lib/src` by folder, each with the sides its files may use. A list beside the folders (`board.dart`)
/// counts as a file of its side; the stand-ins may use every side and no side may use them.
const _allowed = {
  'shared': {'shared'},
  'board': {'board', 'shared'},
  'plans': {'plans', 'board', 'shared'},
  'block': {'block', 'plans', 'board', 'shared'},
  'fake': {'fake', 'plans', 'board', 'shared'},
};

final _line = RegExp('''^\\s*(?:import|export|part of|part)\\s+['"][^;]*;''', multiLine: true);

/// Each file such a line names, the ones behind its `if` too.
final _named = RegExp('''(?<!==\\s*)['"]([^'"]+)['"]''');

/// The side of [file], a path under `lib/src`.
String _side(String file) => file.split('/').first.replaceAll('.dart', '');

/// Every Dart file under `lib/src` with its text.
Map<String, String> _sources() {
  const root = 'lib/src';
  return {
    for (final entry in Directory(root).listSync(recursive: true))
      if (entry is File && entry.path.endsWith('.dart'))
        entry.path.substring(root.length + 1): entry.readAsStringSync(),
  };
}

/// The uses of [sources] that go against the direction, sorted, each as `<file> -> <file it uses>`. A shared file may
/// use no side at all, so a board file cannot reach the plans through one without a line here.
List<String> _breaches(Map<String, String> sources) {
  final found = <String>{};
  for (final MapEntry(key: file, value: text) in sources.entries) {
    for (final match in _line.allMatches(text).expand((line) => _named.allMatches(line.group(0)!))) {
      final uri = match.group(1)!;
      final String used;
      if (uri.startsWith('package:porelo_planning/src/')) {
        used = uri.substring('package:porelo_planning/src/'.length);
      } else if (uri.startsWith('package:porelo_planning/')) {
        // What the package shows a window is made of every side.
        used = uri.substring('package:porelo_planning/'.length);
      } else if (uri.contains(':')) {
        continue;
      } else {
        used = Uri.parse(file).resolve(uri).path;
      }
      if (!(_allowed[_side(file)] ?? const {}).contains(_side(used))) found.add('$file -> $used');
    }
  }
  return found.toList()..sort();
}

void main() {
  test('every file of the screen lies in the folder of a side, and each side holds files', () {
    final sides = _sources().keys.map(_side).toSet();
    expect(sides, _allowed.keys.toSet());
  });

  // Harm: the board reaches into the plans again, unseen, and can no longer be shown without them.
  test('the imports against the direction are exactly the frozen ones', () {
    final found = _breaches(_sources());
    Directory('target').createSync();
    File('target/import_breaches.txt').writeAsStringSync(found.map((line) => '$line\n').join());
    final frozen = File('test/support/import_breaches.txt')
        .readAsLinesSync()
        .where((line) => line.isNotEmpty && !line.startsWith('#'));
    expect(
      found,
      frozen,
      reason:
          'take a new import out of the code, and one that is gone out of test/support/import_breaches.txt; '
          'target/import_breaches.txt holds what was found',
    );
  });

  test('a planted import is found in each form, directly and through a shared file', () {
    expect(
      _breaches({
        'board/ui/card.dart': "import '../../plans/story_work.dart';",
        'board/wide.dart': 'import "package:porelo_planning/src/plans.dart";',
        'board/board.dart': "part '../plans/starts.dart';",
        'shared/client.dart': "export '../plans/story_work.dart' show StoryWork;",
        'plans/fine.dart': "import '../board/planning_board.dart';",
        'board/fine.dart': "import 'dart:io';\nimport '../shared/client.dart';",
        'board/mock.dart': "import '../fake/mock_planning.dart';",
        'board/either.dart': "import '../shared/a.dart'\n    if (dart.library.io) '../plans/b.dart';",
        'board/whole.dart': "import 'package:porelo_planning/planning_fake.dart';",
      }),
      [
        'board/board.dart -> plans/starts.dart',
        'board/either.dart -> plans/b.dart',
        'board/mock.dart -> fake/mock_planning.dart',
        'board/ui/card.dart -> plans/story_work.dart',
        'board/whole.dart -> planning_fake.dart',
        'board/wide.dart -> plans.dart',
        'shared/client.dart -> plans/story_work.dart',
      ],
    );
  });
}
