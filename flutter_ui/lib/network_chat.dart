part of 'main.dart';

String _networkLabel(String? value) => switch (value) {
  'win32' => 'Windows',
  'darwin' => 'Mac',
  'linux' => 'Linux',
  'CODEX' => 'Codex',
  'CLAUDE' => 'Claude Code',
  'GEMINI' => 'Gemini CLI',
  'OPENCODE' => 'OpenCode',
  'GOOSE' => 'Goose',
  'PI' => 'Pi',
  'QWEN' => 'Qwen Code',
  'ANTIGRAVITY' => 'Antigravity',
  'idle' => '新对话',
  'waiting' => '待确认',
  'running' => '运行中',
  'cancelling' => '正在停止',
  'failed' => '失败',
  'interrupted' => '已中断',
  'cancelled' => '已取消',
  'completed' => '已完成',
  'online' => '在线',
  'offline' => '暂时离线',
  'paused' => '已断开',
  'connecting' => '正在连接',
  'blocked' => '需要核对',
  'started' => '调用工具',
  'declined' => '已拒绝',
  'add' => '新增文件',
  'update' => '修改文件',
  'delete' => '删除文件',
  _ => value ?? '',
};

// 仅展示当前连接的身份核验耗时，不是持续探测的网速。
String? _desktopVerification(Wire frame) {
  final ms = frame['connectMs'];
  if (frame['phase'] != 'online' || ms is! int || ms < 0) return null;
  return '上次核验 ${ms == 0 ? '<1' : ms} ms';
}

Wire _networkMap(dynamic value) => value is Map ? Wire.from(value) : const {};
bool _downloads(Wire desk) =>
    desk['permissions'] is List &&
    (desk['permissions'] as List).contains('files.read');

String _desktopAgentDetail(Wire desk, Wire item) {
  final gemini = item['id'] == 'GEMINI';
  final fileApprovals = item['id'] == 'QWEN' || item['id'] == 'OPENCODE';
  if (item['available'] != true) {
    if (gemini) return '请在电脑上检查 CLI 版本、API Key 和模型';
    return fileApprovals ? '请在电脑上检查版本和配置' : '未找到可用的程序';
  }
  final version = item['version'] as String? ?? '';
  final installed = version.isEmpty ? '已安装' : version;
  if (gemini) return '$installed · 仅对话 · 电脑 API Key';
  if (!fileApprovals) return installed;
  // 文件权限属于本次配对，不能沿用本机或另一台电脑的设置。
  final permissions = desk['permissions'];
  final scope = permissions is List && permissions.contains('files.write')
      ? '读写文件需确认'
      : _downloads(desk)
      ? '读取文件需确认'
      : '仅对话';
  return '$installed · $scope';
}

bool _hasDesktopTerminal(Wire desk) =>
    desk['phase'] == 'online' &&
    desk['terminal'] == true &&
    desk['ticket'] is String &&
    (desk['ticket'] as String).isNotEmpty &&
    desk['permissions'] is List &&
    // 临时许可由宿主核对当前设备和配对版本，不能写入二维码签发的长期权限。
    ((desk['permissions'] as List).contains('terminal') ||
        desk['terminalTemporary'] == true);

bool _hasDesktopCode(Wire desk) =>
    desk['phase'] == 'online' &&
    desk['terminalCode'] is String &&
    RegExp(r'^[0-9a-f]{8}$').hasMatch(desk['terminalCode'] as String);

void _openDesktopTerminal(BuildContext context, ChatModel chat, Wire shown) {
  bool current() {
    final now = chat.desktop;
    return _hasDesktopTerminal(now) &&
        now['ticket'] == shown['ticket'] &&
        now['id'] == shown['id'];
  }

  if (!_hasDesktopTerminal(shown) || !current()) return;
  TerminalPage page() => TerminalPage(
    desktopScope: shown['ticket'] as String,
    desktopName: shown['name'] as String? ?? '电脑',
    sessionId: 'desktop',
    onSession: (_) {},
    stillConnected: current,
  );
  FocusManager.instance.primaryFocus?.unfocus();
  chat.home.currentState?.closeDrawer();
  unawaited(
    Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        builder: (_) => ListenableBuilder(
          listenable: chat,
          child: page(),
          // 只有原连接失效时更新终端，避免每个聊天增量都触发终端重建。
          builder: (_, child) => current() ? child! : page(),
        ),
      ),
    ),
  );
}

// 刷新时宿主会重连并换票。面板只跟踪原设备、项目和会话，每次操作仍用当前票据。
Future<void> _desktopConnection(
  BuildContext context,
  ChatModel chat,
  Wire shown,
) async {
  if (!_hasDesktopCode(shown) || chat.desktop['ticket'] != shown['ticket'])
    return;
  FocusManager.instance.primaryFocus?.unfocus();
  var expired = false;
  var hadTerminal = _hasDesktopTerminal(shown);
  final chosen = await showModalBottomSheet<Wire>(
    context: context,
    showDragHandle: true,
    useSafeArea: true,
    isScrollControlled: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => ListenableBuilder(
      listenable: chat,
      builder: (ctx, _) {
        final now = chat.desktop;
        final online = now['phase'] == 'online';
        if (!const ['id', 'session', 'cwd'].every((k) => now[k] == shown[k]) ||
            online && now['terminalCode'] != shown['terminalCode']) {
          expired = true;
        }
        if (expired || !online) {
          return SafeArea(
            top: false,
            child: ListTile(
              title: Text(
                expired
                    ? '连接已变化，请重新打开'
                    : now['phase'] == 'connecting'
                    ? '正在刷新电脑能力…'
                    : '电脑已断开，请重新连接',
              ),
              onTap: () => Navigator.pop(ctx),
            ),
          );
        }
        final terminal = _hasDesktopTerminal(now);
        final temporary = terminal && now['terminalTemporary'] == true;
        final paired =
            now['permissions'] is List &&
            (now['permissions'] as List).contains('terminal');
        hadTerminal |= terminal;
        final theme = Theme.of(ctx);
        final status = temporary
            ? '临时允许申请终端'
            : terminal
            ? '已允许申请终端'
            : hadTerminal
            ? '终端许可已失效'
            : '终端尚未开放';
        return SafeArea(
          top: false,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(22, 0, 22, 18),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('连接与权限', style: theme.textTheme.titleLarge),
                const SizedBox(height: 6),
                Text(
                  '${now['name']} · ${now['cwd']}',
                  style: theme.textTheme.bodyMedium?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
                if (_desktopVerification(now) case final String elapsed)
                  Text(
                    elapsed,
                    style: theme.textTheme.bodyMedium?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
                    ),
                  ),
                const SizedBox(height: 18),
                Text('本机编号', style: theme.textTheme.labelLarge),
                Text(
                  now['terminalCode'] as String,
                  style: theme.textTheme.headlineMedium?.copyWith(
                    letterSpacing: 2,
                    color: theme.colorScheme.primary,
                  ),
                ),
                const SizedBox(height: 18),
                Text(status, style: theme.textTheme.titleMedium),
                const SizedBox(height: 4),
                Text(
                  terminal
                      ? temporary
                            ? '停用终端或退出电脑服务后，临时许可失效。新建终端仍需电脑批准。'
                            : '每次新建终端都需电脑批准。'
                      : paired
                      ? '在电脑输入 t 启用终端，然后刷新。'
                      : '在电脑输入 t 启用终端，再输入 t 选 a，填入本机编号。确认后在这里刷新。',
                ),
                const SizedBox(height: 18),
                Wrap(
                  spacing: 12,
                  runSpacing: 8,
                  children: [
                    if (terminal)
                      FilledButton(
                        onPressed: () => Navigator.pop(ctx, now),
                        child: const Text('打开电脑终端'),
                      ),
                    FilledButton.tonalIcon(
                      onPressed: () => chat.desktopAction(now, 'refresh'),
                      icon: const Icon(Icons.sync_rounded, size: 18),
                      label: const Text('刷新电脑能力'),
                    ),
                  ],
                ),
              ],
            ),
          ),
        );
      },
    ),
  );
  // 刷新、更换票据后原对话组件已重新创建，用当前主页打开，入口再核对新票据。
  final home = chat.home.currentContext;
  if (home != null &&
      home.mounted &&
      !expired &&
      chosen != null &&
      ModalRoute.of(home)?.isCurrent == true) {
    _openDesktopTerminal(home, chat, chosen);
  }
}

