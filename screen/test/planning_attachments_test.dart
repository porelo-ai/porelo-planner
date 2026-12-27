import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart';
import 'package:porelo_block/testing.dart';
import 'package:porelo_contracts_planner/planner.dart' show AttachmentRemoved, AttachmentSaved;
import 'package:porelo_planning/planning_fake.dart';
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/board/ui/planning_detail_view.dart';
import 'package:porelo_planning/src/plans.dart';

import 'support/attached.dart';
import 'support/both_blocks.dart';
import 'support/story_work_support.dart';

/// The window's file dialogs as a test answers them.
class _Dialogs implements PlanningFiles {
  Future<String?> Function() file = () async => null;
  Future<String?> Function(String name) place = (_) async => null;
  int asked = 0;

  @override
  Future<String?> chooseFile() {
    asked++;
    return file();
  }

  @override
  Future<String?> chooseSaveLocation(String suggestedName) => place(suggestedName);
}

/// A planner whose reading an item anew ends when a test lets it.
class _Source extends MockPlanningSource {
  Completer<void>? refreshGate;

  @override
  Future<String> refreshItem(String project, String item) async {
    await refreshGate?.future;
    return super.refreshItem(project, item);
  }
}

/// A page of the board's only story or its only issue, and what it stands on.
class _Page {
  _Page(this.tester);

  final WidgetTester tester;
  final source = _Source();
  final dialogs = _Dialogs();
  final opened = <Uri>[];
  late ProjectBoard board;
  BoardPreferences preferences = BoardPreferences();

  Map<String, dynamic> data = {};

  /// Fills the board whose story ST1 and issue PL1 each hold [files], at [version].
  void hold(
    List<Map<String, Object?>> files, {
    Object? limits = attachedLimits,
    String version = 'v1',
    String text = '',
  }) {
    data = {
      'states': [
        {'name': 'Backlog', 'kind': 'WAITING'},
      ],
      'phases': [
        {
          'name': 'All',
          'states': ['Backlog'],
        },
      ],
      'work': <dynamic>[],
      'faults': <dynamic>[],
      'stories': [
        {
          'id': 'ST1',
          'title': 'A story',
          'state': 'Backlog',
          'priority': 'High',
          'description': 'What it is for.\n\n$text',
          'version': version,
          'attachments': files,
          'issues': [
            {
              'id': 'PL1',
              'repository': 'repo',
              'title': 'An issue',
              'state': 'Backlog',
              'size': 'S',
              'worker': 'AGENT',
              'text': 'What is planned.\n\n$text',
              'version': version,
              'attachments': files,
            },
          ],
        },
      ],
      'attachments': limits,
      'revision': 'r-$version',
      'repositories': ['repo'],
    };
    source.boards['demo'] = data;
  }

  /// Opens the board and the page of PL1, or of ST1 when [story], with [files] the window's dialogs.
  Future<void> open({bool story = false, bool files = true}) async {
    board = ProjectBoard(source, 'demo', preferences: preferences)..runs.planner = source;
    final ours = board;
    addTearDown(() async {
      if (!ours.disposed) ours.dispose();
      await tester.runAsync(source.end);
    });
    await show(story: story, files: files);
  }

  Future<void> show({bool story = false, bool files = true, String issue = 'PL1'}) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: BoardDetailView(
            key: ValueKey((board, story, issue)),
            pageButton: null,
            pageNote: null,
            board: board,
            story: 'ST1',
            issue: story ? null : issue,
            onBoard: () {},
            onParent: () {},
            onStory: (_) {},
            onIssue: (_) {},
            onIssueOf: (_, _) {},
            files: files ? dialogs : null,
            openLink: (address) async => opened.add(address),
          ),
        ),
      ),
    );
    await answered();
  }

  /// Leaves the item's page, as a person going back to the board does.
  Future<void> leave() async {
    await tester.pumpWidget(const SizedBox());
    await answered();
  }

  Future<void> answered() async {
    for (var turn = 0; turn < 4; turn++) {
      await tester.runAsync(() => Future<void>.delayed(const Duration(milliseconds: 20)));
      await settle(tester);
    }
  }

  Future<void> press(String key) async {
    final button = find.byKey(Key(key));
    await tester.ensureVisible(button);
    await tester.pump();
    // In real time, since the files a press reads and writes are real ones.
    await tester.runAsync(() async {
      await tester.tap(button);
      await Future<void>.delayed(const Duration(milliseconds: 60));
    });
    await answered();
  }

  bool enabled(String key) => tester.widget<ButtonStyleButton>(find.byKey(Key(key))).enabled;

  String get problem => textOf('planning-attachments-problem');

  /// What the area says runs; null where it says nothing.
  String? get running =>
      tester.widgetList<Text>(find.byKey(const Key('planning-attachments-running'))).singleOrNull?.data;

  String textOf(String key) => tester.widget<Text>(find.byKey(Key(key))).data!;
}

