import 'package:material_ui/material_ui.dart';

import '../../shared/ui/style.dart';
import '../plan_keys.dart';

/// The end of a release: its date and its time, each typed or chosen from a calendar and a time choice.
class EndField extends StatefulWidget {
  /// Shows [text], an end as `yyyy-MM-dd HH:mm`, and tells [onChanged] each change of it in the same form.
  const EndField({
    required this.name,
    required this.text,
    required this.onChanged,
    this.enabled = true,
    this.helper,
    this.error,
    super.key,
  });

  /// What the keys of the two fields and their buttons start with.
  final String name;

  /// The end shown first.
  final String text;

  /// Takes the end as typed or chosen, which may be none yet.
  final ValueChanged<String> onChanged;

  /// Whether it takes a change.
  final bool enabled;

  /// Where the end proposed comes from, or null to say nothing.
  final String? helper;

  /// Why the end is not taken, said in the helper's place, or null.
  final String? error;

  @override
  State<EndField> createState() => _EndFieldState();
}

class _EndFieldState extends State<EndField> {
  late final _date = TextEditingController(text: _part(0));
  late final _time = TextEditingController(text: _part(1));

  String _part(int at) => widget.text.split(' ').elementAtOrNull(at) ?? '';

  @override
  void dispose() {
    _date.dispose();
    _time.dispose();
    super.dispose();
  }

  void _changed() => widget.onChanged('${_date.text.trim()} ${_time.text.trim()}'.trim());

  static String _two(int value) => value.toString().padLeft(2, '0');

  Future<void> _chooseDate() async {
    final first = DateUtils.dateOnly(DateTime.now());
    final last = DateUtils.addDaysToDate(first, 365);
    final typed = planEndFrom('${_date.text.trim()} 00:00') ?? first;
    final chosen = await showDatePicker(
      context: context,
      // The calendar takes no date outside its own days, which a typed one may be.
      initialDate: typed.isBefore(first)
          ? first
          : typed.isAfter(last)
          ? last
          : typed,
      firstDate: first,
      lastDate: last,
    );
    if (chosen == null || !mounted) return;
    _date.text = '${chosen.year}-${_two(chosen.month)}-${_two(chosen.day)}';
    _changed();
  }

  Future<void> _chooseTime() async {
    final typed = planEndFrom('2000-01-01 ${_time.text.trim()}') ?? DateTime.now();
    final chosen = await showTimePicker(
      context: context,
      initialTime: TimeOfDay.fromDateTime(typed),
      builder: (context, child) =>
          MediaQuery(data: MediaQuery.of(context).copyWith(alwaysUse24HourFormat: true), child: child!),
    );
    if (chosen == null || !mounted) return;
    _time.text = '${_two(chosen.hour)}:${_two(chosen.minute)}';
    _changed();
  }

  Widget _field(String part, TextEditingController typed, IconData icon, VoidCallback choose) => TextField(
    key: Key('${widget.name}-$part'),
    controller: typed,
    enabled: widget.enabled,
    decoration: InputDecoration(
      border: const OutlineInputBorder(),
      labelText: part == 'date' ? 'Date' : 'Time',
      suffixIcon: IconButton(
        key: Key('${widget.name}-$part-choose'),
        tooltip: 'Choose the $part',
        icon: Icon(icon),
        onPressed: widget.enabled ? choose : null,
      ),
    ),
    onChanged: (_) => _changed(),
  );

  @override
  Widget build(BuildContext context) {
    final date = _field('date', _date, Icons.calendar_today, _chooseDate);
    final time = _field('time', _time, Icons.schedule, _chooseTime);
    final theme = Theme.of(context);
    final error = widget.error;
    return Padding(
      // Room for the fields' labels, which stand on their upper border.
      padding: const EdgeInsets.only(top: Space.small),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        spacing: Space.small,
        children: [
          if (MediaQuery.sizeOf(context).width < PlanningStyle.compactWidth)
            Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: Space.wide + Space.small,
              children: [date, time],
            )
          else
            Row(
              spacing: Space.normal,
              children: [
                Expanded(child: date),
                Expanded(child: time),
              ],
            ),
          if (error ?? widget.helper case final words?)
            Text(
              words,
              style: theme.textTheme.bodySmall?.copyWith(
                color: error == null ? theme.colorScheme.onSurfaceVariant : theme.colorScheme.error,
              ),
            ),
        ],
      ),
    );
  }
}
