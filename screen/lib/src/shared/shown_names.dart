/// How the items shown together are named where a whole id takes too much room, by id: each by the short name its
/// tracker's adapter gives it, unchanged, and by its whole id where it has none or two of them share one.
Map<String, String> shownNames(Iterable<(String id, String? shortName)> together) {
  final items = <String, String?>{};
  for (final (id, shortName) in together) {
    items[id] = shortName ?? items[id];
  }
  final uses = <String, int>{};
  for (final name in items.values.nonNulls) {
    uses[name] = (uses[name] ?? 0) + 1;
  }
  return {for (final MapEntry(key: id, value: name) in items.entries) id: name != null && uses[name] == 1 ? name : id};
}
