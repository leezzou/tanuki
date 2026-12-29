part of 'main.dart';

// 历史仅投影宿主确认过的摘要。重开时不重建 TeamPick、不复用预览和原任务令牌。
const _teamHistoryWarning = Padding(
  padding: EdgeInsets.only(top: 4, bottom: 12),
  child: Text('协作历史暂时无法读写，请稍后重新打开协作。'),
);

int? _historyRevision(Wire frame) {
  if (frame['historyUnavailable'] == true) return null;
  final revision = frame['historyRevision'];
  return revision is int && revision >= 0 && frame['history'] is List
      ? revision
      : null;
}

(String, String, String) _teamHistoryScope(ChatModel chat) =>
    (chat.id, chat.text('host'), chat.text('agentScope'));

final _pastStates = {
  ..._teamStates,
  'queued': '尚未发送',
  'sending': '送达待核实',
  'unconfirmed': '状态待核实',
  'interrupted': '已中断',
  'offline': '设备离线',
  'unavailable': '找不到原会话',
  'revoked': '原配对不可用',
};

typedef _PastRun = ({
  String id,
  String agent,
  String program,
  String device,
  String role,
  String state,
  bool canOpen,
});
typedef _PastPhase = ({String label, List<_PastRun> runs});

class _PastRoom {
  _PastRoom(this.id, Wire row)
    : time = row['time'] is int ? row['time'] as int : 0 {
    final stages = records(row['phases']);
    final entries = [for (final stage in stages) ...records(stage['entries'])];
    // 同一会话可参与多轮。用整间协作的回合标识查重，不能靠名字、行号或当前设备匹配。
    final unique = _teamIndex(entries, 'runId');
    for (final stage in stages) {
      final runs = <_PastRun>[];
      for (final entry in records(stage['entries'])) {
        final run = _teamString(entry['runId']);
        final state = _teamString(entry['state']);
        final program = _agentPrograms
            .where((p) => p.$1 == entry['agent'])
            .firstOrNull;
        final alias = _inboxText(entry['hostName']);
        final device = state == 'revoked' || alias.contains('://') ? '' : alias;
        final known = unique.containsKey(run) && _pastStates.containsKey(state);
        runs.add((
          id: run,
          program: program?.$1 ?? '',
          agent: program?.$2 ?? '助手',
          device: device,
          role: entry['role'] == 'none' ? '' : _teamRoles[entry['role']] ?? '',
          state: known ? state : 'unconfirmed',
          canOpen:
              known &&
              entry['canOpen'] == true &&
              program != null &&
              !const {'offline', 'unavailable', 'revoked'}.contains(state),
        ));
      }
      phases.add((label: _teamPhases[stage['phase']] ?? '协作', runs: runs));
    }
  }
  final String id;
  final int time;
  final phases = <_PastPhase>[];
  Iterable<_PastRun> get members => phases.expand((p) => p.runs);

  String get date {
    if (time <= 0 || time > 8640000000000000) return '时间未知';
    final at = DateTime.fromMillisecondsSinceEpoch(time);
    String two(int n) => n.toString().padLeft(2, '0');
    final year = at.year == DateTime.now().year ? '' : '${at.year}年';
    return '$year${at.month}月${at.day}日  ${two(at.hour)}:${two(at.minute)}';
  }

  String get summary {
    final agents = members.map((e) => e.agent).toSet();
    return [
      '${phases.length} 轮',
      if (agents.isNotEmpty)
        agents.take(2).join('、') + (agents.length > 2 ? ' 等' : '')
      else
        '成员记录缺失',
    ].join(' · ');
  }
}

Map<String, _PastRoom> _pastRooms(Wire frame) => _teamIndex(
  records(frame['history']),
  'roomId',
).map((id, row) => MapEntry(id, _PastRoom(id, row)));

class _TeamHistory extends StatefulWidget {
  const _TeamHistory({
    required this.chat,
    required this.scope,
    required this.attached,
  });
  final ChatModel chat;
  final (String, String, String) scope;
  final bool Function() attached;
  @override
  State<_TeamHistory> createState() => _TeamHistoryState();
}

class _TeamHistoryState extends State<_TeamHistory> {
  ChatModel get chat => widget.chat;
  bool get _valid =>
      widget.attached() &&
      _teamHistoryScope(chat) == widget.scope &&
      !chat.has('relayOnly');
  String? _expanded;
  bool _sending = false;
  int? _version;
  Object? _source;
  Map<String, _PastRoom> _rooms = const {};
  bool _damaged = false;
  bool _unavailable = false;

  @override
  void initState() {
    super.initState();
    _read();
    chat.addListener(_refresh);
  }

  @override
  void dispose() {
    chat.removeListener(_refresh);
    super.dispose();
  }

  // 普通流式消息复用同一历史投影，避免每个字都重新构建所有往期协作。
  bool _read() {
    final frame = chat.teamBoard;
    final available = _valid;
    final unavailable = available && frame['historyUnavailable'] == true;
    final version = available ? _historyRevision(frame) : null;
    final rows = version == null ? null : frame['history'];
    if (_unavailable == unavailable &&
        _version == version &&
        identical(_source, rows))
      return false;
    _unavailable = unavailable;
    _version = version;
    _source = rows;
    _rooms = version == null ? const {} : _pastRooms(frame);
    _damaged = rows is List && rows.length != _rooms.length;
    if (!_rooms.containsKey(_expanded)) _expanded = null;
    return true;
  }

  void _refresh() {
    if (_read()) setState(() {});
  }

