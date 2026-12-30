import 'dart:async';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:material_ui/material_ui.dart';
import 'package:porelo_contracts_planner/planner.dart' show Attachment, AttachmentLimits, AttachmentPlace;

import '../../shared/hooks.dart';
import '../../shared/reading.dart';
import '../../shared/ui/style.dart';
import '../board_attachments.dart';
import '../planning_board.dart';
import '../planning_detail.dart';
import 'attachment_previews.dart';
import 'planning_text.dart';

/// The files the area of [detail]'s page lists; empty where it lists none or does not stand.
List<Attachment> planningListedAttachments(ItemDetail detail) =>
    detail.board.snapshot?.attachments == null ? const [] : detail.attached?.files ?? const [];

/// The files attached to the page's issue or story: each with its picture, name and size, how one is added, saved and
/// removed, which such call runs, and why the last one did nothing. The person folds it to one row, which names the
/// files.
class PlanningAttachments extends StatefulWidget {
  /// Shows what [detail] read; without [files], the window's file dialogs, nothing is added or saved.
  const PlanningAttachments({required this.detail, required this.openLink, this.files, super.key});

  /// Whether the planner said what the board of [detail] takes and the item is read.
  static bool stands(ItemDetail detail) =>
      detail.attached != null && (detail.board.snapshot?.attachmentsReported ?? false);

  /// The page's reads.
  final ItemDetail detail;

  /// The window's file dialogs.
  final PlanningFiles? files;

  /// Opens a web address in the person's browser.
  final Future<void> Function(Uri) openLink;

  @override
  State<PlanningAttachments> createState() => _PlanningAttachmentsState();
}

class _PlanningAttachmentsState extends State<PlanningAttachments> {
  late AttachmentPreviews _previews = _newPreviews();

  /// The width from which the closed row holds the names beside the count.
  static const double _wide = 600;

  AttachmentPreviews _newPreviews() {
    final board = widget.detail.board;
    final (tracker, project, item) = (board.tracker, board.project, widget.detail.item);
    return AttachmentPreviews((id) => tracker.fetchAttachment(project, item, id), limits: board.limits)
      ..addListener(_drawn);
  }

  void _drawn() => setState(() {});

  @override
  void didUpdateWidget(PlanningAttachments old) {
    super.didUpdateWidget(old);
    if (identical(old.detail, widget.detail)) return;
    _previews.dispose();
    _previews = _newPreviews();
  }

  @override
  void dispose() {
    _previews.dispose();
    super.dispose();
  }

  Set<String> get _foldedItems => widget.detail.board.preferences.foldedAttachments;

  void _fold() => widget.detail.board.foldAttachments(widget.detail.item);

