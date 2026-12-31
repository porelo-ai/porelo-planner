part of 'analysis_view.dart';

/// The most questions one block holds.
const analysisQuestionsPerBlock = 4;

/// One block of questions: at most [analysisQuestionsPerBlock] of one issue, or of several issues.
@immutable
class AnalysisQuestionBlock {
  /// Takes the values.
  const AnalysisQuestionBlock(this.group, this.questions);

  /// The issue its questions are about, or [analysisAcross].
  final String group;

  /// Its questions, in the planner's order.
  final List<AnalysisQuestion> questions;

  /// How many of its questions are open.
  int get open => questions.where((question) => question.open).length;
}

/// The blocks of [questions]: those about one issue, each issue in [order], then those about several issues or none,
/// each in the planner's order and cut into blocks of at most [analysisQuestionsPerBlock].
List<AnalysisQuestionBlock> analysisQuestionBlocks(List<AnalysisQuestion> questions, List<String> order) {
  final byIssue = <String, List<AnalysisQuestion>>{};
  final across = <AnalysisQuestion>[];
  for (final question in questions) {
    final issues = question.issues.toSet();
    if (issues.length == 1) {
      byIssue.putIfAbsent(issues.single, () => []).add(question);
    } else {
      across.add(question);
    }
  }
  final groups = [
    for (final issue in order)
      if (byIssue.remove(issue) case final questions?) (issue, questions),
    for (final MapEntry(:key, :value) in byIssue.entries) (key, value),
    if (across.isNotEmpty) (analysisAcross, across),
  ];
  return [
    for (final (group, questions) in groups)
      for (var at = 0; at < questions.length; at += analysisQuestionsPerBlock)
        AnalysisQuestionBlock(group, List.unmodifiable(questions.skip(at).take(analysisQuestionsPerBlock))),
  ];
}

/// What the person has done in the tab Questions for you while the page is open; nothing of it is stored.
class _QuestionWalk {
  /// The choice taken for each question not sent yet.
  final choices = <String, String>{};

  /// The words written for each question, kept while the page is open.
  final words = <String, TextEditingController>{};

  /// The questions of the blocks sent, or passed with nothing answered.
  final through = <String>{};

  /// The question shown, or null for the review of the block [last] names.
  String? question;

  /// The questions of the block last shown, in its order; empty where none was chosen.
  List<String> last = const [];

  TextEditingController wordsOf(AnalysisQuestion question) =>
      words.putIfAbsent(question.key, () => TextEditingController(text: question.answer?.words ?? ''));

  /// The answer to [question] as it would go now, or null where the person gave none; [sending] refuses words
  /// longer than the contract takes, which the field keeps out but a value set otherwise could hold.
  AnalysisQuestionAnswer? answerOf(AnalysisQuestion question, {bool sending = false}) {
    if (!question.answerable) return null;
    final choice = choices[question.key];
    final text = words[question.key]?.text.trim() ?? '';
    if (choice == null && text.isEmpty) return null;
    if (sending && text.length > analysisWordsMost) {
      throw PlanningRefusal(
        'WordsTooLong',
        const {},
        'Your words to "${question.text}" are longer than $analysisWordsMost characters; shorten them.',
      );
    }
    return AnalysisQuestionAnswer(question: question.key, choice: choice, words: text.isEmpty ? null : text);
  }

  /// Takes the answers [questions] hold that the person gave elsewhere, in the asking agent's console.
  void follow(List<AnalysisQuestion> questions) {
    for (final question in questions) {
      if (question.open) continue;
      choices.remove(question.key);
      final controller = words[question.key];
      final given = question.answer?.words ?? '';
      if (controller != null && controller.text != given) controller.text = given;
    }
  }

