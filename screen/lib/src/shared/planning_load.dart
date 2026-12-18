/// How far the planner's read of a board is, as its stream tells it while it reads.
class PlanningLoad {
  /// Takes what the planner told; [since] and [readAt] are instants, [read] and [total] counts of items.
  const PlanningLoad({
    required this.since,
    this.lastRead = '',
    this.read,
    this.total,
    this.readAt,
    this.place,
    this.look = false,
    this.waitsFor,
  });

  /// Reads one `load` event's data; null where it is not a read under way.
  static PlanningLoad? from(Object? json) {
    if (json is! Map<String, dynamic> || json['state'] != 'reading') return null;
    final since = json['since'] is String ? DateTime.tryParse(json['since'] as String) : null;
    if (since == null) return null;
    int? count(Object? value) => value is int && value >= 0 ? value : null;
    final lastRead = json['lastRead'] is String ? (json['lastRead'] as String).trim() : '';
    return PlanningLoad(
      since: since,
      lastRead: lastRead.length > 200 ? '${lastRead.substring(0, 200)}…' : lastRead,
      read: count(json['read']),
      total: count(json['total']),
      readAt: json['readAt'] is String ? DateTime.tryParse(json['readAt'] as String) : null,
      place: switch (json['from']) {
        final String from when _placeName.hasMatch(from) => from,
        _ => null,
      },
      // A kind or a wait this window does not know is taken as a whole read that waits for nothing.
      look: json['kind'] == 'look',
      waitsFor: json['waitsFor'] == 'save' ? 'save' : null,
    );
  }

  /// A place's name as the planner gives it: a word or a few, never a path or an address.
  static final _placeName = RegExp(r'^[A-Za-z][A-Za-z0-9 .-]{0,39}$');

  /// When the read began.
  final DateTime since;

  /// What the planner read last, in its words; empty where it named nothing.
  final String lastRead;

  /// How many items it read so far, and how many it expects, where it said so.
  final int? read;
  final int? total;

  /// When it read the last item, where it said so.
  final DateTime? readAt;

  /// Where the planner reads from, in its words ("GitHub"), where it said so.
  final String? place;

  /// Whether the planner only looks at the board's item list for what changed, not reads the board whole.
  final bool look;

  /// What the read waits for now, `save` while a save of the planner holds the project; null while it reads.
  final String? waitsFor;

  /// The share of the read done, from 0 to 1, where the planner told how many items it expects; null where not yet.
  double? get done => switch ((read, total)) {
    (final read?, final total?) when total > 0 => (read / total).clamp(0, 1).toDouble(),
    _ => null,
  };

  /// The read in one sentence for a person: how many entries of how many, once the planner told the total.
  String get words {
    final what = look ? 'Looking for changes' : 'Loading the planning';
    final head = place == null ? what : '$what ${look ? 'on' : 'from'} $place';
    final wait = waitsFor == 'save' ? ', waiting for a save to finish' : '';
    return switch ((read, total)) {
      (final read?, final total?) when total > 0 => '$head: ${_grouped(read)} of ${_grouped(total)} entries$wait',
      _ => wait.isEmpty ? '$head…' : '$head$wait…',
    };
  }

  /// [value] with a comma between each three digits, as "1,384".
  static String _grouped(int value) => value.toString().replaceAllMapped(RegExp(r'\B(?=(\d{3})+(?!\d))'), (_) => ',');
}
