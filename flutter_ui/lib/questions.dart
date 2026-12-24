part of 'main.dart';

/// 只在当前问题仍可用时保留输入，收起面板不会把回答写到普通对话草稿。
class _QuestionDraft {
  _QuestionDraft(int count)
    : picks = List.generate(count, (_) => <int>{}),
      custom = List.filled(count, '');
  final List<Set<int>> picks;
  final List<String> custom;
  final skipped = <int>{};
  int index = 0;

  bool ready(int step) =>
      skipped.contains(step) ||
      picks[step].isNotEmpty ||
      custom[step].trim().isNotEmpty;
  List<Wire> answers() => [
    for (int i = 0; i < picks.length; i++)
      {
        'checked': picks[i].toList()..sort(),
        'custom': custom[i],
        if (skipped.contains(i)) 'skipped': true,
      },
  ];
}

String _questionTitle(Wire row) =>
    (records(row['items']).firstOrNull?['title'] as String?) ?? '待回答问题';

class _QuestionsBar extends StatefulWidget {
  const _QuestionsBar({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<_QuestionsBar> createState() => _QuestionsBarState();
}

class _QuestionsBarState extends State<_QuestionsBar> {
  final drafts = <String, _QuestionDraft>{};

  @override
  void didUpdateWidget(covariant _QuestionsBar oldWidget) {
    super.didUpdateWidget(oldWidget);
    final current = widget.chat
        .rows('questions')
        .map((row) => row['key'])
        .toSet();
    drafts.removeWhere((id, _) => !current.contains(id));
  }

  Future<void> open() async {
    final chat = widget.chat;
    final session = chat.id;
    FocusManager.instance.primaryFocus?.unfocus();
    await showModalBottomSheet<void>(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      showDragHandle: false,
      clipBehavior: Clip.antiAlias,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => ConstrainedBox(
        constraints: BoxConstraints(maxHeight: _modelPanelHeight(ctx)),
        child: _QuestionPanel(chat: chat, session: session, drafts: drafts),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final rows = widget.chat.rows('questions');
    final row = rows.first;
    final first = records(row['items']).firstOrNull;
    final approval = first?['intent'] == 'approval';
    final plan = first?['intent'] == 'plan-review';
    final theme = Theme.of(context);
    final color = approval
        ? theme.colorScheme.error
        : theme.colorScheme.primary;
    final label = rows.length > 1
        ? '去回答'
        : approval
        ? '查看请求'
        : plan
        ? '查看计划'
        : row['continued'] == true
        ? '补充回答'
        : row['timed'] == true
        ? '限时回答'
        : '去回答';
    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Material(
        color: Color.alphaBlend(
          color.withValues(alpha: .08),
          theme.colorScheme.surface,
        ),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: open,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            child: Row(
              children: [
                Icon(
                  approval
                      ? Icons.shield_outlined
                      : plan
                      ? Icons.assignment_outlined
                      : Icons.forum_outlined,
                  color: color,
                  size: 20,
                ),
                const SizedBox(width: 10),
                Expanded(
                  flex: 2,
                  child: Text(
                    rows.length > 1
                        ? '${rows.length} 组问题待处理'
                        : _questionTitle(row),
                    style: theme.textTheme.bodyMedium,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                const SizedBox(width: 8),
                Flexible(
                  fit: FlexFit.loose,
                  child: Text(
                    label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.labelLarge?.copyWith(
                      color: color,
                      fontWeight: FontWeight.bold,
                    ),
                  ),
                ),
                Icon(Icons.chevron_right_rounded, color: color, size: 18),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _QuestionPanel extends StatefulWidget {
  const _QuestionPanel({
    required this.chat,
    required this.session,
    required this.drafts,
  });
  final ChatModel chat;
  final String session;
  final Map<String, _QuestionDraft> drafts;
  @override
  State<_QuestionPanel> createState() => _QuestionPanelState();
}

class _QuestionPanelState extends State<_QuestionPanel> {
  late String? choice = rows.length == 1 ? rows.first['key'] as String : null;
  bool submitting = false;
  bool? confirmDecline;
  String? failure;
  final fields = <(String, int), TextEditingController>{};

  @override
  void dispose() {
    for (final field in fields.values) {
      field.dispose();
    }
    super.dispose();
  }

  List<Wire> get rows =>
      widget.chat.id == widget.session && !widget.chat.has('cli')
      ? widget.chat.rows('questions')
      : const [];
  Wire? get current => rows.where((row) => row['key'] == choice).firstOrNull;
  _QuestionDraft draftFor(Wire row) => widget.drafts.putIfAbsent(
    row['key'] as String,
    () => _QuestionDraft(records(row['items']).length),
  );

  Future<void> submit(
    Wire row,
    _QuestionDraft draft, {
    bool decline = false,
  }) async {
    if (submitting ||
        current?['key'] != row['key'] ||
        current?['sending'] == true)
      return;
    final items = records(row['items']);
    if (!decline && items.indexed.any((e) => !draft.ready(e.$1))) return;
    final requires = decline || items.any((q) => (q['intent'] ?? '') != '');
    if (requires && confirmDecline != decline) {
      FocusManager.instance.primaryFocus?.unfocus();
      setState(() => confirmDecline = decline);
      return;
    }
    setState(() {
      submitting = true;
      failure = null;
    });
    final chat = widget.chat;
    final sent = await chat.tryAction('questionReply', {
      'key': row['key'],
      'decline': decline,
      'confirmed': requires,
      'answers': decline ? <Wire>[] : draft.answers(),
    });
    if (!mounted) return;
    if (sent) {
      if (ModalRoute.of(context)?.isCurrent == true) Navigator.pop(context);
    } else {
      setState(() {
        submitting = false;
        confirmDecline = null;
        failure = '未收到确认，请先核对对话再重试';
      });
    }
  }

  Widget _page(BuildContext context, Wire row) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final items = records(row['items']);
    final draft = draftFor(row);
    final step = draft.index;
    final item = items[step];
    final selected = draft.picks[step];
    final field = fields.putIfAbsent((
      choice!,
      step,
    ), () => TextEditingController(text: draft.custom[step]));
    final multi = item['type'] == 'multi';
    final options = records(item['choices']);
    final approval = item['intent'] == 'approval';
    final plan = item['intent'] == 'plan-review';
    final confirm = confirmDecline;
    final busy = submitting || row['sending'] == true;
    final warning = failure ?? row['error'] as String? ?? '';
    final last = step == items.length - 1;
    final canSkipItem =
        items.length > 1 &&
        items.every((q) => (q['intent'] ?? '') == '') &&
        selected.isEmpty &&
        draft.custom[step].isEmpty;
    final skipped = draft.skipped.contains(step);
    final header = item['header'] as String? ?? '';
    final detail = item['detail'] as String? ?? '';
    final label = approval
        ? '权限请求'
        : plan
        ? '计划确认'
        : row['continued'] == true
        ? '补充回答'
        : row['timed'] == true
        ? '限时提问'
        : '助手提问';
    final next = !last
        ? '下一题'
        : items.any((q) => (q['intent'] ?? '') != '')
        ? '确认选择'
        : '提交回答';
    void move(int index) {
      FocusManager.instance.primaryFocus?.unfocus();
      setState(() {
        draft.index = index;
      });
    }

    Widget confirmView(bool decline) {
      final persistent =
          approval &&
          selected.any((i) => options[i]['action'] == 'rememberApprove');
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            decline
                ? '跳过这组问题？'
                : persistent
                ? '确认长期授权？'
                : approval
                ? '确认权限选择？'
                : '确认计划回复？',
            style: theme.textTheme.titleLarge,
          ),
          const SizedBox(height: 12),
          if (decline)
            const Text('将通知助手你选择了跳过，已填写的内容不会发送。')
          else ...[
            for (final (i, q) in items.indexed) ...[
              Text(q['title'] as String, style: theme.textTheme.titleSmall),
              if ((q['detail'] ?? '') != '')
                Padding(
                  padding: const EdgeInsets.only(top: 6),
                  child: Text(q['detail'] as String),
                ),
              for (final pick in draft.picks[i])
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Text(
                    records(q['choices'])[pick]['label'] as String,
                    style: theme.textTheme.titleMedium?.copyWith(
                      color: colors.primary,
                    ),
                  ),
                ),
              if (draft.custom[i].trim().isNotEmpty)
                Text(draft.custom[i].trim()),
              const SizedBox(height: 12),
            ],
            if (persistent)
              Text(
                '主机会记住这次允许，之后相同范围可能不再询问。',
                style: TextStyle(color: colors.error),
              ),
          ],
          const SizedBox(height: 18),
          FilledButton(
            onPressed: busy ? null : () => submit(row, draft, decline: decline),
            child: Text(
              busy
                  ? '提交中…'
                  : decline
                  ? '确认跳过'
                  : '确认提交',
            ),
          ),
          TextButton(
            onPressed: busy
                ? null
                : () => setState(() => confirmDecline = null),
            child: Text(decline ? '继续回答' : '返回修改'),
          ),
        ],
      );
    }

    final action = FilledButton(
      onPressed: busy || !draft.ready(step)
          ? null
          : () => last ? submit(row, draft) : move(step + 1),
      child: Text(busy ? '提交中…' : next),
    );
    final pinned =
        MediaQuery.sizeOf(context).height >= 186 &&
        MediaQuery.textScalerOf(context).scale(16) <= 32;
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Flexible(
          child: SingleChildScrollView(
            key: ValueKey((choice, step, confirm)),
            padding: EdgeInsets.fromLTRB(
              20,
              8,
              20,
              pinned && confirm == null ? 4 : 18,
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    if (rows.length > 1 && confirm == null)
                      IconButton(
                        onPressed: busy
                            ? null
                            : () => setState(() {
                                choice = null;
                                failure = null;
                              }),
                        icon: const Icon(Icons.arrow_back_rounded),
                        tooltip: '所有问题',
                      ),
                    Expanded(
                      child: Text(
                        items.length > 1
                            ? '$label  ·  ${step + 1}/${items.length}'
                            : label,
                        style: theme.textTheme.labelLarge?.copyWith(
                          color: approval ? colors.error : colors.primary,
                        ),
                      ),
                    ),
                    IconButton(
                      onPressed: () => Navigator.pop(context),
                      icon: const Icon(Icons.close_rounded),
                      tooltip: '收起问题',
                    ),
                  ],
                ),
                if (confirm != null)
                  confirmView(confirm)
                else ...[
                  if (header.isNotEmpty && header != item['title'])
                    Text(header, style: theme.textTheme.bodySmall),
                  Text(
                    item['title'] as String,
                    style: theme.textTheme.titleLarge,
                  ),
                  if (detail.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(top: 10),
                      child: Text(detail),
                    ),
                  if (multi)
                    const Padding(
                      padding: EdgeInsets.only(top: 8),
                      child: Text('可多选'),
                    ),
                  const SizedBox(height: 14),
                  for (final (i, option) in options.indexed)
                    _QuestionChoice(
                      option: option,
                      multi: multi,
                      picked: selected.contains(i),
                      choose: busy
                          ? null
                          : () => setState(() {
                              draft.skipped.remove(step);
                              if (multi) {
                                if (!selected.add(i)) selected.remove(i);
                              } else {
                                selected
                                  ..clear()
                                  ..add(i);
                                draft.custom[step] = '';
                                field.clear();
                                FocusManager.instance.primaryFocus?.unfocus();
                              }
                            }),
                    ),
                  if (!approval)
                    TextFormField(
                      key: ValueKey((choice, step)),
                      controller: field,
                      enabled: !busy,
                      minLines: 1,
                      maxLines: 5,
                      maxLength: 8192,
                      decoration: InputDecoration(
                        labelText: options.isEmpty
                            ? '你的回答'
                            : multi
                            ? '补充说明（可选）'
                            : '其他回答',
                        counterText: '',
                      ),
                      onChanged: (value) => setState(() {
                        draft.skipped.remove(step);
                        draft.custom[step] = value;
                        if (!multi && value.trim().isNotEmpty) selected.clear();
                      }),
                    ),
                  if (warning.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(top: 10),
                      child: Text(
                        warning,
                        style: TextStyle(color: colors.error),
                      ),
                    ),
                  if (!pinned) ...[const SizedBox(height: 16), action],
                  Wrap(
                    alignment: WrapAlignment.spaceBetween,
                    children: [
                      if (step > 0)
                        TextButton(
                          onPressed: busy ? null : () => move(step - 1),
                          child: const Text('上一题'),
                        ),
                      if (canSkipItem)
                        TextButton(
                          onPressed: busy
                              ? null
                              : () {
                                  FocusManager.instance.primaryFocus?.unfocus();
                                  setState(() {
                                    if (skipped) {
                                      draft.skipped.remove(step);
                                    } else {
                                      draft.skipped.add(step);
                                      if (!last) draft.index++;
                                    }
                                  });
                                },
                          child: Text(skipped ? '已跳过' : '跳过本题'),
                        ),
                      if (row['continued'] != true)
                        TextButton(
                          onPressed: busy
                              ? null
                              : () => submit(row, draft, decline: true),
                          child: Text(items.length == 1 ? '跳过' : '整组不答'),
                        ),
                    ],
                  ),
                ],
              ],
            ),
          ),
        ),
        if (pinned && confirm == null)
          Padding(
            padding: const EdgeInsets.fromLTRB(20, 8, 20, 16),
            child: action,
          ),
      ],
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.chat,
    builder: (context, _) {
      final row = current;
      if (rows.isEmpty || choice != null && row == null) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && ModalRoute.of(context)?.isCurrent == true)
            Navigator.pop(context);
        });
        return const SizedBox.shrink();
      }
      if (row == null) {
        return ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.fromLTRB(12, 20, 12, 20),
          children: [
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 14),
              child: Text(
                '等待回答',
                style: Theme.of(context).textTheme.titleLarge,
              ),
            ),
            for (final question in rows)
              ListTile(
                title: Text(
                  _questionTitle(question),
                  maxLines: 3,
                  overflow: TextOverflow.ellipsis,
                ),
                trailing: const Icon(Icons.chevron_right_rounded),
                onTap: () => setState(() => choice = question['key'] as String),
              ),
          ],
        );
      }
      return _page(context, row);
    },
  );
}

