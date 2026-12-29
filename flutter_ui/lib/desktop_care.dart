part of 'main.dart';

// 仅使用电脑提供的公开名称和版本。进程错误统一按协议码翻译。
String _careText(dynamic value, [String fallback = '']) {
  if (value is! String ||
      value.length > 1024 ||
      RegExp(
        r'\b(?:bearer\s+\S+|(?:api[-_]?key|token|cookie|authorization|ticket|nonce)\s*[:=]|sk-[a-z0-9_-]{10,})',
        caseSensitive: false,
      ).hasMatch(value))
    return fallback;
  final text = value
      .replaceAll(RegExp(r'[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]'), ' ')
      .trim();
  return text.isEmpty ? fallback : text;
}

bool _careId(dynamic value) => value is String && value.trim().isNotEmpty;
const _careActive = {'pending', 'installing', 'verifying', 'activating'};
const _careDone = {'ready', 'failed', 'cancelled', 'expired', 'denied'};
String _careCause(dynamic code) => switch (code) {
  'forbidden' => '电脑授权已失效，请核对权限',
  'cancelled' => '已取消',
  'busy' => '电脑正在安装其他助手，请稍后重试',
  'stale' || 'conflict' => '电脑上的版本已变化，请重新核对',
  'npm_missing' => '电脑未找到配套的 npm',
  'node_version' => '电脑上的 Node.js 版本过低',
  'unsupported' => '此电脑暂不支持安装',
  'registry' => '电脑未能获取官方包信息',
  'install_failed' => '电脑安装失败，请重试',
  'invalid_package' => '安装包校验未通过',
  'invalid_version' => '未能确认安装版本',
  'downgrade' => '新版本低于当前版本，已停止',
  'storage' => '电脑无法写入安装目录',
  'no_space' => '电脑存储空间不足',
  'timeout' => '操作超时，请重试',
  'unavailable' => '请在电脑上打开审批窗口',
  'not_found' => '申请已失效，请在电脑上核对结果',
  _ => '操作未完成，请在电脑上核对',
};

String _careDuration(dynamic ms) {
  if (ms is! int || ms < 0) return '';
  final seconds = ms ~/ 1000;
  return seconds < 60 ? '$seconds 秒' : '${seconds ~/ 60} 分 ${seconds % 60} 秒';
}

String _careProgress(Wire job) {
  final state = job['state'];
  if (state == 'failed') return _careCause(job['code']);
  final stage = switch (state) {
    'pending' => '等待电脑确认',
    'installing' => '正在获取并安装官方包',
    'verifying' => '正在检查版本',
    'activating' => '正在切换版本',
    'ready' =>
      job['version'] == job['previousVersion'] && _careId(job['version'])
          ? '已是最新版'
          : '已就绪',
    'denied' => '电脑已拒绝',
    'cancelled' => '已取消',
    'expired' => '申请已过期',
    _ => '请在电脑上核对申请',
  };
  final elapsed = _careDuration(job['elapsedMs']);
  return [
    stage,
    if (_careActive.contains(state) && elapsed.isNotEmpty) elapsed,
  ].join(' · ');
}

// 同名助手、会话仍以原始标识定位，标识重复时不得猜测目标。
List<Wire> _careRows(dynamic rows) {
  final byId = <String, Wire?>{};
  for (final row in records(rows)) {
    final id = row['id'];
    if (id is String && id.isNotEmpty)
      byId[id] = byId.containsKey(id) ? null : row;
  }
  return byId.values.whereType<Wire>().toList();
}

class _CareSnapshot {
  _CareSnapshot(this.desk) : care = _networkMap(desk['care']);
  final Wire desk, care;
  bool get busy =>
      care['busy'] == true || desk['busy'] == true || !_careId(care['nonce']);
  bool get archive => care['archive'] == true;
  bool get loaded => care['loaded'] == true;
  String get name => _careText(desk['name'], '这台电脑');
  late final tools = _careRows(
    desk['tools'],
  ).where((row) => row['maintainable'] is bool).toList();
  late final live = _sessions('live');
  late final saved = _sessions('saved');
  List<Wire> _sessions(String field) {
    if (!archive) return const [];
    return _careRows(care[field]).where((row) {
      final seq = row['seq'];
      if (seq is! int || seq < 0 || !_careId(row['agent'])) return false;
      if (field == 'saved' || row['id'] != desk['session']) return true;
      return row['agent'] == desk['agent'] &&
          (desk['draft'] == null || desk['draft'] == '') &&
          desk['active'] != true &&
          desk['uncertain'] != true &&
          _networkMap(desk['approval']).isEmpty &&
          !const {'running', 'waiting', 'cancelling'}.contains(desk['status']);
    }).toList();
  }

