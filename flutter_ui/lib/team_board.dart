part of 'main.dart';

const _teamPhases = {'work': '分工', 'discuss': '讨论', 'summary': '汇总'};
const _teamRoles = {
  'none': '不指定',
  'planner': '规划者',
  'executor': '执行者',
  'reviewer': '审查者',
};
const _teamStates = {
  'queued': '待发送',
  'sending': '正在发送',
  'running': '运行中',
  'waiting': '等待确认',
  'stopping': '正在停止',
  'unconfirmed': '结果待核对',
  'released': '已解除占用，未取得结果',
  'cancelFailed': '未能停止',
  'done': '已完成',
  'empty': '没有文字回复',
  'missing': '未能读取完整答复',
  'changed': '会话已变化，未发送',
  'cancelled': '已停止',
  'left': '已退出',
  'error': '任务失败',
};

String _teamString(dynamic value) => value is String ? value : '';
List<String> _teamIds(dynamic values) =>
    values is List ? values.whereType<String>().toList() : const [];
final _teamControls = RegExp(r'[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]');
bool _teamInput(String value, int max, {bool required = false}) =>
    (!required && value.isEmpty) ||
    value.trim().isNotEmpty &&
        value.length <= max &&
        !_teamControls.hasMatch(value);

// 名称只用于展示。定位和委派一律使用宿主发来的标识，不用名称或行号匹配。
Map<String, Wire> _teamIndex(List<Wire> rows, [String field = 'id']) {
  final values = <String, Wire?>{};
  for (final row in rows) {
    final id = _teamString(row[field]);
    if (id.trim().isNotEmpty) values[id] = values.containsKey(id) ? null : row;
  }
  return {
    for (final entry in values.entries)
      if (entry.value != null) entry.key: entry.value!,
  };
}

bool _teamSame(Wire row, Wire? other) =>
    other != null &&
    const [
      'id',
      'host',
      'agent',
      'session',
      'model',
      'cwd',
    ].every((key) => row[key] == other[key]);
String _teamName(Wire row) {
  final agent = _networkLabel(_inboxText(row['agent']));
  final title = _inboxText(row['title']);
  return [
    agent.isEmpty ? '助手' : agent,
    if (title.isNotEmpty && title != agent) title,
  ].join(' · ');
}

String _teamMeta(Wire row, {bool directory = false}) {
  final host = _inboxText(row['hostName']);
  final model = _inboxText(row['model']);
  final cwd = _inboxText(row['cwd']);
  return [
    host.isEmpty ? '未命名设备' : host,
    if (model.isNotEmpty) model,
    if (directory && cwd.isNotEmpty) cwd,
  ].join(' · ');
}

String _teamStage(Wire phase) => _teamString(phase['delegatedBy']).isNotEmpty
    ? '委派'
    : _teamPhases[phase['phase']] ?? '协作';

class _TeamView {
  _TeamView(this.data);
  final Wire data;
  late final phases = records(data['phases']);
  late final entries = [
    for (final stage in phases) ...records(stage['entries']),
  ];
  late final last = records(phases.lastOrNull?['entries']);
  late final runs = _teamIndex(entries, 'runId');
  late final peers = _teamIndex(records(data['peers']));
  late final preview = _networkMap(data['preview']);
  late final outgoing = records(preview['entries']);
  late final recipients = _teamIndex(outgoing);
  late final unknown = records(preview['unknown']);
  late final conflicts = records(preview['conflicts']);
  late final departed = {
    for (final e in entries)
      if (e['leaving'] == true) e['id'],
  };
  late final hasDelegated = phases.any(
    (p) => _teamString(p['delegatedBy']).isNotEmpty,
  );
  late final active =
      data['active'] == true || last.any((r) => r['active'] == true);
  bool get stopped => data['stopped'] == true;
  bool get canStart => !active && !stopped && phases.length < 8;
  String get goal => _teamString(data['goal']);
  String get token => _teamString(preview['token']);
  Object? get round => phases.lastOrNull?['id'];
  bool get reviewing => preview.isNotEmpty;

  bool available(Wire row) {
    final current = peers[row['id']];
    return current != null &&
        (!current.containsKey('ready') || current['ready'] == true) &&
        current['busy'] == false &&
        !departed.contains(row['id']) &&
        _teamSame(row, current) &&
        const [
          'host',
          'agent',
          'session',
          'model',
        ].every((k) => _teamString(current[k]).trim().isNotEmpty);
  }

  bool sharable(Wire e) =>
      e['shareable'] == true &&
      e['state'] == 'done' &&
      _teamString(e['answer']).trim().isNotEmpty &&
      available(e) &&
      runs[e['runId']] != null;
  late final sources = entries.reversed.where(sharable).toList();

  // 同一设备上也可能有同名对话。仅添加临时序号，不展示连接和会话标识。
  late final names = () {
    final rows = <String, Wire>{
      for (final row in entries) _teamString(row['id']): row,
      ...peers,
      ...recipients,
    };
    final counts = <String, int>{};
    final seen = <String, int>{};
    final result = <String, String>{};
    for (final row in rows.values) {
      final name = _teamName(row);
      counts[name] = (counts[name] ?? 0) + 1;
    }
    for (final id in rows.keys.toList()..sort()) {
      final name = _teamName(rows[id]!);
      seen[name] = (seen[name] ?? 0) + 1;
      result[id] = counts[name] == 1 ? name : '$name #${seen[name]}';
    }
    return result;
  }();
  String name(Wire row) => names[row['id']] ?? _teamName(row);
  String label(dynamic id) => names[id] ?? '不可用的成员';
  late final _stageOf = {
    for (final (index, stage) in phases.indexed)
      for (final row in records(stage['entries'])) row['runId']: index + 1,
  };
  String sourceLabel(Wire row) =>
      '第 ${_stageOf[row['runId']]} 轮 · ${name(row)}';

  // 回复只能匹配上一轮某一个预设编号。绝不将模型返回的任意正文当成指令。
  Wire? suggestion(Wire row) {
    if (!canStart ||
        hasDelegated ||
        !sharable(row) ||
        row['clipped'] == true ||
        !last.any((e) => e['runId'] == row['runId']))
      return null;
    final answer = _teamString(row['answer']);
    final options = records(row['options']);
    if (answer.length != 1 || !const ['1', '2', '3', '4'].contains(answer))
      return null;
    final n = int.parse(answer);
    if (n > options.length || options.length > 4) return null;
    final option = options[n - 1];
    final target = _teamIndex(last)[option['target']];
    return option['number'] == n &&
            target != null &&
            target['id'] != row['id'] &&
            available(target)
        ? option
        : null;
  }