AttachmentSaved _saved(String name) => AttachmentSaved(revision: 'r', versions: const {}, attachment: attached(name));

/// A folder of this test's own that goes with it.
Directory _folder() {
  final folder = Directory.systemTemp.createTempSync('attachments');
  addTearDown(() => folder.deleteSync(recursive: true));
  return folder;
}

Future<Uint8List> _png(WidgetTester tester, {int width = 4, int height = 4}) async => (await tester.runAsync(() async {
  final recorder = ui.PictureRecorder();
  Canvas(recorder).drawColor(const Color(0xFF006872), BlendMode.src);
  final image = await recorder.endRecording().toImage(width, height);
  return (await image.toByteData(format: ui.ImageByteFormat.png))!.buffer.asUint8List();
}))!;

void main() {
  _Page page(WidgetTester tester) {
    tester.view
      ..physicalSize = const Size(1400, 1400)
      ..devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    return _Page(tester);
  }

  final both = [attachedJson('a.png', size: 418000), attachedJson('b.zip', size: 1200000)];

  // Harm: a file attached to an item cannot be seen, or is looked for in the wrong place.
  testWidgets('an issue shows its files below the description, a story between description and issues', (tester) async {
    final shown = page(tester)..hold(both);
    await shown.open();
    double top(Finder finder) => tester.getTopLeft(finder).dy;
    expect(find.text('ATTACHMENTS'), findsOneWidget);
    expect(find.text('a.png'), findsOneWidget);
    expect(find.text('418 KB · PNG'), findsOneWidget);
    expect(find.text('b.zip'), findsOneWidget);
    expect(find.text('1.2 MB · ZIP'), findsOneWidget);
    expect(shown.textOf('planning-attachments-count'), '2 files');
    expect(top(find.text('ATTACHMENTS')), greaterThan(top(find.text('DESCRIPTION'))));

    await shown.show(story: true);
    expect(find.text('a.png'), findsOneWidget);
    expect(top(find.text('Attachments')), greaterThan(top(find.text('Description'))));
    expect(top(find.text('Attachments')), lessThan(top(find.text('Issues'))));
  });

  // Harm: a person is offered what the tracker or the window cannot do, or is told of no tracker that said nothing.
  testWidgets('a tracker without attachments says so, and one that said nothing of them shows no area', (tester) async {
    final shown = page(tester)
      ..hold(both, limits: null, text: '## Attachments\n\n- ![a.png](https://example.org/files/a.png)\n');
    await shown.open();
    expect(find.text('This tracker offers no attachments, so none are shown or added here.'), findsOneWidget);
    expect(find.byKey(const Key('planning-attachments-add')), findsNothing);
    expect(find.byKey(const Key('planning-attachments-fold')), findsNothing);
    expect(find.text('a.png'), findsNothing);
    // The text keeps its lines, since nothing else shows the file.
    expect(tester.widget<BoardText>(find.byKey(const Key('planning-issue-text'))).text, contains('![a.png]'));

    shown.board.snapshot = BoardSnapshot.saved(shown.board.snapshot!, 'r2', const {}, const {});
    expect(shown.board.snapshot!.attachmentsReported, isTrue, reason: 'a save says nothing new of them');
  });

  // Harm: a press on a button that leads nowhere.
  testWidgets('without the window\'s dialogs nothing is added or saved, and Remove stays', (tester) async {
    final shown = page(tester)..hold(both);
    await shown.open(files: false);
    expect(find.text('Add file'), findsNothing);
    expect(find.text('Save'), findsNothing);
    expect(find.text('Remove'), findsNWidgets(2));

    // A window whose package names the dialogs but which has none says so only when asked.
    shown.dialogs.file = () => throw const PlanningUnsupported('This window has no file dialog.');
    await shown.show();
    await shown.press('planning-attachments-add');
    expect(shown.problem, 'This window has no file dialog.');
    expect(find.text('Add file'), findsNothing);
    expect(find.text('Save'), findsNothing);
  });

  // Harm: Remove is offered for a link in the person's own text, which the planner never takes out.
  testWidgets('a file that stands in the text, or in a place a later planner names, has no Remove', (tester) async {
    final shown = page(tester)
      ..hold([
        attachedJson('a.zip', place: 'TEXT'),
        attachedJson('b.zip', place: 'A_LATER_WORD'),
        attachedJson('c.zip'),
      ]);
    await shown.open();
    expect(find.text('Save'), findsNWidgets(3));
    expect(find.text('Remove'), findsOneWidget);
    expect(find.byKey(const Key('planning-attachment-remove c.zip')), findsOneWidget);
  });

  // Harm: a listed file's raw line stands in the description too.
  testWidgets('the description leaves out the lines of the files the area lists', (tester) async {
    final shown = page(tester)
      ..hold(both, text: '## Attachments\n\n- ![a.png](https://example.org/files/a.png)\n- my own note\n');
    await shown.open();
    final text = tester.widget<BoardText>(find.byKey(const Key('planning-issue-text'))).text;
    expect(text, isNot(contains('![a.png]')));
    expect(text, contains('my own note'));
  });

  group('folding', () {
    // Harm: the person's choice is lost, or one item's choice folds another's page.
    testWidgets('the area opens unfolded and keeps the choice per item, on both pages', (tester) async {
      final shown = page(tester)..hold(both);
      await shown.open();
      final arrow = tester.getCenter(find.byKey(const Key('planning-attachments-fold')));
      await shown.press('planning-attachments-fold');
      expect(shown.textOf('planning-attachments-count'), '2 files · 1.6 MB');
      expect(shown.textOf('planning-attachments-names'), 'a.png, b.zip');
      expect(find.text('Add file'), findsNothing);
      expect(find.text('Save'), findsNothing);
      expect(tester.getCenter(find.byKey(const Key('planning-attachments-fold'))), arrow);

      await shown.show(story: true);
      expect(find.text('Add file'), findsOneWidget);
      await shown.press('planning-attachments-fold');
      expect(find.text('Add file'), findsNothing);
      await shown.press('planning-attachments-folded');
      expect(find.text('Add file'), findsOneWidget);

      await shown.show();
      expect(find.text('Add file'), findsNothing);
    });

    // Harm: a sum over the known sizes alone tells a person a few kilobytes where gigabytes are.
    testWidgets('a file of unknown size leaves the sum out, and no file has none', (tester) async {
      final shown = page(tester)..hold([...both, attachedJson('c.zip', size: null)]);
      shown.preferences.foldedAttachments.addAll(['PL1', 'ST1']);
      await shown.open();
      expect(shown.textOf('planning-attachments-count'), '3 files');
      shown.hold(const []);
      await tester.runAsync(() async => shown.source.push('demo', shown.data));
      await shown.show(story: true);
      expect(shown.textOf('planning-attachments-count'), 'No files attached.');
    });

    // Harm: a file name wider than the row breaks the page, or names are cut in the middle without a count.
    testWidgets('a narrow page names as many whole files as fit and how many more there are', (tester) async {
      final shown = page(tester)..hold([for (var at = 0; at < 9; at++) attachedJson('a-long-file-name-$at.zip')]);
      tester.view.physicalSize = const Size(560, 1400);
      shown.preferences.foldedAttachments.add('PL1');
      await shown.open();
      expect(
        shown.textOf('planning-attachments-names'),
        matches(r'^a-long-file-name-0\.zip(, a-long-file-name-\d\.zip)* \+\d more$'),
      );
      expect(tester.takeException(), isNull);
    });
  });

  group('Add', () {
    File file(String name, int length) => File('${_folder().path}/$name')..writeAsBytesSync(Uint8List(length));

    // Harm: a file the tracker never takes is read and sent, minutes of it, only to be refused.
    testWidgets('a file of another type or over its type\'s limit is refused in words, and nothing is sent', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      var calls = 0;
      shown.source.attaching = (_, _, name, _, _) async {
        calls++;
        return _saved(name);
      };
      await shown.open();
      shown.dialogs.file = () async => '/nowhere/setup-notes.docx';
      await shown.press('planning-attachments-add');
      expect(
        shown.problem,
        'setup-notes.docx was not attached: this tracker takes PNG, JPEG and MP4 files of at most 10 MB.',
      );
      shown.dialogs.file = () async => '/nowhere/agent-answers.zip';
      await shown.press('planning-attachments-add');
      expect(shown.problem, startsWith('agent-answers.zip was not attached: this tracker takes '));
      final large = file('large.png', attachedMost + 1).path;
      shown.dialogs.file = () async => large;
      await shown.press('planning-attachments-add');
      expect(shown.problem, 'large.png was not attached: this tracker takes PNG files of at most 10 MB.');
      expect(calls, 0);
    });

    // Harm: a file that is attached does not show, or is attached against another state of the item than is shown.
    testWidgets('a chosen file is sent whole with its name, type and the version shown, and the item is read again', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      final sent = <Object>[];
      shown.source.attaching = (item, bytes, name, type, version) async {
        sent.addAll([item, bytes.length, name, type, version]);
        shown.hold([...both, attachedJson('new.PNG')], version: 'v2');
        return _saved(name);
      };
      await shown.open();
      final path = file('new.PNG', attachedMost).path;
      shown.dialogs.file = () async => path;
      await shown.press('planning-attachments-add');
      expect(sent, ['PL1', attachedMost, 'new.PNG', 'image/png', 'v1']);
      expect(find.byKey(const Key('planning-attachments-problem')), findsNothing);
      expect(shown.textOf('planning-attachments-count'), '3 files');
      expect(shown.enabled('planning-attachments-add'), isTrue);
    });

    // Harm: a second press attaches the file twice, also after the page was left and opened again meanwhile.
    testWidgets('a running call stands on the item, not on its page, and so does its refusal', (tester) async {
      final shown = page(tester)..hold(both);
      final answer = Completer<AttachmentSaved>();
      var calls = 0;
      shown.source.attaching = (_, _, _, _, _) {
        calls++;
        return answer.future;
      };
      await shown.open();
      final path = file('new.png', 10).path;
      shown.dialogs.file = () async => path;
      await shown.press('planning-attachments-add');
      expect(shown.enabled('planning-attachments-add'), isFalse);
      expect(shown.enabled('planning-attachment-save b.zip'), isFalse);
      expect(shown.enabled('planning-attachment-remove b.zip'), isFalse);
      await shown.leave();
      await shown.show(story: true);
      expect(shown.enabled('planning-attachments-add'), isTrue, reason: 'another item');
      await shown.show();
      expect(shown.enabled('planning-attachments-add'), isFalse);
      await shown.press('planning-attachments-fold');
      answer.completeError(const PlanningRefusal('EditNotAllowed', {}, 'the text holds two sections Attachments'));
      await shown.answered();
      expect(shown.problem, 'new.png was not attached: the text holds two sections Attachments');
      expect(find.text('Add file'), findsNothing, reason: 'the area stays folded');
      await shown.show(story: true);
      expect(find.byKey(const Key('planning-attachments-problem')), findsNothing);
      await shown.show();
      expect(shown.problem, startsWith('new.png was not attached'));
      expect(calls, 1);
    });

    // Harm: the person takes a slow upload for a press that did nothing, and leaves or closes the window.
    testWidgets('the area names the file being added, open, folded and on return, until the answer comes', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      final answer = Completer<AttachmentSaved>();
      shown.source.attaching = (_, _, _, _, _) => answer.future;
      await shown.open();
      final path = file('plan.png', 10).path;
      shown.dialogs.file = () async => path;
      await shown.press('planning-attachments-add');
      expect(shown.running, 'Adding plan.png…');
      await shown.press('planning-attachments-fold');
      expect(shown.running, 'Adding plan.png…');
      await shown.leave();
      await shown.show(story: true);
      expect(shown.running, isNull, reason: 'another item');
      await shown.show();
      expect(shown.running, 'Adding plan.png…');
      answer.complete(_saved('plan.png'));
      await shown.answered();
      expect(shown.running, isNull);
      expect(find.byKey(const Key('planning-attachments-problem')), findsNothing);
    });

    // Harm: the area says a file is being added while the person still looks for one, or chose none.
    testWidgets('no line stands while the file dialog is open, nor after it was left', (tester) async {
      final shown = page(tester)..hold(both);
      shown.source.attaching = (_, _, _, _, _) => Completer<AttachmentSaved>().future;
      await shown.open();
      var chosen = Completer<String?>();
      shown.dialogs.file = () => chosen.future;
      await shown.press('planning-attachments-add');
      expect(shown.enabled('planning-attachments-add'), isFalse);
      expect(shown.running, isNull);
      chosen.complete(null);
      await shown.answered();
      expect(shown.running, isNull);
      chosen = Completer();
      await shown.press('planning-attachments-add');
      chosen.complete(file('plan.png', 10).path);
      await shown.answered();
      expect(shown.running, 'Adding plan.png…');
    });

    // Harm: the area says that a file is being added and that it may be attached already.
    testWidgets('after a lost answer the refusal stands alone while the item is read anew', (tester) async {
      final shown = page(tester)..hold(both);
      final answer = Completer<AttachmentSaved>();
      final gate = shown.source.refreshGate = Completer();
      shown.source.attaching = (_, _, _, _, _) => answer.future;
      await shown.open();
      final path = file('plan.png', 10).path;
      shown.dialogs.file = () async => path;
      await shown.press('planning-attachments-add');
      expect(shown.running, 'Adding plan.png…');
      answer.completeError(const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s'));
      await shown.answered();
      expect(shown.source.itemRefreshes, isEmpty, reason: 'the item is still being read anew');
      expect(shown.running, isNull);
      expect(shown.problem, startsWith('plan.png may already be attached'));
      expect(shown.enabled('planning-attachments-add'), isFalse);
      gate.complete();
      await shown.answered();
      expect(shown.running, isNull);
      expect(shown.enabled('planning-attachments-add'), isTrue);
    });

    // Harm: the file of a dialog left open goes to an item the person no longer looks at.
    testWidgets('a file chosen after the page is gone is not sent', (tester) async {
      final shown = page(tester)..hold(both);
      var calls = 0;
      shown.source.attaching = (_, _, name, _, _) async {
        calls++;
        return _saved(name);
      };
      await shown.open();
      final chosen = Completer<String?>();
      shown.dialogs.file = () => chosen.future;
      await shown.press('planning-attachments-add');
      await shown.leave();
      chosen.complete(file('new.png', 10).path);
      await shown.answered();
      expect(calls, 0);
      await shown.show();
      expect(shown.enabled('planning-attachments-add'), isTrue);
      expect(find.byKey(const Key('planning-attachments-problem')), findsNothing);
    });

    // Harm: an attached file is sent a second time because its answer was lost, or Add stands before the item is read.
    testWidgets('after a lost answer the item is read again before Add is offered, and nothing is sent again', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      var calls = 0;
      shown.source.attaching = (_, _, _, _, _) async {
        calls++;
        throw const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s');
      };
      await shown.open();
      final path = file('new.png', 10).path;
      shown.dialogs.file = () async => path;
      shown.source.partFailures['Issue'] = const PlanningRefusal('Unreachable', {}, 'the tracker is away');
      await shown.press('planning-attachments-add');
      expect(
        shown.problem,
        allOf(startsWith('new.png may already be attached'), contains('did not answer within 120 s')),
      );
      expect(shown.enabled('planning-attachments-add'), isFalse, reason: 'the item could not be read yet');
      shown.source.partFailures.clear();
      await tester.tap(find.text('Retry details'));
      await shown.answered();
      expect(shown.enabled('planning-attachments-add'), isTrue);
      expect(shown.problem, startsWith('new.png may already be attached'));
      expect(calls, 1);
    });

    // Harm: the person adds a file again that lies at the tracker already, open to whoever has its address.
    testWidgets('a refusal that names the uploaded file says where it lies', (tester) async {
      final shown = page(tester)..hold(both);
      shown.source.attaching = (_, _, _, _, _) async =>
          throw const PlanningRefusal('ItemChanged', {'uploaded': 'https://example.org/files/new.png'}, 'PL1 changed');
      await shown.open();
      final path = file('new.png', 10).path;
      shown.dialogs.file = () async => path;
      await shown.press('planning-attachments-add');
      expect(shown.problem, contains('The file lies at the tracker, though no text links it.'));
      expect(shown.problem, isNot(contains('may already')));
    });

    // Harm: a file that is attached is told as linked nowhere, so the person attaches it a second time.
    testWidgets('a lost outcome that names the uploaded file says it may be attached and reads the item', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      shown.source.attaching = (_, _, _, _, _) async => throw const PlanningRefusal('Unreachable', {
        'uploaded': 'https://example.org/files/new.png',
      }, 'The file is attached, but the item could not be read back.');
      await shown.open();
      final path = file('new.png', 10).path;
      shown.dialogs.file = () async => path;
      shown.source.partFailures['Issue'] = const PlanningRefusal('Unreachable', {}, 'the tracker is away');
      await shown.press('planning-attachments-add');
      expect(shown.problem, startsWith('new.png may already be attached'));
      expect(shown.problem, isNot(contains('no text links it')));
      expect(shown.enabled('planning-attachments-add'), isFalse, reason: 'the item could not be read yet');
    });

    // Harm: words of the file system or a crash in place of an answer to the press.
    testWidgets('a file that is gone when it is read is said so', (tester) async {
      final shown = page(tester)..hold(both);
      await shown.open();
      shown.dialogs.file = () async => '${_folder().path}/gone.png';
      await shown.press('planning-attachments-add');
      expect(shown.problem, startsWith('gone.png was not attached: '));
      expect(shown.enabled('planning-attachments-add'), isTrue);
    });
  });

  // Harm: a window that cannot ask for a file, or refuses it now, breaks the page in place of saying so.
  test('the window\'s refusals of its file dialogs come as the screen\'s own', () async {
    final window = FakeBlockHost();
    final host = boardWindow(window, planner: null);
    await expectLater(host.chooseFile(), throwsA(isA<PlanningUnsupported>()));
    window.choosingSaveLocation = (name) async => '/chosen/$name';
    await expectLater(host.chooseSaveLocation('a.png'), throwsA(isA<PlanningRefusal>()), reason: 'no page is shown');
    window.go(const BlockPlace(place: 'project=demo'));
    expect(await host.chooseSaveLocation('a.png'), '/chosen/a.png');
    window.choosingFile = () async => null;
    expect(await host.chooseFile(), isNull);
  });

  group('Save', () {
    Future<void> open(_Page shown) async {
      shown.hold(both);
      await shown.open();
    }

    // Harm: another file than the one named is written, since an id names another file once the item changed.
    testWidgets('a file is written whole, and never where the answer is another file\'s', (tester) async {
      final shown = page(tester);
      final folder = _folder();
      var location = 'https://example.org/files/b.zip?token=1#part';
      shown.source.fetchingAttachment = (item, id) async =>
          (bytes: Uint8List.fromList([1, 2, 3]), location: id == 'b.zip' ? location : null);
      String? suggested;
      shown.dialogs.place = (name) async {
        suggested = name;
        return '${folder.path}/chosen.zip';
      };
      await open(shown);
      await shown.press('planning-attachment-save b.zip');
      expect(suggested, 'b.zip');
      expect(File('${folder.path}/chosen.zip').readAsBytesSync(), [1, 2, 3]);
      expect(folder.listSync(), hasLength(1));

      File('${folder.path}/chosen.zip').deleteSync();
      location = 'https://example.org/files/other.zip';
      await shown.press('planning-attachment-save b.zip');
      expect(folder.listSync(), isEmpty);
      expect(shown.problem, startsWith('b.zip was not saved: the issue changed since it was read.'));
      expect(find.text('Open in browser'), findsNothing);
    });

    // Harm: the person takes a slow save for a press that did nothing, and leaves or closes the window.
    testWidgets('the area names the file being saved once its place is chosen, until it is written', (tester) async {
      final shown = page(tester);
      final folder = _folder();
      final answer = Completer<AttachmentFile>();
      shown.source.fetchingAttachment = (_, id) =>
          id == 'b.zip' ? answer.future : Future.value((bytes: Uint8List(0), location: null));
      final chosen = Completer<String?>();
      shown.dialogs.place = (_) => chosen.future;
      await open(shown);
      await shown.press('planning-attachment-save b.zip');
      expect(shown.running, isNull, reason: 'the dialog is still open');
      chosen.complete('${folder.path}/chosen.zip');
      await shown.answered();
      expect(shown.running, 'Saving b.zip…');
      answer.complete((bytes: Uint8List(1), location: 'https://example.org/files/b.zip'));
      await shown.answered();
      expect(File('${folder.path}/chosen.zip').existsSync(), isTrue);
      expect(shown.running, isNull);
    });

    // Harm: a file nobody can save here can be got nowhere, or the window opens an address it never should.
    testWidgets('a file that cannot be saved here offers the browser, for an address the page may open alone', (
      tester,
    ) async {
      final shown = page(tester)..hold([attachedJson('b.zip'), attachedJson('c.zip', url: 'http://example.org/c.zip')]);
      shown.source.fetchingAttachment = (_, _) async => throw const PlanningRefusal('AttachmentRefused', {
        'reason': 'tracker',
      }, 'only a signed-in browser may read it');
      shown.dialogs.place = (name) async => '/nowhere/$name';
      await shown.open();
      await shown.press('planning-attachment-save b.zip');
      expect(shown.problem, 'b.zip was not saved: only a signed-in browser may read it');
      await shown.press('planning-attachments-browser');
      expect(shown.opened, [Uri.parse('https://example.org/files/b.zip')]);
      await shown.press('planning-attachment-save c.zip');
      expect(shown.problem, startsWith('c.zip was not saved: '));
      expect(find.text('Open in browser'), findsNothing);
    });

    // Harm: the window refuses the name another person gave the file before it asks, and the file cannot be saved.
    testWidgets('a name the window refuses is suggested cleaned', (tester) async {
      final shown = page(tester)..hold([attachedJson('../x.zip', id: '1')]);
      await shown.open();
      String? suggested;
      shown.dialogs.place = (name) async {
        suggested = name;
        return null;
      };
      await shown.press('planning-attachment-save 1');
      expect(whyNotFileName(suggested!), isNull);
      expect(suggested, endsWith('_x.zip'));
    });

    // Harm: the file is fetched for nothing, or saved after the person turned elsewhere before choosing a place.
    testWidgets('without a place chosen nothing is fetched, and a full folder is said', (tester) async {
      final shown = page(tester);
      var fetched = 0;
      shown.source.fetchingAttachment = (_, id) async {
        if (id == 'b.zip') fetched++;
        return (bytes: Uint8List(1), location: 'https://example.org/files/b.zip');
      };
      await open(shown);
      await shown.press('planning-attachment-save b.zip');
      expect(fetched, 0);
      expect(find.byKey(const Key('planning-attachments-problem')), findsNothing);
      shown.dialogs.place = (_) async => '${_folder().path}/no/such/folder.zip';
      await shown.press('planning-attachment-save b.zip');
      expect(fetched, 1);
      expect(shown.problem, startsWith('b.zip was not saved: '));
      expect(shown.enabled('planning-attachment-save b.zip'), isTrue);
    });
  });

  group('Remove', () {
    // Harm: a file goes without the person having been asked, or without the tracker's own warning.
    testWidgets('it asks first, with the tracker\'s note unchanged and nothing in its place without one', (
      tester,
    ) async {
      final shown = page(tester)..hold(both);
      var calls = 0;
      shown.source.removingAttachment = (_, _, _) async {
        calls++;
        return const AttachmentRemoved(revision: 'r', versions: {}, fileStays: true);
      };
      await shown.open();
      await shown.press('planning-attachment-remove a.png');
      expect(find.text('Remove a.png from this issue?'), findsOneWidget);
      expect(find.text('The attachment is removed from this issue.'), findsOneWidget);
      expect(shown.textOf('planning-attachment-remove-note'), 'The file stays at the tracker.');
      await tester.tap(find.text('Cancel'));
      await shown.answered();
      expect(calls, 0);

      shown.hold(both, limits: {...attachedLimits}..remove('removalNote'));
      await tester.runAsync(() async => shown.source.push('demo', shown.data));
      await shown.show(story: true);
      await shown.press('planning-attachment-remove a.png');
      expect(find.text('Remove a.png from this story?'), findsOneWidget);
      expect(find.byKey(const Key('planning-attachment-remove-note')), findsNothing);
      expect(find.byIcon(Icons.info_outline), findsNothing);
    });

    // Harm: a reload while the dialog stands gives the id to another file, which is then removed in its place.
    testWidgets('what was shown at the press is what is sent, whatever was read since', (tester) async {
      final shown = page(tester)..hold([attachedJson('a.png', id: '1'), attachedJson('b.zip', id: '2')]);
      final sent = <String>[];
      shown.source.removingAttachment = (item, id, version) async {
        sent.addAll([item, id, version]);
        throw const PlanningRefusal('ItemChanged', {}, 'PL1 changed since it was read');
      };
      await shown.open();
      await shown.press('planning-attachment-remove 1');
      shown.hold([attachedJson('b.zip', id: '1')], version: 'v2');
      await tester.runAsync(() async => shown.source.push('demo', shown.data));
      await shown.answered();
      expect(shown.textOf('planning-attachments-count'), '1 file');
      await tester.tap(find.byKey(const Key('planning-attachment-remove-confirm')));
      await shown.answered();
      expect(sent, ['PL1', '1', 'v1']);
      expect(shown.problem, startsWith('a.png was not removed: '));
    });

    // Harm: the person takes a slow removal for a press that did nothing, and leaves or closes the window.
    testWidgets('the area names the file being removed once that is confirmed, until the answer comes', (tester) async {
      final shown = page(tester)..hold(both);
      final answer = Completer<AttachmentRemoved>();
      shown.source.removingAttachment = (_, _, _) => answer.future;
      await shown.open();
      await shown.press('planning-attachment-remove a.png');
      expect(shown.running, isNull, reason: 'the question still stands');
      await tester.tap(find.byKey(const Key('planning-attachment-remove-confirm')));
      await shown.answered();
      expect(shown.running, 'Removing a.png…');
      answer.complete(const AttachmentRemoved(revision: 'r', versions: {}, fileStays: true));
      await shown.answered();
      expect(shown.running, isNull);
    });

    // Harm: a file taken out already is told as still there, and the person takes another one out in its place.
    testWidgets('a lost answer says it may be removed, and nothing is pressed until the item is read', (tester) async {
      final shown = page(tester)..hold(both);
      shown.source.removingAttachment = (_, _, _) async =>
          throw const PlanningRefusal('TimedOut', {}, 'the planner did not answer within 120 s');
      await shown.open();
      shown.source.partFailures['Issue'] = const PlanningRefusal('Unreachable', {}, 'the tracker is away');
      await shown.press('planning-attachment-remove a.png');
      await tester.tap(find.byKey(const Key('planning-attachment-remove-confirm')));
      await shown.answered();
      expect(shown.problem, startsWith('a.png may already be removed'));
      expect(shown.enabled('planning-attachment-remove b.zip'), isFalse);
    });
  });

  group('pictures', () {
    Finder picture() => find.byType(RawImage);

    // Harm: another item's or another file's picture stands over a file's name.
    testWidgets('a picture shows by its address, and another file\'s answer shows nothing and says why', (
      tester,
    ) async {
      final shown = page(tester)..hold([attachedJson('a.png', id: '1')]);
      final png = await _png(tester);
      var location = 'https://example.org/files/a.png';
      final asked = <String>[];
      shown.source.fetchingAttachment = (_, id) async {
        asked.add(id);
        return (bytes: png, location: location);
      };
      await shown.open();
      expect(picture(), findsOneWidget);
      // The same file under another id is not fetched again.
      shown.hold([attachedJson('a.png', id: '9')], version: 'v2');
      await tester.runAsync(() async => shown.source.push('demo', shown.data));
      await shown.answered();
      expect(find.byKey(const Key('planning-attachment 9')), findsOneWidget);
      expect(picture(), findsOneWidget);
      expect(asked, ['1']);

      location = 'https://example.org/files/b.png';
      await shown.show(story: true);
      expect(picture(), findsNothing);
      expect(shown.textOf('planning-attachments-changed'), contains('the story changed since it was read'));
    });

    // Harm: the previews take every place the planner has, or a busy planner is asked in a loop, or never again.
    testWidgets('two at once are fetched, and one the planner was too busy for is asked again later', (tester) async {
      final shown = page(tester)..hold([for (var at = 0; at < 5; at++) attachedJson('$at.png')]);
      final png = await _png(tester);
      var running = 0, most = 0, busy = 0;
      shown.source.fetchingAttachment = (_, id) async {
        running++;
        most = running > most ? running : most;
        await Future<void>.delayed(const Duration(milliseconds: 5));
        running--;
        if (id == '0.png' && busy++ == 0) throw const PlanningRefusal('Busy', {'repository': 'repo'}, 'busy');
        return (bytes: png, location: 'https://example.org/files/$id');
      };
      await shown.open();
      for (var turn = 0; turn < 10; turn++) {
        await tester.pump(const Duration(seconds: 1));
        await shown.answered();
      }
      expect(picture(), findsNWidgets(5));
      expect(most, 2);
      expect(busy, 2);
    });

    // Harm: a page of pictures nobody looks at is fetched whole over the person's own access.
    testWidgets('only pictures on the screen are fetched, and none while the area is folded', (tester) async {
      final shown = page(tester)..hold([for (var at = 0; at < 30; at++) attachedJson('$at.png')]);
      tester.view.physicalSize = const Size(560, 1000);
      shown.preferences.foldedAttachments.add('PL1');
      final png = await _png(tester);
      final asked = <String>{};
      shown.source.fetchingAttachment = (_, id) async {
        asked.add(id);
        return (bytes: png, location: 'https://example.org/files/$id');
      };
      await shown.open();
      expect(asked, isEmpty);
      await shown.press('planning-attachments-fold');
      for (var turn = 0; turn < 5; turn++) {
        await shown.answered();
      }
      expect(asked, isNotEmpty);
      expect(asked, isNot(contains('29.png')));
      await tester.ensureVisible(find.text('29.png'));
      for (var turn = 0; turn < 5; turn++) {
        await shown.answered();
      }
      expect(asked, contains('29.png'));
    });

    // Harm: a small file that unfolds to gigabytes takes the window down.
    testWidgets('a picture too large to decode, and one that is none, leave the file\'s sign', (tester) async {
      final shown = page(tester)..hold([attachedJson('wide.png'), attachedJson('none.png'), attachedJson('good.png')]);
      final wide = await _png(tester, width: AttachmentPreviews.mostSide + 1, height: 1);
      final png = await _png(tester);
      shown.source.fetchingAttachment = (_, id) async => (
        bytes: switch (id) {
          'wide.png' => wide,
          'none.png' => Uint8List.fromList([1, 2, 3]),
          _ => png,
        },
        location: 'https://example.org/files/$id',
      );
      await shown.open();
      expect(picture(), findsOneWidget);
      expect(find.byIcon(Icons.insert_drive_file_outlined), findsNWidgets(2));
      expect(find.byKey(const Key('planning-attachments-changed')), findsNothing);
    });
  });
}
