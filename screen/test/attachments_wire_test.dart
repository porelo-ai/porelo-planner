import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_block/porelo_block.dart' show BlockConnectFailure, BlockConnectRefused, whyNotFileName;
import 'package:porelo_contracts_planner/planner.dart' show AttachmentLimits;
import 'package:porelo_planning/src/board.dart';
import 'package:porelo_planning/src/shared/http/planner_wire.dart';

import 'support/attached.dart';
import 'support/http_planner.dart';
import 'support/http_sources.dart';

/// Answers the window's save dialog with [path].
class _Place implements PlanningFiles {
  _Place(this.path, {this.file});

  final String path;
  final String? file;

  @override
  Future<String?> chooseFile() async => file;

  @override
  Future<String?> chooseSaveLocation(String suggestedName) async => path;
}

Directory _folder() {
  final folder = Directory.systemTemp.createTempSync('att');
  addTearDown(() => folder.deleteSync(recursive: true));
  return folder;
}

/// A planner on a Unix socket that lets [answer] serve each request, and what reaches it.
Future<HttpSources> _planner(
  Future<void> Function(HttpRequest request) answer, {
  Duration timeout = const Duration(seconds: 20),
  Duration? writeTimeout,
}) async {
  final at = InternetAddress('${_folder().path}/s', type: InternetAddressType.unix);
  final server = await HttpServer.bind(at, 0);
  addTearDown(() => server.close(force: true));
  server.listen((request) => unawaited(answer(request).catchError((Object _) {})));
  final sources = HttpSources(() => Socket.connect(at, 0), timeout: timeout, writeTimeout: writeTimeout ?? timeout);
  addTearDown(sources.close);
  return sources;
}

Uint8List _bytes(int length) {
  final random = Random(7);
  return Uint8List.fromList([for (var at = 0; at < length; at++) random.nextInt(256)]);
}

/// The item's version, as the planner names one.
final _version = '0123456789abcdef' * 4;

const _address = 'https://example.org/files/b.zip';

/// Answers [bytes] as the file at [_address], saying that they are [length].
Future<void> _file(HttpRequest request, List<int> bytes, {int? length}) async {
  request.response
    ..headers.set('content-type', 'application/zip')
    ..headers.set('content-location', _address)
    ..contentLength = length ?? bytes.length
    ..add(bytes);
  await request.response.close();
}