  /// What answers the item as the page shows it when asked, null once this page is gone or shows another item.
  AttachedItem? Function() _now() {
    final detail = widget.detail;
    return () => mounted && identical(widget.detail, detail) ? detail.attached : null;
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final board = widget.detail.board;
    final limits = board.snapshot?.attachments;
    final read = widget.detail.attached;
    if (limits == null || read == null) {
      return Padding(
        padding: const EdgeInsets.symmetric(vertical: Space.small),
        child: Text(
          'This tracker offers no attachments, so none are shown or added here.',
          key: const Key('planning-attachments-none'),
          style: muted,
        ),
      );
    }
    final calls = board.attachments.of(read.item);
    final files = board.attachments.filesNotOffered ? null : widget.files;
    final folded = _foldedItems.contains(read.item);
    final below = [
      // Still: an endless animation would keep the page from settling.
      if (calls.doing case final doing?)
        Text(
          doing,
          key: const Key('planning-attachments-running'),
          style: TextStyle(color: theme.colorScheme.onSurfaceVariant),
        ),
      if (calls.problem case final problem?) _problem(context, problem),
      if (_previews.changedAt == read.version)
        Text(
          'A picture is not shown: ${attachmentChanged(story: read.story)}',
          key: const Key('planning-attachments-changed'),
          style: TextStyle(color: theme.colorScheme.error),
        ),
      if (!folded && read.files.isNotEmpty)
        Wrap(
          spacing: Space.wide,
          runSpacing: Space.wide,
          children: [for (final file in read.files) _tile(context, file, read, calls, files, limits)],
        ),
    ];
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (folded)
          _closed(context, read.files)
        else
          Row(
            children: [
              Expanded(
                child: Text(_count(read.files), key: const Key('planning-attachments-count'), style: muted),
              ),
              if (files != null)
                OutlinedButton.icon(
                  key: const Key('planning-attachments-add'),
                  onPressed: calls.free ? () => unawaited(calls.add(files, limits, _now())) : null,
                  icon: const Icon(Icons.attach_file, size: PlanningStyle.rowIcon),
                  label: const Text('Add file'),
                ),
              const SizedBox(width: Space.small),
              _arrow(folded: false),
            ],
          ),
        for (final each in below)
          Padding(padding: const EdgeInsets.fromLTRB(0, Space.tight, Space.small, Space.small), child: each),
      ],
    );
  }

  static String _count(List<Attachment> files) => switch (files.length) {
    0 => 'No files attached.',
    1 => '1 file',
    final count => '$count files',
  };

  Widget _arrow({required bool folded}) => IconButton(
    key: const Key('planning-attachments-fold'),
    tooltip: folded ? 'Unfold the attachments' : 'Fold the attachments',
    icon: Icon(folded ? Icons.expand_more : Icons.expand_less),
    constraints: const BoxConstraints.tightFor(width: 48, height: 48),
    onPressed: _fold,
  );

  /// The folded area: how many files of what size, and the first names; a press anywhere on it unfolds it.
  Widget _closed(BuildContext context, List<Attachment> files) {
    final theme = Theme.of(context);
    final muted = theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant);
    final sizes = [for (final file in files) ?file.size];
    // A sum over the known sizes alone would be too small a one.
    final sum = files.isEmpty || sizes.length < files.length
        ? ''
        : ' · ${attachmentSize(sizes.fold(0, (sum, size) => sum + size))}';
    final count = Text(
      '${_count(files)}$sum',
      key: const Key('planning-attachments-count'),
      style: theme.textTheme.bodyMedium,
    );
    final clip = Icon(Icons.attach_file, size: 20, color: theme.colorScheme.onSurfaceVariant);
    final names = _Names([for (final file in files) planningShown(file.name, multiline: false)], style: muted);
    return InkWell(
      key: const Key('planning-attachments-folded'),
      onTap: _fold,
      child: LayoutBuilder(
        builder: (context, constraints) => constraints.maxWidth >= _wide || files.isEmpty
            ? Row(
                children: [
                  clip,
                  const SizedBox(width: Space.small),
                  count,
                  const SizedBox(width: 24),
                  Expanded(child: files.isEmpty ? const SizedBox.shrink() : names),
                  const SizedBox(width: Space.small),
                  _arrow(folded: true),
                ],
              )
            : Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(
                    children: [
                      clip,
                      const SizedBox(width: Space.small),
                      Expanded(child: count),
                      _arrow(folded: true),
                    ],
                  ),
                  Padding(padding: const EdgeInsets.fromLTRB(28, 0, Space.small, Space.small), child: names),
                ],
              ),
      ),
    );
  }

  Widget _problem(BuildContext context, AttachmentProblem problem) {
    final words = Text(
      planningShown(problem.words, multiline: false),
      key: const Key('planning-attachments-problem'),
      style: TextStyle(color: Theme.of(context).colorScheme.error),
    );
    final address = planningLinkAddress(problem.address ?? '');
    if (address == null) return words;
    return Row(
      spacing: Space.normal,
      children: [
        Expanded(child: words),
        OutlinedButton.icon(
          key: const Key('planning-attachments-browser'),
          onPressed: () => unawaited(widget.openLink(address)),
          icon: const Icon(Icons.open_in_new, size: PlanningStyle.rowIcon),
          label: const Text('Open in browser'),
        ),
      ],
    );
  }

  Widget _tile(
    BuildContext context,
    Attachment file,
    AttachedItem read,
    ItemAttachments calls,
    PlanningFiles? files,
    AttachmentLimits limits,
  ) {
    final theme = Theme.of(context);
    final kind = attachmentKind(file);
    return SizedBox(
      key: Key('planning-attachment ${file.id}'),
      width: 200,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        spacing: Space.tight,
        children: [
          Container(
            width: 200,
            height: 150,
            clipBehavior: Clip.antiAlias,
            decoration: BoxDecoration(
              color: theme.colorScheme.surfaceContainerLow,
              border: Border.all(color: theme.colorScheme.outlineVariant),
              borderRadius: BorderRadius.circular(PlanningStyle.radiusSmall),
            ),
            child: _Picture(
              // A picture the planner would refuse to send, and one no decoder here draws, are never asked for.
              wanted: file.image && file.contentType != 'image/svg+xml' && (file.size ?? 0) <= limits.image,
              file: file,
              version: read.version,
              previews: _previews,
              none: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                spacing: 6,
                children: [
                  Icon(_icon(file), size: 40, color: theme.colorScheme.onSurfaceVariant),
                  if (kind.isNotEmpty) Text(kind, style: theme.textTheme.labelMedium),
                ],
              ),
            ),
          ),
          Text(
            planningShown(file.name, multiline: false),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: theme.textTheme.bodyMedium,
          ),
          Text(
            [if (file.size case final size?) attachmentSize(size), if (kind.isNotEmpty) kind].join(' · '),
            style: theme.textTheme.bodySmall,
          ),
          // Larger letters take a second row.
          Wrap(
            children: [
              if (files != null)
                TextButton.icon(
                  key: Key('planning-attachment-save ${file.id}'),
                  onPressed: calls.free ? () => unawaited(calls.save(files, file, read, _now())) : null,
                  icon: const Icon(Icons.download, size: PlanningStyle.rowIcon),
                  label: const Text('Save'),
                ),
              if (file.place == AttachmentPlace.attachments)
                TextButton.icon(
                  key: Key('planning-attachment-remove ${file.id}'),
                  onPressed: calls.free ? () => unawaited(_remove(calls, file, read, limits.removalNote)) : null,
                  icon: const Icon(Icons.delete_outline, size: PlanningStyle.rowIcon),
                  label: const Text('Remove'),
                ),
            ],
          ),
        ],
      ),
    );
  }

  static IconData _icon(Attachment file) => switch (file.contentType) {
    'image/svg+xml' => Icons.draw_outlined,
    'video/mp4' => Icons.movie_outlined,
    'application/zip' => Icons.folder_zip_outlined,
    _ => Icons.insert_drive_file_outlined,
  };

  /// Asks first and then removes [file] as [read] named it at the press, so a reload meanwhile takes no other file out.
  Future<void> _remove(ItemAttachments calls, Attachment file, AttachedItem read, String? note) async {
    final item = read.story ? 'story' : 'issue';
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) {
        final colors = Theme.of(context).colorScheme;
        return AlertDialog(
          title: Text('Remove ${planningShown(file.name, multiline: false)} from this $item?'),
          content: SizedBox(
            width: 460,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: Space.normal,
              children: [
                Text('The attachment is removed from this $item.'),
                if (note != null && note.trim().isNotEmpty)
                  Container(
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: colors.surfaceContainerHigh,
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      spacing: Space.small,
                      children: [
                        Icon(Icons.info_outline, size: PlanningStyle.rowIcon, color: colors.onSurfaceVariant),
                        Expanded(child: Text(planningShown(note), key: const Key('planning-attachment-remove-note'))),
                      ],
                    ),
                  ),
              ],
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Cancel')),
            FilledButton(
              key: const Key('planning-attachment-remove-confirm'),
              onPressed: () => Navigator.of(context).pop(true),
              child: const Text('Remove'),
            ),
          ],
        );
      },
    );
    if (confirmed == true && mounted) await calls.remove(file, read);
  }
}

