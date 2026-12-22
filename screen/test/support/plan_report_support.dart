/// What happened in one night under the mock plan, an event at least in every group of a report, each with the change
/// the planner writes for its kind.
library;

Map<String, dynamic> reportEvent(
  int revision,
  String at,
  String kind,
  String subject,
  String text, {
  String maker = 'PLANNER',
  String? role,
  String code = 'X',
  String? rule,
  Map<String, String> change = const {},
}) => {
  'revision': revision,
  'at': at,
  'kind': kind,
  'maker': {'kind': maker, 'role': ?role},
  'reason': {'code': code, 'text': text},
  'rule': ?rule,
  'subject': subject,
  'change': change,
};

/// The night's report as getPlanReport answers its entries, from revision 11 on, in the order of the revisions.
List<Map<String, dynamic>> nightReport() {
  Map<String, dynamic> entry(String group, Map<String, dynamic> event, [Map<String, dynamic>? cause]) => {
    'group': group,
    'event': event,
    'cause': ?cause,
  };
  final question = reportEvent(
    15,
    '2026-01-01T19:20:00Z',
    'ATTENTION_RAISED',
    'B2',
    'The run was stopped.',
    code: 'STOPPED',
    change: {'run': 'r1', 'story': 'ST1'},
  );
  final landed = reportEvent(
    20,
    '2026-01-01T21:12:00Z',
    'WORK_LANDED',
    'offer-7',
    "An offer's work landed.",
    maker: 'TASK',
    role: 'author',
    change: {'run': 'r2', 'offer': 'offer-7', 'story': 'ST2', 'role': 'author', 'issues': 'B7'},
  );
  return [
    entry(
      'DECISION',
      reportEvent(
        11,
        '2026-01-01T17:45:00Z',
        'INPUT_CHANGED',
        'mock-plan',
        "The person set the plan's inputs.",
        maker: 'PERSON',
        change: {'wip': '4'},
      ),
    ),
    entry(
      'DECISION',
      reportEvent(
        12,
        '2026-01-01T18:05:00Z',
        'ISSUE_MOVED',
        'B1',
        'An item of the plan moved to another state.',
        maker: 'TASK',
        role: 'author',
        change: {'story': 'ST1', 'from': 'Building', 'to': 'Reading', 'save': 'save-3', 'number': '3'},
      ),
    ),
    entry(
      'DECISION',
      reportEvent(
        13,
        '2026-01-01T18:30:00Z',
        'RUN_ORDERED',
        'ST2',
        "The released plan's story or issue was ordered into it.",
        code: 'ORDERED',
        rule: 'Building',
        change: {'run': 'r2', 'story': 'ST2', 'issues': 'B7,B8'},
      ),
    ),
    entry(
      'TASK_STOPPED',
      reportEvent(
        14,
        '2026-01-01T19:20:00Z',
        'TASK_STOPPED',
        'offer-5',
        'The task of an offer was stopped.',
        change: {'run': 'r1', 'offer': 'offer-5', 'story': 'ST1', 'role': 'author', 'issues': 'B2,B3'},
      ),
      question,
    ),
    entry('LEFT_FOR_PERSON', question),
    entry(
      'ISSUE_CREATED',
      reportEvent(
        17,
        '2026-01-01T20:02:00Z',
        'ISSUE_CREATED',
        'B9',
        'An issue was made in a story of the plan.',
        maker: 'TASK',
        role: 'reader',
        change: {'story': 'ST1', 'save': 'save-4', 'number': '4'},
      ),
    ),
    entry(
      'AT_GATE',
      reportEvent(
        18,
        '2026-01-01T20:40:00Z',
        'WORK_AT_GATE',
        'B7',
        "An issue's work waits at its place.",
        maker: 'TASK',
        role: 'author',
        change: {'run': 'r2', 'story': 'ST2'},
      ),
    ),
    entry('LANDED', landed),
    entry(
      'FORECAST_MOVED',
      reportEvent(
        21,
        '2026-01-01T21:12:00Z',
        'PLACED',
        'ST2',
        "The story's forecast ends moved against its baseline.",
        change: {
          'endByEstimates': '2026-01-02T02:40:00Z',
          'baseline': '2026-01-02T01:15:00Z',
          'againstBaseline': '85',
          'movedBy': '20',
        },
      ),
      landed,
    ),
    entry(
      'USAGE',
      reportEvent(
        23,
        '2026-01-01T23:30:00Z',
        'PLAN_HELD',
        'mock-plan',
        "The agents' usage limit is reached.",
        code: 'USAGE_REACHED',
        change: {'held': 'USAGE_REACHED'},
      ),
    ),
    entry(
      'USAGE',
      reportEvent(
        24,
        '2026-01-02T00:30:00Z',
        'PLAN_RESUMED',
        'mock-plan',
        "The agents' usage limit is reached.",
        code: 'USAGE_REACHED',
        change: {'held': 'USAGE_REACHED'},
      ),
    ),
    entry(
      'PLANNER_AWAY',
      reportEvent(
        26,
        '2026-01-02T03:16:00Z',
        'PLANNER_AWAY',
        'mock-plan',
        'The planner did not run, so nothing of the plan went on.',
        change: {'from': '2026-01-02T01:04:00Z', 'to': '2026-01-02T03:16:00Z'},
      ),
    ),
    entry(
      'LEFT_FOR_PERSON',
      reportEvent(28, '2026-01-02T03:40:00Z', 'PLAN_HELD', 'mock-plan', 'The Porelo-Vault is locked.'),
    ),
  ];
}