void main() {
  final whole = _bytes(PlannerWire.mostFile);
  final file = attached('b.zip');
  final AttachedItem read = (item: 'PL1', version: _version, files: [file], story: false);

  /// Saves [file] over [sources] to [path], and answers why it was not saved.
  Future<String?> save(HttpSources sources, String path) async {
    final board = ProjectBoard(sources.tracker, 'demo', watching: false);
    addTearDown(board.dispose);
    final calls = board.attachments.of('PL1');
    await calls.save(_Place(path), file, read, () => read);
    return calls.problem?.words;
  }

  // Harm: the largest file a tracker holds cannot be saved, since the screen bounds every answer lower.
  test('a file of 25000000 bytes is saved as it is, through a file beside it that is gone after', () async {
    final asked = <String>[];
    final sources = await _planner((request) {
      asked.add('${request.method} ${request.uri}');
      return _file(request, whole);
    });
    final folder = _folder();
    final path = '${folder.path}/chosen.zip';
    File(path).writeAsStringSync('what stood there');
    expect(await save(sources, path), isNull);
    expect(asked, ['GET /projects/demo/items/PL1/attachments/b.zip']);
    expect(await File(path).readAsBytes(), whole);
    expect(folder.listSync(), hasLength(1));
  });

  // Harm: half a file stands under the chosen name and looks whole, or the file that stood there is lost.
  test('an answer cut short, of no said length or too long leaves what stood there', () async {
    final some = whole.sublist(0, 100000);
    for (final answer in <Future<void> Function(HttpRequest)>[
      (request) async {
        final socket = await request.response.detachSocket(writeHeaders: false);
        socket
          ..write('HTTP/1.1 200 OK\r\ncontent-location: $_address\r\ncontent-length: 200000\r\n\r\n')
          ..add(some);
        await socket.flush();
        await socket.close();
      },
      (request) => _file(request, some, length: -1),
      (request) => _file(request, [...whole, 1]),
      (request) async {
        request.response
          ..statusCode = 206
          ..headers.set('content-location', _address)
          ..contentLength = some.length
          ..add(some);
        await request.response.close();
      },
    ]) {
      final folder = _folder();
      final path = '${folder.path}/chosen.zip';
      File(path).writeAsStringSync('what stood there');
      expect(await save(await _planner(answer), path), startsWith('b.zip was not saved: '));
      expect(File(path).readAsStringSync(), 'what stood there');
      expect(folder.listSync(), hasLength(1));
    }
  });

  // Harm: a file that comes slowly is given up at the short limit of a read, however often it is asked for.
  test('a fetched file may take as long as a write', () async {
    final sources = await _planner(
      (request) async {
        await Future<void>.delayed(const Duration(milliseconds: 600));
        await _file(request, [1, 2, 3]);
      },
      timeout: const Duration(milliseconds: 200),
      writeTimeout: const Duration(seconds: 20),
    );
    expect((await sources.tracker.fetchAttachment('demo', 'PL1', 'b.zip')).bytes, [1, 2, 3]);
  });

  // Harm: an attached file differs from the one chosen, or stands under another name or type.
  test('a file is sent byte by byte with its name, type and version', () async {
    late Uri uri;
    late int said;
    final got = BytesBuilder(copy: false);
    final sources = await _planner((request) async {
      uri = request.uri;
      said = request.contentLength;
      await request.forEach(got.add);
      request.response
        ..headers.contentType = ContentType.json
        ..write(jsonEncode({'revision': 'r2', 'versions': <String, String>{}, 'attachment': attachedJson('a ä&.png')}));
      await request.response.close();
    });
    final saved = await sources.tracker.attachFile(
      'demo',
      'PL1',
      whole,
      name: 'a ä&.png',
      type: 'image/png',
      version: _version,
    );
    expect(saved.attachment.name, 'a ä&.png');
    expect(uri.path, '/projects/demo/items/PL1/attachments');
    expect(uri.queryParameters, {'name': 'a ä&.png', 'type': 'image/png', 'version': _version});
    expect(said, whole.length);
    expect(got.takeBytes(), whole);
  });

  // Harm: the planner's reason is lost where it refuses while the file is still on its way, and the person is told
  // that the file may be attached.
  test('a refusal given before the file was read is the planner\'s own', () async {
    final at = InternetAddress('${_folder().path}/s', type: InternetAddressType.unix);
    final server = await ServerSocket.bind(at, 0);
    addTearDown(server.close);
    server.listen((socket) {
      unawaited(socket.done.catchError((Object _) {}));
      late StreamSubscription<Uint8List> reading;
      reading = socket.listen((_) async {
        // As a server does that refuses by the head alone: it answers, reads no more and closes a moment later.
        reading.pause();
        final body = jsonEncode(
          problemAnswer('AttachmentTooLarge', {'contentType': 'image/png', 'limit': 5}, 'too large', 413),
        );
        socket.write(
          'HTTP/1.1 413 Payload Too Large\r\ncontent-type: application/problem+json\r\nconnection: close\r\n'
          'content-length: ${utf8.encode(body).length}\r\n\r\n$body',
        );
        await socket.flush();
        await Future<void>.delayed(const Duration(milliseconds: 200));
        socket.destroy();
      }, onError: (Object _) {});
    });
    final sources = HttpSources(() => Socket.connect(at, 0), timeout: const Duration(seconds: 20));
    addTearDown(sources.close);
    final refusal = await refusalOf(
      sources.tracker.attachFile(
        'demo',
        'PL1',
        Uint8List(25000000),
        name: 'a.png',
        type: 'image/png',
        version: _version,
      ),
    );
    expect(refusal.name, 'AttachmentTooLarge');
  });

  // Harm: a hidden copy of the file stays beside the target of each save that failed.
  test('a save that cannot take its place leaves nothing of its own behind', () async {
    final folder = _folder();
    final taken = Directory('${folder.path}/taken')..createSync();
    File('${taken.path}/inside').writeAsStringSync('x');
    await expectLater(writeWhole(taken.path, Uint8List(3)), throwsA(isA<FileSystemException>()));
    expect(folder.listSync().map((each) => each.path.split('/').last), ['taken']);
  });

  // Harm: a person told that a file may be attached or removed, though nothing was sent, looks for it in vain and
  // cannot try again; and one not told so, though the planner had the call, attaches the file twice.
  test('only a call that went out may have been carried out', () async {
    const limits = AttachmentLimits(attach: {'image/png': 1000}, image: 1000, file: 1000, images: []);
    final chosen = File('${_folder().path}/new.png')..writeAsBytesSync([1, 2, 3]);
    Future<(String?, String?, bool)> told(HttpSources sources) async {
      final board = ProjectBoard(sources.tracker, 'demo', watching: false);
      addTearDown(board.dispose);
      final adding = board.attachments.of('PL1');
      await adding.add(_Place('', file: chosen.path), limits, () => read);
      final removing = board.attachments.of('PL2');
      await removing.remove(file, read);
      return (adding.problem?.words, removing.problem?.words, adding.free && removing.free);
    }

    HttpSources over(PlannerOpen open) {
      final sources = HttpSources(open, timeout: const Duration(seconds: 20));
      addTearDown(sources.close);
      return sources;
    }

    final nobody = InternetAddress('${_folder().path}/s', type: InternetAddressType.unix);
    for (final open in <PlannerOpen>[
      () => Socket.connect(nobody, 0),
      () async => throw const BlockConnectRefused(BlockConnectFailure.unreachable, 'unreachable', 'No way there.'),
    ]) {
      final (added, removed, free) = await told(over(open));
      expect(added, startsWith('new.png was not attached: '));
      expect(removed, startsWith('b.zip was not removed: '));
      expect(free, isTrue, reason: 'nothing was sent, so nothing has to be read first');
    }

    final broken = await _planner((request) async {
      await request.drain<void>();
      (await request.response.detachSocket(writeHeaders: false)).destroy();
    });
    final (added, removed, _) = await told(broken);
    expect(added, startsWith('new.png may already be attached: '));
    expect(removed, startsWith('b.zip may already be removed: '));
  });

  // Harm: the window refuses the name another person gave the file, and the file cannot be saved at all.
  test('a name the window refuses is cleaned until it takes it, and any other stays', () {
    expect(attachmentFileName('plan b.png'), 'plan b.png');
    for (final name in ['', '.', '..', '.hidden', 'a/b\\c:d.zip', 'x\u202egnp.zip', '${'ä' * 300}.zip', '\u0000']) {
      expect(whyNotFileName(attachmentFileName(name)), isNull, reason: name);
    }
    expect(attachmentFileName('a/b.zip'), 'a_b.zip');
    expect(attachmentFileName('${'ä' * 300}.zip'), endsWith('ä.zip'));
  });

  test('sizes read as the planner writes them', () {
    expect([0, 999, 1000, 36400, 999499, 999500, 1200000, 9266000, 25000000].map(attachmentSize), [
      '0 B', '999 B', '1 KB', '36 KB', '999 KB', '1 MB', '1.2 MB', '9.3 MB', '25 MB', //
    ]);
  });
}