  Wire? job(Wire row) {
    if (row['maintenance'] == null) return null;
    final job = _networkMap(row['maintenance']);
    if (job['agentId'] != row['id'] ||
        !_careId(job['jobId']) ||
        !const {'install', 'update'}.contains(job['action']) ||
        !(_careActive.contains(job['state']) ||
            _careDone.contains(job['state'])))
      return null;
    return job;
  }

  String? command(Wire row) {
    if (row['maintainable'] != true || row['managedVersion'] is! String)
      return null;
    final grants = desk['permissions'];
    if (grants is List && !grants.contains('install')) return null;
    final latest = job(row);
    if (row['maintenance'] != null && latest == null) return null;
    if (_careActive.contains(latest?['state'])) return 'cancel';
    return row['managedVersion'] == '' ? 'install' : 'update';
  }

  String agent(dynamic id) {
    final name = tools.where((row) => row['id'] == id).firstOrNull?['name'];
    final known = id is String ? _networkLabel(id) : '';
    return _careText(name, known == id || known.isEmpty ? '助手' : known);
  }

  // 确认框可能跨过设备重连、版本切换和新草稿，提交前按最新目录复核。
  bool accepts(_CareSnapshot shown, Wire args) {
    if (busy ||
        shown.busy ||
        shown.desk['session'] != desk['session'] ||
        shown.care['nonce'] != care['nonce'])
      return false;
    final op = args['action'];
    if (op == 'history')
      return archive &&
          (args['after'] == '' ||
              _careId(args['after']) && args['after'] == care['next']);
    if (op == 'archive' || op == 'restore') {
      final rows = op == 'archive' ? live : saved;
      return rows.any(
        (s) =>
            s['id'] == args['item'] &&
            s['agent'] == args['program'] &&
            s['seq'] == args['expected'],
      );
    }
    final row = tools.where((t) => t['id'] == args['program']).firstOrNull;
    final before = shown.tools
        .where((t) => t['id'] == args['program'])
        .firstOrNull;
    if (row == null ||
        before == null ||
        command(row) != op ||
        row['managedVersion'] != before['managedVersion'] ||
        job(row)?['jobId'] != shown.job(before)?['jobId'])
      return false;
    return op != 'cancel' || job(row)?['jobId'] == args['jobId'];
  }
}

class DesktopCare extends StatefulWidget {
  const DesktopCare({
    super.key,
    required this.chat,
    required this.shown,
    this.openArchive = false,
  });
  final bool openArchive;
  final ChatModel chat;
  final Wire shown;
  @override
  State<DesktopCare> createState() => _DesktopCareState();
}

class _DesktopCareState extends State<DesktopCare> {
  late final ChatModel _owner = widget.chat;
  late final Object? _id = widget.shown['id'], _ticket = widget.shown['ticket'];
  String _tab = 'tools';
  bool _leaving = false, _sending = false;
  bool _waitingForHistory = false;
  int _firstPage = 0;
  DialogRoute<bool>? _dialog;
  _CareSnapshot? _read() {
    final desk = _owner.desktop;
    if (_leaving ||
        widget.chat != _owner ||
        !_careId(_id) ||
        !_careId(_ticket) ||
        desk['id'] != _id ||
        desk['ticket'] != _ticket ||
        desk['phase'] != 'online' ||
        _networkMap(desk['care']).isEmpty)
      return null;
    return _CareSnapshot(desk);
  }

  @override
  void initState() {
    super.initState();
    _owner.addListener(_changed);
    final first = _read();
    if (first == null) {
      _leave();
    } else if (widget.openArchive && first.archive) {
      _tab = 'saved';
      _waitingForHistory = !first.loaded && _careId(first.care['nonce']);
      WidgetsBinding.instance.addPostFrameCallback((_) => _loadFirstPage());
    }
  }