/// As many whole names as the width takes, and how many more there are.
class _Names extends StatelessWidget {
  const _Names(this.names, {required this.style});

  final List<String> names;
  final TextStyle? style;

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, constraints) => Text(
      _within(context, constraints.maxWidth),
      key: const Key('planning-attachments-names'),
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: style,
    ),
  );

  String _within(BuildContext context, double width) {
    String of(int count) =>
        names.take(count).join(', ') + (count < names.length ? ' +${names.length - count} more' : '');
    final painter = TextPainter(
      textDirection: Directionality.of(context),
      textScaler: MediaQuery.textScalerOf(context),
      maxLines: 1,
    );
    bool fits(int count) {
      painter
        ..text = TextSpan(text: of(count), style: DefaultTextStyle.of(context).style.merge(style))
        ..layout();
      return painter.width <= width;
    }

    var shown = 1;
    // From the first name on, so that a long list is not measured whole.
    while (shown < names.length && fits(shown + 1)) {
      shown++;
    }
    // All names may fit where all but one do not, since the words on more leave then.
    if (shown == names.length - 2 && fits(names.length)) shown = names.length;
    painter.dispose();
    return of(shown);
  }
}

/// A file's small picture, asked for only while its place is on the screen; [none] stands there without one.
class _Picture extends StatefulWidget {
  const _Picture({
    required this.wanted,
    required this.file,
    required this.version,
    required this.previews,
    required this.none,
  });

