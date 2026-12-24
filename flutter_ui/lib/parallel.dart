part of 'main.dart';

class PeerPage extends StatefulWidget {
  const PeerPage({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<PeerPage> createState() => _PeerPageState();
}

String _participant(Wire row) {
  final program = (row['name'] ?? row['cwd'] ?? 'Agent') as String;
  final title = row['title'] as String? ?? '';
  final name = title.isEmpty || title == program
      ? program
      : '$program · $title';
  final ordinal = row['ordinal'] as int? ?? 0;
  return ordinal > 0 ? '$name #$ordinal' : name;
}

class _PeerPageState extends State<PeerPage> {
  ChatModel get chat => widget.chat;
  final prompt = TextEditingController();
  final roles = <String, TextEditingController>{};
  final chosen = <String, String>{};
  String? leader, roundId;
  bool split = false, sending = false, stale = false;
  bool confirming = false;
  (String, bool, bool) get _host =>
      (chat.text('host'), chat.has('remote'), chat.has('sshOnly'));
  late final (String, bool, bool) origin;
  late List<Wire> history;
  late List<Wire> sessions;
  late int revision;
  late String token;

  @override
  void initState() {
    super.initState();
    origin = _host;
    sessions = chat.sessions;
    revision = chat.number('parallelRevision');
    token = chat.text('parallelToken');
    history = chat.rows('parallelRounds');
    roundId = history.firstOrNull?['id'] as String?;
    chat.addListener(_observe);
  }

  @override
  void dispose() {
    chat.removeListener(_observe);
    prompt.dispose();
    for (final c in roles.values) {
      c.dispose();
    }
    super.dispose();
  }

  // 只在成员列表或协作状态变化时刷新，聊天正文逐字到达时不重建表单。
  void _observe() {
    if (!mounted || stale) return;
    if (_host != origin) {
      setState(() => stale = true);
      return;
    }
    final nextRevision = chat.number('parallelRevision');
    final nextToken = chat.text('parallelToken');
    if (identical(sessions, chat.sessions) &&
        revision == nextRevision &&
        token == nextToken)
      return;
    setState(() {
      sessions = chat.sessions;
      final oldToken = token;
      token = nextToken;
      revision = nextRevision;
      history = chat.rows('parallelRounds');
      if (token != oldToken) {
        roundId = history.firstOrNull?['id'] as String?;
        chosen.clear();
        leader = null;
      } else if (roundId != null && !history.any((r) => r['id'] == roundId)) {
        roundId = history.firstOrNull?['id'] as String?;
      }
      final available = _available;
      chosen.removeWhere((id, key) => available[id] != key);
      if (!available.containsKey(leader)) leader = null;
    });
  }

  List<Wire> get _active => sessions
      .where((s) => s['external'] == true && s['archived'] != true)
      .toList();
  Map<String, String> get _available => {
    for (final s in _active)
      if (s['live'] == true && s['running'] != true && s['pending'] != true)
        s['id'] as String: s['connection'] as String? ?? '',
  };

  String _label(String id) {
    final row = sessions.firstWhere((s) => s['id'] == id);
    final label = _participant(row);
    final matches = sessions
        .where(
          (s) =>
              s['external'] == true &&
              s['archived'] != true &&
              _participant(s) == label,
        )
        .toList();
    return matches.length < 2 ? label : '$label #${matches.indexOf(row) + 1}';
  }

  String _preview(Wire row) {
    if (row['pending'] == true) return '等待授权';
    if (row['running'] == true) return '执行中';
    if (row['loading'] == true) return '连接中';
    if (row['live'] != true)
      return (row['error'] as String?)?.isNotEmpty == true
          ? row['error'] as String
          : '未就绪';
    final preview = (row['preview'] as String? ?? '')
        .replaceAll(RegExp(r'\*\*|\x60+'), '')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
    final model = row['model'] as String? ?? '';
    return model.isNotEmpty
        ? _modelLabel(model)
        : preview.isEmpty
        ? '空闲'
        : preview;
  }

  Future<void> _summarizer(Map<String, String> available) async {
    final labels = {for (final id in available.keys) id: _label(id)};
    final models = {
      for (final row in _active) row['id']: row['model'] as String? ?? '',
    };
    final selected = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 6),
            child: Text('谁来汇总？', style: Theme.of(ctx).textTheme.titleMedium),
          ),
          ListTile(
            leading: const Icon(Icons.block_outlined),
            title: const Text('不汇总'),
            onTap: () => Navigator.pop(ctx, ''),
          ),
          for (final id in available.keys)
            ListTile(
              leading: const Icon(Icons.person_outline_rounded),
              title: Text(labels[id]!),
              subtitle: Text(
                [
                  chosen.containsKey(id) ? '作答后汇总' : '仅负责汇总',
                  if (models[id]?.isNotEmpty == true) _modelLabel(models[id]!),
                ].join(' · '),
              ),
              trailing: id == leader ? const Icon(Icons.check_rounded) : null,
              onTap: () => Navigator.pop(ctx, id),
            ),
        ],
      ),
    );
    if (!mounted || selected == null) return;
    if (selected.isNotEmpty && _available[selected] != available[selected]) {
      chat.message('成员连接已变化，请重新选择');
      return;
    }
    setState(() => leader = selected.isEmpty ? null : selected);
  }

  Future<void> _send() async {
    final task = prompt.text.trim();
    if (sending || task.isEmpty || chosen.isEmpty) return;
    final expected = token;
    final current = chat.id;
    final targets = _available.keys.where(chosen.containsKey).toList();
    final reporter = leader;
    final assignments = <String, String>{
      if (split)
        for (final id in targets) id: roles[id]?.text.trim() ?? '',
    };
    if (assignments.values.any((v) => v.isEmpty)) {
      chat.message('请为每位成员填写分工');
      return;
    }
    if (assignments.values.any((v) => v.length > 1000)) {
      chat.message('每位成员的分工最多 1000 字');
      return;
    }
    if (task.length >
        (reporter != null
            ? 12000
            : split
            ? 62900
            : 64000)) {
      chat.message(reporter != null ? '自动汇总时共同任务最多 12000 字' : '任务太长，请缩短后重试');
      return;
    }
    final markers = {
      ...chosen,
      if (reporter != null) reporter: _available[reporter],
    };
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      sending = true;
      confirming = reporter != null;
    });
    try {
      if (reporter != null) {
        final names = targets.map(_label).join('、');
        final model =
            sessions.firstWhere((s) => s['id'] == reporter)['model']
                as String? ??
            '';
        final recipient = [
          _label(reporter),
          if (model.isNotEmpty) model,
        ].join(' · ');
        final ok = await showDialog<bool>(
          context: context,
          animationStyle: panelMotion(context),
          builder: (ctx) => AlertDialog(
            scrollable: true,
            title: const Text('确认自动汇总？'),
            content: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('${_hostLabel(chat)} · $names'),
                const SizedBox(height: 12),
                Text('将任务、成功成员的分工和回复（每人最多 6000 字）发给「$recipient」，保留在其原对话中。'),
                const SizedBox(height: 8),
                const Text('不转发工具记录和失败回复。成员沿用各自的历史、目录和权限。'),
              ],
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('取消'),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: const Text('确认并发送'),
              ),
            ],
          ),
        );
        if (!mounted || ok != true) return;
        setState(() => confirming = false);
      }
      if (stale ||
          token != expected ||
          chat.id != current ||
          markers.entries.any((e) => _available[e.key] != e.value)) {
        chat.message('成员或对话已变化，请重新选择');
        return;
      }
      final ok = await chat.tryAction('parallel', {
        'token': expected,
        'targets': targets,
        'text': task,
        'mode': split ? 'split' : 'independent',
        'connections': markers,
        'assignments': assignments,
        'shareResults': reporter != null,
        if (reporter != null) 'summaryBy': reporter,
      });
      if (!mounted || !ok) return;
      prompt.clear();
      for (final c in roles.values) {
        c.clear();
      }
      chosen.clear();
      leader = null;
      FocusManager.instance.primaryFocus?.unfocus();
    } finally {
      if (mounted)
        setState(() {
          sending = false;
          confirming = false;
        });
    }
  }

  Future<void> _history() async {
    final next = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        children: [
          const Padding(
            padding: EdgeInsets.fromLTRB(20, 0, 20, 10),
            child: Text('本次连接的最近四轮'),
          ),
          for (final round in history)
            ListTile(
              leading: Icon(
                round['active'] == true
                    ? Icons.timelapse_rounded
                    : Icons.history_rounded,
              ),
              title: Text(
                round['task'] as String,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
              subtitle: Text(round['active'] == true ? '执行中' : '已结束'),
              onTap: () => Navigator.pop(ctx, round['id']),
            ),
        ],
      ),
    );
    if (mounted && history.any((r) => r['id'] == next))
      setState(() => roundId = next);
  }

  Widget _member(Wire row, Map<String, String> available) {
    final id = row['id'] as String;
    final selected = chosen.containsKey(id);
    final label = _label(id);
    void toggle(bool? value) => setState(() {
      if (value == true) {
        chosen[id] = available[id]!;
      } else {
        chosen.remove(id);
      }
    });
    return Column(
      key: ValueKey(id),
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Checkbox(
              value: selected,
              onChanged: available.containsKey(id) ? toggle : null,
            ),
            Expanded(
              child: InkWell(
                onTap: available.containsKey(id)
                    ? () => toggle(!selected)
                    : null,
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 10),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        label,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.titleSmall,
                      ),
                      Text(
                        _preview(row),
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                    ],
                  ),
                ),
              ),
            ),
            IconButton(
              tooltip: '打开对话',
              onPressed: () => _openPeer(context, chat, id),
              icon: const Icon(Icons.chevron_right_rounded),
            ),
          ],
        ),
        if (split && selected)
          Padding(
            padding: const EdgeInsets.fromLTRB(14, 2, 14, 14),
            child: TextField(
              controller: roles.putIfAbsent(id, () => TextEditingController()),
              maxLines: 3,
              minLines: 1,
              decoration: InputDecoration(
                labelText: '$label 的分工',
                hintText: '仅发送给该成员',
                isDense: true,
              ),
            ),
          ),
      ],
    );
  }

  Widget _mode(bool divide) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final selected = split == divide;
    final narrow = MediaQuery.sizeOf(context).width < 300;
    return Expanded(
      child: Semantics(
        button: true,
        selected: selected,
        child: Pressable(
          child: Material(
            color: selected
                ? colors.primaryContainer
                : colors.surface.withValues(alpha: .78),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(18),
              side: BorderSide(
                color: selected
                    ? colors.primary.withValues(alpha: .5)
                    : colors.outlineVariant.withValues(alpha: .4),
              ),
            ),
            clipBehavior: Clip.antiAlias,
            animationDuration: MediaQuery.disableAnimationsOf(context)
                ? Duration.zero
                : const Duration(milliseconds: 160),
            child: InkWell(
              onTap: () => setState(() => split = divide),
              child: Padding(
                padding: EdgeInsets.all(narrow ? 9 : 13),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Icon(
                          divide
                              ? Icons.call_split_rounded
                              : Icons.forum_outlined,
                          size: 21,
                          color: selected
                              ? colors.onPrimaryContainer
                              : colors.onSurfaceVariant,
                        ),
                        if (selected)
                          Icon(
                            Icons.check_circle_rounded,
                            color: colors.primary,
                            size: 17,
                          ),
                      ],
                    ),
                    const SizedBox(height: 7),
                    Text(
                      divide ? '分工做' : '独立作答',
                      style: theme.textTheme.titleSmall?.copyWith(
                        color: selected
                            ? colors.onPrimaryContainer
                            : colors.onSurface,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    if (!narrow)
                      Text(
                        divide ? '按人分配任务' : '同题独立回答',
                        style: theme.textTheme.bodySmall,
                      ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _compose() {
    final active = _active;
    final available = _available;
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final all = available.isNotEmpty && available.length == chosen.length;
    void add() => chooseAgent(context, chat, forParallel: true);
    if (active.isEmpty)
      return SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(22, 44, 22, 20),
        child: Column(
          children: [
            CircleAvatar(
              radius: 32,
              backgroundColor: colors.primaryContainer,
              child: const Icon(Icons.groups_outlined, size: 32),
            ),
            const SizedBox(height: 20),
            Text('先添加一位成员', style: theme.textTheme.titleLarge),
            const SizedBox(height: 10),
            Text(
              '在「${_hostLabel(chat)}」启动一个外部 Agent，再添加其他成员。已有对话可从对话列表恢复。',
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 20),
            FilledButton.icon(
              onPressed: add,
              icon: const Icon(Icons.add),
              label: const Text('添加第一个 Agent'),
            ),
            TextButton(
              onPressed: () => showAccounts(context, chat),
              child: const Text('登录 / API Key'),
            ),
          ],
        ),
      );
    return AbsorbPointer(
      absorbing: sending,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: SingleChildScrollView(
              padding: const EdgeInsets.fromLTRB(16, 6, 16, 8),
              keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  TextField(
                    controller: prompt,
                    minLines: 2,
                    maxLines: 5,
                    onChanged: (_) => setState(() {}),
                    decoration: InputDecoration(
                      labelText: split ? '共同目标' : '任务',
                      hintText: '这次希望完成什么？',
                      filled: true,
                      fillColor: colors.surface,
                    ),
                  ),
                  const SizedBox(height: 12),
                  Row(
                    children: [
                      _mode(false),
                      const SizedBox(width: 10),
                      _mode(true),
                    ],
                  ),
                  const SizedBox(height: 4),
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          '${_hostLabel(chat)} · ${available.length} 个空闲',
                          style: theme.textTheme.labelLarge,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      TextButton(
                        onPressed: available.isEmpty
                            ? null
                            : () => setState(() {
                                chosen.clear();
                                if (!all) chosen.addAll(available);
                              }),
                        child: Text(all ? '取消全选' : '全选空闲'),
                      ),
                    ],
                  ),
                  _HubGroup('', [
                    for (final row in active) _member(row, available),
                  ]),
                  if (active.length < 5)
                    OutlinedButton.icon(
                      onPressed: add,
                      icon: const Icon(Icons.person_add_alt_1_outlined),
                      label: const Text('添加成员'),
                    ),
                  const SizedBox(height: 12),
                  _HubGroup('', [
                    _HubRow(
                      Icons.summarize_outlined,
                      '自动汇总',
                      available.isEmpty ? null : () => _summarizer(available),
                      detail: leader == null ? '关闭 · 各自保留结果' : _label(leader!),
                    ),
                  ]),
                  Text(
                    '仅分发本轮任务。成员沿用各自的历史、工作目录和权限。',
                    style: theme.textTheme.bodySmall,
                  ),
                ],
              ),
            ),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 5, 16, 10),
            child: Pressable(
              child: FilledButton(
                onPressed:
                    sending || chosen.isEmpty || prompt.text.trim().isEmpty
                    ? null
                    : _send,
                child: Text(
                  confirming
                      ? '等待确认'
                      : sending
                      ? '正在分发…'
                      : '发送给 ${chosen.length} 个 Agent',
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final round = history.where((r) => r['id'] == roundId).firstOrNull;
    final active = history.where((r) => r['active'] == true).firstOrNull;
    return _StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          centerTitle: true,
          backgroundColor: Colors.transparent,
          surfaceTintColor: Colors.transparent,
          title: const Text('并行协作'),
          actions: [
            if (!stale && history.isNotEmpty)
              IconButton(
                tooltip: '最近协作',
                onPressed: _history,
                icon: const Icon(Icons.history_rounded),
              ),
          ],
        ),
        body: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: stale
                ? const Padding(
                    padding: EdgeInsets.all(24),
                    child: Text('主机已切换，请重新打开并行协作。'),
                  )
                : round == null
                ? _compose()
                : _RoundBoard(
                    key: ValueKey(round['id']),
                    chat: chat,
                    round: round,
                    next: active == null || round['id'] != active['id']
                        ? () =>
                              setState(() => roundId = active?['id'] as String?)
                        : null,
                    hasActive: active != null,
                  ),
          ),
        ),
      ),
    );
  }
}