  int get remaining {
    final time = preview['time'];
    if (time is! int) return 0;
    final age = DateTime.now().millisecondsSinceEpoch - time;
    return age < 0 ? 0 : 180000 - age;
  }

  late final _matches = _matchesPreview();
  bool get validPreview => remaining > 0 && _matches;
  bool _matchesPreview() {
    if (!canStart ||
        token.isEmpty ||
        !_teamPhases.containsKey(preview['phase']) ||
        outgoing.isEmpty ||
        outgoing.length > 5 ||
        outgoing.length != recipients.length ||
        !_teamInput(_teamString(preview['goal']), 12000, required: true) ||
        (phases.isNotEmpty && preview['goal'] != goal))
      return false;
    for (final entry in outgoing) {
      if (!available(entry) ||
          !_teamInput(_teamString(entry['prompt']), 64000, required: true))
        return false;
      for (final id in _teamIds(entry['sources'])) {
        final source = runs[id];
        if (source == null || !sharable(source)) return false;
      }
    }
    for (final field in ['unknown', 'conflicts']) {
      final list = preview[field];
      if (list is! List || records(list).length != list.length) return false;
    }
    final checked = <(String, String)>{};
    for (final pair in unknown) {
      final first = _teamString(pair['first']),
          second = _teamString(pair['second']);
      if (first == second ||
          !recipients.containsKey(first) ||
          !recipients.containsKey(second) ||
          checked.contains((second, first)) ||
          !checked.add((first, second)))
        return false;
    }
    final delegatedBy = _teamString(preview['delegatedBy']);
    if (delegatedBy.isNotEmpty) {
      final owner = runs[delegatedBy];
      final proposal = owner == null ? null : suggestion(owner);
      if (proposal == null ||
          outgoing.length != 1 ||
          proposal['target'] != outgoing.single['id'] ||
          proposal['assignment'] != outgoing.single['assignment'])
        return false;
    }
    return true;
  }
}

class _TeamPick {
  const _TeamPick(
    this.peer, {
    this.role = 'none',
    this.assignment = '',
    this.sources = const [],
    this.options = const [],
  });
  final Wire peer;
  final String role, assignment;
  final List<String> sources;
  final List<Wire> options;
  String get id => peer['id'] as String;
  Wire get wire => {
    'id': id,
    'role': role,
    'assignment': assignment,
    'sources': sources,
    'options': options,
  };
}

Widget _teamCard(BuildContext context, Widget child, {bool inset = true}) =>
    Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Material(
        color: Theme.of(context).colorScheme.surface,
        borderRadius: BorderRadius.circular(20),
        clipBehavior: Clip.antiAlias,
        child: inset
            ? Padding(padding: const EdgeInsets.all(16), child: child)
            : child,
      ),
    );

Widget _teamHeading(BuildContext context, String text) => Padding(
  padding: const EdgeInsets.only(top: 4, bottom: 10),
  child: Semantics(
    header: true,
    child: Text(text, style: Theme.of(context).textTheme.titleMedium),
  ),
);
Widget _teamScroll(List<Widget> children, {Key? key}) => Align(
  alignment: Alignment.topCenter,
  child: ConstrainedBox(
    constraints: const BoxConstraints(maxWidth: 760),
    child: SingleChildScrollView(
      key: key,
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      padding: const EdgeInsets.fromLTRB(16, 10, 16, 28),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: children,
      ),
    ),
  ),
);
Widget _teamField(
  String label,
  TextEditingController controller,
  ValueChanged<String> changed, {
  int limit = 1000,
  bool goal = false,
  bool option = false,
}) {
  final valid = _teamInput(controller.text, limit);
  return TextField(
    controller: controller,
    minLines: goal ? 3 : 2,
    maxLines: 5,
    autocorrect: false,
    enableSuggestions: false,
    onChanged: changed,
    decoration: InputDecoration(
      labelText: label,
      alignLabelWithHint: true,
      floatingLabelBehavior: FloatingLabelBehavior.always,
      hintText: goal
          ? '想让大家一起完成什么？'
          : option
          ? '必填，请写下要委派的任务'
          : '留空时只发送共同目标和所选内容',
      errorText: valid
          ? null
          : controller.text.length > limit
          ? '最多 $limit 个字符'
          : '请勿只填空白或控制字符',
    ),
  );
}

// 使用纯文本展示实际内容。回答中的链接和代码不会自动执行。
void _teamRead(BuildContext context, String title, String text) {
  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    useSafeArea: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => SafeArea(
      top: false,
      child: FractionallySizedBox(
        heightFactor: .8,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      title,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: Theme.of(ctx).textTheme.titleMedium,
                    ),
                  ),
                  const CloseButton(),
                ],
              ),
              const SizedBox(height: 12),
              Expanded(
                child: SingleChildScrollView(child: SelectableText(text)),
              ),
            ],
          ),
        ),
      ),
    ),
  );
}

