import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show IssueWorker;

import '../../shared/reading.dart';
import '../planning_board.dart';
import 'planning_detail_widgets.dart';
import '../../shared/ui/style.dart';

/// The form for an idea added as a new issue: its repository, title, what must be true, who works it and, if known,
/// its size.
///
/// It answers the new issue's id once the planner has written it; a refusal stays in the form, in the planner's words,
/// so nothing written is lost. A line the planner warns of is shown with its place, and the issue is added with it only
/// once the person confirms; a change of the text drops the confirmation, so the changed text is checked anew.
class NewIssueDialog extends StatefulWidget {
  /// Takes the board the issue is added against.
  const NewIssueDialog({required this.board, super.key});

  /// The board whose revision and repositories the issue is added against.
  final ProjectBoard board;

  @override
  State<NewIssueDialog> createState() => _NewIssueDialogState();
}

class _NewIssueDialogState extends State<NewIssueDialog> {
  static const _sizes = ['XS', 'S', 'M', 'L', 'XL'];

  /// The most characters a request carries, whatever the tracker; a limit of the tracker's own is the planner's to
  /// refuse.
  static const _mostTitle = 1000;
  static const _mostText = 262144;

  final _title = TextEditingController();
  final _mustBeTrue = TextEditingController();
  // Only a single repository is chosen for the person: with several, an unseen default sends the issue astray.
  late String? _repository = widget.board.repositories.length == 1 ? widget.board.repositories.single : null;
  String? _size;
  String _worker = IssueWorker.agent;
  String? _problem;
  bool _sending = false;

  /// The board's words on an issue nobody can tell of, which is no failure; null without them.
  String? _untold;

  static const _connectionLost =
      'The planner was lost before it told whether the issue was written. Look at the board once it is reached again, '
      'before you send it again.';

  /// The lines the planner warned of for the text as it stands, each with its place; empty when none waits.
  List<String> _warnings = const [];

  @override
  void dispose() {
    _title.dispose();
    _mustBeTrue.dispose();
    super.dispose();
  }

  /// The planner counts code points, while the fields count what a person sees as one character.
  bool get _complete =>
      _repository != null &&
      _title.text.trim().isNotEmpty &&
      _title.text.trim().runes.length <= _mostTitle &&
      _mustBeTrue.text.trim().isNotEmpty &&
      _mustBeTrue.text.trim().runes.length <= _mostText;

  Future<void> _create() async {
    final repository = _repository;
    if (repository == null || _sending) return;
    setState(() {
      _sending = true;
      _problem = null;
    });
    final id = await widget.board.createIssue(
      repository,
      _title.text,
      _mustBeTrue.text,
      _size,
      worker: _worker,
      confirm: _warnings.isNotEmpty,
    );
    if (!mounted) return;
    if (id != null) {
      Navigator.pop(context, id);
      return;
    }
    _untold = widget.board.saveUntold;
    final refusal = widget.board.refusal;
    final warned = refusal?.name == 'TextNeedsConfirm'
        ? [if (refusal!.parameters['warnings'] case final List<dynamic> lines) ...lines.whereType<String>()]
        : const <String>[];
    setState(() {
      _sending = false;
      _warnings = warned;
      _problem = warned.isNotEmpty
          ? 'The planner warns of these lines. Add the issue anyway, or change the text.'
          : _untold ??
                widget.board.actionProblem ??
                (widget.board.disposed ? _connectionLost : 'The planner did not add the issue.');
    });
  }

  @override
  Widget build(BuildContext context) => PopScope(
    // While the issue is sent the form stays open, so its answer, an id or a refusal, is seen.
    canPop: !_sending,
    child: _form(context),
  );

  Widget _form(BuildContext context) => AlertDialog(
    title: const Text('New issue'),
    content: SizedBox(
      width: PlanningStyle.dialog,
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('The issue is written in state New and pushed at once, as a move is saved.'),
            const SizedBox(height: Space.normal),
            DropdownButtonFormField<String>(
              key: const Key('new-issue-repository'),
              initialValue: _repository,
              decoration: const InputDecoration(labelText: 'Repository'),
              isExpanded: true,
              items: [for (final name in widget.board.repositories) DropdownMenuItem(value: name, child: Text(name))],
              onChanged: _sending ? null : (name) => setState(() => _repository = name),
            ),
            TextField(
              key: const Key('new-issue-title'),
              controller: _title,
              enabled: !_sending,
              maxLength: _mostTitle,
              decoration: const InputDecoration(labelText: 'Title'),
              onChanged: (_) => setState(() => _warnings = const []),
            ),
            TextField(
              key: const Key('new-issue-must-be-true'),
              controller: _mustBeTrue,
              enabled: !_sending,
              maxLength: _mostText,
              minLines: 3,
              maxLines: 8,
              decoration: const InputDecoration(labelText: 'What must be true'),
              onChanged: (_) => setState(() => _warnings = const []),
            ),
            DropdownButtonFormField<String?>(
              key: const Key('new-issue-size'),
              initialValue: _size,
              decoration: const InputDecoration(labelText: 'Size, if known'),
              isExpanded: true,
              items: [
                const DropdownMenuItem<String?>(child: Text('Not known yet')),
                for (final size in _sizes) DropdownMenuItem<String?>(value: size, child: Text(size)),
              ],
              onChanged: _sending ? null : (size) => setState(() => _size = size),
            ),
            DropdownButtonFormField<String>(
              key: const Key('new-issue-worker'),
              initialValue: _worker,
              decoration: const InputDecoration(labelText: 'Worked by'),
              isExpanded: true,
              items: [
                for (final worker in const [IssueWorker.agent, IssueWorker.manual])
                  DropdownMenuItem(value: worker, child: Text(planningWorker(worker))),
              ],
              onChanged: _sending ? null : (worker) => setState(() => _worker = worker ?? IssueWorker.agent),
            ),
            if (_problem case final problem?)
              Padding(
                padding: const EdgeInsets.only(top: Space.small),
                child: Text(
                  problem,
                  key: const Key('new-issue-error'),
                  style: problem == _untold || problem == _connectionLost
                      ? null
                      : TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              ),
            if (_warnings.isNotEmpty)
              Padding(
                key: const Key('new-issue-text-warnings'),
                padding: const EdgeInsets.only(top: Space.small),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [for (final line in _warnings) Text(planningShown(line))],
                ),
              ),
          ],
        ),
      ),
    ),
    actions: [
      TextButton(
        key: const Key('new-issue-cancel'),
        onPressed: _sending ? null : () => Navigator.pop(context),
        child: const Text('Cancel'),
      ),
      FilledButton(
        key: const Key('new-issue-create'),
        onPressed: _sending || !_complete ? null : _create,
        child: ListenableBuilder(
          listenable: widget.board,
          builder: (_, _) => Text(
            _sending
                ? (widget.board.looksUpSave('createIssue') ? 'Looking up the save…' : 'Adding…')
                : (_warnings.isEmpty ? 'Add issue' : 'Add anyway'),
          ),
        ),
      ),
    ],
  );
}
