import 'package:flutter_test/flutter_test.dart';
import 'package:porelo_contracts_planner/planner.dart' show Attachment;
import 'package:porelo_planning/src/board.dart';

import 'support/attached.dart';

String _left(String text, List<Attachment> files, {String format = 'MARKDOWN'}) =>
    planningWithoutAttachments(text, format, files);

void main() {
  final picture = attached('a.png');
  final zip = attached('b.zip', size: 1200000);

  // Harm: each file stands on the page twice, once as raw lines of the text.
  test('the planner\'s own lines and their heading leave the text', () {
    final text =
        'Before.\n\n## Attachments\n\n- ![a.png](${picture.url})\n- b.zip (1.2 MB)\n\n  [b.zip](${zip.url})\n\n## After\n\nMore.\n';
    expect(_left(text, [picture, zip]), 'Before.\n\n## After\n\nMore.\n');
  });

  // Harm: what a person wrote under the heading is on no page any more.
  test('a person\'s own words stay, with the heading over them', () {
    final text =
        '## Attachments\n\nLook at the second one.\n- ![a.png](${picture.url})\n- [notes](https://example.org/n)\n';
    expect(_left(text, [picture]), '## Attachments\n\nLook at the second one.\n- [notes](https://example.org/n)\n');
  });

  // Harm: a person's own sentence that ends like a size goes with the file below it.
  test('words above a file\'s link go only where they name that file', () {
    final text = '## Attachments\n\n- the big one (2 MB)\n\n  [b.zip](${zip.url})\n';
    expect(_left(text, [zip]), contains('- the big one (2 MB)'));
  });

  // Harm: a link the page does not list, or lists as standing in the text, can be reached nowhere.
  test('a line of no listed file, or of one that stands in the text, stays', () {
    final text = '## Attachments\n\n- ![a.png](${picture.url})\n';
    expect(_left(text, []), text);
    expect(_left(text, [attached('a.png', place: 'TEXT')]), text);
    expect(_left(text, [attached('a.png', place: 'A_LATER_WORD')]), text);
    expect(_left(text, [zip]), text);
    expect(_left(text, [picture], format: 'PLAIN'), text);
  });

  // Harm: a link in the person's own text goes because the same file is attached too.
  test('only the section is looked at, and no code block', () {
    final own = '## See\n\n![a.png](${picture.url})\n\n```\n## Attachments\n![a.png](${picture.url})\n```\n';
    expect(_left(own, [picture]), own);
    final fenced = '## Attachments\n\n```\n![a.png](${picture.url})\n```\n';
    expect(_left(fenced, [picture]), fenced);
  });

  test('of two equal lines as many go as files are listed, and escaped names and addresses are read', () {
    final odd = attached('a (1) [x].zip', url: 'https://example.org/a(1).zip');
    final line = '- a \\(1\\) \\[x\\].zip (3 KB)\n\n  [a \\(1\\) \\[x\\].zip](https://example.org/a\\(1\\).zip)\n';
    expect(_left('T\n\n## Attachments\n\n$line', [odd]), 'T\n');
    final twice = '## Attachments\n\n- ![a.png](${picture.url})\n- ![a.png](${picture.url})\n';
    expect(_left(twice, [picture, picture]), isEmpty);
    expect('![a.png]'.allMatches(_left(twice, [picture])), hasLength(1));
  });
}