class TeamBoard extends StatefulWidget {
  const TeamBoard({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<TeamBoard> createState() => _TeamBoardState();
}

class _TeamBoardState extends State<TeamBoard> {
  ChatModel get chat => widget.chat;
  final _goal = TextEditingController();
  final _chosen = <String, _TeamPick>{};
  final _independent = <(String, String)>{};
  late _TeamView _view;
  Timer? _expiry;
  String _phase = 'work';
  String? _displayed, _submitted;
  bool _editing = false, _sending = false;

  @override
  void initState() {
    super.initState();
    _view = _TeamView(chat.teamBoard);
    chat.addListener(_sync);
    _scheduleExpiry();
  }

  void _scheduleExpiry() {
    _expiry?.cancel();
    final duration = _view.remaining;
    if (_view.reviewing && duration > 0) {
      _expiry = Timer(Duration(milliseconds: duration), () {
        if (mounted) setState(() {});
      });
    }
  }

  void _resetForm() {
    _chosen.clear();
    _editing = false;
    _phase = 'work';
    _displayed = null;
    _goal.clear();
  }

  void _sync() {
    final next = chat.teamBoard;
    final before = _view;
    // 正文流式到达时避免无关页面重建。预览的确认勾选不能跨令牌沿用。
    if (const [
      'revision',
      'goal',
      'active',
      'stopped',
      'peers',
      'releasable',
      'retryableReads',
      'historyRevision',
      'historyUnavailable',
      'history',
      'phases',
      'preview',
    ].every((k) => identical(before.data[k], next[k])))
      return;
    setState(() {
      _view = _TeamView(next);
      if (before.round != _view.round || before.goal != _view.goal)
        _resetForm();
      if (_independent.isNotEmpty && !_view.validPreview) _independent.clear();
      if (before.token != _view.token) {
        _independent.clear();
        _submitted = null;
        _scheduleExpiry();
      }
    });
  }

  @override
  void didUpdateWidget(TeamBoard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.chat == chat) return;
    oldWidget.chat.removeListener(_sync);
    _view = _TeamView(chat.teamBoard);
    _resetForm();
    _independent.clear();
    _submitted = null;
    _scheduleExpiry();
    chat.addListener(_sync);
  }

  @override
  void dispose() {
    chat.removeListener(_sync);
    _goal.dispose();
    _expiry?.cancel();
    super.dispose();
  }

  Future<bool> _action(Wire args, {_TeamView? from}) async {
    if (!mounted || _sending || ModalRoute.of(context)?.isCurrent != true)
      return false;
    // 只提交发起动作那一帧的版本，确认等待期间不得替换为更新后的轮次。
    final shown = from ?? _view;
    final revision = shown.data['revision'];
    final checking = args['op'] == 'confirm' || args['op'] == 'discard';
    if (checking) {
      if (shown.token.isEmpty || shown.token != _TeamView(chat.teamBoard).token)
        return false;
    } else if (revision is! int || revision != chat.teamBoard['revision'])
      return false;
    final owner = chat;
    FocusScope.of(context).unfocus();
    setState(() => _sending = true);
    try {
      final ok = await owner.tryAction('team', {
        ...args,
        if (checking) 'token': shown.token else 'revision': revision,
      });
      return ok && mounted && owner == chat;
    } finally {
      if (mounted) setState(() => _sending = false);
    }
  }

  void _begin(String phase) {
    if (_sending || !_view.canStart) return;
    setState(() {
      _phase = phase;
      _chosen.clear();
      _editing = true;
    });
  }

  void _back() {
    if (_sending) return;
    if (_view.reviewing) {
      if (_view.token.isEmpty || _submitted == _view.token) {
        Navigator.maybePop(context);
      } else {
        _action({'op': 'discard'});
      }
    } else if (_editing) {
      setState(() {
        _editing = false;
        _chosen.clear();
      });
    }
  }

  bool _unchanged(_TeamView view) =>
      mounted &&
      view.round == _view.round &&
      view.goal == _view.goal &&
      !_view.reviewing &&
      _view.canStart;
  Future<void> _select() async {
    FocusScope.of(context).unfocus();
    final shown = _view;
    final result = await Navigator.push<Map<String, _TeamPick>>(
      context,
      MaterialPageRoute(
        builder: (_) => _TeamMembers(
          chat: chat,
          selected: _chosen,
          single: _phase == 'summary',
        ),
      ),
    );
    if (result != null && _unchanged(shown)) {
      setState(() {
        _chosen
          ..clear()
          ..addAll(result);
      });
    }
  }

  Future<void> _edit(_TeamPick choice) async {
    FocusScope.of(context).unfocus();
    final shown = _view;
    final result = await Navigator.push<_TeamPick>(
      context,
      MaterialPageRoute(
        builder: (_) => _TeamEditor(
          chat: chat,
          pick: choice,
          people: _chosen.values.toList(),
          phase: _phase,
        ),
      ),
    );
    if (result != null && _unchanged(shown)) {
      setState(() => _chosen[result.id] = result);
    }
  }

  String? _problem(_TeamView view) {
    if (_chosen.isEmpty) return null;
    if (_chosen.values.any((p) => !view.available(p.peer)))
      return '成员已变化，请重新选择';
    for (final pick in _chosen.values) {
      for (final id in pick.sources) {
        final row = view.runs[id];
        if (row == null || !view.sharable(row)) return '参考回复已失效，请检查分享范围';
      }
      if (pick.options.any((o) => !_chosen.containsKey(o['target'])))
        return '请修改编号分工，选项成员已被移除';
    }
    if (_phase == 'summary' && _chosen.values.single.sources.isEmpty)
      return '点汇总成员，选择要分享的回复';
    return null;
  }

  String _objective(_TeamView view) =>
      view.phases.isEmpty ? _goal.text : view.goal;
  bool _canPreview(_TeamView view) =>
      !view.reviewing &&
      view.canStart &&
      _teamInput(_objective(view), 12000, required: true) &&
      _chosen.isNotEmpty &&
      _problem(view) == null;
  void _preview() {
    final live = _TeamView(chat.teamBoard);
    if (!_canPreview(live) || !_unchanged(live)) return;
    _action({
      'op': 'preview',
      'goal': _objective(live),
      'phase': _phase,
      'picks': [for (final item in _chosen.values) item.wire],
    });
  }

  bool _canConfirm(_TeamView view) =>
      !_sending &&
      view.token != _submitted &&
      view.conflicts.isEmpty &&
      view.validPreview &&
      view.unknown.every(
        (p) => _independent.contains((p['first'], p['second'])),
      );
  Future<void> _confirm() async {
    final live = _TeamView(chat.teamBoard);
    if (live.token != _view.token || !_canConfirm(live)) return;
    final ok = await _action({
      'op': 'confirm',
      'independent': [
        for (final pair in live.unknown)
          {'first': pair['first'], 'second': pair['second']},
      ],
    });
    if (ok && mounted && _view.token == live.token)
      setState(() => _submitted = live.token);
  }

  Future<void> _manage(String op, [Wire? entry]) async {
    final shown = _view;
    final (title, body, action) = switch (op) {
      'release' => (
        '解除${shown.name(entry!)}的占用？',
        '请先在原设备确认这项任务已经结束。解除占用不会停止远程任务，其他助手随后可以修改这个工作区。',
        '已核实结束',
      ),
      'leave' => (
        '移出${shown.name(entry!)}？',
        '将停止该成员的协作任务，并从各轮移除其回复。已发出的内容无法撤回。',
        '确认移出',
      ),
      'stop' => ('停止协作？', '将停止本轮全部任务。原会话保留，清空协作后才能重新开始。', '确认停止'),
      _ => (
        '清空当前协作？',
        _historyRevision(shown.data) != null ||
                shown.data['historyUnavailable'] == true
            ? '将移除当前目标、分工和结果。协作历史和原会话会保留。'
            : '将移除这里的目标、分工和结果，原会话不会被删除。',
        '确认清空',
      ),
    };
    final yes = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text(title),
        content: Text(body),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(action),
          ),
        ],
      ),
    );
    if (yes != true || !mounted) return;
    final live = _TeamView(chat.teamBoard);
    if (shown.round != live.round ||
        live.reviewing ||
        shown.data['revision'] != live.data['revision'] ||
        op == 'stop' && !live.active ||
        op == 'reset' && live.active ||
        op == 'release' &&
            !_teamIds(live.data['releasable']).contains(entry?['runId']) ||
        op == 'leave' && live.runs[entry?['runId']]?['canLeave'] != true)
      return;
    await _action({
      'op': op,
      if (entry != null) 'id': entry['id'],
      if (op == 'release') ...{'runId': entry!['runId'], 'verified': true},
    }, from: shown);
  }

  Future<void> _locate(Wire entry) async {
    final live = _TeamView(chat.teamBoard);
    if (!_teamSame(entry, live.peers[entry['id']]) ||
        live.runs[entry['runId']] == null)
      return;
    final route = ModalRoute.of(context);
    final ok = await _action({'op': 'locate', 'id': entry['id']});
    if (ok && mounted && route?.isCurrent == true)
      Navigator.of(context).popUntil((r) => r.isFirst);
  }

  bool get _resume =>
      !_editing &&
      !_view.reviewing &&
      _view.phases.isEmpty &&
      _view.peers.isEmpty &&
      _historyRevision(_view.data) != null &&
      (_view.data['history'] as List).isNotEmpty;

  void _openHistory() {
    if (!mounted ||
        _sending ||
        ModalRoute.isCurrentOf(context) != true ||
        _historyRevision(chat.teamBoard) == null ||
        chat.has('relayOnly'))
      return;
    final owner = chat;
    final scope = _teamHistoryScope(owner);
    FocusScope.of(context).unfocus();
    Navigator.push<void>(
      context,
      MaterialPageRoute(
        builder: (_) => _TeamHistory(
          chat: owner,
          scope: scope,
          attached: () => mounted && identical(owner, chat),
        ),
      ),
    );
  }

  void _followup(Wire entry) {
    final live = _TeamView(chat.teamBoard);
    final row = live.runs[entry['runId']];
    if (row == null || live.reviewing || live.suggestion(row) == null) return;
    _action({'op': 'followup', 'runId': row['runId']});
  }

  Widget _goalCard(String goal) {
    final theme = Theme.of(context);
    return _teamCard(
      context,
      Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('协作目标', style: theme.textTheme.bodySmall),
          const SizedBox(height: 5),
          Text(
            goal,
            maxLines: 3,
            overflow: TextOverflow.ellipsis,
            style: theme.textTheme.titleMedium,
          ),
          if (goal.length > 45 || goal.contains('\n'))
            TextButton(
              onPressed: () => _teamRead(context, '协作目标', goal),
              child: const Text('查看完整目标'),
            ),
        ],
      ),
    );
  }

  Widget _compose() {
    final summary = _phase == 'summary';
    final first = _view.phases.isEmpty;
    final problem = _problem(_view);
    final available = _view.peers.values.where(_view.available).length;
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    if (_resume)
      return _teamScroll([
        const SizedBox(height: 36),
        Icon(Icons.history_rounded, size: 48, color: colors.primary),
        const SizedBox(height: 12),
        Text(
          '之前的协作',
          textAlign: TextAlign.center,
          style: theme.textTheme.titleLarge,
        ),
        const Padding(
          padding: EdgeInsets.all(14),
          child: Text('查看各轮进度，或打开成员的原会话。', textAlign: TextAlign.center),
        ),
        Center(
          child: Tooltip(
            message: '协作历史',
            child: FilledButton(
              onPressed: _sending ? null : _openHistory,
              child: const Text('查看协作历史'),
            ),
          ),
        ),
        Center(
          child: TextButton(
            onPressed: () => Navigator.maybePop(context),
            child: const Text('返回聊天'),
          ),
        ),
      ]);
    if (first && _view.peers.isEmpty)
      return _teamScroll([
        if (_view.data['historyUnavailable'] == true) _teamHistoryWarning,
        const SizedBox(height: 36),
        Icon(Icons.group_add_outlined, size: 48, color: colors.primary),
        const SizedBox(height: 12),
        Text(
          '先创建会话',
          textAlign: TextAlign.center,
          style: theme.textTheme.titleLarge,
        ),
        const Padding(
          padding: EdgeInsets.all(14),
          child: Text(
            '先在聊天里选择助手和模型。使用电脑时，请先连接设备。',
            textAlign: TextAlign.center,
          ),
        ),
        Center(
          child: FilledButton(
            onPressed: () => Navigator.maybePop(context),
            child: const Text('返回聊天'),
          ),
        ),
      ]);
    return _teamScroll([
      if (_view.data['historyUnavailable'] == true) _teamHistoryWarning,
      if (first)
        _teamField(
          '协作目标',
          _goal,
          (_) => setState(() {}),
          limit: 12000,
          goal: true,
        )
      else
        _goalCard(_view.goal),
      const SizedBox(height: 12),
      _teamHeading(
        context,
        summary ? '选择一位汇总成员' : '协作成员 · ${_chosen.length} / 5',
      ),
      if (available == 0)
        const Padding(
          padding: EdgeInsets.only(bottom: 12),
          child: Text('暂无可用成员。请检查设备连接或等当前任务结束。'),
        ),
      for (final choice in _chosen.values) _chosenCard(choice),
      OutlinedButton.icon(
        onPressed: _sending ? null : _select,
        icon: const Icon(Icons.person_add_alt_rounded),
        label: const Text('选择成员'),
      ),
      if (problem != null)
        Padding(
          padding: const EdgeInsets.only(top: 12),
          child: Text(
            problem,
            style: TextStyle(
              color:
                  summary &&
                      _chosen.isNotEmpty &&
                      _chosen.values.first.sources.isEmpty
                  ? colors.primary
                  : colors.error,
            ),
          ),
        ),
      const SizedBox(height: 12),
      FilledButton.icon(
        onPressed: !_sending && _canPreview(_view) ? _preview : null,
        icon: const Icon(Icons.preview_outlined),
        label: const Text('预览发送内容'),
      ),
      if (!first)
        TextButton(
          onPressed: _sending ? null : _back,
          child: const Text('返回进度'),
        ),
    ], key: const ValueKey('compose'));
  }

  Widget _chosenCard(_TeamPick pick) {
    final peer = pick.peer;
    final ready = _view.available(peer);
    final role = _teamRoles[pick.role];
    final meta = [
      _teamMeta(peer),
      if (!ready)
        '会话已变化'
      else ...[
        if (pick.role != 'none') role,
        if (pick.assignment.isNotEmpty) pick.assignment,
        if (pick.sources.isNotEmpty) '分享 ${pick.sources.length} 份回复',
        if (pick.options.isNotEmpty) '${pick.options.length} 个编号选项',
      ],
    ];
    return _teamCard(
      context,
      inset: false,
      ListTile(
        title: Text(
          _view.name(peer),
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
        ),
        subtitle: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              meta.join(' · '),
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
            ),
            if (ready)
              Text(
                '设置分工与分享',
                style: TextStyle(color: Theme.of(context).colorScheme.primary),
              ),
          ],
        ),
        trailing: IconButton(
          tooltip: '取消选择',
          icon: const Icon(Icons.close_rounded),
          onPressed: _sending
              ? null
              : () => setState(() => _chosen.remove(pick.id)),
        ),
        onTap: !_sending && ready ? () => _edit(pick) : null,
      ),
    );
  }

  Widget _prompt(Wire row) {
    final prompt = _teamString(row['prompt']);
    final refs = _teamIds(row['sources']);
    final options = records(row['options']);
    final title = _view.name(row);
    final theme = Theme.of(context);
    return _teamCard(
      context,
      Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: theme.textTheme.titleMedium),
          Text(
            _teamMeta(row, directory: true),
            style: theme.textTheme.bodySmall,
          ),
          if (refs.isNotEmpty) ...[
            const SizedBox(height: 8),
            Text(
              '将收到 ${refs.length} 份回复',
              style: TextStyle(color: theme.colorScheme.primary),
            ),
            for (final id in refs)
              Text(
                _view.runs[id] == null
                    ? '来源已失效'
                    : _view.sourceLabel(_view.runs[id]!),
              ),
          ],
          if (options.isNotEmpty) ...[
            const SizedBox(height: 8),
            const Text('建议编号只生成委派预览，每次发送都要另行确认。'),
            for (final option in options)
              Text(
                '${option['number']} · ${_view.label(option['target'])} · ${_teamString(option['assignment'])}',
              ),
          ],
          const Divider(height: 24),
          Text(prompt, maxLines: 6, overflow: TextOverflow.ellipsis),
          TextButton.icon(
            onPressed: () => _teamRead(context, title, prompt),
            icon: const Icon(Icons.article_outlined, size: 18),
            label: const Text('查看全文'),
          ),
        ],
      ),
    );
  }

  String _pairMember(dynamic id) {
    final row = _view.recipients[id] ?? _view.peers[id];
    if (row == null) return '不可用的成员';
    final path = _inboxText(row['cwd']);
    return '${_view.name(row)} · ${_inboxText(row['hostName'])}\n${path.isEmpty ? '目录未知' : path}';
  }

  Widget _pairCard(Wire pair, bool blocked) {
    final first = _teamString(pair['first']),
        second = _teamString(pair['second']);
    final key = (first, second);
    final text = '${_pairMember(first)}\n\n${_pairMember(second)}';
    if (blocked) return _teamCard(context, Text(text));
    return _teamCard(
      context,
      inset: false,
      Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 14, 16, 4),
            child: Text(text, style: Theme.of(context).textTheme.bodyMedium),
          ),
          const Divider(height: 8),
          CheckboxListTile(
            value: _independent.contains(key),
            onChanged: _sending || !_view.validPreview
                ? null
                : (value) => setState(() {
                    if (value == true) {
                      _independent.add(key);
                    } else {
                      _independent.remove(key);
                    }
                  }),
            controlAffinity: ListTileControlAffinity.leading,
            title: const Text('我确认这两个目录相互独立'),
          ),
        ],
      ),
    );
  }

  Widget _review() {
    final conflicts = _view.conflicts;
    final color = Theme.of(context).colorScheme.error;
    final valid = _view.validPreview;
    final owner = _view.runs[_view.preview['delegatedBy']];
    final proposal = owner == null ? null : _view.suggestion(owner);
    return _teamScroll([
      _teamHeading(
        context,
        '${_teamStage(_view.preview)} · ${_view.outgoing.length} 位接收人',
      ),
      if (owner != null && proposal != null)
        Padding(
          padding: const EdgeInsets.only(bottom: 8),
          child: Text('${_view.name(owner)} 建议第 ${proposal['number']} 项'),
        ),
      for (final row in _view.outgoing) _prompt(row),
      if (conflicts.isNotEmpty) ...[
        Text('目录冲突，请分开执行或等待其他任务结束。', style: TextStyle(color: color)),
        const SizedBox(height: 10),
        for (final pair in conflicts) _pairCard(pair, true),
      ] else if (!valid)
        Text('预览已失效，请返回修改后重新预览。', style: TextStyle(color: color))
      else if (_view.unknown.isNotEmpty) ...[
        _teamHeading(context, '无法自动核实目录，请逐对确认'),
        for (final pair in _view.unknown) _pairCard(pair, false),
      ],
      FilledButton.icon(
        onPressed: _canConfirm(_view) ? _confirm : null,
        icon: const Icon(Icons.send_rounded),
        label: const Text('确认发送'),
      ),
      TextButton(onPressed: _sending ? null : _back, child: const Text('返回修改')),
    ], key: _DrawerKey(('review', _view.token)));
  }

  Widget _result(Wire entry) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final name = _view.name(entry);
    final state = entry['state'];
    final leave = entry['canLeave'] == true;
    final answer = _teamString(entry['answer']);
    final assignment = _teamString(entry['assignment']);
    final recipients = _teamIds(entry['recipients']);
    final share = _teamIds(entry['sources']);
    final suggestion = _view.suggestion(entry);
    final role = entry['role'];
    final status = entry['leaving'] == true && state == 'stopping'
        ? '正在退出'
        : _teamStates[state] ?? '待核对';
    final error = const [
      'cancelFailed',
      'unconfirmed',
      'missing',
      'changed',
      'error',
    ].contains(state);
    final live = _view.peers[entry['id']];
    final canLocate = live != null && _teamSame(entry, live);
    return _teamCard(
      context,
      Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  name,
                  style: theme.textTheme.titleMedium,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              if (leave)
                IconButton(
                  tooltip: entry['leaving'] == true ? '重试退出' : '移出成员',
                  onPressed: _sending ? null : () => _manage('leave', entry),
                  icon: const Icon(Icons.person_remove_outlined),
                ),
            ],
          ),
          Text(
            [
              _teamMeta(entry),
              if (role != 'none' && _teamRoles.containsKey(role))
                _teamRoles[role],
            ].join(' · '),
            style: theme.textTheme.bodySmall,
          ),
          const SizedBox(height: 5),
          Text(
            status,
            style: theme.textTheme.labelLarge?.copyWith(
              color: error
                  ? colors.error
                  : state == 'waiting'
                  ? (colors.brightness == Brightness.light
                        ? const Color(0xff93500e)
                        : const Color(0xffffc587))
                  : colors.primary,
            ),
          ),
          if (_teamIds(_view.data['retryableReads']).contains(entry['runId']))
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton(
                onPressed: _sending
                    ? null
                    : () => _action({
                        'op': 'read',
                        'id': entry['id'],
                        'runId': entry['runId'],
                      }),
                child: const Text('重新读取答复'),
              ),
            ),
          if (_teamIds(_view.data['releasable']).contains(entry['runId']))
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton(
                onPressed: _sending ? null : () => _manage('release', entry),
                child: const Text('解除占用'),
              ),
            ),
          if (assignment.isNotEmpty) ...[
            const SizedBox(height: 6),
            Text(assignment, maxLines: 3, overflow: TextOverflow.ellipsis),
          ],
          if (share.isNotEmpty)
            Text('引用 ${share.length} 份结果', style: theme.textTheme.bodySmall),
          if (recipients.isNotEmpty)
            Text(
              '后续引用 · ${recipients.map(_view.label).join('、')}',
              style: theme.textTheme.bodySmall,
            ),
          if (state == 'done' &&
              answer.isNotEmpty &&
              entry['leaving'] != true) ...[
            const Divider(height: 20),
            Text(answer, maxLines: 4, overflow: TextOverflow.ellipsis),
            if (entry['clipped'] == true) const Text('结果已截断，可到原会话查看全文'),
          ],
          if (suggestion == null &&
              records(entry['options']).isNotEmpty &&
              state == 'done' &&
              _view.canStart &&
              !_view.hasDelegated &&
              _view.last.any((row) => row['runId'] == entry['runId']))
            const Text('未能核对编号或成员状态，请手动分工。'),
          if (suggestion != null) ...[
            const SizedBox(height: 8),
            Text('建议委派给 ${_view.label(suggestion['target'])}'),
            Text(
              _teamString(suggestion['assignment']),
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
            ),
            FilledButton.tonal(
              onPressed: _sending ? null : () => _followup(entry),
              child: const Text('预览委派'),
            ),
          ],
          if (canLocate || answer.isNotEmpty)
            Wrap(
              spacing: 12,
              children: [
                if (state == 'done' &&
                    answer.isNotEmpty &&
                    entry['leaving'] != true)
                  TextButton(
                    onPressed: () => _teamRead(context, name, answer),
                    child: const Text('查看结果'),
                  ),
                if (canLocate)
                  TextButton.icon(
                    onPressed: _sending ? null : () => _locate(entry),
                    icon: const Icon(Icons.open_in_new_rounded, size: 17),
                    label: const Text('原会话'),
                  ),
              ],
            ),
        ],
      ),
    );
  }

  Widget _history() {
    final phases = _view.phases;
    final stage =
        phases.where((p) => p['id'] == _displayed).firstOrNull ?? phases.last;
    final latest = stage == phases.last;
    final rows = records(stage['entries']);
    final index = phases.indexOf(stage);
    final current = _view.last;
    final done = current.where((e) => e['active'] != true).length;
    return _teamScroll([
      if (_view.data['historyUnavailable'] == true) _teamHistoryWarning,
      _goalCard(_view.goal),
      if (_view.active) ...[
        _teamHeading(context, '当前进度 · $done / ${current.length} 已结束'),
        OutlinedButton.icon(
          onPressed:
              _sending ||
                  current.every(
                    (e) => e['active'] != true || e['state'] == 'stopping',
                  )
              ? null
              : () => _manage('stop'),
          icon: const Icon(Icons.stop_rounded),
          label: const Text('停止协作'),
        ),
      ] else if (_view.canStart)
        Wrap(
          spacing: 8,
          runSpacing: 6,
          children: [
            FilledButton.tonal(
              onPressed: _sending ? null : () => _begin('work'),
              child: const Text('继续分工'),
            ),
            OutlinedButton(
              onPressed: _sending ? null : () => _begin('discuss'),
              child: const Text('讨论方案'),
            ),
            if (_view.sources.isNotEmpty)
              OutlinedButton(
                onPressed: _sending ? null : () => _begin('summary'),
                child: const Text('手动汇总'),
              ),
          ],
        )
      else
        Text(_view.stopped ? '协作已停止，清空记录后可重新开始' : '已达 8 轮上限，清空记录后可重新开始'),
      const SizedBox(height: 12),
      if (phases.length > 1)
        SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: Row(
            children: [
              for (final (i, p) in phases.indexed.toList().reversed)
                Padding(
                  padding: const EdgeInsets.only(right: 6),
                  child: ChoiceChip(
                    showCheckmark: false,
                    selected: i == index,
                    onSelected: (_) =>
                        setState(() => _displayed = p['id'] as String?),
                    label: Text('第 ${i + 1} 轮 · ${_teamStage(p)}'),
                  ),
                ),
            ],
          ),
        )
      else
        _teamHeading(context, '第 1 轮 · ${_teamStage(stage)}'),
      if (!latest && _view.active)
        TextButton(
          onPressed: () => setState(() => _displayed = null),
          child: const Text('回到当前进度'),
        ),
      for (final row in rows) _result(row),
    ], key: const ValueKey('progress'));
  }

  @override
  Widget build(BuildContext context) {
    final reviewing = _view.reviewing;
    final history = !reviewing && _view.phases.isNotEmpty && !_editing;
    final title = reviewing
        ? '核对发送内容'
        : _editing
        ? switch (_phase) {
            'summary' => '手动汇总',
            'discuss' => '讨论方案',
            _ => '继续分工',
          }
        : '团队协作';
    return PopScope<void>(
      canPop: reviewing
          ? _view.token.isEmpty || _submitted == _view.token
          : !_editing,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _back();
      },
      child: StudioToolPage(
        title: Text(title, maxLines: 1, overflow: TextOverflow.ellipsis),
        actions: [
          if (!reviewing &&
              !_editing &&
              !_resume &&
              _historyRevision(_view.data) != null)
            Tooltip(
              message: '协作历史',
              child: TextButton.icon(
                onPressed: _sending ? null : _openHistory,
                icon: const Icon(Icons.history_rounded, size: 20),
                label: const Text('历史'),
              ),
            ),
          if (history && !_view.active)
            IconButton(
              tooltip: _historyRevision(_view.data) == null ? '清空记录' : '清空当前协作',
              onPressed: _sending ? null : () => _manage('reset'),
              icon: const Icon(Icons.delete_outline_rounded),
            ),
        ],
        body: Column(
          children: [
            if (_sending)
              const LinearProgressIndicator(semanticsLabel: '正在处理协作请求'),
            Expanded(
              child: reviewing
                  ? _review()
                  : history
                  ? _history()
                  : _compose(),
            ),
          ],
        ),
      ),
    );
  }
}