class _QuestionChoice extends StatelessWidget {
  const _QuestionChoice({
    required this.option,
    required this.multi,
    required this.picked,
    required this.choose,
  });
  final Wire option;
  final bool multi;
  final bool picked;
  final VoidCallback? choose;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context), colors = theme.colorScheme;
    final description = option['description'] as String? ?? '';
    final action = switch (option['action']) {
      'rememberApprove' => '允许并记住',
      'rememberReject' => '拒绝并记住',
      'approve' => '允许',
      'reject' => '拒绝',
      _ => '',
    };
    return Semantics(
      checked: picked,
      inMutuallyExclusiveGroup: !multi,
      button: true,
      child: Padding(
        padding: const EdgeInsets.only(bottom: 10),
        child: Material(
          color: picked ? colors.primaryContainer : colors.surfaceContainerLow,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(16),
            side: BorderSide(
              color: picked ? colors.primary : colors.outlineVariant,
            ),
          ),
          clipBehavior: Clip.antiAlias,
          child: InkWell(
            onTap: choose,
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(
                    multi
                        ? picked
                              ? Icons.check_box_rounded
                              : Icons.check_box_outline_blank_rounded
                        : picked
                        ? Icons.radio_button_checked_rounded
                        : Icons.radio_button_unchecked_rounded,
                    size: 22,
                    color: picked ? colors.primary : colors.onSurfaceVariant,
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Text(
                          option['label'] as String,
                          style: theme.textTheme.titleSmall,
                        ),
                        if (action.isNotEmpty && action != option['label'])
                          Text(
                            action,
                            style: theme.textTheme.bodySmall?.copyWith(
                              color: colors.primary,
                            ),
                          ),
                        if (description.isNotEmpty)
                          Text(description, style: theme.textTheme.bodySmall),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// 一次只有一道普通选择题时直接在时间线上作答。审批、计划和恢复的请求留在复核面板。
Wire? _inlineRequest(ChatModel chat) {
  if (chat.has('cli')) return null;
  final pending = chat.rows('questions');
  if (pending.length != 1) return null;
  final row = pending.single;
  if (row['timed'] == true || row['continued'] == true) return null;
  final items = records(row['items']);
  if (items.length != 1) return null;
  final item = items.single;
  if ((item['intent'] ?? '') != '' || item['type'] != 'single') return null;
  final options = records(item['choices']);
  return options.length >= 2 && options.length <= 6 ? row : null;
}

class _InlineAnswer extends StatefulWidget {
  const _InlineAnswer({
    super.key,
    required this.chat,
    required this.request,
    required this.onAccepted,
  });
  final ChatModel chat;
  final Wire request;
  final ValueChanged<String> onAccepted;
  @override
  State<_InlineAnswer> createState() => _InlineAnswerState();
}

class _InlineAnswerState extends State<_InlineAnswer>
    with AutomaticKeepAliveClientMixin {
  final draft = _QuestionDraft(1);
  final custom = TextEditingController();
  bool typing = false;
  bool skipping = false;
  bool sending = false;
  bool failed = false;
  @override
  bool get wantKeepAlive => true;

  @override
  void dispose() {
    custom.dispose();
    super.dispose();
  }

  bool get disabled => sending || widget.request['sending'] == true;
  Future<void> submit() async {
    final chat = widget.chat;
    final id = chat.id;
    final key = widget.request['key'];
    if (disabled ||
        _inlineRequest(chat)?['key'] != key ||
        (!skipping && !draft.ready(0)))
      return;
    final item = records(widget.request['items']).single;
    final answer = skipping
        ? ''
        : draft.picks.single.isEmpty
        ? custom.text.trim()
        : records(item['choices'])[draft.picks.single.single]['label']
              as String;
    final accepted = widget.onAccepted;
    setState(() {
      sending = true;
      failed = false;
    });
    FocusManager.instance.primaryFocus?.unfocus();
    final ok = await chat.tryAction('questionReply', {
      'key': key,
      'decline': skipping,
      'confirmed': skipping,
      'answers': skipping ? <Wire>[] : draft.answers(),
    });
    if (ok && id == chat.id) {
      if (answer.isNotEmpty) accepted(answer);
    } else if (mounted) {
      setState(() {
        sending = false;
        failed = true;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    super.build(context);
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final item = records(widget.request['items']).single;
    final options = records(item['choices']);
    final selected = draft.picks.single;
    final header = item['header'] as String? ?? '';
    final detail = item['detail'] as String? ?? '';
    return Container(
      margin: const EdgeInsets.symmetric(vertical: 10),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: colors.surface.withValues(alpha: .83),
        border: Border.all(color: colors.primary.withValues(alpha: .25)),
        borderRadius: BorderRadius.circular(21),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Icon(Icons.help_outline_rounded, size: 19, color: colors.primary),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  header.isEmpty ? '等你回答' : header,
                  style: theme.textTheme.titleSmall,
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Text(item['title'] as String, style: theme.textTheme.bodyLarge),
          if (detail.isNotEmpty) Text(detail, style: theme.textTheme.bodySmall),
          const SizedBox(height: 13),
          if (!skipping) ...[
            for (final (i, option) in options.indexed)
              _QuestionChoice(
                option: option,
                multi: false,
                picked: selected.contains(i),
                choose: disabled
                    ? null
                    : () => setState(() {
                        selected
                          ..clear()
                          ..add(i);
                        draft.custom[0] = '';
                        custom.clear();
                        typing = false;
                        FocusManager.instance.primaryFocus?.unfocus();
                      }),
              ),
            if (typing)
              TextFormField(
                autofocus: true,
                controller: custom,
                enabled: !disabled,
                minLines: 1,
                maxLines: 4,
                maxLength: 8192,
                decoration: const InputDecoration(
                  labelText: '其他回答',
                  counterText: '',
                ),
                onChanged: (value) => setState(() {
                  draft.custom[0] = value;
                  if (value.trim().isNotEmpty) selected.clear();
                }),
              )
            else
              Align(
                alignment: Alignment.centerLeft,
                child: TextButton.icon(
                  onPressed: disabled
                      ? null
                      : () => setState(() => typing = true),
                  icon: const Icon(Icons.add_rounded, size: 18),
                  label: const Text('其他回答'),
                ),
              ),
          ] else
            const Text('跳过这个问题？已填写的内容不会发送。'),
          if (failed || (widget.request['error'] ?? '') != '')
            Text('提交未确认，请核对当前对话。', style: TextStyle(color: colors.error)),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: OutlinedButton(
                  onPressed: disabled
                      ? null
                      : () => setState(() => skipping = !skipping),
                  child: Text(skipping ? '继续回答' : '跳过'),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: FilledButton(
                  onPressed: disabled || (!skipping && !draft.ready(0))
                      ? null
                      : submit,
                  child: Text(
                    disabled
                        ? '提交中…'
                        : skipping
                        ? '确认跳过'
                        : '提交',
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

/// 只在当前会话本次打开期间保留回执，用户回答不当成新一轮提问。
class _AnswerReceipt extends StatelessWidget {
  const _AnswerReceipt(this.title, this.answer);
  final String title;
  final String answer;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.symmetric(vertical: 6),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: colors.primary.withValues(alpha: .07),
        borderRadius: BorderRadius.circular(20),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.check, size: 17, color: colors.primary),
              const SizedBox(width: 6),
              Text(
                '已回答',
                style: theme.textTheme.labelLarge?.copyWith(
                  color: colors.primary,
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Text(title, style: theme.textTheme.bodySmall),
          const SizedBox(height: 4),
          SelectableText(answer),
        ],
      ),
    );
  }
}
