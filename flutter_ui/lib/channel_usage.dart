part of 'main.dart';

// 固定本机目录代次。切回同一台手机或同名渠道，也不能复活旧菜单。
typedef _UsageOwner = ({String scope, int version, int request});

_UsageOwner? _localUsageOwner(ChatModel chat, int request) {
  final scope = chat.text('agentScope');
  if (_computerSession(chat) || chat.desktop.isNotEmpty || scope.trim().isEmpty)
    return null;
  return (
    scope: scope,
    version: chat.number('channelRevision'),
    request: request,
  );
}

String _usageName(Object? raw, String fallback) {
  final name = _inboxText(raw);
  return name.isEmpty || name.contains('://') ? fallback : name;
}

PopupMenuItem<String>? _usageEntry(
  BuildContext context,
  ChatModel chat,
  ValueNotifier<_UsageOwner?> source,
  Wire row,
) {
  final open = _usageAction(context, chat, source, row);
  return open == null
      ? null
      : PopupMenuItem<String>(onTap: open, child: const Text('用量与健康'));
}

VoidCallback? _usageAction(
  BuildContext context,
  ChatModel chat,
  ValueNotifier<_UsageOwner?> source,
  Wire row,
) {
  final owner = source.value;
  if (owner == null || row['usageAvailable'] != true) return null;
  final id = row['id'], revision = row['revision'], edit = row['editRevision'];
  if ([id, revision, edit].any((v) => v is! String || v.trim().isEmpty))
    return null;
  final session = chat.id;
  bool current() =>
      context.mounted &&
      session == chat.id &&
      source.value == owner &&
      owner == _localUsageOwner(chat, owner.request);
  if (!current()) return null;
  // 菜单和直达入口都绑定展示时的目录。异步刷新后不能按列表位置读另一个账号。
  return () {
    if (!current() || ModalRoute.of(context)?.isCurrent != true) return;
    _pushHub(
      context,
      _UsagePage(
        chat: chat,
        changes: Listenable.merge([chat, source]),
        current: current,
        name: _usageName(row['name'], '本机渠道'),
        paused: row['enabled'] == false,
        identity: {
          'scope': owner.scope,
          'profileId': id,
          'revision': revision,
          'editRevision': edit,
        },
      ),
    );
  };
}

class _UsagePage extends StatefulWidget {
  const _UsagePage({
    required this.chat,
    required this.changes,
    required this.current,
    required this.name,
    required this.paused,
    required this.identity,
  });
  final ChatModel chat;
  final Listenable changes;
  final bool Function() current;
  final String name;
  final bool paused;
  final Wire identity;

  @override
  State<_UsagePage> createState() => _UsagePageState();
}

class _UsagePageState extends State<_UsagePage> {
  int _request = 0, _days = 7;
  bool _closed = false, _failed = false, _byAgent = false;
  Wire? _report;