class _TeamMembers extends StatefulWidget {
  const _TeamMembers({
    required this.chat,
    required this.selected,
    required this.single,
  });
  final ChatModel chat;
  final Map<String, _TeamPick> selected;
  final bool single;
  @override
  State<_TeamMembers> createState() => _TeamMembersState();
}

class _TeamMembersState extends State<_TeamMembers> {
  late final selected = Map<String, _TeamPick>.of(widget.selected);
  String query = '';
  int get limit => widget.single ? 1 : 5;

  Widget _member(_TeamView view, Wire peer) {
    final id = peer['id'] as String;
    final checked = selected.containsKey(id);
    final duplicate = selected.values.any(
      (p) =>
          p.id != id &&
          p.peer['host'] == peer['host'] &&
          p.peer['session'] == peer['session'],
    );
    final reason = checked && !view.available(selected[id]!.peer)
        ? '原会话已变化，请取消选择'
        : view.departed.contains(id)
        ? '已退出'
        : peer['busy'] == true
        ? '忙碌中'
        : !view.available(peer)
        ? '暂不可用'
        : duplicate
        ? '同一会话已加入'
        : !checked && !widget.single && selected.length >= limit
        ? '已选满'
        : null;
    return _teamCard(
      context,
      inset: false,
      CheckboxListTile(
        title: Text(
          view.name(peer),
          maxLines: 2,
          overflow: TextOverflow.ellipsis,
        ),
        subtitle: Text(
          [
            if (reason != null) reason,
            _teamMeta(peer, directory: true),
          ].join(' · '),
          maxLines: 3,
          overflow: TextOverflow.ellipsis,
        ),
        value: checked,
        selected: checked,
        onChanged: reason != null && !checked
            ? null
            : (value) => setState(() {
                if (checked) {
                  selected.remove(id);
                  return;
                }
                if (widget.single) selected.clear();
                selected[id] = _TeamPick(peer);
              }),
      ),
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.chat,
    builder: (context, _) {
      final view = _TeamView(widget.chat.teamBoard);
      final stale = selected.values
          .where((p) => !view.available(p.peer))
          .toList();
      final people = view.peers.values
          .where(
            (p) =>
                query.isEmpty ||
                '${view.name(p)} ${_teamMeta(p, directory: true)}'
                    .toLowerCase()
                    .contains(query),
          )
          .toList();
      return StudioToolPage(
        title: const Text('选择成员', maxLines: 1, overflow: TextOverflow.ellipsis),
        actions: [
          TextButton(
            onPressed: stale.isNotEmpty || !view.canStart || view.reviewing
                ? null
                : () => Navigator.pop(context, selected),
            child: const Text('完成选择'),
          ),
        ],
        body: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 760),
            child: ListView.builder(
              keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
              padding: const EdgeInsets.fromLTRB(16, 8, 16, 30),
              itemCount: 1 + (people.isEmpty ? 1 : people.length),
              itemBuilder: (context, index) {
                if (index == 0)
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      TextField(
                        decoration: const InputDecoration(
                          labelText: '搜索成员',
                          prefixIcon: Icon(Icons.search_rounded),
                        ),
                        autocorrect: false,
                        enableSuggestions: false,
                        onChanged: (value) =>
                            setState(() => query = value.trim().toLowerCase()),
                      ),
                      const SizedBox(height: 10),
                      _teamHeading(context, '已选 ${selected.length} / $limit'),
                      if (stale.isNotEmpty)
                        TextButton(
                          onPressed: () => setState(() {
                            for (final pick in stale) {
                              selected.remove(pick.id);
                            }
                          }),
                          child: const Text('移除失效成员'),
                        ),
                    ],
                  );
                if (people.isEmpty) return const Center(child: Text('没有匹配的会话'));
                return _member(view, people[index - 1]);
              },
            ),
          ),
        ),
      );
    },
  );
}