Future<void> _openPeer(BuildContext context, ChatModel chat, String id) async {
  final nav = Navigator.of(context);
  if (await chat.tryAction('select', {'target': id}) && nav.mounted) {
    nav.popUntil((r) => r.isFirst);
  }
}

class _RoundBoard extends StatelessWidget {
  const _RoundBoard({
    super.key,
    required this.chat,
    required this.round,
    required this.next,
    required this.hasActive,
  });
  final ChatModel chat;
  final Wire round;
  final VoidCallback? next;
  final bool hasActive;

  Widget _result(BuildContext context, Wire row, {bool summary = false}) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final result = row['answer'] as String? ?? '';
    final role = row['assignment'] as String? ?? '';
    final state = row['state'];
    final model = row['model'] as String? ?? '';
    final expandable =
        result.length > 65 || result.contains('\n') || row['clipped'] == true;
    final info = switch (state) {
      'done' => '已完成',
      'running' => row['tool'] == true ? '使用工具中' : '执行中',
      'waiting' => '等待成员',
      'changed' => '连接或对话已变更',
      'empty' => '未返回正文',
      'skipped' => '已跳过',
      'stopping' => '正在停止',
      'cancelled' => '已停止',
      'cancelFailed' => '停止失败，请在原对话中重试',
      _ => '未完成，请检查原对话',
    };
    final paint = state == 'done' || state == 'running'
        ? colors.primary
        : state == 'error' || state == 'cancelFailed'
        ? colors.error
        : colors.onSurfaceVariant;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 12, 8, 14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      _participant(row),
                      style: theme.textTheme.titleSmall,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                    ),
                    Text(
                      model.isEmpty ? info : '$info · ${_modelLabel(model)}',
                      style: theme.textTheme.bodySmall?.copyWith(color: paint),
                    ),
                  ],
                ),
              ),
              if (chat.sessions.any((s) => s['id'] == row['id']))
                IconButton(
                  tooltip: '打开原对话',
                  onPressed: () =>
                      _openPeer(context, chat, row['id'] as String),
                  icon: const Icon(Icons.arrow_outward_rounded, size: 19),
                ),
            ],
          ),
          if (role.isNotEmpty) Text(role, style: theme.textTheme.bodySmall),
          if (result.isNotEmpty) ...[
            const SizedBox(height: 8),
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    result,
                    maxLines: expandable ? (summary ? 9 : 4) : null,
                    overflow: expandable ? TextOverflow.ellipsis : null,
                  ),
                  if (expandable)
                    TextButton(
                      onPressed: () => showModalBottomSheet<void>(
                        context: context,
                        showDragHandle: true,
                        isScrollControlled: true,
                        sheetAnimationStyle: panelMotion(context),
                        builder: (ctx) => ConstrainedBox(
                          constraints: BoxConstraints(
                            maxHeight: MediaQuery.sizeOf(ctx).height * .72,
                          ),
                          child: SingleChildScrollView(
                            padding: const EdgeInsets.fromLTRB(20, 0, 20, 24),
                            child: SelectableText(result),
                          ),
                        ),
                      ),
                      child: Text(
                        row['clipped'] == true ? '查看前 6000 字' : '展开回复',
                      ),
                    ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final members = records(round['members']);
    final summary = (round['summary'] as Map?)?.cast<String, dynamic>();
    final complete = members
        .where((m) => !['running', 'stopping'].contains(m['state']))
        .length;
    final running = round['active'] == true;
    return ListView(
      padding: const EdgeInsets.fromLTRB(16, 6, 16, 20),
      children: [
        Text(
          round['task'] as String,
          style: Theme.of(context).textTheme.titleLarge,
          maxLines: 4,
          overflow: TextOverflow.ellipsis,
        ),
        Wrap(
          alignment: WrapAlignment.spaceBetween,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Text(
              '${round['mode'] == 'split' ? '分工做' : '独立作答'} · $complete/${members.length} 已结束',
            ),
            if (running)
              TextButton.icon(
                onPressed: round['stopped'] == true
                    ? null
                    : () =>
                          chat.action('parallelStop', {'roundId': round['id']}),
                icon: const Icon(Icons.stop_circle_outlined, size: 18),
                label: Text(round['stopped'] == true ? '正在停止' : '停止本轮'),
              ),
            if (next != null)
              TextButton.icon(
                onPressed: next,
                icon: const Icon(Icons.add_rounded),
                label: Text(hasActive ? '回到当前轮' : '新一轮'),
              ),
          ],
        ),
        if (members.isNotEmpty)
          LinearProgressIndicator(
            value: complete / members.length,
            borderRadius: BorderRadius.circular(3),
          ),
        const SizedBox(height: 16),
        if (summary != null)
          _HubGroup('汇总', [_result(context, summary, summary: true)]),
        _HubGroup('成员结果', [for (final row in members) _result(context, row)]),
        Text(
          '最近四轮保留到本次连接结束，原对话可在对话列表查看。',
          style: Theme.of(context).textTheme.bodySmall,
        ),
      ],
    );
  }
}