  @override
  void initState() {
    super.initState();
    widget.changes.addListener(_checkOwner);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _read(_days);
    });
  }

  @override
  void dispose() {
    widget.changes.removeListener(_checkOwner);
    _request++;
    super.dispose();
  }

  void _checkOwner() {
    if (_closed || widget.current()) return;
    _request++;
    setState(() {
      _closed = true;
      _report = null;
    });
  }

  bool get _active =>
      mounted &&
      !_closed &&
      widget.current() &&
      ModalRoute.of(context)?.isCurrent == true;

  Future<void> _read(int days) async {
    if (!_active) return;
    final request = ++_request;
    setState(() {
      _days = days;
      _failed = false;
      _report = null;
    });
    try {
      final raw = await widget.chat.query('hubChannelUsage', {
        ...widget.identity,
        'days': days,
      });
      if (!_active || request != _request) return;
      final report = _usageReport(raw, days);
      setState(() => _report = report);
    } catch (_) {
      // 宿主错误和旧响应的原文不进入界面，也不替用户发送测试请求。
      if (_active && request == _request) setState(() => _failed = true);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final gone = _closed || !widget.current();
    final report = _report;
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          title: const Text('用量与健康'),
          centerTitle: true,
          backgroundColor: Colors.transparent,
          actions: [
            if (!gone)
              IconButton(
                tooltip: '刷新用量',
                onPressed: report == null && !_failed
                    ? null
                    : () => _read(_days),
                icon: const Icon(Icons.refresh_rounded),
              ),
          ],
        ),
        body: SafeArea(
          top: false,
          child: ListView(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
            children: [
              if (gone)
                const Text('设备或渠道已变化，请返回后重新打开')
              else ...[
                Text(widget.name, style: theme.textTheme.titleLarge),
                const SizedBox(height: 4),
                Wrap(
                  spacing: 12,
                  runSpacing: 2,
                  children: [
                    for (final text in [
                      if (widget.paused) '已暂停',
                      '本机记录',
                      '按 UTC 统计',
                    ])
                      Text(
                        text,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                  ],
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    for (final (period, caption) in const [
                      (1, '今天'),
                      (7, '近 7 天'),
                      (30, '近 30 天'),
                    ])
                      ChoiceChip(
                        label: Text(caption),
                        selected: period == _days,
                        showCheckmark: false,
                        onSelected: (yes) {
                          if (yes) _read(period);
                        },
                      ),
                  ],
                ),
                const SizedBox(height: 14),
                if (_failed)
                  const _HubGroup('', [
                    _HubRow(
                      Icons.error_outline_rounded,
                      '暂时无法读取本机用量',
                      null,
                      detail: '请刷新，或从账号页重新打开',
                    ),
                  ])
                else if (report == null)
                  const LinearProgressIndicator()
                // 旧记录超出本机保存上限时，空结果不能当作零次调用。
                else if (report['damaged'] == true ||
                    report['truncated'] == true && report['requests'] == 0)
                  const _HubGroup('', [
                    _HubRow(
                      Icons.info_outline_rounded,
                      '本机记录不完整',
                      null,
                      detail: '无法确认这段时间的用量',
                    ),
                  ])
                else if (report['requests'] == 0)
                  const _HubGroup('', [
                    _HubRow(
                      Icons.history_rounded,
                      '这段时间没有调用记录',
                      null,
                      detail: '只统计通过这台手机发出的请求',
                    ),
                  ])
                else ...[
                  _HubGroup('', [_UsageStats(report)]),
                  if (report['truncated'] == true)
                    const Padding(
                      padding: EdgeInsets.only(bottom: 12),
                      child: Text('仅统计已保存的调用，部分分组可能未显示。'),
                    ),
                  if ((report['groups'] as List).isNotEmpty) ...[
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: [
                        for (final choice in [false, true])
                          ChoiceChip(
                            label: Text(choice ? '按助手' : '按模型'),
                            selected: _byAgent == choice,
                            showCheckmark: false,
                            onSelected: (yes) {
                              if (yes) setState(() => _byAgent = choice);
                            },
                          ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    ..._usageGroups(report['groups'] as List<Wire>, _byAgent),
                  ],
                ],
              ],
            ],
          ),
        ),
      ),
    );
  }
}

// 缺报、真实零值和不可用三种状态分别处理，不能用输入加输出推算上游总数。
Wire _usageReport(Object? raw, int days) {
  if (raw is! Map || raw['days'] != days || raw['damaged'] is! bool)
    throw const FormatException();
  final report = Wire.from(raw);
  if (report['damaged'] == true) return report;
  if (raw['groups'] is! List ||
      raw['truncated'] is! bool ||
      (raw['groups'] as List).length > 64)
    throw const FormatException();
  final groups = records(raw['groups']);
  if (groups.length != (raw['groups'] as List).length ||
      groups.any(
        (row) =>
            row['test'] is! bool ||
            row['model'] is! String ||
            row['client'] is! String,
      )) {
    throw const FormatException();
  }
  report['groups'] = groups;
  for (final row in [report, ...groups]) {
    if (row['overflow'] is! bool) throw const FormatException();
    for (final key in [
      'requests',
      'success',
      'failed',
      'cancelled',
      'tests',
      'inputMissing',
      'outputMissing',
      'totalMissing',
    ]) {
      final count = row[key];
      if (count is! int || count < 0 || count > row['requests'])
        throw const FormatException();
    }
    if (row['success'] + row['failed'] + row['cancelled'] != row['requests'])
      throw const FormatException();
    for (final key in ['inputTokens', 'outputTokens', 'totalTokens']) {
      final count = row[key];
      if (count != null && (count is! int || count < 0))
        throw const FormatException();
    }
  }
  return report;
}

const _usageOutcomes = {
  'SUCCESS': '调用成功',
  'AUTH': '授权失败',
  'FORBIDDEN': '模型服务拒绝请求',
  'RATE_LIMIT': '达到调用限制',
  'MODEL': '模型不可用',
  'REFUSAL': '模型拒绝回答',
  'UPSTREAM': '上游服务异常',
  'NETWORK': '网络异常',
  'PROTOCOL': '响应格式异常',
  'INTERRUPTED': '请求中断',
  'CANCELLED': '已取消',
};

String _usageTime(Object? value) {
  if (value is! int || value < 0 || value > 8640000000000000) return '';
  final instant = DateTime.fromMillisecondsSinceEpoch(value, isUtc: true);
  return '${instant.toIso8601String().substring(5, 16).replaceFirst('T', ' ')} UTC';
}

final _thousands = RegExp(r'\d(?=(?:\d{3})+$)');
String _usageNumber(int value) =>
    value.toString().replaceAllMapped(_thousands, (m) => '${m[0]},');