List<(String, IconData, String)> _networkShortcuts(Wire desk) => [
  ('hosts', Icons.devices_rounded, '设备'),
  if (_downloads(desk) && desk['phase'] == 'online')
    ('files', Icons.folder_outlined, '文件'),
  if (_hasDesktopTerminal(desk))
    ('desktopTerminal', Icons.terminal_rounded, '终端')
  else if (desk['phase'] != 'connecting')
    ('refresh', Icons.sync_rounded, desk['phase'] == 'online' ? '刷新' : '重新连接'),
  ('back', Icons.arrow_back_rounded, '返回'),
];

List<Wire> _networkSessions(_DrawerHost? host) {
  if (host == null || !host.online || host.kind != 'desktop') return const [];
  final out = <Wire>[];
  final seen = <(String, String)>{};
  for (final agent in records(host.data['agents'])) {
    for (final row in records(agent['sessions'])) {
      final id = row['id'];
      final program = agent['id'];
      if (id is! String ||
          id.isEmpty ||
          program is! String ||
          program.isEmpty ||
          row['agentId'] != program ||
          !seen.add((program, id)))
        continue;
      out.add({...row, 'agent': agent['name'], 'program': agent['id']});
    }
  }
  out.sort(
    (a, b) => (b['updated'] as int? ?? 0).compareTo(a['updated'] as int? ?? 0),
  );
  return out;
}

class _NetworkSessionTile extends StatelessWidget {
  const _NetworkSessionTile({
    required this.desk,
    required this.item,
    required this.onTap,
  });
  final Wire desk;
  final Wire item;
  final VoidCallback? onTap;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final selected =
        item['id'] == desk['session'] && item['program'] == desk['agent'];
    return ListTile(
      selected: selected,
      selectedTileColor: colors.primaryContainer.withValues(alpha: .55),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      contentPadding: const EdgeInsets.symmetric(horizontal: 14),
      title: Text(
        item['title'] as String? ?? '新对话',
        overflow: TextOverflow.ellipsis,
        maxLines: 1,
      ),
      subtitle: Text(
        [
          item['agent'],
          if (item['closed'] == true)
            '已结束'
          else if (item['archived'] == true)
            '已归档'
          else
            _networkLabel(item['status'] as String?),
          if ((item['model'] as String? ?? '').isNotEmpty) item['model'],
        ].join(' · '),
        maxLines: 1,
        overflow: TextOverflow.ellipsis,
      ),
      trailing: item['attention'] == true
          ? Icon(Icons.pending_actions_rounded, color: colors.error)
          : item['unread'] == true
          ? Badge(backgroundColor: colors.primary)
          : null,
      onTap: onTap,
    );
  }
}

// 授权和操作票据的寿命不同。只认宿主为本次配对分配的标识，不能用设备名或设备号替代。
Record? _networkScope(_DrawerHost? host, Wire desk) {
  final anchor = host?.data['anchor'];
  final access = desk['permissions'];
  if (host == null ||
      host.kind != 'desktop' ||
      !host.current ||
      host.id != desk['id'] ||
      anchor is! String ||
      anchor.isEmpty ||
      host.online != (desk['phase'] == 'online') ||
      host.data['phase'] != desk['phase'] ||
      host.data['platform'] != desk['platform'] ||
      !const ['online', 'offline', 'connecting'].contains(desk['phase']) ||
      access is! List ||
      !access.contains('chat') ||
      !access.every((value) => value is String) ||
      !const ['id', 'ticket', 'cwd'].every((key) {
        final item = desk[key];
        return item is String && item.isNotEmpty;
      })) {
    return null;
  }
  final agent = desk['agent'];
  final session = desk['session'];
  if (agent is! String ||
      session is! String ||
      agent.isEmpty != session.isEmpty)
    return null;
  final permissions = List<String>.from(access)..sort();
  return (
    host.id,
    anchor,
    desk['platform'],
    desk['cwd'],
    desk['agent'],
    desk['session'],
    jsonEncode(permissions),
  );
}

// 消息仅来自当前帧。记录刚才在线阅读的页码，宿主已清空或更换窗口时绝不回放旧正文。
Record? _networkPage(Wire desk) {
  final page = _networkMap(desk['messages']);
  final events = page['events'];
  final first = page['first'];
  final last = page['last'];
  final seq = page['seq'];
  if (events is! List ||
      events.isEmpty ||
      first is! int ||
      last is! int ||
      seq is! int ||
      first < 1 ||
      events.length > 180 ||
      events.first is! Map ||
      events.first['seq'] != first ||
      events.last is! Map ||
      events.last['seq'] != last ||
      last > seq ||
      events.length != last - first + 1 ||
      page['latest'] is! bool)
    return null;
  return (first, last, seq, page['latest']);
}

class _NetworkVisit extends StatefulWidget {
  const _NetworkVisit({
    required super.key,
    required this.chat,
    required this.desk,
    required this.wide,
    required this.scope,
    required this.label,
  });
  final ChatModel chat;
  final Wire desk;
  final bool wide;
  final Record? scope;
  final String label;

  static Widget disconnected(ChatModel chat) => Scaffold(
    body: StudioBackdrop(
      child: Center(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(20),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Text('电脑连接或授权已变化'),
              const SizedBox(height: 12),
              FilledButton.tonal(
                onPressed: () => chat.action('hosts'),
                child: const Text('管理电脑'),
              ),
            ],
          ),
        ),
      ),
    ),
  );

  // 目录比对话先刷新时，不能把上一台设备的对话、列表或审批放在新设备名下。
  static Widget? open(
    ChatModel chat,
    _DrawerHosts hosts,
    Wire desk,
    bool wide,
  ) {
    final host = hosts.current;
    final scope = _networkScope(host, desk);
    if (desk['phase'] == 'online' && scope == null) return null;
    return _NetworkVisit(
      key: _DrawerKey((
        chat,
        scope ?? (desk['id'], desk['ticket'], desk['session']),
      )),
      chat: chat,
      desk: desk,
      wide: wide,
      scope: scope,
      label: host != null && host.id == desk['id']
          ? hosts.label(host)
          : (desk['name'] as String? ?? ''),
    );
  }

  @override
  State<_NetworkVisit> createState() => _NetworkVisitState();
}

// 倒序列表的原点在底部。多行草稿或审批收起时，在布局阶段补偿视口高度变化。
class _NetworkPosition extends ScrollPositionWithSingleContext {
  _NetworkPosition({
    required super.context,
    required super.physics,
    required super.oldPosition,
    required super.initialPixels,
  }) : super(keepScrollOffset: false);

