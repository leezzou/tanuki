part of 'main.dart';

bool _isOpenAgent(Wire row) =>
    row['external'] == true &&
    row['archived'] != true &&
    (row['live'] == true || row['loading'] == true || row['running'] == true);

List<Wire> _openAgents(ChatModel chat) {
  final rows = chat.sessions.where(_isOpenAgent);
  return [
    ...rows.where((row) => row['id'] == chat.id),
    ...rows.where((row) => row['id'] != chat.id),
  ];
}

Wire? _currentAgent(ChatModel chat) => chat.sessions
    .where((row) => row['id'] == chat.id && _isOpenAgent(row))
    .firstOrNull;

// cwd 是工作目录，可能是 /workspaces 或电脑路径。关闭确认只使用助手身份。
String _programLabel(Wire item) {
  final id = item['program'];
  if (id is String && id.isNotEmpty) return _sourceName(id);
  final label = item['agent'];
  return label is String && label.trim().isNotEmpty ? label : 'Agent';
}

/// 对话、登录和引擎页共用同一组进程状态。标题可以重复，操作只绑定连接标识。
class _RunningAgents extends StatelessWidget {
  const _RunningAgents(this.chat, {this.filter});
  final ChatModel chat;
  final String? filter;

  @override
  Widget build(BuildContext context) {
    final rows = _openAgents(
      chat,
    ).where((row) => filter == null || row['program'] == filter).toList();
    if (rows.isEmpty) return const SizedBox.shrink();
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Material(
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
        color: colors.surfaceContainerLow,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(12, 4, 6, 6),
          child: Column(
            children: [
              Row(
                children: [
                  Expanded(
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 8),
                      child: Text(
                        '已打开 · ${rows.length}',
                        style: theme.textTheme.labelLarge?.copyWith(
                          color: colors.onSurfaceVariant,
                        ),
                      ),
                    ),
                  ),
                  if (rows.length > 1 && filter == null)
                    TextButton(
                      onPressed: () =>
                          _confirmAgentClose(context, chat, rows, group: true),
                      child: const Text('关闭全部'),
                    ),
                ],
              ),
              for (final item in rows)
                Row(
                  children: [
                    _AgentMark(item['program'] as String? ?? ''),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            [
                              _programLabel(item),
                              if (item['id'] == chat.id) '当前',
                              if (item['loading'] == true)
                                '连接中'
                              else if (item['running'] == true)
                                '回复中',
                            ].join(' · '),
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            style: theme.textTheme.titleSmall,
                          ),
                          if (item['title'] != null &&
                              item['title'] != _programLabel(item))
                            Text(
                              item['title'] as String,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: theme.textTheme.bodySmall?.copyWith(
                                color: colors.onSurfaceVariant,
                              ),
                            ),
                        ],
                      ),
                    ),
                    Tooltip(
                      message: '关闭 ${_programLabel(item)}',
                      child: TextButton(
                        onPressed: () => closeExternal(context, chat, item),
                        child: const Text('关闭'),
                      ),
                    ),
                  ],
                ),
            ],
          ),
        ),
      ),
    );
  }
}

Future<void> closeExternal(BuildContext context, ChatModel chat, Wire item) =>
    _confirmAgentClose(context, chat, [item]);

Future<void> _confirmAgentClose(
  BuildContext context,
  ChatModel chat,
  List<Wire> items, {
  bool group = false,
}) async {
  if (items.isEmpty || chat.has('relayOnly')) return;
  final first = items.first;
  final deleting = !group && first['archived'] == true;
  final scope = chat.text('agentScope');
  final origin = (
    chat.id,
    scope,
    chat.text('host'),
    chat.has('remote'),
    chat.has('sshOnly'),
  );
  final expected = {
    for (final row in items)
      row['id'] as String: row['connection'] as String? ?? '',
  };
  final answering = items.any((row) => row['running'] == true);
  final confirmed = await showDialog<bool>(
    context: context,
    animationStyle: panelMotion(context),
    builder: (ctx) => AlertDialog(
      scrollable: true,
      title: Text(
        deleting
            ? '删除归档？'
            : group
            ? '关闭 ${items.length} 个 Agent？'
            : '关闭 ${_programLabel(first)}？',
      ),
      content: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          for (final row in items)
            if (group || deleting || row['title'] != _programLabel(row))
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Text(
                  [
                    if (group) _programLabel(row),
                    if (!group || row['title'] != _programLabel(row))
                      row['title'],
                    if (deleting && row['draftHint'] != null)
                      '草稿 · ${row['draftHint']}',
                    if (group && row['running'] == true) '回复中',
                  ].join(' · '),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: Theme.of(ctx).textTheme.titleSmall,
                ),
              ),
          Text(
            deleting
                ? '删除后无法恢复对话记录。主机上的文件会保留。'
                : answering
                ? '当前回复会中断。已显示的内容和草稿会保留，可从对话列表继续。'
                : '关闭后保留对话和草稿，可从对话列表继续。',
          ),
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('取消'),
        ),
        FilledButton(
          style: deleting
              ? FilledButton.styleFrom(
                  backgroundColor: Theme.of(ctx).colorScheme.error,
                )
              : null,
          onPressed: () => Navigator.pop(ctx, true),
          child: Text(deleting ? '彻底删除' : '确认关闭'),
        ),
      ],
    ),
  );
  if (confirmed != true ||
      !context.mounted ||
      origin !=
          (
            chat.id,
            chat.text('agentScope'),
            chat.text('host'),
            chat.has('remote'),
            chat.has('sshOnly'),
          ))
    return;
  if ((group && _openAgents(chat).length != items.length) ||
      !items.every(
        (item) => chat.sessions.any(
          (now) =>
              now['external'] == true &&
              now['id'] == item['id'] &&
              now['connection'] == item['connection'] &&
              now['archived'] == item['archived'] &&
              (!group || _isOpenAgent(now)),
        ),
      )) {
    chat.message('会话已变化，请重新确认');
    return;
  }
  await chat.action(
    deleting
        ? 'closeAgent'
        : group
        ? 'archiveAgents'
        : 'archiveAgent',
    {
      'scope': scope,
      if (group)
        'connections': expected
      else ...{
        'target': first['id'],
        'connection': expected[first['id']],
      },
    },
  );
}

bool _hasUpgrade(Wire row) =>
    row['state'] == 'INSTALLED' &&
    row['targetVersion'] is String &&
    row['version'] is String &&
    row['version'] != row['targetVersion'];

String _managedVersion(Wire row) {
  final version = row['version'];
  if (version == null) return '已安装';
  if (row['updated'] == true) return '已更新 · $version';
  if (_hasUpgrade(row)) return '$version → ${row['targetVersion']}';
  return switch (row['source']) {
    'OFFLINE' => '$version · 未能检查更新',
    'ONLINE' => '$version · 已是最新',
    _ => '$version',
  };
}
