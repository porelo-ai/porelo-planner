import 'dart:convert';
import 'dart:io';

/// Runs `dart analyze --fatal-infos` over the folders given, or the whole package, and lets exactly one deprecation
/// pass: the import of Flutter's own material library, which the window and the planning screen leave together.
/// Everything else the analyzer says is printed and ends this with 1.
///
///     dart tool/analyze.dart [<folder>...]
Future<void> main(List<String> folders) async {
  final ran = await Process.run(Platform.resolvedExecutable, [
    'analyze',
    '--fatal-infos',
    '--format=machine',
    ...folders,
  ]);
  final verdict = judged('${ran.stdout}\n${ran.stderr}', exitCode: ran.exitCode);
  verdict.said.forEach(stdout.writeln);
  exitCode = verdict.code;
}

// SEVERITY|TYPE|CODE|FILE|LINE|COLUMN|LENGTH|MESSAGE
final _finding = RegExp(r'^(INFO|WARNING|ERROR)\|');
final _passes = RegExp(r"^INFO\|[^|]*\|DEPRECATED_MEMBER_USE\|.*\|'package:flutter/material\.dart' is deprecated ");

/// What is said of [printed], the analyzer's answer in its machine format, and what this ends with.
({List<String> said, int code}) judged(String printed, {required int exitCode}) {
  final lines = const LineSplitter().convert(printed).where((line) => line.trim().isNotEmpty).toList();
  final findings = lines.where(_finding.hasMatch).toList();
  final passed = findings.where(_passes.hasMatch).length;
  final left = lines.where((line) => !_passes.hasMatch(line)).toList();
  return switch ((exitCode, findings.length - passed)) {
    (0, 0) => (said: const ['No issues found!'], code: 0),
    // The analyzer ends with 1 for an info, 2 for a warning and 3 for an error; anything else is no verdict of it.
    (1, 0) when passed > 0 && left.isEmpty => (
      said: ["No issues found, but for $passed imports of Flutter's own material library, which is deprecated."],
      code: 0,
    ),
    _ => (said: [...left, 'dart analyze ended with $exitCode.'], code: 1),
  };
}