String _usageTokens(Wire row, String kind) {
  final known = row['${kind}Tokens'];
  if (known == null)
    return row['overflow'] == true && row['${kind}Missing'] != row['requests']
        ? '无法统计'
        : '未报告';
  return _usageNumber(known as int);
}

String _totalUsage(Wire row) {
  final total = _usageTokens(row, 'total');
  if (row['totalTokens'] == null) return '总 Token $total';
  return row['totalMissing'] > 0 ? '已知 $total Token' : '$total Token';
}

class _UsageStats extends StatelessWidget {
  const _UsageStats(this.row);
  final Wire row;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final detail = theme.textTheme.bodySmall?.copyWith(
      color: theme.colorScheme.onSurfaceVariant,
    );
    final health = row['health'];
    final status = row['healthStatus'];
    final lastCancelled = row['lastOutcome'] == 'CANCELLED';
    final kind = row['healthTest'] ?? (!lastCancelled ? row['lastTest'] : null);
    final outcome = _usageOutcomes[health] ?? '尚无完成的调用';
    final headline = [
      outcome,
      if (status is int &&
          status >= 100 &&
          status < 600 &&
          (health != 'REFUSAL' || status != 200))
        'HTTP $status',
    ].join(' · ');
    final missing = <int, List<String>>{};
    for (final (key, label) in const [
      ('input', '输入'),
      ('output', '输出'),
      ('total', '总量'),
    ]) {
      final omitted = row['${key}Missing'] as int;
      if (omitted > 0 && row['${key}Tokens'] != null) {
        missing.putIfAbsent(omitted, () => []).add(label);
      }
    }
    Widget line(List<String> parts, {TextStyle? style}) => Wrap(
      spacing: 14,
      runSpacing: 2,
      children: [for (final part in parts) Text(part, style: style)],
    );
    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Icon(
                health == 'SUCCESS'
                    ? Icons.check_circle_outline_rounded
                    : Icons.info_outline_rounded,
                size: 20,
                color: health == null
                    ? theme.colorScheme.onSurfaceVariant
                    : health == 'SUCCESS'
                    ? theme.colorScheme.primary
                    : theme.colorScheme.error,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(headline, style: theme.textTheme.titleSmall),
              ),
            ],
          ),
          if (health != null)
            line([
              kind == true
                  ? '上次测试'
                  : kind == false
                  ? '上次推理'
                  : '最近结果',
              _usageTime(row['healthAt']),
            ], style: detail),
          if (lastCancelled)
            line([
              row['lastTest'] == true ? '最近测试已取消' : '最近请求已取消',
              _usageTime(row['lastAt']),
            ], style: detail),
          const Divider(height: 24),
          Text(
            '${_usageNumber(row['requests'])} 次调用',
            style: theme.textTheme.titleMedium,
          ),
          line([
            '推理 ${row['requests'] - row['tests']} 次',
            '测试 ${row['tests']} 次',
          ]),
          line([
            '成功 ${row['success']}',
            '失败 ${row['failed']}',
            '取消 ${row['cancelled']}',
          ], style: detail),
          const Divider(height: 24),
          Text(_totalUsage(row), style: theme.textTheme.titleMedium),
          line([
            '输入 ${_usageTokens(row, 'input')}',
            '输出 ${_usageTokens(row, 'output')}',
          ], style: detail),
          for (final entry in missing.entries)
            Text(
              '${entry.value.join('、')}${entry.value.length > 1 ? '各有' : '有'} ${entry.key} 次未报告',
              style: detail,
            ),
          if (row['overflow'] == true)
            Text('部分 Token 超出统计范围，无法汇总。', style: theme.textTheme.bodySmall),
        ],
      ),
    );
  }
}

String _usageClient(Wire row) {
  final client = row['client'];
  if (client == 'PROBE') return '模型测试';
  if (client == 'DSH') return 'DSH';
  return _agentPrograms.where((entry) => entry.$1 == client).firstOrNull?.$2 ??
      '其他助手';
}

List<Widget> _usageGroups(List<Wire> rows, bool byAgent) {
  final grouped = <String, List<Wire>>{};
  String name(Wire row, bool agent) =>
      agent ? _usageClient(row) : _usageName(row['model'], '未标明模型');
  for (final row in rows) {
    grouped.putIfAbsent(name(row, byAgent), () => []).add(row);
  }
  return [
    for (final (index, entry) in grouped.entries.indexed)
      KeyedSubtree(
        key: ValueKey((byAgent, index)),
        child: _HubGroup(entry.key, [
          for (final row in entry.value)
            ExpansionTile(
              shape: const Border(),
              collapsedShape: const Border(),
              title: Text(name(row, !byAgent)),
              subtitle: Text(
                [
                  if (row['test'] == true && row['client'] != 'PROBE') '测试',
                  '${row['requests']} 次',
                  _totalUsage(row),
                ].join(' · '),
              ),
              children: [_UsageStats(row)],
            ),
        ]),
      ),
  ];
}
