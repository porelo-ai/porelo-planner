import 'dart:async';

import 'package:porelo_contracts_planner/planner.dart' show PlannerClient, ProjectRow;

import '../client.dart';
import '../planning_limits.dart';
import '../planning_machines.dart';
import 'planner_events.dart';
import 'planner_http.dart';
import 'planner_link.dart';
import 'planner_wire.dart';
import 'planning_json.dart';

export 'planner_link.dart'
    show PlannerLink, PlannerOpen, plannerRefusalOf, plannerRefusalOfBlock, plannerService, plannerSocket;
export 'planner_http.dart' show PlannerAnswer, callPlanner;

/// The way to one planner over HTTP: its sockets, the limits its calls follow and the projects it lists. The tracker's
/// source and the plans' source are each made from one.
///
/// Each call goes straight to `projects/{project}/...`: the planner lists the projects itself, and a project it does
/// not list is its `NoSuchProject` answer. An `application/problem+json` answer arrives as a [PlanningRefusal] named
/// after `urn:porelo-planner:`; what the planner does not offer as [PlanningUnsupported].
class PlannerConnection {
  /// Calls the planner over the sockets [open] gives, such as the window's [BlockConnection.open] to the planner's
  /// socket of [machine].
  ///
  /// Each limit not given is its default times its group's factor in [limits]: [timeout] and [writeTimeout] follow
  /// `services`, [backoff] and [backoffMost] follow `retries`. [loadStale] and [silence] are built on the planner's
  /// own fixed intervals and follow none.
  PlannerConnection(
    PlannerOpen open, {
    this.label = 'planner',
    this.machine = 'this computer',
    this.limits = PlanningLimits.ones,
    Duration? timeout,
    Duration? writeTimeout,
    this.loadStale = const Duration(seconds: 20),
    this.maxBody = 16 * 1024 * 1024,
    this.silence = const Duration(seconds: 45),
    Duration? backoff,
    Duration? backoffMost,
  }) : timeout = timeout ?? limits.servicesOf(PlannerHttp.defaultTimeout),
       writeTimeout = writeTimeout ?? limits.servicesOf(PlannerHttp.defaultWriteTimeout),
       backoff = backoff ?? limits.retryPauseOf(PlannerHttp.defaultBackoff),
       backoffMost = backoffMost ?? limits.retryPauseOf(PlannerHttp.defaultBackoffMost) {
    http = PlannerHttp(
      PlannerLink(open, machine: machine, timeout: this.timeout),
      timeout: this.timeout,
      maxBody: maxBody,
    );
  }

  /// The machine the planner runs on, as a refusal names it.
  final String machine;

  /// The factors this source's limits follow, and those of each source made from it.
  final PlanningLimits limits;

  /// The planner's base URI, its host `localhost` on whichever socket the window opens.
  Uri get base => PlannerLink.base;

  final String label;

  /// How long one HTTP request may take, from connecting to the last byte of its answer; a source call that makes
  /// several requests, such as a snapshot or a retry after `NoSuchProject`, may take several times as long.
  final Duration timeout;

  /// How long a write may take in place of [timeout]: a move of a story with many issues writes each of them at the
  /// forge, and a planner's own answer, its refusal included, must reach the card rather than a wait that ran out.
  final Duration writeTimeout;

  /// How long a read the planner told may go untold before it counts as ended: it tells one every few seconds, and a
  /// read that ended without a word must not hold its bar.
  final Duration loadStale;

  /// The most bytes one answer may have, and one event of the stream.
  final int maxBody;

  /// How long the stream may stay without a line before its connection counts as lost; the planner sends one at
  /// least every 15 s.
  final Duration silence;

  /// The first wait before the stream is opened again; it doubles with each failure up to [backoffMost].
  final Duration backoff;

  /// The longest wait before the stream is opened again.
  final Duration backoffMost;

  /// The projects the planner lists, in its order.
  Future<List<ProjectRow>> listProjects() async {
    final listed = await wire.call((transport) => PlannerClient(transport).getProjects(), array: true);
    final rows = listed.value ?? const <ProjectRow>[];
    try {
      for (final row in rows) {
        row.check();
      }
    } on FormatException catch (error) {
      throw PlanningRefusal(
        'BadAnswer',
        const {},
        'the planner answered projects that cannot be read: ${error.message}',
      );
    }
    return rows;
  }

  /// What the event streams are read with.
  late final PlannerHttp http;

  /// The address of the event stream of [project]; a name no project can have is refused as `InvalidName`.
  Uri eventsOf(String project) {
    PlanningJson.checked('project', project, PlanningJson.projectName);
    return base.replace(pathSegments: ['projects', project, 'events']);
  }

  /// The way of the generated client.
  late final PlannerWire wire = PlannerWire(this);

  /// The events of the projects' streams, passed on to whoever takes them.
  final events = PlannerEvents();

  final _closing = <void Function()>[];

  /// Runs [end] when the connection is closed, before its sockets are.
  void onClose(void Function() end) => _closing.add(end);

  /// Closes the connections it holds; calls after it fail.
  void close() {
    for (final end in _closing) {
      end();
    }
    http.link.close();
  }

  @override
  String toString() => 'PlannerConnection($label, $machine)';
}