  @override
  bool applyViewportDimension(double dimension) {
    final shift = hasViewportDimension ? viewportDimension - dimension : 0;
    final ok = super.applyViewportDimension(dimension);
    if (shift == 0 || !hasPixels || pixels <= 30) return ok;
    correctPixels(math.max(0, pixels + shift));
    return false;
  }
}

class _NetworkController extends ScrollController {
  _NetworkController(this.scope) : super(keepScrollOffset: false);

  final Record? scope;

  final viewport = GlobalKey();
  bool pinned = true;
  int? through;
  // 只保存阅读意图。服务端滚动窗口移走旧页时，不代表用户已经回到最新。
  bool previousPage = false;

  // 记录暂时不可用时卸下列表，不缓存原文。恢复相同阅读范围时只还原像素位置。
  double? _heldOffset;
  @override
  void detach(ScrollPosition position) {
    _heldOffset = !pinned && position.hasPixels ? position.pixels : null;
    super.detach(position);
  }

  @override
  ScrollPosition createScrollPosition(
    ScrollPhysics physics,
    ScrollContext context,
    ScrollPosition? oldPosition,
  ) => _NetworkPosition(
    physics: physics,
    context: context,
    oldPosition: oldPosition,
    initialPixels: pinned ? 0 : (_heldOffset ?? 0),
  );
}

class _NetworkVisitState extends State<_NetworkVisit> {
  // 换票时只移动阅读区，输入、操作菜单和审批保持原来的票据隔离。
  late final list = _NetworkController(widget.scope);
  Record? _page;

  @override
  void dispose() {
    list.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final desk = widget.desk;
    final page = widget.scope == null ? null : _networkPage(desk);
    final online = desk['phase'] == 'online';
    if (online) {
      _page = page;
    } else if (_page != page) {
      _page = null;
    }
    return _NetworkChat(
      key: _DrawerKey((desk['id'], desk['ticket'], desk['session'])),
      chat: widget.chat,
      desk: desk,
      wide: widget.wide,
      reader: list,
      label: widget.label,
      reading: !online && _page != null,
    );
  }
}

// 所有操作都携带呈现时的主机与会话票据。这里不借用本机的渠道和消息输入框。
class _NetworkChat extends StatefulWidget {
  final ChatModel chat;
  final Wire desk;
  final bool wide;
  final _NetworkController reader;
  final String label;
  final bool reading;
  const _NetworkChat({
    super.key,
    required this.chat,
    required this.desk,
    required this.wide,
    required this.reader,
    required this.label,
    required this.reading,
  });
  @override
  State<_NetworkChat> createState() => _NetworkChatState();
}