class _TeamOption {
  _TeamOption(this.target, [String value = ''])
    : text = TextEditingController(text: value);
  final String target;
  final TextEditingController text;
  Wire get wire => {'target': target, 'assignment': text.text};
}

class _TeamEditor extends StatefulWidget {
  const _TeamEditor({
    required this.chat,
    required this.pick,
    required this.people,
    required this.phase,
  });
  final ChatModel chat;
  final _TeamPick pick;
  final List<_TeamPick> people;
  final String phase;
  @override
  State<_TeamEditor> createState() => _TeamEditorState();
}

class _TeamEditorState extends State<_TeamEditor> {
  late final _text = TextEditingController(text: widget.pick.assignment);
  late final _sources = widget.pick.sources.toSet();
  late final _options = [
    for (final row in widget.pick.options)
      _TeamOption(_teamString(row['target']), _teamString(row['assignment'])),
  ];
  late String _role = widget.pick.role;
  @override
  void dispose() {
    _text.dispose();
    for (final option in _options) {
      option.text.dispose();
    }
    super.dispose();
  }

  List<_TeamPick> _targets(_TeamView view) => [
    for (final person in widget.people)
      if (person.id != widget.pick.id && view.available(person.peer)) person,
  ];
  bool _allowOptions(_TeamView view) =>
      widget.phase == 'work' &&
      !view.hasDelegated &&
      !widget.people.any((p) => p.id != widget.pick.id && p.options.isNotEmpty);
  List<String> _missing(_TeamView view) => _sources.where((id) {
    final row = view.runs[id];
    return row == null || !view.sharable(row);
  }).toList();
  bool _valid(_TeamView view) {
    if (!view.canStart ||
        view.reviewing ||
        !view.available(widget.pick.peer) ||
        !_teamInput(_text.text, 1000) ||
        _missing(view).isNotEmpty ||
        (widget.phase == 'summary' && _sources.isEmpty))
      return false;
    if (_options.isEmpty) return true;
    if (!_allowOptions(view)) return false;
    final ids = _targets(view).map((p) => p.id).toSet();
    return _options.every(
      (o) =>
          ids.contains(o.target) &&
          _teamInput(o.text.text, 1000, required: true),
    );
  }