  /// The question of [now] each question of [before] became whose key is gone: of the same agent with the same text and
  /// the same issues, else with the same text alone; none where several could be meant.
  static Map<String, AnalysisQuestion> _changed(List<AnalysisQuestion> before, List<AnalysisQuestion> now) {
    final held = {for (final question in before) question.key};
    final keys = {for (final question in now) question.key};
    final gone = before.where((each) => !keys.contains(each.key)).toList();
    final fresh = now.where((each) => !held.contains(each.key)).toList();
    final became = <String, AnalysisQuestion>{};
    for (final byIssues in [true, false]) {
      for (final old in [...gone]) {
        bool same(AnalysisQuestion each) =>
            each.agent == old.agent &&
            each.text == old.text &&
            (!byIssues || setEquals({...each.issues}, {...old.issues}));
        if (gone.where(same).length != 1) continue;
        if (fresh.where(same).toList() case [final only]) {
          became[old.key] = only;
          gone.remove(old);
          fresh.remove(only);
        }
      }
    }
    return became;
  }

  /// Keeps what the person gave and did not send for the questions of [before] whose keys [now] holds no longer: at the
  /// question of the same agent with the same text, a choice only where it is offered there as it was. Answers what the
  /// person is told of each.
  List<String> carry(List<AnalysisQuestion> before, List<AnalysisQuestion> now) {
    final renamed = _changed(before, now);
    final keys = {for (final question in now) question.key};
    final told = <String>[];
    for (final old in before) {
      if (!old.open || keys.contains(old.key)) continue;
      final next = renamed[old.key];
      if (next != null) {
        if (question == old.key) question = next.key;
        last = [for (final key in last) key == old.key ? next.key : key];
      }
      final taken = choices.remove(old.key);
      final choice = old.choices.where((each) => each.id == taken).firstOrNull;
      final text = words[old.key]?.text.trim() ?? '';
      if (choice == null && text.isEmpty) continue;
      if (next == null || !next.answerable) {
        final given = [?choice?.text, if (text.isNotEmpty) text].join(' · ');
        final again = now.any((each) => each.agent == old.agent && each.text == old.text);
        told.add(
          'The question "${old.text}" ${again ? 'changed: read it again' : 'is asked no longer'}; '
          'your answer to it was not sent: "$given"',
        );
        continue;
      }
      if (text.isNotEmpty) wordsOf(next).text = text;
      final offered = next.choices.any(
        (each) => each.id == choice?.id && each.text == choice?.text && each.line == choice?.line,
      );
      if (offered) choices[next.key] = choice!.id;
      told.add(
        'The question "${old.text}" changed: read it again. '
        '${choice == null || offered ? 'Your answer is kept, not sent yet.' : 'Your choice "${choice.text}" is offered no longer.'}',
      );
    }
    return told;
  }

  /// Whether [question] is open and in no block the person is through with.
  bool _waits(AnalysisQuestion question) => question.open && !through.contains(question.key);

  /// Shows [block] at the question at [index], or its review past the last one.
  void go(AnalysisQuestionBlock block, int index) {
    question = index < block.questions.length ? block.questions[index].key : null;
    last = [for (final each in block.questions) each.key];
  }

  /// Where the person is in [block], the one [shown] gave: the question's index, or its length for the review.
  int at(AnalysisQuestionBlock block) =>
      question == null ? block.questions.length : block.questions.indexWhere((each) => each.key == question);

  /// Shows [block] at its first question that waits, else its first open one.
  void open(AnalysisQuestionBlock block) {
    final waits = block.questions.indexWhere(_waits);
    final first = waits < 0 ? block.questions.indexWhere((question) => question.open) : waits;
    go(block, first < 0 ? 0 : first);
  }

  /// The block to show among [blocks]: the one that holds the question shown, else the one that kept the most
  /// questions of the block last shown, else the first with a question that waits; null for the list.
  AnalysisQuestionBlock? shown(List<AnalysisQuestionBlock> blocks) {
    for (final each in blocks) {
      final index = each.questions.indexWhere((question) => question.key == this.question);
      if (index >= 0) {
        go(each, index);
        return each;
      }
    }
    AnalysisQuestionBlock? nearest;
    var most = 0;
    for (final each in blocks) {
      final kept = each.questions.where((question) => last.contains(question.key)).length;
      if (kept > most) (nearest, most) = (each, kept);
    }
    if (nearest != null) {
      // A question no longer asked leaves its place to the one after it.
      final end = nearest.questions.length;
      go(nearest, question == null ? end : last.indexOf(question!).clamp(0, end - 1));
      return nearest;
    }
    for (final each in blocks) {
      if (each.questions.any(_waits)) {
        open(each);
        return each;
      }
    }
    return null;
  }

