part of 'main.dart';

/// 按最近一次用户消息划分，时间只来自确实存在的记录，Token 只属于选中的这次模型输出。
class _ReplyFacts {
  _ReplyFacts(this.row, this.prompt, this.latest, this.steps);
  final Wire row;
  final Wire? prompt;
  final bool latest;
  final List<Wire> steps;

  static _ReplyFacts? forSeq(ChatModel chat, int seq) {
    final rows = chat.history;
    final i = rows.lastIndexWhere(
      (r) => r['seq'] == seq && r['text'] is String && r['user'] != true,
    );
    if (i < 0) return null;
    final p = rows.lastIndexWhere((r) => r['user'] == true, i);
    return _ReplyFacts(
      rows[i],
      p < 0 ? null : rows[p],
      i == rows.lastIndexWhere((r) => r['text'] is String),
      p < 0
          ? const []
          : [
              for (int index = p + 1; index < i; index++)
                ...records(rows[index]['steps']),
            ],
    );
  }

  String get time {
    final start = prompt?['time'];
    final end = row['time'];
    if (start is! int || end is! int || start <= 0 || end <= start) return '';
    final ms = end - start;
    if (ms < 100) return '不足 0.1 秒';
    if (ms < 60000) return '${(ms / 1000).toStringAsFixed(1)} 秒';
    return '${ms ~/ 60000} 分 ${ms ~/ 1000 % 60} 秒';
  }

  String get caption => [
    if (row['interrupted'] == true) '已中断',
    if (time.isNotEmpty) time,
    if (steps.isNotEmpty) '${steps.length} 次工具',
  ].join(' · ');

  bool get retry {
    final text = prompt?['text'];
    return latest &&
        prompt?['textOnly'] != false &&
        text is String &&
        text.trim().isNotEmpty &&
        text.length <= ChatModel.maxLength;
  }
}

class _ReplyMenu extends StatelessWidget {
  const _ReplyMenu(this.chat, this.facts);
  final ChatModel chat;
  final _ReplyFacts facts;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final usage = facts.row['usage'] as Map? ?? const {};
    final busy =
        chat.has('sending') ||
        chat.has('running') ||
        chat.waitingToSend ||
        chat.has('loading') ||
        chat.has('stopping') ||
        chat.has('creating');
    final available =
        facts.row['partial'] != true &&
        !busy &&
        (!chat.has('cli') || chat.has('live'));
    final length = (facts.row['text'] as String).length;
    Widget action(String value, IconData icon, String title) => ListTile(
      title: Text(title),
      leading: Icon(icon, color: theme.colorScheme.onSurface),
      onTap: () => Navigator.of(context).pop(value),
    );
    Widget detail(String name, String value) => Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 5),
      child: Row(
        children: [
          Expanded(child: Text(name, style: theme.textTheme.bodySmall)),
          const SizedBox(width: 8),
          Flexible(
            child: Text(
              value,
              textAlign: TextAlign.end,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
    return SafeArea(
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(12, 0, 12, 16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 0, 16, 10),
              child: Text('回答操作', style: theme.textTheme.titleLarge),
            ),
            if (available && facts.retry)
              action('retryReply', Icons.replay_rounded, '重新回答'),
            if (available && (!chat.has('cli') || length <= 30000))
              action('forkReply', Icons.account_tree_outlined, '从这里继续'),
            if (length <= 64000)
              action('shareReply', Icons.ios_share_rounded, '分享文字'),
            if (busy)
              const Padding(
                padding: EdgeInsets.all(16),
                child: Text('回复结束后可重答或创建分支'),
              ),
            if (facts.caption.isNotEmpty || usage.isNotEmpty) ...[
              const Divider(height: 24),
              if (facts.row['interrupted'] == true) detail('状态', '已中断'),
              if (facts.time.isNotEmpty) detail('从提问到此回复', facts.time),
              for (final (key, label) in [
                ('inputTokens', '输入 Token'),
                ('outputTokens', '输出 Token'),
                ('cacheReadTokens', '缓存命中 Token'),
                ('reasoningTokens', '推理 Token'),
              ])
                if (usage[key] is int) detail(label, usage[key].toString()),
              if (facts.steps.isNotEmpty)
                ExpansionTile(
                  title: Text('工具记录 · ${facts.steps.length}'),
                  shape: const Border(),
                  collapsedShape: const Border(),
                  children: [
                    for (final step in facts.steps)
                      detail(
                        step['name'] as String? ?? '工具',
                        switch (step['status']) {
                          'FAILED' => '失败',
                          'SUCCESS' => '已完成',
                          'RUNNING' => '进行中',
                          'CANCELLED' => '已中断',
                          _ => '状态未知',
                        },
                      ),
                  ],
                ),
            ],
          ],
        ),
      ),
    );
  }
}

Future<void> _showReplyMenu(
  BuildContext context,
  ChatModel chat,
  int seq,
) async {
  final id = chat.id;
  final ticket = chat.modelTicket;
  final facts = _ReplyFacts.forSeq(chat, seq);
  if (facts == null) return;
  FocusManager.instance.primaryFocus?.unfocus();
  final method = await showModalBottomSheet<String>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    showDragHandle: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (_) => _ReplyMenu(chat, facts),
  );
  if (!context.mounted ||
      method == null ||
      chat.id != id ||
      (method != 'shareReply' && chat.modelTicket != ticket))
    return;
  await _performReply(context, chat, seq, method);
}

Future<void> _performReply(
  BuildContext context,
  ChatModel chat,
  int seq,
  String method,
) async {
  final id = chat.id;
  if (_ReplyFacts.forSeq(chat, seq) == null) return;
  if (method != 'shareReply') {
    final ticket = chat.modelTicket;
    if (chat.modelSwitch != null) return;
    if (chat.needsModel) {
      await showModelPicker(context, chat);
      return;
    }
    final retry = method == 'retryReply';
    final confirmed = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        title: Text(retry ? '重新回答？' : '从这条回复继续？'),
        scrollable: true,
        content: Text(
          retry
              ? '保留原回答，向当前对话重新发送上一条文字。可能再次执行任务并产生费用。'
              : chat.has('cli')
              ? '新对话会带上截至这里的近期文字，最多 3 万字。原对话和草稿保留。'
              : '将创建一条截至这里的 DSH 分支。原对话和草稿保留。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(retry ? '重新发送' : '新建分支'),
          ),
        ],
      ),
    );
    if (confirmed != true ||
        !context.mounted ||
        chat.id != id ||
        chat.modelTicket != ticket ||
        chat.modelSwitch != null)
      return;
  }
  try {
    final notice = await chat.query(method, {'seq': seq});
    if (notice is String && notice.isNotEmpty) chat.message(notice);
  } on PlatformException catch (error) {
    if (chat.id == id) chat.reportActionError(error);
  } on MissingPluginException {
    if (chat.id == id) chat.message('没有连接 Android 宿主');
  }
}