  void _save() {
    if (!_valid(_TeamView(widget.chat.teamBoard))) return;
    Navigator.pop(
      context,
      _TeamPick(
        widget.pick.peer,
        role: _role,
        assignment: _text.text,
        sources: _sources.toList(),
        options: [for (final o in _options) o.wire],
      ),
    );
  }

  Widget _source(_TeamView view, Wire e) {
    final id = e['runId'] as String;
    final selected = _sources.contains(id);
    final answer = _teamString(e['answer']);
    final label = view.sourceLabel(e);
    return CheckboxListTile(
      value: selected,
      contentPadding: const EdgeInsets.symmetric(horizontal: 8),
      title: Text(label, maxLines: 2, overflow: TextOverflow.ellipsis),
      subtitle: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(_teamMeta(e), maxLines: 2, overflow: TextOverflow.ellipsis),
          Text(answer, maxLines: 3, overflow: TextOverflow.ellipsis),
          if (e['clipped'] == true) const Text('已截断，点文档图标核对分享范围'),
        ],
      ),
      secondary: IconButton(
        tooltip: '查看来源内容',
        icon: const Icon(Icons.article_outlined),
        onPressed: () => _teamRead(context, label, answer),
      ),
      onChanged: !selected && _sources.length >= 4
          ? null
          : (value) => setState(() {
              if (value == true) {
                _sources.add(id);
              } else {
                _sources.remove(id);
              }
            }),
    );
  }

  Widget _references(_TeamView view) {
    final missing = _missing(view);
    return _teamCard(
      context,
      inset: false,
      ExpansionTile(
        title: const Text('分享已有结果'),
        subtitle: Text('仅发给当前成员 · ${_sources.length} / 4'),
        initiallyExpanded: widget.phase == 'summary' || _sources.isNotEmpty,
        shape: const Border(),
        collapsedShape: const Border(),
        children: [
          if (missing.isNotEmpty)
            TextButton(
              onPressed: () => setState(() => _sources.removeAll(missing)),
              child: const Text('移除失效回复'),
            ),
          for (final row in view.sources) _source(view, row),
        ],
      ),
    );
  }

  Future<void> _add(_TeamView view) async {
    final targets = _targets(view);
    if (targets.isEmpty || _options.length >= 4) return;
    FocusScope.of(context).unfocus();
    final person = await showDialog<_TeamPick>(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: const Text('选择委派对象'),
        children: [
          for (final target in targets)
            ListTile(
              title: Text(view.name(target.peer)),
              subtitle: Text(_teamMeta(target.peer)),
              onTap: () => Navigator.pop(ctx, target),
            ),
        ],
      ),
    );
    if (mounted &&
        person != null &&
        _TeamView(widget.chat.teamBoard).available(person.peer)) {
      setState(() => _options.add(_TeamOption(person.id)));
    }
  }

  void _remove(_TeamOption option) {
    FocusScope.of(context).unfocus();
    setState(() => _options.remove(option));
    WidgetsBinding.instance.addPostFrameCallback((_) => option.text.dispose());
  }

  Widget _numbered(_TeamView view) {
    final targets = _targets(view);
    return _teamCard(
      context,
      inset: false,
      ExpansionTile(
        title: const Text('编号分工'),
        subtitle: const Text('让这位成员建议一个编号，委派前再由你确认。'),
        initiallyExpanded: _options.isNotEmpty,
        shape: const Border(),
        collapsedShape: const Border(),
        childrenPadding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
        children: [
          for (final (index, option) in _options.indexed)
            Padding(
              key: ObjectKey(option),
              padding: const EdgeInsets.only(bottom: 8),
              child: Column(
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          targets.any((t) => t.id == option.target)
                              ? '${index + 1} · ${view.label(option.target)}'
                              : '目标已失效，请移除此项',
                        ),
                      ),
                      IconButton(
                        tooltip: '移除选项 ${index + 1}',
                        onPressed: () => _remove(option),
                        icon: const Icon(Icons.remove_circle_outline_rounded),
                      ),
                    ],
                  ),
                  _teamField(
                    '选项 ${index + 1} 的任务',
                    option.text,
                    (_) => setState(() {}),
                    option: true,
                  ),
                ],
              ),
            ),
          if (_options.length < 4)
            TextButton.icon(
              onPressed: targets.isEmpty ? null : () => _add(view),
              label: const Text('添加选项'),
              icon: const Icon(Icons.add_rounded),
            ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: widget.chat,
    builder: (context, _) {
      final view = _TeamView(widget.chat.teamBoard);
      final row = widget.pick.peer;
      final valid = view.available(row) && view.canStart && !view.reviewing;
      return StudioToolPage(
        title: const Text(
          '分工与分享',
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
        ),
        actions: [
          TextButton(
            onPressed: _valid(view) ? _save : null,
            child: const Text('保存'),
          ),
        ],
        body: !valid
            ? const Center(child: Text('成员或轮次已变化，请返回重新选择。'))
            : _teamScroll([
                _teamHeading(context, view.name(row)),
                Text(
                  _teamMeta(row, directory: true),
                  style: Theme.of(context).textTheme.bodySmall,
                ),
                const SizedBox(height: 16),
                _teamField('具体分工', _text, (_) => setState(() {})),
                const SizedBox(height: 12),
                _teamHeading(context, '角色（可选）'),
                Wrap(
                  spacing: 6,
                  runSpacing: 5,
                  children: [
                    for (final role in _teamRoles.entries)
                      ChoiceChip(
                        selected: _role == role.key,
                        showCheckmark: false,
                        onSelected: (_) => setState(() => _role = role.key),
                        label: Text(role.value),
                      ),
                  ],
                ),
                const SizedBox(height: 14),
                if (view.sources.isNotEmpty || _sources.isNotEmpty)
                  _references(view),
                if (_options.isNotEmpty ||
                    _allowOptions(view) && _targets(view).isNotEmpty)
                  _numbered(view),
              ]),
      );
    },
  );
}