  /// Marks [block] through and shows the next block after it with a question that waits, else the list.
  void passed(AnalysisQuestionBlock block, List<AnalysisQuestionBlock> blocks) {
    through.addAll(block.questions.map((question) => question.key));
    final from = blocks.indexOf(block);
    final next = [...blocks.skip(from + 1), ...blocks.take(from)].where((each) => each.questions.any(_waits));
    if (next.isEmpty) {
      question = null;
      last = const [];
    } else {
      open(next.first);
    }
  }

  void dispose() {
    for (final controller in words.values) {
      controller.dispose();
    }
  }
}

/// The tab Questions for you: the agents' questions a block at a time, a review before Submit, and the list of the
/// blocks once all are through.
class _QuestionsTab extends StatefulWidget {
  const _QuestionsTab({
    required this.read,
    required this.board,
    required this.walk,
    required this.narrow,
    required this.busy,
    required this.canDiscuss,
    required this.ended,
    required this.submit,
    required this.discuss,
    required this.refuse,
  });

  final Analysis read;
  final AnalysisBoard board;
  final _QuestionWalk walk;
  final bool narrow;
  final bool busy;
  final bool canDiscuss;

  /// Whether the analysis ended: its questions are read, no longer answered.
  final bool ended;

  /// Sends a block's answers, then calls the function given once they are sent.
  final void Function(List<AnalysisQuestionAnswer> answers, VoidCallback sent) submit;

  final void Function(AnalysisQuestion question) discuss;

  /// Shows why a block is not sent.
  final void Function(String problem) refuse;

  @override
  State<_QuestionsTab> createState() => _QuestionsTabState();
}

class _QuestionsTabState extends State<_QuestionsTab> {
  _QuestionWalk get _walk => widget.walk;

  @override
  void initState() {
    super.initState();
    _walk.follow(widget.read.questions);
  }

  @override
  void didUpdateWidget(_QuestionsTab old) {
    super.didUpdateWidget(old);
    if (!identical(old.read, widget.read)) _walk.follow(widget.read.questions);
  }

  List<AnalysisQuestionBlock> get _blocks => analysisQuestionBlocks(widget.read.questions, [
    for (final story in widget.read.stories) ...widget.board.issuesOf(story),
  ]);

  String _groupName(String group) =>
      group == analysisAcross ? analysisAcross : '$group ${widget.board.issueTitle(group) ?? ''}'.trim();

  static String _choiceText(AnalysisQuestion question, String? id) {
    for (final choice in question.choices) {
      if (choice.id == id) return choice.text;
    }
    return id ?? '';
  }

  void _submit(AnalysisQuestionBlock block, List<AnalysisQuestionBlock> blocks) {
    final List<AnalysisQuestionAnswer> answers;
    try {
      answers = [for (final question in block.questions) ?_walk.answerOf(question, sending: true)];
    } on PlanningRefusal catch (refusal) {
      widget.refuse('$refusal');
      return;
    }
    void sent() => setState(() {
      for (final answer in answers) {
        _walk.choices.remove(answer.question);
      }
      _walk.passed(block, blocks);
    });
    if (answers.isEmpty) {
      sent();
    } else {
      widget.submit(answers, sent);
    }
  }