class _NetworkChatState extends State<_NetworkChat>
    with WidgetsBindingObserver {
  late final _input = TextEditingController(
    text: desk['draft'] as String? ?? '',
  );
  ScrollController get _list => widget.reader;
  bool _sending = false;
  bool _pending = false;
  bool get _pinned => widget.reader.pinned;
  set _pinned(bool value) {
    widget.reader.pinned = value;
    widget.reader.through = !value && newest ? messages['last'] as int? : null;
  }

  bool get _waitingForReader {
    final end = widget.reader.through;
    final latest = messages['last'];
    return newest && end != null && latest is int && latest > end;
  }

  final _touching = <int>{};
  bool _appVisible = true;
  int _read = -1;
  late int _entrySeq = desk['seq'] as int? ?? 0;
  Wire get desk => widget.desk;
  ChatModel get chat => widget.chat;
  String get host => widget.label;
  String get id => desk['session'] as String? ?? '';
  Wire get messages => _networkMap(desk['messages']);
  bool get online => desk['phase'] == 'online';
  bool get live => desk['active'] == true;
  bool get busy => desk['busy'] == true;
  bool get canAct => online && !busy && !_sending && !_pending;
  bool get ready => newest && canAct && desk['loaded'] == true;
  bool get _hasCare => online && _networkMap(desk['care']).isNotEmpty;

  void _openCare() {
    if (!_currentVisit || !_hasCare) return;
    final shown = desk;
    final owner = chat;
    FocusManager.instance.primaryFocus?.unfocus();
    unawaited(
      Navigator.of(context).push(
        MaterialPageRoute<void>(
          builder: (_) => DesktopCare(chat: owner, shown: shown),
        ),
      ),
    );
  }

  // 电脑持续输出时目录会领先于消息页，停止只绑定这次任务。
  bool get canCancel =>
      newest &&
      canAct &&
      live &&
      desk['status'] != 'cancelling' &&
      desk['task'] is String &&
      (desk['task'] as String).isNotEmpty;
  bool _returnRequested = false;
  bool get _pageMoved =>
      widget.reader.previousPage && messages['latest'] == true;
  bool get newest => !widget.reader.previousPage && messages['latest'] == true;

  void _returnToTail() {
    widget.reader.previousPage = false;
    _returnRequested = false;
    _pinned = true;
  }

  // 回调和重绘之间可能已重新配对，不能仅凭相同的主机名或会话号操作。
  bool get _currentVisit {
    if (!mounted) return false;
    final scope = widget.reader.scope;
    return scope == null
        ? !online
        : scope == _networkScope(_DrawerHosts(chat).current, chat.desktop);
  }

  // 会话序号代表电脑上的最新进度，不能据此推断用户看到了最新页。
  // 按下按钮和收到宿主新帧之间可能还没重绘，提交前再核对一次实际目标。
  bool _matches(Wire shown, {bool stopping = false}) {
    if (!newest || !_currentVisit) return false;
    final current = chat.desktop;
    return [desk, current].every(
      (frame) =>
          frame['phase'] == 'online' &&
          _networkMap(frame['messages'])['latest'] == true &&
          const [
            'id',
            'ticket',
            'session',
            'task',
            'agent',
          ].every((key) => frame[key] == shown[key]) &&
          (stopping || frame['loaded'] == true && frame['seq'] == shown['seq']),
    );
  }

  bool _approvalCurrent(Wire shown) {
    if (!_matches(shown) ||
        !ready ||
        !live ||
        chat.desktop['active'] != true ||
        chat.desktop['busy'] == true)
      return false;
    final before = _networkMap(shown['approval']);
    return before.isNotEmpty &&
        const [
          'title',
          'name',
          'cwd',
        ].every((k) => shown[k] == chat.desktop[k]) &&
        mapEquals(before, _networkMap(desk['approval'])) &&
        mapEquals(before, _networkMap(chat.desktop['approval']));
  }

  String _contextLabel(Wire frame) => [
    host,
    _networkLabel(frame['agent'] as String?),
    frame['title'],
  ].whereType<String>().where((value) => value.trim().isNotEmpty).join(' · ');

  bool _canDiscard(Wire shown) {
    if (!_matches(shown) || !ready) return false;
    final text = shown['draft'];
    return text is String &&
        text.isNotEmpty &&
        [desk, chat.desktop].every(
          (frame) =>
              frame['draft'] == text &&
              frame['ended'] == true &&
              frame['active'] != true &&
              frame['busy'] != true &&
              frame['uncertain'] != true &&
              _networkMap(frame['approval']).isEmpty,
        );
  }

  // 确认框可能比对话页活得更久。目标失效时同时移除原会话的标题。
  Widget _confirmText(Wire shown, String text, {bool stopping = false}) =>
      ListenableBuilder(
        listenable: chat,
        builder: (_, _) => _matches(shown, stopping: stopping)
            ? Text('${_contextLabel(shown)}\n$text')
            : const Text('连接或任务已变化，原操作已失效。'),
      );

  Future<void> _discard(Wire shown) async {
    if (!_canDiscard(shown) ||
        !_appVisible ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    final details = _confirmText(shown, '草稿清除后无法找回。电脑上的对话记录会保留。');
    final yes = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: const Text('清除这条草稿？'),
        content: details,
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认清除'),
          ),
        ],
      ),
    );
    if (yes != true ||
        !mounted ||
        !_appVisible ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    if (!_canDiscard(shown)) {
      if (chat.desktop['ticket'] == shown['ticket']) {
        chat.message('对话状态已变化，未清除草稿。');
      }
      return;
    }
    // 原样核对，包括换行和空白。只在宿主返回更新后的草稿时移除展示。
    await _invoke('discardDraft', {'text': shown['draft']});
  }

  @override
  void initState() {
    super.initState();
    _appVisible =
        WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;
    if (messages['latest'] == false) widget.reader.previousPage = true;
    WidgetsBinding.instance.addObserver(this);
    _afterLayout();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _appVisible = state == AppLifecycleState.resumed;
    if (!_appVisible) _returnRequested = false;
    if (_appVisible) {
      _afterLayout();
      WidgetsBinding.instance.scheduleFrame();
    }
  }

  @override
  void didUpdateWidget(_NetworkChat oldWidget) {
    super.didUpdateWidget(oldWidget);
    final before = oldWidget.desk;
    final oldPage = _networkMap(before['messages']);
    // 缺页是补读中的短暂状态。保留上滑时的末序号，避免重连或换票自动标为已读。
    if (!online || messages['latest'] == null) _returnRequested = false;
    if (messages['latest'] == false) {
      widget.reader.previousPage = true;
      if (oldPage['latest'] != false || oldPage['last'] != messages['last']) {
        _returnRequested = false;
        _pinned = true;
      }
    } else if (_returnRequested && _pageMoved) {
      _returnToTail();
    }
    if (_sending &&
        (busy || before['task'] != desk['task'] || desk['error'] != ''))
      _sending = false;
    if (!busy &&
        (before['busy'] == true ||
            before['task'] != desk['task'] ||
            before['uncertain'] == true)) {
      final stored = desk['draft'] as String? ?? '';
      if (_input.text != stored)
        _input.value = TextEditingValue(
          text: stored,
          selection: TextSelection.collapsed(offset: stored.length),
        );
    }
    if (desk['messages'] != before['messages'] ||
        desk['loaded'] != before['loaded'] ||
        desk['approval'] != before['approval']) {
      _afterLayout();
    }
  }

  void _afterLayout() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted ||
          !online ||
          !_list.hasClients ||
          !newest ||
          _touching.isNotEmpty ||
          _list.position.isScrollingNotifier.value)
        return;
      if (_pinned && _list.offset > 0) _list.jumpTo(0);
      _acknowledge();
    });
  }

  void _acknowledge() {
    if (!mounted ||
        !online ||
        !_appVisible ||
        !_pinned ||
        id.isEmpty ||
        !_matches(desk) ||
        !_list.hasClients ||
        _list.offset > 36 ||
        ModalRoute.of(context)?.isCurrent != true ||
        chat.home.currentState?.isDrawerOpen == true)
      return;
    final seq = desk['seq'] as int? ?? 0;
    if (seq <= 0 ||
        seq == _read ||
        messages['last'] != null && messages['last'] != seq)
      return;
    _read = seq;
    unawaited(chat.desktopAction(desk, 'read'));
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _input.dispose();
    super.dispose();
  }

  Future<void> _invoke(String op, [Wire args = const {}]) async {
    if (!_currentVisit || _pending) return;
    final current = desk;
    final latest = chat.desktop;
    if (current['ticket'] != latest['ticket'] ||
        current['id'] != latest['id'] ||
        current['phase'] != latest['phase'] ||
        current['session'] != latest['session'] ||
        (!online && !const ['resume', 'recover', 'back'].contains(op)))
      return;
    setState(() => _pending = true);
    try {
      final ok = await chat.desktopAction(current, op, args);
      // 宿主切页结果和新帧可能先后到达。操作仅在原票据、前台和原会话中生效。
      if (op == 'newest' &&
          ok &&
          mounted &&
          online &&
          _appVisible &&
          _currentVisit &&
          chat.desktop['ticket'] == current['ticket'] &&
          ModalRoute.of(context)?.isCurrent == true &&
          messages['latest'] != null &&
          (_pageMoved ||
              messages['last'] == _networkMap(current['messages'])['last'])) {
        if (_pageMoved) {
          _returnToTail();
          _afterLayout();
        } else {
          _returnRequested = true;
        }
      }
    } finally {
      if (mounted) setState(() => _pending = false);
    }
  }

  Future<void> _confirm(String op) async {
    if (!_currentVisit) return;
    final before = desk;
    final closing = op == 'close';
    final draft = _input.text;
    if ((closing ? !ready || live || desk['uncertain'] == true : !canCancel) ||
        !_matches(before, stopping: !closing))
      return;
    final details = _confirmText(
      before,
      [
        closing ? '将释放这个助手进程，保留电脑上的历史。' : '只停止这条对话正在运行的任务。',
        if (closing && draft.isNotEmpty) '结束后会在手机上临时保留草稿，可复制或选择「清除草稿」。',
      ].join('\n'),
      stopping: !closing,
    );
    final yes = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text(closing ? '结束这条对话？' : '停止当前任务？'),
        content: details,
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(closing ? '结束对话' : '停止任务'),
          ),
        ],
      ),
    );
    if (yes != true ||
        !_matches(before, stopping: !closing) ||
        !_appVisible ||
        ModalRoute.of(context)?.isCurrent != true ||
        chat.desktop['busy'] == true)
      return;
    if (closing
        ? ready &&
              !live &&
              chat.desktop['active'] != true &&
              chat.desktop['uncertain'] != true &&
              chat.desktop['closed'] != true &&
              _input.text == draft
        : canCancel && chat.desktop['active'] == true) {
      await _invoke(op);
    }
  }

  Future<void> _send(Wire shown) async {
    if (!mounted ||
        !ready ||
        !_appVisible ||
        !_matches(shown) ||
        ModalRoute.of(context)?.isCurrent != true ||
        live ||
        desk['ended'] == true ||
        desk['uncertain'] == true ||
        chat.desktop['ended'] == true ||
        chat.desktop['active'] == true ||
        chat.desktop['busy'] == true ||
        chat.desktop['uncertain'] == true)
      return;
    final text = _input.text;
    if (text.trim().isEmpty) return;
    // 电脑端仍独立核验。先在手机提示，保留草稿以便改正。
    if (shown['agent'] == 'QWEN') {
      if (RegExp(r'^\s*[!/]').hasMatch(text)) {
        chat.message('远程 Qwen Code 不支持以 ! 或 / 开头的指令');
        return;
      }
      if (RegExp(r'(^|[^\\])@').hasMatch(text)) {
        chat.message(r'远程 Qwen Code 不展开文件引用，普通 @ 请写成 \@');
        return;
      }
    }
    if (utf8.encode(text).length > 65536) {
      chat.message('单条消息最多 64 KiB，请分开发送');
      return;
    }
    setState(() {
      _sending = true;
      _pinned = true;
    });
    final ok = await chat.desktopAction(shown, 'send', {'text': text});
    if (mounted && !ok) setState(() => _sending = false);
  }

  void _scrollLatest() {
    if (!_currentVisit || !online || desk['ticket'] != chat.desktop['ticket'])
      return;
    if (!_appVisible || _pending) return;
    if (_pageMoved) {
      setState(_returnToTail);
      _afterLayout();
    } else if (!newest) {
      unawaited(_invoke('newest'));
    } else if (_waitingForReader || MediaQuery.disableAnimationsOf(context)) {
      setState(() => _pinned = true);
      _afterLayout();
    } else if (_list.hasClients) {
      unawaited(
        _list.animateTo(
          0,
          duration: const Duration(milliseconds: 220),
          curve: Curves.easeOutCubic,
        ),
      );
    }
  }

  // 缩短的窗口也会触发滚动通知。新记录还在折叠时，只接受用户滚动或明确点击。
  bool _userScrolled = false;
  void _readingPosition(ScrollMetrics metrics) {
    if (!newest) return;
    final atBottom = metrics.pixels <= 30;
    if (atBottom && _waitingForReader && !_userScrolled) return;
    if (_pinned == atBottom) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted ||
          !newest ||
          !_list.hasClients ||
          (_list.offset <= 30) != atBottom ||
          _pinned == atBottom)
        return;
      setState(() => _pinned = atBottom);
      if (atBottom) _afterLayout();
    });
  }

  Widget _older() {
    final shown = desk;
    final first = messages['first'];
    return TextButton(
      onPressed: _pending
          ? null
          : () {
              if (!mounted ||
                  !online ||
                  shown['ticket'] != desk['ticket'] ||
                  first != messages['first'] ||
                  messages['older'] != true)
                return;
              _invoke('older', {'first': first});
            },
      child: const Text('查看更早记录'),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final agent = _networkLabel(desk['agent'] as String?);
    final model = desk['model'] as String? ?? '';
    final phase = _networkLabel(desk['phase'] as String?);
    final heading = host;
    final unavailable = !online && !widget.reading;
    final subtitle = id.isEmpty || unavailable
        ? [
            _networkLabel(desk['platform'] as String?),
            if (online) phase,
            ?_desktopVerification(desk),
          ].join(' · ')
        : '$agent · ${model.isEmpty ? '电脑默认模型' : model}';
    final viewport = MediaQuery.sizeOf(context);
    final tiny = viewport.height < 246 || viewport.width < 274;
    final compact = tiny || MediaQuery.textScalerOf(context).scale(14) >= 21;
    final top = math.min(58.0, viewport.height * .24);
    final create = id.isEmpty;
    final folder = desk['cwd'] as String? ?? '';
    final leaf = folder
        .split(RegExp(r'[/\\]+'))
        .where((part) => part.isNotEmpty)
        .lastOrNull;
    final location = (compact || folder.length > 26) && leaf != null
        ? leaf
        : folder;
    return Column(
      children: [
        SizedBox(
          height: top,
          child: Row(
            children: [
              if (!widget.wide)
                IconButton(
                  tooltip: '对话列表',
                  onPressed: () => chat.home.currentState?.openDrawer(),
                  icon: const Icon(Icons.menu_rounded),
                ),
              if (widget.wide) const SizedBox(width: 16),
              Expanded(
                child: Tooltip(
                  message: unavailable
                      ? '$heading · $subtitle'
                      : '$heading · $subtitle\n$folder',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Flexible(
                        child: Text(
                          heading,
                          style: theme.textTheme.titleMedium,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      if (!compact)
                        Flexible(
                          child: Row(
                            children: [
                              Icon(
                                Icons.circle,
                                size: 7,
                                color: online
                                    ? colors.primary
                                    : colors.onSurfaceVariant,
                              ),
                              const SizedBox(width: 5),
                              Flexible(
                                child: Text(
                                  subtitle,
                                  style: theme.textTheme.bodySmall?.copyWith(
                                    color: colors.onSurfaceVariant,
                                  ),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                            ],
                          ),
                        ),
                    ],
                  ),
                ),
              ),
              if (!tiny && online && !create)
                IconButton(
                  tooltip: '在这台电脑新建对话',
                  onPressed: () => _invoke('new'),
                  icon: const Icon(Icons.edit_square, size: 21),
                ),
              PopupMenuButton<String>(
                tooltip: '对话操作',
                onSelected: (op) {
                  if (!mounted) return;
                  if (op == 'desktopTerminal') {
                    _openDesktopTerminal(context, chat, desk);
                  } else if (op == 'connection') {
                    unawaited(_desktopConnection(context, chat, desk));
                  } else if (op == 'care') {
                    _openCare();
                  } else if (op == 'close') {
                    unawaited(_confirm(op));
                  } else if (op == 'hosts') {
                    unawaited(chat.action('hosts'));
                  } else {
                    unawaited(_invoke(op));
                  }
                },
                itemBuilder: (_) => [
                  if (_hasCare)
                    const PopupMenuItem(value: 'care', child: Text('助手与会话')),
                  if (_hasDesktopCode(desk))
                    const PopupMenuItem(
                      value: 'connection',
                      child: Text('连接与权限'),
                    ),
                  if (_hasDesktopTerminal(desk))
                    const PopupMenuItem(
                      value: 'desktopTerminal',
                      child: Text('电脑终端'),
                    ),
                  if (online && _downloads(desk))
                    const PopupMenuItem(value: 'files', child: Text('项目文件')),
                  const PopupMenuItem(value: 'hosts', child: Text('管理电脑')),
                  if (online)
                    const PopupMenuItem(
                      value: 'refresh',
                      child: Text('重新检测助手'),
                    ),
                  if (newest &&
                      online &&
                      !create &&
                      !live &&
                      desk['closed'] != true &&
                      desk['uncertain'] != true)
                    PopupMenuItem(
                      value: 'close',
                      enabled: ready,
                      child: const Text('结束对话'),
                    ),
                  const PopupMenuItem(value: 'back', child: Text('回到上一台设备')),
                ],
              ),
            ],
          ),
        ),
        if (!tiny && !unavailable)
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16),
            child: Row(
              children: [
                Icon(
                  compact && !create
                      ? Icons.computer_rounded
                      : Icons.folder_outlined,
                  size: 15,
                  color: colors.onSurfaceVariant,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    compact && !create ? agent : location,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colors.onSurfaceVariant,
                    ),
                  ),
                ),
                if (!create)
                  ConstrainedBox(
                    constraints: BoxConstraints(maxWidth: viewport.width * .45),
                    child: Padding(
                      padding: const EdgeInsets.only(left: 8),
                      child: Text(
                        online
                            ? _networkLabel(desk['status'] as String?)
                            : phase,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.labelMedium?.copyWith(
                          color: online
                              ? colors.primary
                              : colors.onSurfaceVariant,
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          ),
        const SizedBox(height: 6),
        if (desk['phase'] == 'connecting' ||
            (busy && !live) ||
            (online && !create && desk['loaded'] != true))
          const LinearProgressIndicator(minHeight: 2)
        else
          const SizedBox(height: 2),
        Expanded(
          child: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 820),
              child: unavailable
                  ? _unavailable(theme)
                  : create
                  ? _choose(theme)
                  : _timeline(theme),
            ),
          ),
        ),
        if ((online || widget.reading) && !create && viewport.height > 130)
          ConstrainedBox(
            constraints: BoxConstraints(
              maxHeight: viewport.height * (tiny ? .49 : .43),
              maxWidth: 820,
            ),
            child: SingleChildScrollView(
              reverse:
                  newest &&
                  _networkMap(desk['approval']).isEmpty &&
                  desk['ended'] != true,
              child: widget.reading ? _readOnly(theme) : _compose(theme),
            ),
          ),
      ],
    );
  }

  Widget _readOnly(ThemeData theme) {
    final connecting = desk['phase'] == 'connecting';
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 6, 12, 12),
      child: Material(
        color: theme.colorScheme.surfaceContainer,
        borderRadius: BorderRadius.circular(24),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 4, horizontal: 10),
          child: ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 48),
            child: Wrap(
              alignment: WrapAlignment.center,
              crossAxisAlignment: WrapCrossAlignment.center,
              spacing: 4,
              children: [
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 6),
                  child: Text(
                    connecting ? '连接期间只读' : '只读',
                    style: theme.textTheme.bodyMedium,
                  ),
                ),
                if (!connecting) ...[
                  FilledButton.tonal(
                    onPressed: _pending ? null : () => _invoke('resume'),
                    child: const Text('重新连接'),
                  ),
                  IconButton(
                    tooltip: '电脑换了网络？',
                    onPressed: _pending ? null : () => _invoke('recover'),
                    icon: const Icon(Icons.qr_code_scanner_rounded, size: 21),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _unavailable(ThemeData theme) {
    final shown = desk;
    final detail = desk['problem'] as String? ?? '';
    final connecting = desk['phase'] == 'connecting';
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 36),
      children: [
        Icon(
          connecting ? Icons.sync_rounded : Icons.computer_rounded,
          size: 40,
          color: theme.colorScheme.primary,
        ),
        const SizedBox(height: 18),
        Text(
          _networkLabel(desk['phase'] as String?),
          textAlign: TextAlign.center,
          style: theme.textTheme.titleLarge,
        ),
        if (detail.isNotEmpty)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 12),
            child: Text(
              detail,
              textAlign: TextAlign.center,
              style: theme.textTheme.bodyMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          ),
        if (!connecting)
          Center(
            child: Wrap(
              alignment: WrapAlignment.center,
              spacing: 12,
              children: [
                TextButton(
                  onPressed: () => chat.action('hosts'),
                  child: const Text('管理电脑'),
                ),
                FilledButton(
                  onPressed: _pending ? null : () => _invoke('resume'),
                  child: const Text('重新连接'),
                ),
              ],
            ),
          ),
        if (!connecting)
          Padding(
            padding: const EdgeInsets.only(top: 14),
            child: Center(
              child: OutlinedButton.icon(
                onPressed: _pending
                    ? null
                    : () {
                        if (!mounted ||
                            desk['ticket'] != shown['ticket'] ||
                            desk['id'] != shown['id'])
                          return;
                        _invoke('recover');
                      },
                icon: const Icon(Icons.qr_code_scanner_rounded, size: 18),
                label: const Text('电脑换了网络？'),
              ),
            ),
          ),
      ],
    );
  }

  Widget _choose(ThemeData theme) {
    final colors = theme.colorScheme;
    final agents = records(desk['tools']);
    final sessions = _networkSessions(_DrawerHosts(chat).current);
    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 26, 18, 28),
      children: [
        Wrap(
          spacing: 12,
          alignment: WrapAlignment.spaceBetween,
          crossAxisAlignment: WrapCrossAlignment.center,
          children: [
            Text('选择助手', style: theme.textTheme.titleLarge),
            if (_hasCare)
              TextButton.icon(
                onPressed: _openCare,
                icon: const Icon(Icons.tune_rounded, size: 18),
                label: const Text('助手与会话'),
              ),
          ],
        ),
        const SizedBox(height: 6),
        Text(
          '在 $host 上运行，使用电脑上的模型和账号。',
          style: theme.textTheme.bodyMedium?.copyWith(
            color: colors.onSurfaceVariant,
          ),
        ),
        const SizedBox(height: 16),
        if (agents.isEmpty) const Text('这台电脑还没有开放助手'),
        if (agents.isNotEmpty)
          Material(
            color: colors.surface,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(20),
              side: BorderSide(
                color: colors.outlineVariant.withValues(alpha: .5),
              ),
            ),
            clipBehavior: Clip.antiAlias,
            child: Column(
              children: [
                for (final (i, item) in agents.indexed) ...[
                  if (i > 0) const Divider(height: 1, indent: 62),
                  ListTile(
                    minVerticalPadding: 12,
                    leading: Icon(
                      Icons.terminal_rounded,
                      color: colors.primary,
                    ),
                    title: Text(
                      item['name'] as String? ?? item['id'] as String,
                    ),
                    subtitle: Text(_desktopAgentDetail(desk, item)),
                    enabled: !busy && !_pending && item['available'] == true,
                    trailing: const Icon(Icons.add_rounded),
                    onTap: () => _invoke('create', {'program': item['id']}),
                  ),
                ],
              ],
            ),
          ),
        if ((desk['error'] as String? ?? '').isNotEmpty)
          Padding(
            padding: const EdgeInsets.only(top: 12),
            child: Text(
              desk['error'] as String,
              style: TextStyle(color: colors.error),
            ),
          ),
        if (sessions.isNotEmpty) ...[
          const SizedBox(height: 28),
          Text('最近对话', style: theme.textTheme.titleMedium),
          const SizedBox(height: 6),
          for (final item in sessions.take(6))
            _NetworkSessionTile(
              desk: desk,
              item: item,
              onTap: busy
                  ? null
                  : () => _invoke('select', {'target': item['id']}),
            ),
        ],
      ],
    );
  }

  Widget _timeline(ThemeData theme) {
    if (messages['latest'] == null && widget.reader.through != null) {
      return const Center(child: Text('正在同步记录'));
    }
    final events = records(messages['events']);
    final items = <_NetworkLine>[];
    // 上滑时只记住原页末序号。当前窗口持续接收，审批和停止仍跟随最新任务。
    final waiting = _waitingForReader;
    final runningNow =
        online && !waiting && newest && live && desk['status'] == 'running';
    final seen = <(Object?, Object?)>{};
    final enteringAfter = _entrySeq;
    _entrySeq = math.max(_entrySeq, desk['seq'] as int? ?? 0);
    var retrying = false;
    var hasNew = false;
    for (final event in events) {
      if (waiting && (event['seq'] as int) > widget.reader.through!) {
        if (event['type'] != 'complete' && event['type'] != 'progress')
          hasNew = true;
        continue;
      }
      // 同一窗口不能因续接重叠而重复绘制；两个相同字词仍是合法的独立增量。
      if (!seen.add((event['seq'], event['id'])) || event['type'] == 'complete')
        continue;
      if (event['type'] == 'progress') {
        // 电脑会把瞬时提示写进可补读的历史。处理状态由当前任务显示，权限和文件变更说明仍须保留。
        if (event['text'] == '正在处理') continue;
        if (event['text'] == '正在重试') {
          if (!runningNow ||
              event['task'] != desk['task'] ||
              !identical(event, events.last)) {
            continue;
          }
          retrying = true;
        }
      }
      if (items.isNotEmpty && items.last.append(event)) continue;
      items.add(_NetworkLine(event));
    }
    if (_pageMoved || (waiting && items.isEmpty)) {
      return ListView(
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 28),
        children: [
          Text(
            messages['older'] == true ? '阅读位置已移出当前页' : '更早的记录已由电脑清理',
            textAlign: TextAlign.center,
            style: theme.textTheme.bodyMedium,
          ),
          if (online) ...[
            if (messages['older'] == true) _older(),
            if (!_pageMoved || MediaQuery.sizeOf(context).height <= 130)
              Center(
                child: FilledButton.tonal(
                  onPressed: _pending ? null : _scrollLatest,
                  child: const Text('回到最新'),
                ),
              ),
          ],
        ],
      );
    }
    if (!online && items.isEmpty) return const Center(child: Text('本页暂无消息'));
    if (newest &&
        items.isEmpty &&
        desk['loaded'] == true &&
        desk['ended'] != true &&
        !live) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(20),
          child: Text(
            '向 ${_networkLabel(desk['agent'] as String?)} 发送第一条消息',
            style: theme.textTheme.bodyLarge?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
            textAlign: TextAlign.center,
          ),
        ),
      );
    }
    Key lineKey(_NetworkLine line) =>
        _DrawerKey((line.row['seq'], line.row['id']));
    final indices = {
      for (var i = 0; i < items.length; i++)
        lineKey(items[i]): items.length - i,
    };
    final working =
        runningNow &&
        !retrying &&
        (items.isEmpty ||
            items.last.type != 'delta' ||
            items.last.row['task'] != desk['task']);
    return Stack(
      alignment: Alignment.bottomCenter,
      children: [
        NotificationListener<ScrollNotification>(
          onNotification: (n) {
            if (n.depth != 0) return false;
            if (n is ScrollStartNotification) {
              _userScrolled = n.dragDetails != null;
            } else if (n is ScrollUpdateNotification && n.dragDetails != null) {
              _userScrolled = true;
            }
            if (n is ScrollUpdateNotification || n is ScrollEndNotification) {
              _readingPosition(n.metrics);
              if (n is ScrollEndNotification) _userScrolled = false;
              if (n is ScrollEndNotification && n.metrics.pixels <= 30)
                _afterLayout();
            }
            return false;
          },
          child: KeyedSubtree(
            key: widget.reader.viewport,
            child: _ConversationList(
              controller: _list,
              heldOffset: () =>
                  !_pinned && _list.hasClients ? _list.offset : null,
              onTouch: (pointer, down) {
                if (down) {
                  _touching.add(pointer);
                } else if (_touching.remove(pointer) &&
                    _touching.isEmpty &&
                    _pinned) {
                  _afterLayout();
                }
              },
              onMetrics: () {
                if (_list.hasClients && !_waitingForReader)
                  _readingPosition(_list.position);
              },
              findChildIndexCallback: (key) => indices[key],
              padding: const EdgeInsets.fromLTRB(18, 14, 18, 12),
              itemCount: items.length + 2,
              itemBuilder: (context, index) {
                if (index == 0)
                  return working
                      ? const _ReplyActivity(sending: false, thinking: true)
                      : const SizedBox.shrink();
                if (index > items.length)
                  return Center(
                    child: online && messages['older'] == true
                        ? _older()
                        : messages['trimmed'] == true
                        ? const Text('更早的记录已由电脑清理')
                        : const SizedBox.shrink(),
                  );
                final line = items[items.length - index];
                final running =
                    online &&
                    !waiting &&
                    live &&
                    newest &&
                    index == 1 &&
                    line.row['task'] == desk['task'];
                final outgoing = line.type == 'user';
                final entering =
                    online &&
                    newest &&
                    _pinned &&
                    (line.row['seq'] as int) > enteringAfter;
                return IgnorePointer(
                  key: lineKey(line),
                  ignoring: !online,
                  child: ExcludeFocus(
                    excluding: !online,
                    child: _Arrival(
                      animate: entering,
                      outgoing: outgoing,
                      child: outgoing
                          ? _Message(chat: chat, user: true, text: line.value)
                          : line.type == 'delta'
                          ? _AnswerSpace(
                              children: [
                                Padding(
                                  padding: const EdgeInsets.symmetric(
                                    vertical: 8,
                                  ),
                                  child: _ReplyBody(
                                    text: line.value,
                                    chat: chat,
                                    streaming: running,
                                    reveal: entering,
                                  ),
                                ),
                                if (running)
                                  const StreamingCursor(width: 15, height: 2),
                              ],
                            )
                          : line.activity(theme),
                    ),
                  ),
                );
              },
            ),
          ),
        ),
        if (online &&
            (newest ? !_pinned : MediaQuery.sizeOf(context).height <= 130))
          Padding(
            padding: const EdgeInsets.only(bottom: 8),
            child: FilledButton.tonalIcon(
              onPressed: _scrollLatest,
              icon: const Icon(Icons.south_rounded, size: 17),
              label: Text(hasNew ? '有新消息' : '回到最新'),
            ),
          ),
      ],
    );
  }

  Widget _compose(ThemeData theme) {
    if (messages['latest'] == null) return const SizedBox.shrink();
    if (!newest) {
      return Padding(
        padding: const EdgeInsets.fromLTRB(14, 6, 14, 12),
        child: Wrap(
          alignment: WrapAlignment.center,
          crossAxisAlignment: WrapCrossAlignment.center,
          spacing: 12,
          children: [
            Text('较早记录 · 只读', style: theme.textTheme.bodySmall),
            FilledButton.tonalIcon(
              onPressed: _pending ? null : _scrollLatest,
              icon: const Icon(Icons.south_rounded, size: 17),
              label: const Text('回到最新'),
            ),
          ],
        ),
      );
    }
    final shown = desk;
    final saved = shown['draft'] as String? ?? '';
    final colors = theme.colorScheme;
    final approval = _networkMap(desk['approval']);
    final error = desk['error'] as String? ?? '';
    final uncertain = desk['uncertain'] == true;
    final ended = desk['ended'] == true;
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 6, 12, 12),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (error.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(error, style: TextStyle(color: colors.error)),
            ),
          if (uncertain)
            OutlinedButton(
              onPressed: ready && !_waitingForReader
                  ? () => _invoke('acknowledge')
                  : null,
              child: const Text('我已核对记录，保留草稿'),
            )
          else if (approval.isNotEmpty)
            _NetworkApproval(
              key: _DrawerKey((desk['ticket'], desk['task'], approval['id'])),
              approval: approval,
              label: _contextLabel(shown),
              owner: chat,
              current: () => _approvalCurrent(shown),
              act: !ready
                  ? null
                  : (op) {
                      if (_approvalCurrent(shown) &&
                          _appVisible &&
                          ModalRoute.of(context)?.isCurrent == true) {
                        _invoke(op, {'approval': approval['id']});
                      }
                    },
            )
          else if (ended) ...[
            if (saved.isNotEmpty) ...[
              Row(
                children: [
                  Expanded(
                    child: Text(
                      saved.trim().isEmpty ? '未发草稿 · 仅含空白' : '未发草稿',
                      style: theme.textTheme.labelMedium,
                    ),
                  ),
                  TextButton(
                    onPressed: _canDiscard(shown)
                        ? () => _discard(shown)
                        : null,
                    child: const Text('清除草稿'),
                  ),
                ],
              ),
              if (saved.trim().isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: SelectableText(saved, minLines: 1, maxLines: 3),
                ),
            ],
            FilledButton.tonalIcon(
              onPressed: () => _invoke('new'),
              icon: const Icon(Icons.add_rounded),
              label: Text(
                desk['closed'] == true ? '对话已结束，另开对话' : '无法续接这个进程，另开对话',
              ),
            ),
          ] else
            Material(
              color: colors.surface,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(24),
                side: BorderSide(
                  color: colors.outlineVariant.withValues(alpha: .65),
                ),
              ),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 4, 5, 4),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _input,
                        minLines: 1,
                        maxLines: 5,
                        enabled: !busy && !_sending,
                        textInputAction: TextInputAction.newline,
                        keyboardType: TextInputType.multiline,
                        decoration: InputDecoration(
                          hintText:
                              '发给 ${_networkLabel(desk['agent'] as String?)}',
                          border: InputBorder.none,
                          enabledBorder: InputBorder.none,
                          focusedBorder: InputBorder.none,
                          filled: false,
                          contentPadding: const EdgeInsets.symmetric(
                            vertical: 12,
                          ),
                        ),
                        onChanged: (value) {
                          if (_currentVisit)
                            chat.desktopAction(shown, 'draft', {'text': value});
                        },
                      ),
                    ),
                    if (live)
                      IconButton.filledTonal(
                        tooltip: '停止任务',
                        onPressed: canCancel ? () => _confirm('cancel') : null,
                        icon: const Icon(Icons.stop_rounded),
                      )
                    else
                      ValueListenableBuilder<TextEditingValue>(
                        valueListenable: _input,
                        builder: (context, value, _) => IconButton.filled(
                          icon: const Icon(Icons.arrow_upward_rounded),
                          tooltip: '发送消息',
                          onPressed: ready && value.text.trim().isNotEmpty
                              ? () => _send(shown)
                              : null,
                        ),
                      ),
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }
}

