import 'package:porelo_contracts_planner/planner.dart' show Attachment;

/// The largest file of each type [attachedLimits] take.
const attachedMost = 10000000;

/// What a tracker takes, as a whole board names it.
const attachedLimits = <String, Object?>{
  'attach': {'image/png': attachedMost, 'image/jpeg': attachedMost, 'video/mp4': attachedMost},
  'image': attachedMost,
  'file': 25000000,
  'images': ['image/png', 'image/jpeg', 'image/svg+xml'],
  'removalNote': 'The file stays at the tracker.',
};

/// The file [name] as an item lists it, its [id] its name unless given.
Map<String, Object?> attachedJson(
  String name, {
  String? id,
  String? url,
  int? size = 1000,
  String place = 'ATTACHMENTS',
}) => {
  'id': id ?? name,
  'name': name,
  'url': url ?? 'https://example.org/files/${Uri.encodeComponent(name)}',
  'image': name.endsWith('.png'),
  'contentType': switch (name.split('.').last) {
    'png' => 'image/png',
    'zip' => 'application/zip',
    _ => null,
  },
  'size': size,
  'place': place,
};

/// [attachedJson] as the screen reads it.
Attachment attached(String name, {String? id, String? url, int? size = 1000, String place = 'ATTACHMENTS'}) =>
    Attachment.fromJson(attachedJson(name, id: id, url: url, size: size, place: place));