  final bool wanted;
  final Attachment file;
  final String version;
  final AttachmentPreviews previews;
  final Widget none;

  @override
  State<_Picture> createState() => _PictureState();
}

class _PictureState extends State<_Picture> {
  ScrollPosition? _scrolled;
  bool _planned = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final scrolled = Scrollable.maybeOf(context)?.position;
    if (!identical(scrolled, _scrolled)) {
      _scrolled?.removeListener(_look);
      _scrolled = scrolled?..addListener(_look);
    }
    _plan();
  }

  @override
  void didUpdateWidget(_Picture old) {
    super.didUpdateWidget(old);
    if (!identical(old.previews, widget.previews) || old.file.url != widget.file.url) old.previews.leave(old.file);
    _plan();
  }

  /// Looks once this frame is laid out.
  void _plan() {
    if (_planned) return;
    _planned = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _planned = false;
      _look();
    });
  }

  void _look() {
    if (!mounted || !widget.wanted) return;
    if (_onScreen()) {
      final box = context.size! * MediaQuery.devicePixelRatioOf(context);
      widget.previews.want(widget.file, widget.version, box);
    } else {
      widget.previews.leave(widget.file);
    }
  }

  bool _onScreen() {
    final box = context.findRenderObject();
    if (box is! RenderBox || !box.attached || !box.hasSize || !TickerMode.valuesOf(context).enabled) return false;
    final viewport = RenderAbstractViewport.maybeOf(box);
    if (viewport is! RenderBox) return true;
    final view = viewport! as RenderBox;
    return (view.localToGlobal(Offset.zero) & view.size).overlaps(box.localToGlobal(Offset.zero) & box.size);
  }

  @override
  void dispose() {
    _scrolled?.removeListener(_look);
    widget.previews.leave(widget.file);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => SizedBox.expand(
    child: switch (widget.wanted ? widget.previews.of(widget.file) : null) {
      final ui.Image picture => RawImage(
        image: picture,
        fit: BoxFit.scaleDown,
        scale: MediaQuery.devicePixelRatioOf(context),
      ),
      null => widget.none,
    },
  );
}