  @override
  void didUpdateWidget(DesktopCare oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.shown['id'] != _id ||
        widget.shown['ticket'] != _ticket ||
        _read() == null)
      _leave();
  }

  @override
  void dispose() {
    _owner.removeListener(_changed);
    super.dispose();
  }

  void _changed() {
    if (_leaving) return;
    if (_read() == null) _leave();
    setState(() {});
    if (_waitingForHistory)
      WidgetsBinding.instance.addPostFrameCallback((_) => _loadFirstPage());
  }

  void _leave() {
    if (_leaving) return;
    _leaving = true;
    // 只移除本页及所属的确认框，避免误关稍后到达的通知页面。
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      final nav = Navigator.of(context);
      final page = ModalRoute.of(context);
      final dialog = _dialog;
      if (dialog != null && dialog.isActive) nav.removeRoute(dialog);
      if (page != null && page.isActive && !page.isFirst) nav.removeRoute(page);
    });
  }

  bool _enabled(_CareSnapshot view) => !_sending && !view.busy;
  Future<void> _send(_CareSnapshot shown, Wire args) async {
    if (!mounted ||
        _sending ||
        ModalRoute.of(context)?.isCurrent != true ||
        _read()?.accepts(shown, args) != true)
      return;
    setState(() => _sending = true);
    try {
      await _owner.desktopAction(shown.desk, 'care', {
        ...args,
        'nonce': shown.care['nonce'],
      });
    } finally {
      if (mounted) {
        setState(() => _sending = false);
        _loadFirstPage();
      }
    }
  }

  Future<void> _confirm(
    _CareSnapshot shown,
    Wire args,
    String title,
    String message,
    String submit,
  ) async {
    if (_dialog != null || _sending || _read()?.accepts(shown, args) != true)
      return;
    final dialog = DialogRoute<bool>(
      context: context,
      builder: (ctx) => ListenableBuilder(
        listenable: _owner,
        builder: (ctx, _) {
          final ok = mounted && _read()?.accepts(shown, args) == true;
          return AlertDialog(
            scrollable: true,
            title: Text(
              ok ? title : '状态已变化',
              maxLines: 3,
              overflow: TextOverflow.ellipsis,
            ),
            content: Text(ok ? message : '请返回列表重新核对。'),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('取消'),
              ),
              if (ok)
                FilledButton(
                  onPressed: () => Navigator.pop(ctx, true),
                  child: Text(submit),
                ),
            ],
          );
        },
      ),
    );
    _dialog = dialog;
    final yes = await Navigator.of(context).push(dialog);
    _dialog = null;
    if (yes == true && mounted) await _send(shown, args);
  }

  void _request(_CareSnapshot view, Wire row, String action) {
    final name = view.agent(row['id']);
    final job = view.job(row);
    final cancel = action == 'cancel';
    final operation = action == 'install' ? '安装' : '更新';
    _confirm(
      view,
      {
        'action': action,
        'program': row['id'],
        if (cancel) 'jobId': job!['jobId'],
      },
      cancel ? '撤回 $name 的申请？' : '申请$operation $name？',
      cancel
          ? '尝试在${view.name}停止本次申请，已生效的版本会保留。'
          : '需在电脑上批准。${view.name}会从官方仓库${operation}最新稳定版的私有副本，供新会话优先使用。已有程序和当前会话不受影响。',
      cancel ? '确认撤回' : '提交申请',
    );
  }

  void _move(_CareSnapshot view, Wire row, bool saved) {
    final label = saved ? '恢复' : '归档';
    final title = _careText(row['title'], '未命名会话');
    _confirm(
      view,
      {
        'action': saved ? 'restore' : 'archive',
        'item': row['id'],
        'program': row['agent'],
        'expected': row['seq'],
      },
      '${label}会话？',
      saved
          ? '将「$title」恢复到${view.name}，不会发送消息或重启任务。'
          : '将${view.name}上的「$title」移到归档，稍后可在这台电脑上恢复。',
      '确认$label',
    );
  }

  void _history(_CareSnapshot view, [String after = '']) {
    _waitingForHistory = false;
    if (after.isEmpty) setState(() => _firstPage++);
    _send(view, {'action': 'history', 'after': after});
  }

  // 仅在用户首次打开归档时等电脑空闲读一次，切到其他页即放弃，不重试任何修改。
  void _loadFirstPage() {
    if (!mounted || !_waitingForHistory) return;
    final view = _read();
    if (view == null || !view.archive || view.loaded || _tab != 'saved') {
      _waitingForHistory = false;
    } else if (_enabled(view)) {
      _history(view);
    }
  }

  void _choose(_CareSnapshot view, String tab) {
    setState(() => _tab = tab);
    _waitingForHistory =
        tab == 'saved' && !view.loaded && _careId(view.care['nonce']);
    _loadFirstPage();
  }

  Widget _card({
    required IconData icon,
    required String title,
    required String detail,
    String? state,
    bool failed = false,
    bool progressing = false,
    Widget? button,
  }) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final narrow =
        MediaQuery.sizeOf(context).width < 370 ||
        MediaQuery.textScalerOf(context).scale(16) > 21;
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: Material(
        color: colors.surface,
        shape: RoundedRectangleBorder(
          side: BorderSide(color: colors.outlineVariant.withValues(alpha: .5)),
          borderRadius: BorderRadius.circular(20),
        ),
        clipBehavior: Clip.antiAlias,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(14, 14, 12, 14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Padding(
                    padding: const EdgeInsets.only(top: 2),
                    child: Icon(icon, color: colors.primary, size: 22),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          title,
                          style: theme.textTheme.titleMedium,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                        ),
                        const SizedBox(height: 4),
                        Text(
                          detail,
                          style: theme.textTheme.bodySmall,
                          maxLines: 3,
                          overflow: TextOverflow.ellipsis,
                        ),
                        if (state != null) ...[
                          const SizedBox(height: 6),
                          Text(
                            state,
                            style: theme.textTheme.bodyMedium?.copyWith(
                              color: failed ? colors.error : colors.primary,
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                  if (!narrow && button != null) ...[
                    const SizedBox(width: 6),
                    button,
                  ],
                ],
              ),
              if (narrow && button != null)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Align(alignment: Alignment.centerRight, child: button),
                ),
              if (progressing) ...[
                const SizedBox(height: 10),
                LinearProgressIndicator(semanticsLabel: state),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Widget _tool(_CareSnapshot view, Wire row) {
    final job = view.job(row);
    final state = job?['state'];
    final managed = _careText(row['managedVersion']);
    final previous = _careText(row['version']);
    final detail = managed.isNotEmpty
        ? '私有副本 · $managed'
        : row['available'] == true
        ? ['已有程序', if (previous.isNotEmpty) previous].join(' · ')
        : '未安装私有副本';
    final op = view.command(row);
    final status = job != null
        ? _careProgress(job)
        : row['maintenance'] != null
        ? '请在电脑上核对申请'
        : op == null
        ? '电脑未开放维护'
        : null;
    return _card(
      title: view.agent(row['id']),
      icon: Icons.terminal_rounded,
      detail: detail,
      state: MediaQuery.textScalerOf(context).scale(16) > 21
          ? status?.replaceFirst(' · ', '\n')
          : status,
      failed: state == 'failed' || state == 'denied',
      progressing: _careActive.contains(state) && state != 'pending',
      button: op == null
          ? null
          : FilledButton.tonal(
              onPressed: _enabled(view) ? () => _request(view, row, op) : null,
              child: Text(switch (op) {
                'cancel' => '撤回申请',
                'update' => '申请更新',
                _ => '申请安装',
              }),
            ),
    );
  }

  Widget _session(_CareSnapshot view, Wire row, bool saved) {
    final time = row['time'];
    String two(int n) => n.toString().padLeft(2, '0');
    String? when;
    if (time is int && time > 0 && time <= 8640000000000000) {
      final date = DateTime.fromMillisecondsSinceEpoch(time);
      when =
          '${date.year}/${date.month}/${date.day} ${two(date.hour)}:${two(date.minute)}';
    }
    return _card(
      icon: saved ? Icons.inventory_2_outlined : Icons.forum_outlined,
      title: _careText(row['title'], '未命名会话'),
      detail: [
        view.agent(row['agent']),
        if (row['closed'] == true) '已关闭',
        if (when != null) when,
      ].join(' · '),
      button: FilledButton.tonal(
        onPressed: _enabled(view) ? () => _move(view, row, saved) : null,
        child: Text(saved ? '恢复' : '归档'),
      ),
    );
  }

  Widget _header(_CareSnapshot view, String tab) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final path = _careText(view.desk['cwd']);
    final tabs = {
      if (view.tools.isNotEmpty) 'tools': '助手',
      if (view.archive) ...{'live': '可归档', 'saved': '已归档'},
    };
    final error = _careText(view.care['problem']);
    final issue = RegExp(r'^[\u3400-\u9fff，。、：！？ ]{1,100}$').hasMatch(error)
        ? error
        : _careCause(error);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.computer_rounded, color: colors.primary),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      view.name,
                      style: theme.textTheme.titleMedium,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    if (path.isNotEmpty)
                      Text(
                        path,
                        style: theme.textTheme.bodySmall,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                  ],
                ),
              ),
            ],
          ),
          if (tabs.length > 1) ...[
            const SizedBox(height: 10),
            Wrap(
              spacing: 6,
              children: [
                for (final choice in tabs.entries)
                  ChoiceChip(
                    showCheckmark: false,
                    selected: choice.key == tab,
                    label: Text(
                      choice.value,
                      style: TextStyle(
                        color: choice.key == tab
                            ? colors.onPrimary
                            : colors.onSurface,
                      ),
                    ),
                    selectedColor: colors.primary,
                    backgroundColor: colors.surface,
                    shape: const StadiumBorder(),
                    side: BorderSide.none,
                    onSelected: (_) => _choose(view, choice.key),
                  ),
              ],
            ),
          ],
          if (error.isNotEmpty) ...[
            const SizedBox(height: 8),
            Text(
              issue,
              style: theme.textTheme.bodyMedium?.copyWith(color: colors.error),
            ),
          ],
          if (view.care['busy'] == true || _sending) ...[
            const SizedBox(height: 10),
            const LinearProgressIndicator(semanticsLabel: '正在处理请求'),
          ],
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final view = _read();
    if (view == null)
      return const StudioToolPage(
        title: Text('助手与会话'),
        body: Center(child: Text('连接已失效')),
      );
    final tab = !view.archive
        ? 'tools'
        : _tab == 'tools' && view.tools.isEmpty
        ? 'live'
        : _tab;
    final saved = tab == 'saved';
    final rows = switch (tab) {
      'tools' => view.tools,
      'live' => view.live,
      _ => view.saved,
    };
    final next = view.care['next'];
    final empty = switch (tab) {
      'tools' => '暂无可管理的助手',
      'live' => '暂无可归档会话。这里只显示已结束且没有草稿的会话。',
      _ =>
        view.loaded
            ? '暂无归档'
            : _waitingForHistory || view.care['busy'] == true || _sending
            ? '正在等待电脑…'
            : '归档尚未载入',
    };
    return StudioToolPage(
      title: const Text('助手与会话', maxLines: 1, overflow: TextOverflow.ellipsis),
      actions: [
        if (saved)
          IconButton(
            tooltip: '刷新归档',
            onPressed: _enabled(view) ? () => _history(view) : null,
            icon: const Icon(Icons.refresh_rounded),
          ),
      ],
      body: Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 760),
          child: ListView.builder(
            key: ValueKey((tab, saved ? _firstPage : 0)),
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 24),
            itemCount:
                1 +
                (rows.isEmpty ? 1 : rows.length) +
                (saved && _careId(next) ? 1 : 0),
            itemBuilder: (ctx, index) {
              if (index == 0) return _header(view, tab);
              if (rows.isEmpty && index == 1)
                return Padding(
                  padding: const EdgeInsets.all(24),
                  child: Text(empty, textAlign: TextAlign.center),
                );
              if (index > rows.length)
                return Center(
                  child: TextButton(
                    onPressed: _enabled(view)
                        ? () => _history(view, next as String)
                        : null,
                    child: const Text('加载更多'),
                  ),
                );
              final row = rows[index - 1];
              return tab == 'tools'
                  ? _tool(view, row)
                  : _session(view, row, saved);
            },
          ),
        ),
      ),
    );
  }
}
