import 'package:material_ui/material_ui.dart';

/// The planning screen's spacing, on the window's own scale.
abstract final class Space {
  /// Hairline separation, inside a row.
  static const double tight = 4;

  /// Between a mark and the words beside it.
  static const double small = 8;

  /// Between rows, and inside a dense control.
  static const double normal = 12;

  /// Inside a pane, around its content.
  static const double wide = 16;
}

/// How the start of an assistant stands, by the colors it is drawn in.
enum StartLook {
  /// Under way, or waiting to be.
  starting,

  /// Ready for the person.
  ready,

  /// Failed.
  failed,
}

/// Planning board dimensions and the design's priority colors, derived from the window's color scheme.
abstract final class PlanningStyle {
  /// The width of a phase column.
  static const double column = 280;

  /// The width of a phase folded to its summary.
  static const double foldedColumn = 136;

  /// The room a priority mark takes in a folded column, the widest mark's.
  static const double foldedMark = 28;

  /// A menu button that takes only its icon's room.
  static const double denseButton = 28;

  /// The miniature progress indicator's width.
  static const double progress = 56;

  /// The width of a filter above the board.
  static const double filter = 200;

  /// The least width at which the board's toolbar keeps its filters in the same row as its controls: room for the
  /// info, two choices and the open search at the filter's width, three buttons and some of the filters.
  static const double toolbarRow = 1040;

  /// A mark beside a line of text.
  static const double mark = 16;

  /// An icon in a row.
  static const double rowIcon = 18;

  /// The width of the Start work dialog.
  static const double dialog = 620;

  /// The most width of the dialog that sets several entries at once.
  static const double setAllDialog = 690;

  /// The room a move's Confirm and Cancel take below the warnings.
  static const double moveButtons = 56;

  /// The least height the board keeps below what stands above it.
  static const double boardMinimum = 120;

  /// The least height of the button that shows an assistant's start, and its corner.
  static const double startButton = 56, startButtonRadius = 22;

  /// The height of the bar of an assistant's start.
  static const double startBar = 6;

  /// The least height of a button in the line of an assistant's start.
  static const double lineButton = 44;

  /// The least height of a line on a card that opens what it names.
  static const double cardLine = 32;

  /// The mark of the line of an assistant's start.
  static const double lineMark = 24;

  /// The corner of a state.
  static const double radiusSmall = 8;

  /// The corner of a phase.
  static const double radiusMedium = 12;

  /// A card being dragged, left where it was.
  static const double stale = 0.5;

  /// Below this window width the start's ways of working stand one under the other.
  static const double compactWidth = 600;

  /// Below this room the fields of one choice stand one under the other.
  static const double fieldsBeside = 520;

  /// Light surfaces follow the board design; dark surfaces follow the window.
  static Color phase(ColorScheme scheme) =>
      scheme.brightness == Brightness.light ? const Color(0xFFECEEF1) : scheme.surfaceContainer;

  /// A working state's quiet tint.
  static Color working(ColorScheme scheme) =>
      scheme.brightness == Brightness.light ? const Color(0xFFFBF6EA) : scheme.tertiaryContainer;

  /// The Start assistant button's own color, apart from the working tint of the boxes beside it.
  static Color assistant(ColorScheme scheme) =>
      scheme.brightness == Brightness.light ? const Color(0xFFE3ECFA) : scheme.secondaryContainer;

  /// The colors of an assistant's start: its line above the board with the line's border and mark, and its button with
  /// what stands on it.
  static ({Color line, Color border, Color mark, Color button, Color onButton}) start(
    StartLook look,
    ColorScheme scheme,
  ) {
    if (scheme.brightness == Brightness.light) {
      return switch (look) {
        StartLook.starting => (
          line: const Color(0xFFEAFBFC),
          border: const Color(0xFF8ADCE4),
          mark: const Color(0xFF006872),
          button: const Color(0xFFC2F6FA),
          onButton: const Color(0xFF00474E),
        ),
        StartLook.ready => (
          line: const Color(0xFFF0FADF),
          border: const Color(0xFFA9D36A),
          mark: const Color(0xFF2F5200),
          button: const Color(0xFFD6F5A4),
          onButton: const Color(0xFF2F5200),
        ),
        StartLook.failed => (
          line: const Color(0xFFFDEDF0),
          border: const Color(0xFFE79AAA),
          mark: const Color(0xFFB3123A),
          button: const Color(0xFFFBD9DF),
          onButton: const Color(0xFF8C0F2E),
        ),
      };
    }
    final (mark, button, onButton) = switch (look) {
      StartLook.starting => (scheme.primary, scheme.primaryContainer, scheme.onPrimaryContainer),
      StartLook.ready => (scheme.tertiary, scheme.tertiaryContainer, scheme.onTertiaryContainer),
      StartLook.failed => (scheme.error, scheme.errorContainer, scheme.onErrorContainer),
    };
    return (
      line: Color.alphaBlend(button.withValues(alpha: 0.4), scheme.surface),
      border: mark.withValues(alpha: 0.5),
      mark: mark,
      button: button,
      onButton: onButton,
    );
  }

  /// What is left of the bar of an assistant's start.
  static Color startLeft(ColorScheme scheme) =>
      scheme.brightness == Brightness.light ? const Color(0xFFCBE6EA) : scheme.surfaceContainerHighest;

  /// Background and foreground for priority chips, including an unknown priority.
  static ({Color background, Color foreground}) priority(String priority, ColorScheme scheme) {
    if (scheme.brightness == Brightness.dark) {
      return (
        background: scheme.surfaceContainerHigh,
        foreground: switch (priority) {
          'Highest' => const Color(0xFFFF8FA2),
          'High' => const Color(0xFFFFCB6B),
          'Medium' => const Color(0xFF9DB0FF),
          _ => scheme.onSurface,
        },
      );
    }
    return switch (priority) {
      'Highest' => (background: const Color(0xFFFDE8E8), foreground: const Color(0xFF9B1C1C)),
      'High' => (background: const Color(0xFFFDEEDC), foreground: const Color(0xFF8A4B0F)),
      'Medium' => (background: const Color(0xFFE6EEFB), foreground: const Color(0xFF1E4E8C)),
      _ => (background: const Color(0xFFECEFF2), foreground: const Color(0xFF4A535D)),
    };
  }
}