class _NetworkApproval extends StatelessWidget {
  const _NetworkApproval({
    super.key,
    required this.approval,
    required this.label,
    required this.owner,
    required this.current,
    required this.act,
  });
  final Wire approval;
  final String label;
  final ChatModel owner;
  final bool Function() current;
  final ValueChanged<String>? act;

  Widget _actions(ValueChanged<String>? choose) => Wrap(
    spacing: 12,
    children: [
      OutlinedButton(
        onPressed: choose == null ? null : () => choose('deny'),
        child: const Text('拒绝'),
      ),
      FilledButton(
        onPressed: choose == null ? null : () => choose('approve'),
        child: const Text('仅允许这次'),
      ),
    ],
  );

  // 长审批按阅读顺序排列，标题和会话固定在顶部，动作放在明细末尾。
  // 原请求或宿主变化时撤掉详情与按钮，不在此页面替换成另一条审批。
  Future<void> _review(BuildContext context) async {
    if (!current() || ModalRoute.of(context)?.isCurrent != true) return;
    var expired = false;
    final answer = await Navigator.of(context).push<String>(
      MaterialPageRoute<String>(
        fullscreenDialog: true,
        builder: (ctx) => ListenableBuilder(
          listenable: owner,
          builder: (context, _) {
            if (!current()) expired = true;
            if (expired)
              return const StudioToolPage(
                title: Text('审批详情'),
                body: Center(child: Text('请求已变化，请返回原会话核对。')),
              );
            final theme = Theme.of(context);
            final detail = approval['detail'] as String? ?? '';
            void choose(String op) {
              if (ctx.mounted &&
                  !expired &&
                  current() &&
                  ModalRoute.of(ctx)?.isCurrent == true) {
                Navigator.pop(ctx, op);
              }
            }

            return StudioToolPage(
              toolbarHeight: 74,
              title: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Flexible(
                    child: Text(
                      label,
                      style: theme.textTheme.labelMedium,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  Flexible(
                    child: Text(
                      approval['title'] as String,
                      style: theme.textTheme.titleMedium,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                ],
              ),
              body: SafeArea(
                child: Align(
                  alignment: Alignment.topCenter,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 720),
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.fromLTRB(18, 10, 18, 24),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          if (label.length > 34) ...[
                            Text(label, style: theme.textTheme.bodyMedium),
                            const SizedBox(height: 10),
                          ],
                          if (detail.isNotEmpty) SelectableText(detail),
                          const SizedBox(height: 18),
                          if ((approval['title'] as String).length > 12) ...[
                            Text(
                              approval['title'] as String,
                              style: theme.textTheme.titleMedium,
                            ),
                            const SizedBox(height: 8),
                          ],
                          _actions(choose),
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            );
          },
        ),
      ),
    );
    if (answer != null && context.mounted && !expired && current())
      act?.call(answer);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final detail = approval['detail'] as String? ?? '';
    final title = approval['title'] as String;
    final media = MediaQuery.of(context);
    final review =
        detail.contains('\n') ||
        label.length > 34 ||
        detail.length > 64 ||
        title.length > 28 ||
        media.size.height - media.viewInsets.vertical < 590 ||
        media.size.width < 340 ||
        media.textScaler.scale(16) > 20;
    return Material(
      color: theme.colorScheme.secondaryContainer.withValues(alpha: .68),
      borderRadius: BorderRadius.circular(20),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              label,
              style: theme.textTheme.labelMedium,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
            const SizedBox(height: 6),
            Text(
              title,
              style: theme.textTheme.titleMedium,
              maxLines: review ? 2 : null,
              overflow: review ? TextOverflow.ellipsis : null,
            ),
            if (!review && detail.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: SelectableText(detail),
              ),
            const SizedBox(height: 10),
            if (review)
              FilledButton.icon(
                onPressed: act == null ? null : () => _review(context),
                label: const Text('查看审批详情'),
                icon: const Icon(Icons.chevron_right_rounded, size: 18),
                iconAlignment: IconAlignment.end,
              )
            else
              _actions(act),
          ],
        ),
      ),
    );
  }
}

