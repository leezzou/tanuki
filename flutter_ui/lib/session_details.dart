part of 'main.dart';

/// 汇总仅来自这次已加载的对话。没有主机用量的回复不参与 Token 统计。
class _LoadedActivity {
  final rows = <Wire>[];
  final changes = <Wire>[];
  final paths = <String>{};
  int steps = 0;
  int turns = 0;
  _LoadedActivity(List<Wire> history) {
    for (final row in history) {
      if (row['user'] == true) turns++;
      if (row['steps'] is List) {
        final items = records(row['steps']);
        steps += items.length;
        for (final item in items) {
          for (final diff in records(item['diffs'])) {
            if (diff['path'] is! String || diff['new'] is! String) continue;
            paths.add(diff['path']);
            changes.add(diff);
          }
        }
        rows.add({'steps': items, 'seq': row['seq']});
      } else if (row['text'] is String &&
          (row['text'] as String).trim().isNotEmpty) {
        rows.add(row);
      }
    }
  }
}

class _SessionDetails extends StatefulWidget {
  const _SessionDetails(this.chat, {required this.progress});
  final ChatModel chat;
  final bool progress;
  @override
  State<_SessionDetails> createState() => _SessionDetailsState();
}

class _SessionDetailsState extends State<_SessionDetails> {
  ChatModel get chat => widget.chat;
  late int tab = widget.progress && !chat.has('cli') ? 2 : 0;
  int revision = -1;
  late _LoadedActivity activity;
  final _scroll = ScrollController();
  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  Widget _empty(IconData icon, String text) {
    final colors = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 48),
      child: Column(
        children: [
          Icon(icon, size: 42, color: colors.primary.withValues(alpha: .6)),
          const SizedBox(height: 12),
          Text(text, style: TextStyle(color: colors.onSurfaceVariant)),
        ],
      ),
    );
  }

  Widget _summary() {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final cli = chat.has('cli');
    final model = chat.text('currentModel').trim();
    final host = _hostLabel(chat);
    final state = chat.text('approval').isNotEmpty
        ? '待确认'
        : !cli && chat.rows('questions').isNotEmpty
        ? (chat
                  .rows('questions')
                  .any(
                    (row) => records(
                      row['items'],
                    ).any((item) => item['intent'] == 'approval'),
                  )
              ? '待授权'
              : '待回答')
        : chat.has('running') || chat.has('sending')
        ? '执行中'
        : '';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          chat.text('title').isNotEmpty ? chat.text('title') : '新对话',
          style: theme.textTheme.titleLarge,
          maxLines: 3,
          overflow: TextOverflow.ellipsis,
        ),
        const SizedBox(height: 4),
        Text(
          [
            chat.text('agent'),
            host,
            state,
          ].where((s) => s.isNotEmpty).join(' · '),
          style: theme.textTheme.bodyMedium?.copyWith(
            color: colors.onSurfaceVariant,
          ),
        ),
        if (chat.text('cwd').isNotEmpty)
          SelectableText(chat.text('cwd'), style: theme.textTheme.bodySmall),
        Wrap(
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            if (model.isNotEmpty)
              TextButton.icon(
                onPressed: () => showModelPicker(context, chat),
                icon: const Icon(Icons.tune_rounded, size: 16),
                label: Text(
                  _modelLabel(model),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
            if (_canChoosePermission(chat)) _PermissionButton(chat),
          ],
        ),
        if (chat.has('older') || chat.has('loadingOlder'))
          Text('仅统计已加载的记录', style: theme.textTheme.bodySmall),
        Padding(
          padding: const EdgeInsets.only(bottom: 14, top: 8),
          child: Wrap(
            spacing: 18,
            runSpacing: 8,
            children: [
              for (final label in [
                '${activity.turns} 轮对话',
                if (!cli || activity.steps > 0) '${activity.steps} 次工具',
                if (!cli || activity.paths.isNotEmpty)
                  '${activity.paths.length} 个文件',
              ])
                Text(label, style: theme.textTheme.titleSmall),
            ],
          ),
        ),
        if (!cli)
          _ViewSwitch(const ['轨迹', '改动', '进度'], tab, (value) {
            if (tab == value) return;
            if (_scroll.hasClients) _scroll.jumpTo(0);
            setState(() => tab = value);
          }),
      ],
    );
  }

  Widget _item(Wire row) {
    if (row.containsKey('steps')) return _Steps(steps: row['steps']);
    final user = row['user'] == true;
    final usage = row['usage'] as Map? ?? const {};
    final caption = [
      if (user) '我' else chat.text('agent').isEmpty ? '助手' : chat.text('agent'),
      if (usage['inputTokens'] is int) '输入 ${usage['inputTokens']}',
      if (usage['outputTokens'] is int) '输出 ${usage['outputTokens']}',
      if (row['partial'] == true) '未完成',
    ].join(' · ');
    final colors = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Material(
        color: colors.surface,
        borderRadius: BorderRadius.circular(16),
        clipBehavior: Clip.antiAlias,
        child: ExpansionTile(
          shape: const Border(),
          collapsedShape: const Border(),
          leading: Icon(
            user ? Icons.person_outline_rounded : Icons.auto_awesome_outlined,
            color: user ? colors.onSurfaceVariant : colors.primary,
          ),
          title: Text(caption, style: Theme.of(context).textTheme.labelLarge),
          subtitle: Text(
            row['text'],
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
          childrenPadding: const EdgeInsets.fromLTRB(16, 4, 16, 16),
          expandedCrossAxisAlignment: CrossAxisAlignment.stretch,
          children: [SelectionArea(child: Text(row['text']))],
        ),
      ),
    );
  }

  Widget _progress() {
    final tasks = chat.rows('tasks');
    final goal = chat.text('goal');
    final done = tasks.where((task) => task['status'] == 'COMPLETED').length;
    final colors = Theme.of(context).colorScheme;
    if (goal.isEmpty && tasks.isEmpty)
      return _empty(Icons.checklist_rounded, '暂无目标和待办');
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (goal.isNotEmpty)
          _HubGroup(chat.text('goalStatus'), [
            _HubRow(
              Icons.flag_outlined,
              goal,
              null,
              detail: chat.text('goalDetail'),
            ),
          ]),
        if (tasks.isNotEmpty) ...[
          LinearProgressIndicator(
            value: done / tasks.length,
            borderRadius: BorderRadius.circular(6),
          ),
          const SizedBox(height: 10),
          _HubGroup('已完成 $done / ${tasks.length}', [
            for (final task in tasks)
              ListTile(
                leading: switch (task['status']) {
                  'COMPLETED' => Icon(
                    Icons.check_circle_rounded,
                    color: colors.primary,
                  ),
                  'IN_PROGRESS' => Icon(
                    Icons.timelapse_rounded,
                    color: colors.primary,
                  ),
                  _ => Icon(Icons.circle_outlined, color: colors.outline),
                },
                title: Text(task['text']),
                subtitle: task['status'] == 'IN_PROGRESS'
                    ? const Text('进行中')
                    : null,
              ),
          ]),
        ],
      ],
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      if (chat.revision != revision) {
        revision = chat.revision;
        activity = _LoadedActivity(chat.history);
      }
      final rows = tab == 1 ? activity.changes : activity.rows;
      final older = tab != 2 && (chat.has('older') || chat.has('loadingOlder'));
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          appBar: AppBar(
            backgroundColor: Colors.transparent,
            title: const Text('会话详情'),
          ),
          body: SafeArea(
            top: false,
            child: Center(
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 720),
                child: ListView.builder(
                  controller: _scroll,
                  padding: const EdgeInsets.fromLTRB(16, 6, 16, 40),
                  itemCount:
                      1 +
                      (older ? 1 : 0) +
                      (tab == 2 || rows.isEmpty ? 1 : rows.length),
                  itemBuilder: (context, index) {
                    if (index == 0) return _summary();
                    if (older && index == 1)
                      return TextButton.icon(
                        onPressed: chat.has('loadingOlder')
                            ? null
                            : () => chat.action('older'),
                        icon: const Icon(Icons.history_rounded, size: 16),
                        label: Text(
                          chat.has('loadingOlder') ? '正在加载' : '加载更早记录',
                        ),
                      );
                    if (tab == 2) return _progress();
                    if (rows.isEmpty)
                      return tab == 1
                          ? _empty(Icons.difference_outlined, '暂无文件改动')
                          : _empty(Icons.timeline_rounded, '暂无对话记录');
                    final row = rows[index - (older ? 2 : 1)];
                    return KeyedSubtree(
                      key: ValueKey((revision, tab, index)),
                      child: tab == 1
                          ? Padding(
                              padding: const EdgeInsets.symmetric(vertical: 4),
                              child: Material(
                                color: Theme.of(context).colorScheme.surface,
                                borderRadius: BorderRadius.circular(16),
                                clipBehavior: Clip.antiAlias,
                                child: _ChangeTile(row),
                              ),
                            )
                          : _item(row),
                    );
                  },
                ),
              ),
            ),
          ),
        ),
      );
    },
  );
}