  @override
  Widget build(BuildContext context) {
    final blocks = _blocks;
    if (blocks.isEmpty) {
      return const Padding(
        padding: EdgeInsets.symmetric(vertical: 16),
        child: Text('No questions for you yet.', style: TextStyle(color: AnalysisColors.muted)),
      );
    }
    final block = _walk.shown(blocks);
    return Padding(
      padding: const EdgeInsets.only(top: 16),
      child: Align(
        alignment: Alignment.topLeft,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 860),
          child: block == null ? _list(blocks) : _block(block, blocks),
        ),
      ),
    );
  }

  // The list once the blocks are through.

  Widget _list(List<AnalysisQuestionBlock> blocks) {
    final open = widget.read.questionsOpen;
    final head = switch (open) {
      0 => 'Every question is answered.',
      1 => 'The blocks are through; 1 question is still open.',
      _ => 'The blocks are through; $open questions are still open.',
    };
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(
          head,
          key: const Key('analysis-questions-through'),
          style: const TextStyle(fontWeight: FontWeight.w700, color: AnalysisColors.waits),
        ),
        const SizedBox(height: 6),
        for (final (index, block) in blocks.indexed)
          Container(
            decoration: const BoxDecoration(
              border: Border(bottom: BorderSide(color: AnalysisColors.line)),
            ),
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Row(
              children: [
                Expanded(
                  child: Text.rich(
                    TextSpan(
                      children: [
                        TextSpan(text: 'Block ${index + 1} · ${_groupName(block.group)} · '),
                        TextSpan(
                          text: block.open == 0 ? 'answered' : '${block.open} open',
                          style: TextStyle(
                            fontSize: 13,
                            fontWeight: FontWeight.w600,
                            color: block.open == 0 ? AnalysisColors.green : AnalysisColors.waits,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
                TextButton(
                  key: Key('analysis-question-open ${index + 1}'),
                  style: TextButton.styleFrom(
                    foregroundColor: AnalysisColors.tealDeep,
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    minimumSize: const Size(0, 28),
                    tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                  ),
                  onPressed: () => setState(() => _walk.open(block)),
                  child: _label('Open'),
                ),
              ],
            ),
          ),
      ],
    );
  }

  // One block.

  Widget _block(AnalysisQuestionBlock block, List<AnalysisQuestionBlock> blocks) {
    final questions = block.questions;
    // An ended analysis has no answers to review and send, so its last question ends the block.
    if (widget.ended && _walk.at(block) >= questions.length) _walk.go(block, questions.length - 1);
    final at = _walk.at(block);
    final review = at >= questions.length;
    final total = widget.read.questions.length;
    final sent = total - widget.read.questionsOpen;
    // An ended analysis takes no answer, so none waits to be sent.
    final unsent = widget.ended
        ? 0
        : widget.read.questions.where((question) => question.open && _walk.answerOf(question) != null).length;
    final answered = sent + unsent;
    final count = switch (unsent) {
      0 => '$answered of $total answered',
      _ when sent == 0 => '$answered of $total answered, not sent yet',
      _ => '$answered of $total answered, $unsent not sent yet',
    };
    final steps = questions.length + (widget.ended ? 0 : 1);
    // Where both do not fit on one line, the bar stands below the count.
    final progress = Wrap(
      spacing: 10,
      runSpacing: 6,
      crossAxisAlignment: WrapCrossAlignment.center,
      children: [
        Text(count, style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
        SizedBox(
          width: widget.narrow ? 90 : 160,
          child: ClipRRect(
            borderRadius: BorderRadius.circular(3),
            child: LinearProgressIndicator(
              value: total == 0 ? 0 : answered / total,
              minHeight: 5,
              color: AnalysisColors.teal,
              backgroundColor: AnalysisColors.line,
            ),
          ),
        ),
      ],
    );
    final title = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          'Block ${blocks.indexOf(block) + 1} of ${blocks.length}',
          style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
        ),
        const SizedBox(height: 2),
        Text(_groupName(block.group), style: const TextStyle(fontSize: 13, color: AnalysisColors.heading)),
      ],
    );
    return Container(
      decoration: BoxDecoration(
        border: Border.all(color: AnalysisColors.line),
        borderRadius: BorderRadius.circular(12),
      ),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (widget.narrow) ...[
            title,
            const SizedBox(height: 8),
            progress,
          ] else
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(child: title),
                Padding(padding: const EdgeInsets.only(top: 10), child: progress),
              ],
            ),
          const SizedBox(height: 12),
          Wrap(
            children: [
              for (final (index, question) in questions.indexed)
                _step(
                  Text('${index + 1}'),
                  told: 'Step ${index + 1} of $steps: question ${index + 1}',
                  first: index == 0,
                  key: Key('analysis-question-bullet ${index + 1}'),
                  current: at == index,
                  done: !question.open || _walk.answerOf(question) != null,
                  onTap: () => setState(() => _walk.go(block, index)),
                ),
              if (!widget.ended)
                _step(
                  const Icon(Icons.checklist, size: 15),
                  name: 'Review',
                  told: 'Step $steps of $steps: review',
                  first: false,
                  key: const Key('analysis-question-bullet submit'),
                  current: review,
                  done: false,
                  onTap: () => setState(() => _walk.go(block, questions.length)),
                ),
            ],
          ),
          const SizedBox(height: 16),
          if (review) _review(block, blocks) else _question(block, at),
        ],
      ),
    );
  }

  /// One step of the block on the line that joins them: a circle with [mark], or a check mark once [done], and the
  /// step's [name] beside it. It shows where the person is, is told as [told] and opens its question.
  Widget _step(
    Widget mark, {
    required Key key,
    required String told,
    required bool first,
    required bool current,
    required bool done,
    required VoidCallback onTap,
    String? name,
  }) {
    final edge = current
        ? AnalysisColors.tealDeep
        : done
        ? const Color(0xFF9AD3A8)
        : AnalysisColors.grey;
    final ink = current ? AnalysisColors.tealDeep : AnalysisColors.heading;
    final circle = Container(
      width: 28,
      height: 28,
      alignment: Alignment.center,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        border: Border.all(color: edge, width: current ? 2.5 : 1),
      ),
      child: done && !current ? const Icon(Icons.check, size: 16, color: AnalysisColors.green) : mark,
    );
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (!first) Container(width: 20, height: 2, color: AnalysisColors.line),
        MergeSemantics(
          child: Semantics(
            label: done ? '$told, answered' : told,
            button: true,
            selected: current,
            child: InkWell(
              key: key,
              customBorder: const StadiumBorder(),
              onTap: onTap,
              child: ExcludeSemantics(
                child: SizedBox(
                  height: 44,
                  child: IconTheme.merge(
                    data: IconThemeData(color: ink),
                    child: DefaultTextStyle.merge(
                      style: TextStyle(
                        fontSize: 13,
                        fontWeight: current ? FontWeight.w700 : FontWeight.w400,
                        color: ink,
                      ),
                      child: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          circle,
                          if (name != null)
                            Padding(padding: const EdgeInsets.symmetric(horizontal: 6), child: Text(name)),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }

  Widget _question(AnalysisQuestionBlock block, int at) {
    final question = block.questions[at];
    final open = question.answerable && !widget.ended;
    final chosen = open ? _walk.choices[question.key] : question.answer?.choice;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(
          // A standing this screen does not know is shown as the planner names it.
          'asked by ${question.agent}${question.open && !question.answerable ? ' · ${planningUnknownWord(question.standing)}' : ''}',
          style: const TextStyle(fontSize: 13, color: AnalysisColors.muted),
        ),
        const SizedBox(height: 4),
        Text(question.text, style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w700)),
        if (question.example.isNotEmpty) ...[
          const SizedBox(height: 6),
          Text('Example: ${question.example}', style: const TextStyle(color: AnalysisColors.heading)),
        ],
        const SizedBox(height: 12),
        for (final choice in question.choices)
          Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: _choice(question, choice, chosen: choice.id == chosen, enabled: open),
          ),
        const SizedBox(height: 4),
        Text(
          // A question for a fact offers no choices.
          question.choices.isEmpty ? 'Your answer' : 'Or in your own words, also as an addition to your choice',
          style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
        ),
        const SizedBox(height: 6),
        TextField(
          key: Key('analysis-question-words ${question.key}'),
          controller: _walk.wordsOf(question),
          enabled: open,
          minLines: 3,
          maxLines: 6,
          style: const TextStyle(fontSize: 13),
          inputFormatters: const [_CodeUnitLimit(analysisWordsMost)],
          onChanged: (_) => setState(() {}),
          decoration: const InputDecoration(
            hintText: 'Your answer',
            isDense: true,
            border: OutlineInputBorder(),
            contentPadding: EdgeInsets.all(12),
          ),
        ),
        const SizedBox(height: 14),
        Wrap(
          spacing: 12,
          runSpacing: 8,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            _outlined(
              'Back',
              key: const Key('analysis-question-back'),
              onPressed: at == 0 ? null : () => setState(() => _walk.go(block, at - 1)),
            ),
            if (widget.canDiscuss && open && question.task != null)
              _action(
                'Discuss in console',
                Icons.terminal,
                key: Key('analysis-question-discuss ${question.key}'),
                onPressed: widget.busy ? null : () => widget.discuss(question),
              ),
            if (!widget.ended || at < block.questions.length - 1)
              _outlined(
                'Next',
                key: const Key('analysis-question-next'),
                onPressed: () => setState(() => _walk.go(block, at + 1)),
              ),
          ],
        ),
      ],
    );
  }

  Widget _choice(AnalysisQuestion question, AnalysisChoice choice, {required bool chosen, required bool enabled}) =>
      InkWell(
        key: Key('analysis-question-choice ${question.key} ${choice.id}'),
        borderRadius: BorderRadius.circular(8),
        onTap: enabled ? () => setState(() => _walk.choices[question.key] = choice.id) : null,
        child: Container(
          decoration: BoxDecoration(
            border: Border.all(color: chosen ? AnalysisColors.teal : AnalysisColors.line, width: chosen ? 1.5 : 1),
            borderRadius: BorderRadius.circular(8),
          ),
          padding: const EdgeInsets.fromLTRB(16, 14, 16, 14),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Icon(
                chosen ? Icons.radio_button_checked : Icons.radio_button_unchecked,
                size: 22,
                color: chosen ? AnalysisColors.teal : AnalysisColors.heading,
              ),
              const SizedBox(width: 14),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      choice.recommended ? '${choice.text} (Recommended)' : choice.text,
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                    if (choice.line.isNotEmpty)
                      Text(choice.line, style: const TextStyle(fontSize: 13, color: AnalysisColors.heading)),
                  ],
                ),
              ),
            ],
          ),
        ),
      );

  // The review.

  Widget _review(AnalysisQuestionBlock block, List<AnalysisQuestionBlock> blocks) {
    String? words(AnalysisQuestion question) {
      final answer = question.answerable ? _walk.answerOf(question) : question.answer;
      if (answer == null) return null;
      final choice = answer.choice == null ? null : _choiceText(question, answer.choice);
      return switch ((choice, answer.words)) {
        (final choice?, final words?) => '$choice, and: $words',
        (final choice?, null) => choice,
        (null, final words?) => words,
        (null, null) => null,
      };
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const Text('Your answers in this block', style: TextStyle(fontWeight: FontWeight.w700)),
        const SizedBox(height: 6),
        for (final (index, question) in block.questions.indexed)
          Container(
            decoration: const BoxDecoration(
              border: Border(bottom: BorderSide(color: AnalysisColors.line)),
            ),
            padding: const EdgeInsets.symmetric(vertical: 8),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text('Question ${index + 1}', style: const TextStyle(fontSize: 13, color: AnalysisColors.muted)),
                      Text(question.text),
                      switch (words(question)) {
                        final answer? => Text(
                          answer,
                          style: const TextStyle(
                            fontSize: 13,
                            fontWeight: FontWeight.w500,
                            color: AnalysisColors.green,
                          ),
                        ),
                        null => const Text(
                          'not answered: asked again later',
                          style: TextStyle(fontSize: 13, fontWeight: FontWeight.w500, color: AnalysisColors.waits),
                        ),
                      },
                    ],
                  ),
                ),
                if (question.answerable)
                  _textButton(
                    'Change',
                    key: Key('analysis-question-change ${question.key}'),
                    onPressed: () => setState(() => _walk.go(block, index)),
                  ),
              ],
            ),
          ),
        const SizedBox(height: 16),
        Align(
          alignment: Alignment.centerLeft,
          child: _filled(
            'Submit answers',
            key: const Key('analysis-question-submit'),
            onPressed: widget.busy ? null : () => _submit(block, blocks),
          ),
        ),
      ],
    );
  }
}