class _NetworkLine {
  final Wire row;
  _NetworkLine(this.row) {
    buffer.write(row['text'] ?? '');
  }
  final buffer = StringBuffer();
  String get type => row['type'] as String;
  String get value => buffer.toString();

  bool append(Wire next) {
    if (next['type'] != 'delta' ||
        type != 'delta' ||
        next['task'] != row['task'])
      return false;
    buffer.write(next['text']);
    return true;
  }

  Widget activity(ThemeData theme) {
    final note = row['note'] as String? ?? '';
    final failed = type == 'error' || note == 'failed';
    final status = switch (type) {
      'approval.result' => note == 'allow' ? '已允许这次操作' : '已拒绝',
      'approval' || 'question' => '请求确认',
      'cancelled' => '已停止任务',
      'tool' || 'tool.result' || 'file' => _networkLabel(note),
      _ => '',
    };
    final icon = switch (type) {
      'error' => Icons.error_outline_rounded,
      'file' => Icons.description_outlined,
      'approval' ||
      'approval.result' ||
      'question' => Icons.verified_user_outlined,
      'tool' || 'tool.result' => Icons.terminal_rounded,
      _ => Icons.bolt_rounded,
    };
    final color = failed
        ? theme.colorScheme.error
        : theme.colorScheme.onSurfaceVariant;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 5),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 17, color: color),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              [
                if (status.isNotEmpty) status,
                if (value.isNotEmpty) value,
              ].join(' · '),
              style: theme.textTheme.bodySmall?.copyWith(color: color),
            ),
          ),
        ],
      ),
    );
  }
}
