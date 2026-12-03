import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

void main() {
  // Harm: CI builds the screen with another Flutter than the window embeds it with.
  test('the pinned SDKs are the Flutter version both pubspecs name', () {
    final versions = {
      for (final pubspec in ['../screen/pubspec.yaml', 'pubspec.yaml'])
        RegExp(r'^    flutter: (\S+)$', multiLine: true).firstMatch(File(pubspec).readAsStringSync())!.group(1)!,
    };
    expect(versions, hasLength(1), reason: 'screen and screen-app name one Flutter version');
    final version = versions.single;
    final url = File('../tool/pins/flutter-linux').readAsStringSync().split(' ').first;
    expect(
      url,
      endsWith('/stable/linux/flutter_linux_$version-stable.tar.xz'),
      reason: 'the pin is the archive of Flutter $version',
    );
  });
}