  Future<void> _act(int version, _PastRoom room, {_PastRun? member}) async {
    if (!mounted || _sending || !_valid) return;
    final route = ModalRoute.of(context);
    if (route?.isCurrent != true || _historyRevision(chat.teamBoard) != version)
      return;
    if (member == null) {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: const Text('移除这条协作记录？'),
          content: const Text('只从这台手机移除历史记录。原会话会保留，正在运行的任务不受影响。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认移除'),
            ),
          ],
        ),
      );
      if (confirmed != true ||
          !mounted ||
          !route!.isCurrent ||
          _sending ||
          !_valid)
        return;
    }
    // 对话框停留期间，设备权限和会话归属可能变化。只提交已查看的原版本，宿主再核对一次。
    final current = chat.teamBoard;
    final live = _historyRevision(current) == version
        ? _pastRooms(current)[room.id]
        : null;
    if (live == null ||
        live.time != room.time ||
        member != null && (!member.canOpen || !live.members.contains(member))) {
      chat.message('记录已更新，请重新选择');
      return;
    }
    setState(() => _sending = true);
    try {
      final ok = await chat.tryAction('team', {
        'op': member == null ? 'forgetHistory' : 'locateHistory',
        'historyRevision': version,
        'roomId': room.id,
        if (member != null) 'runId': member.id,
      });
      if (!ok || !mounted || !widget.attached() || !route!.isCurrent) return;
      if (member != null) {
        Navigator.of(context).popUntil((r) => r.isFirst);
      } else {
        _expanded = null;
      }
    } finally {
      if (mounted) setState(() => _sending = false);
    }
  }

  Widget _member(
    int version,
    _PastRoom room,
    List<_PastRun> members,
    int index,
  ) {
    final member = members[index];
    final repeated =
        members
            .where((r) => r.agent == member.agent && r.device == member.device)
            .length >
        1;
    final name = repeated ? '${member.agent} #${index + 1}' : member.agent;
    final theme = Theme.of(context);
    final label = _pastStates[member.state]!;
    final issue = const {
      'error',
      'interrupted',
      'cancelFailed',
    }.contains(member.state);
    return Padding(
      padding: const EdgeInsets.only(top: 8, bottom: 10),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _AgentMark(member.program),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Wrap(
                  spacing: 8,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    Text(name, style: theme.textTheme.titleMedium),
                    if (member.role.isNotEmpty)
                      Text(member.role, style: theme.textTheme.bodyMedium),
                  ],
                ),
                if (member.device.isNotEmpty)
                  Text(
                    member.device,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.bodySmall,
                  ),
                Wrap(
                  alignment: WrapAlignment.spaceBetween,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  spacing: 6,
                  children: [
                    Text(
                      label,
                      style: theme.textTheme.bodyMedium?.copyWith(
                        color: issue
                            ? theme.colorScheme.error
                            : theme.colorScheme.onSurfaceVariant,
                      ),
                    ),
                    if (member.canOpen)
                      TextButton.icon(
                        onPressed: _sending
                            ? null
                            : () => _act(version, room, member: member),
                        icon: const Icon(Icons.open_in_new_rounded, size: 16),
                        label: const Text('打开原会话'),
                      )
                    else if (member.state == 'done')
                      Text('原会话暂不可用', style: theme.textTheme.bodySmall),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _room(int version, _PastRoom room) {
    final expanded = room.id == _expanded;
    final theme = Theme.of(context);
    return _teamCard(
      context,
      inset: false,
      Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Tooltip(
            message: expanded ? '收起记录' : '展开记录',
            child: InkWell(
              onTap: _sending
                  ? null
                  : () => setState(() => _expanded = expanded ? null : room.id),
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(room.date, style: theme.textTheme.titleMedium),
                          const SizedBox(height: 4),
                          Text(
                            room.summary,
                            style: theme.textTheme.bodyMedium?.copyWith(
                              color: theme.colorScheme.onSurfaceVariant,
                            ),
                          ),
                        ],
                      ),
                    ),
                    const SizedBox(width: 8),
                    Icon(
                      expanded
                          ? Icons.keyboard_arrow_up_rounded
                          : Icons.keyboard_arrow_down_rounded,
                    ),
                  ],
                ),
              ),
            ),
          ),
          if (expanded)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (final (index, stage) in room.phases.indexed) ...[
                    const Divider(),
                    _teamHeading(context, '第 ${index + 1} 轮 · ${stage.label}'),
                    if (stage.runs.isEmpty) const Text('成员记录缺失'),
                    for (var n = 0; n < stage.runs.length; n++)
                      _member(version, room, stage.runs, n),
                  ],
                  const Divider(),
                  Align(
                    alignment: Alignment.centerRight,
                    child: TextButton.icon(
                      onPressed: _sending ? null : () => _act(version, room),
                      icon: const Icon(Icons.delete_outline_rounded, size: 18),
                      label: const Text('移除这条记录'),
                    ),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _body() {
    final version = _version;
    if (_unavailable && _valid) return _teamScroll([_teamHistoryWarning]);
    if (version == null || !_valid)
      return const Center(child: Text('协作历史已失效，请重新打开'));
    if (_rooms.isEmpty && !_damaged) return const Center(child: Text('暂无协作历史'));
    return _teamScroll([
      if (_sending) const LinearProgressIndicator(semanticsLabel: '正在处理历史记录'),
      if (_damaged)
        const Padding(
          padding: EdgeInsets.symmetric(vertical: 12),
          child: Text('部分记录无法核实，已隐藏。'),
        ),
      for (final room in _rooms.values) _room(version, room),
    ]);
  }

  @override
  Widget build(BuildContext context) => StudioToolPage(
    title: const Text('协作历史', maxLines: 1, overflow: TextOverflow.ellipsis),
    body: _body(),
  );
}
