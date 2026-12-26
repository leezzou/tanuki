part of 'main.dart';

/// 顶部标题随滚动收起，始终保留返回操作，不改变内容区的宽度。
class _HubBar extends StatelessWidget {
  const _HubBar(this.title, {this.settings, this.update});
  final String title;
  final VoidCallback? settings;
  final _HubRow? update;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final compact =
        MediaQuery.sizeOf(context).height < 420 ||
        MediaQuery.textScalerOf(context).scale(18) > 26;
    final controls = IconButton.styleFrom(
      backgroundColor: colors.surface.withValues(alpha: .86),
      foregroundColor: colors.onSurface,
    );
    // 预留相同的点击区域，收到更新时只替换版本文案与红点。
    final updateWidth = math.min(MediaQuery.sizeOf(context).width * .48, 174.0);
    const collapsed = 56.0;
    final open = compact ? collapsed : 108.0;
    return SliverAppBar(
      pinned: true,
      primary: false,
      backgroundColor: Colors.transparent,
      surfaceTintColor: Colors.transparent,
      scrolledUnderElevation: 0,
      elevation: 0,
      expandedHeight: open,
      toolbarHeight: collapsed,
      leadingWidth: 68,
      leading: Center(child: BackButton(style: controls)),
      actions: [
        if (update case final entry?)
          Padding(
            padding: const EdgeInsetsDirectional.only(end: 12),
            child: SizedBox(
              width: updateWidth,
              height: 48,
              child: _HubUpdateButton(entry),
            ),
          ),
        if (settings != null)
          Padding(
            padding: const EdgeInsetsDirectional.only(end: 10),
            child: IconButton(
              style: controls,
              tooltip: '设置',
              onPressed: settings,
              icon: const Icon(Icons.settings_outlined),
            ),
          ),
      ],
      flexibleSpace: LayoutBuilder(
        builder: (context, bounds) {
          final fraction = compact
              ? 0.0
              : ((bounds.maxHeight - collapsed) / (open - collapsed)).clamp(
                  0.0,
                  1.0,
                );
          // 收起时先横移避开返回键，再向上对齐。中等大字也不会扫过按键。
          final slide = const Interval(.6, 1).transform(fraction);
          final rise = const Interval(0, .6).transform(fraction);
          final covered =
              context
                  .dependOnInheritedWidgetOfExactType<
                    FlexibleSpaceBarSettings
                  >()
                  ?.isScrolledUnder ??
              true;
          return ColoredBox(
            // 紧凑布局没有展开过程。正文一旦滚入标题下方必须完全遮住。
            color: covered
                ? colors.surface
                : colors.surface.withValues(alpha: compact ? 0 : 1 - fraction),
            child: Padding(
              padding: EdgeInsetsDirectional.only(
                start: 68 - 46 * slide,
                end: update == null ? 64 : updateWidth + 22,
                bottom: slide * 13,
              ),
              child: Align(
                alignment: AlignmentDirectional(-1, rise),
                child: Semantics(
                  header: true,
                  child: FittedBox(
                    fit: BoxFit.scaleDown,
                    child: Text(
                      title,
                      maxLines: 1,
                      style: theme.textTheme.titleLarge?.copyWith(
                        fontSize: 20 + 6 * fraction,
                        height: 1.1,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ),
                ),
              ),
            ),
          );
        },
      ),
    );
  }
}

class _HubUpdateButton extends StatelessWidget {
  const _HubUpdateButton(this.entry);
  final _HubRow entry;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final detail = entry.detail;
    // 版本号的末位也要显示。两行独立缩放，版本长度变化不影响标题位置。
    Widget line(String text, TextStyle? style) => Expanded(
      child: FittedBox(
        fit: BoxFit.scaleDown,
        alignment: AlignmentDirectional.centerStart,
        child: Text(text, maxLines: 1, style: style),
      ),
    );
    return Pressable(
      child: Material(
        color: colors.primary.withValues(alpha: .08),
        borderRadius: BorderRadius.circular(18),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: entry.onTap,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 5),
            child: Row(
              children: [
                _UpdateMark(
                  Icon(entry.icon, size: 20, color: colors.primary),
                  entry.updateDot,
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      line(
                        entry.label,
                        theme.textTheme.labelLarge?.copyWith(
                          color: colors.onSurface,
                          fontWeight: FontWeight.w600,
                          height: 1.15,
                        ),
                      ),
                      if (detail != null)
                        line(
                          detail,
                          theme.textTheme.bodySmall?.copyWith(
                            color: colors.onSurfaceVariant,
                            fontSize: 12,
                            height: 1.15,
                          ),
                        ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 只为跨页常用动作分配固定图标色，相同入口在搜索和工具格中保持一致。
class _HubIcon extends StatelessWidget {
  const _HubIcon(this.icon, {this.size = 33});
  final IconData icon;
  final double size;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final dark = theme.brightness == Brightness.dark;
    final accent = theme.colorScheme.primary;
    final ink = switch (icon) {
      Icons.folder_open_rounded ||
      Icons.storage_outlined ||
      Icons.phone_android_outlined ||
      Icons.notifications_none_rounded =>
        dark ? const Color(0xffffc587) : const Color(0xff945013),
      Icons.language_rounded ||
      Icons.route_outlined ||
      Icons.dns_outlined ||
      Icons.manage_accounts_outlined ||
      Icons.tune_rounded =>
        dark ? const Color(0xffaaccff) : const Color(0xff2b5f9e),
      Icons.groups_outlined ||
      Icons.hub_outlined ||
      Icons.extension_outlined ||
      Icons.smart_toy_outlined =>
        dark ? const Color(0xffd5bbff) : const Color(0xff6a469f),
      _ => accent,
    };
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: ink.withValues(alpha: dark ? .17 : .105),
      ),
      alignment: Alignment.center,
      child: Icon(icon, size: size * .58, color: ink),
    );
  }
}

String _toolTitle(String tool) => switch (tool) {
  'team' => 'DSH 团队',
  'terminal' => '交互式终端',
  _ => '语音通话',
};

/// 终端、团队与通话需要先绑定一个对话。让用户明确选择，不自动安装、建会话或切换主机。
Future<void> _prepareTool(
  BuildContext context,
  ChatModel chat,
  String tool,
) async {
  final voice = tool == 'voice';
  final name = _toolTitle(tool);
  final computerTerminal = tool == 'terminal' && _hasComputerDshTerminal(chat);
  final transfer = computerTerminal && chat.has('cli')
      ? ComputerTerminalSwitch(chat.id, chat.text('agentScope'))
      : null;
  Record host() => (chat.text('host'), _accountHost(chat));
  (String, bool) session() => (chat.id, chat.has('cli'));
  final origin = host();
  bool currentHost() =>
      origin == host() && (!computerTerminal || _hasComputerDshTerminal(chat));
  var target = session();
  var starting = false;
  bool canStart() =>
      tool != 'terminal' &&
      !chat.has('busy') &&
      !chat.has('online') &&
      chat.has('installed') &&
      !chat.has('remote') &&
      !chat.has('sshOnly') &&
      const {'START', ''}.contains(chat.text('prepare'));
  bool ready() =>
      (tool == 'terminal' &&
          _useLocalTerminal(chat) &&
          (chat.has('baseReady') ||
              chat.has('agentReady') ||
              chat.has('online')) &&
          !chat.has('runtimeStopped')) ||
      !chat.has('serviceStopping') &&
          chat.id.isNotEmpty &&
          (voice ||
              chat.has('online') && !chat.has('sshOnly') && !chat.has('cli'));
  final action = await showModalBottomSheet<String>(
    context: context,
    routeSettings: transfer == null ? null : RouteSettings(arguments: transfer),
    showDragHandle: true,
    isScrollControlled: true,
    useSafeArea: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => StatefulBuilder(
      builder: (context, refresh) => ListenableBuilder(
        listenable: chat,
        builder: (context, _) {
          if (!currentHost()) {
            return ListTile(
              title: const Text('主机已切换，请重新打开'),
              onTap: () => Navigator.pop(ctx),
            );
          }
          final remote = chat.has('remote') || chat.has('sshOnly');
          final stopping = chat.has('serviceStopping');
          final online =
              chat.has('online') && !chat.has('sshOnly') && !stopping;
          final busy = chat.has('busy') || starting;
          final available = ready();
          final selected = session();
          bool current() =>
              ctx.mounted &&
              ModalRoute.of(ctx)?.isCurrent == true &&
              currentHost() &&
              selected == session();
          void choose(String value) {
            if (!current()) return;
            target = selected;
            Navigator.pop(ctx, value);
          }

          // 切换助手的回执不带 DSH 会话编号。留在本页等宿主回传会话，
          // 用户核对电脑与对话后再打开终端，迟到的切换或新建回执本身不触发连接。
          Future<void> prepareComputer() async {
            if (!computerTerminal ||
                !current() ||
                starting ||
                transfer?.requested == true ||
                chat.has('creating') ||
                (!selected.$2 && selected.$1.isNotEmpty))
              return;
            refresh(() => starting = true);
            try {
              if (selected.$2) {
                if (transfer == null) return;
                transfer.requested = true;
                if (!await chat.tryAction('agent', {'program': 'DSH'})) {
                  transfer.requested = false;
                }
              } else {
                await chat.action('create');
              }
            } finally {
              if (context.mounted) refresh(() => starting = false);
            }
          }

          Future<void> start() async {
            if (starting ||
                !canStart() ||
                selected != session() ||
                origin != host())
              return;
            refresh(() => starting = true);
            try {
              await chat.action('start');
            } finally {
              if (context.mounted) refresh(() => starting = false);
            }
          }

          return SingleChildScrollView(
            // 宿主进度出现或退出时保持按钮在原来的顺序，并同步过渡底部留白。
            child: AnimatedPadding(
              duration: panelMotion(context).duration ?? Duration.zero,
              curve: Curves.easeOutCubic,
              padding: EdgeInsets.fromLTRB(16, 0, 16, busy ? 80 : 18),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Padding(
                    padding: const EdgeInsetsDirectional.fromSTEB(
                      12,
                      0,
                      12,
                      14,
                    ),
                    child: Text(
                      name,
                      style: Theme.of(ctx).textTheme.titleLarge,
                    ),
                  ),
                  if (available)
                    _HubRow(
                      Icons.arrow_forward_rounded,
                      tool == 'team' ? '进入团队' : '打开$name',
                      () => choose('open'),
                      detail: computerTerminal && chat.text('title').isNotEmpty
                          ? '${_hostLabel(chat)} · ${chat.text('title')}'
                          : _hostLabel(chat),
                    )
                  else if (online)
                    if (chat.has('cli'))
                      _HubRow(
                        Icons.eco_outlined,
                        '切换到 DSH',
                        computerTerminal
                            ? (starting || transfer?.requested == true
                                  ? null
                                  : prepareComputer)
                            : () => choose('dsh'),
                        detail: '保留 ${chat.text('agent')} 对话',
                      )
                    else
                      _HubRow(
                        Icons.add_comment_outlined,
                        '新建 DSH 对话',
                        computerTerminal
                            ? (starting || chat.has('creating')
                                  ? null
                                  : prepareComputer)
                            : () => choose('create'),
                        detail: _hostLabel(chat),
                      )
                  else if (!remote)
                    _HubRow(
                      Icons.memory_outlined,
                      stopping
                          ? '查看停止进度'
                          : busy
                          ? '查看准备进度'
                          : canStart()
                          ? '启动本机引擎'
                          : '准备本机环境',
                      !busy && canStart() ? start : () => choose('local'),
                    ),
                  _HubRow(
                    Icons.dns_outlined,
                    remote ? '管理远程主机' : '连接电脑',
                    () => choose('remote'),
                    detail: chat.has('sshOnly') ? '当前仅连接 SSH，可选择托管 DSH' : null,
                  ),
                  if (voice && !chat.has('relayOnly'))
                    _HubRow(
                      Icons.smart_toy_outlined,
                      '选择 Agent',
                      () => choose('agent'),
                    ),
                ],
              ),
            ),
          );
        },
      ),
    ),
  );
  if (!context.mounted ||
      action == null ||
      !currentHost() ||
      target != session())
    return;
  switch (action) {
    case 'open':
      if (ready()) {
        if (tool == 'terminal' && _useLocalTerminal(chat)) {
          _localTerminal(context, chat);
        } else {
          _openTool(context, chat, tool);
        }
      }
    case 'remote':
      await chat.action('hosts');
    case 'local':
      await _pushHub(context, _RuntimePage(chat));
    case 'agent':
      await chooseAgent(context, chat);
    case 'dsh':
      if (!chat.has('online')) return;
      if (await chat.tryAction('agent', {'program': 'DSH'}) &&
          context.mounted) {
        Navigator.of(context).popUntil((route) => route.isFirst);
      }
    case 'create':
      if (!chat.has('online') ||
          !await _openFirstSession(chat) ||
          !context.mounted)
        return;
      if (ModalRoute.of(context)?.isCurrent == true &&
          origin == host() &&
          ready()) {
        _openTool(context, chat, tool);
      }
  }
}

bool _hasSshTerminal(ChatModel chat) =>
    chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    chat.text('agentScope').isNotEmpty;

// 远程 DSH 的终端由电脑上的 DSH 会话提供。只有纯 SSH 才能使用独立的 SSH 终端。
bool _hasComputerDshTerminal(ChatModel chat) =>
    chat.has('remote') &&
    !chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    chat.has('online') &&
    !chat.has('serviceStopping') &&
    chat.text('agentScope').isNotEmpty;

void _openComputerTerminal(BuildContext context, ChatModel chat) {
  if (_hasSshTerminal(chat)) return _computerTerminal(context, chat);
  if (!_hasComputerDshTerminal(chat)) return;
  if (chat.has('cli') || chat.id.isEmpty) {
    _prepareTool(context, chat, 'terminal');
  } else {
    _openTool(context, chat, 'terminal');
  }
}

void _computerTerminal(BuildContext context, ChatModel chat) {
  if (!_hasSshTerminal(chat)) {
    chat.message('电脑连接尚未就绪');
    return;
  }
  final scope = chat.text('agentScope');
  final name = chat.text('host').trim();
  bool current() => _hasSshTerminal(chat) && chat.text('agentScope') == scope;
  _pushHub(
    context,
    ListenableBuilder(
      listenable: chat,
      builder: (context, _) {
        void manage() {
          if (!context.mounted || ModalRoute.of(context)?.isCurrent != true)
            return;
          Navigator.of(context).pop();
          chat.action('hosts');
        }

        if (!current()) {
          final other = _computerSession(chat);
          final now = chat.text('host').trim();
          return StudioToolPage(
            title: const Text('连接状态'),
            body: Center(
              child: SingleChildScrollView(
                padding: const EdgeInsets.all(24),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(
                      Icons.link_off_rounded,
                      size: 42,
                      color: Theme.of(context).colorScheme.primary,
                    ),
                    const SizedBox(height: 16),
                    Text(
                      other
                          ? '连接已更改，请重新打开终端'
                          : '与${name.isEmpty ? "原电脑" : name}的连接已断开',
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                    if (other && now.isNotEmpty) ...[
                      const SizedBox(height: 8),
                      Text(
                        name.isNotEmpty && name != now
                            ? '已从 $name 切换到 $now'
                            : '当前电脑 · $now',
                        textAlign: TextAlign.center,
                      ),
                    ],
                    const SizedBox(height: 18),
                    FilledButton(
                      onPressed: other
                          ? () => Navigator.of(
                              context,
                            ).popUntil((route) => route.isFirst)
                          : manage,
                      child: Text(other ? '返回对话' : '管理连接'),
                    ),
                  ],
                ),
              ),
            ),
          );
        }
        return TerminalPage(
          sessionId: 'ssh',
          sshScope: scope,
          sshName: name,
          stillConnected: current,
          manageConnection: () {
            if (current()) manage();
          },
          onSession: (_) {},
        );
      },
    ),
  );
}

bool _useLocalTerminal(ChatModel chat) =>
    !chat.has('remote') &&
    !chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    (chat.has('cli') || chat.id.isEmpty || !chat.has('online'));

void _localTerminal(BuildContext context, ChatModel chat) {
  if (chat.has('remote') || chat.has('sshOnly') || chat.has('relayOnly'))
    return;
  if (chat.has('runtimeStopped')) {
    _pushHub(context, _RuntimePage(chat));
    return;
  }
  if (!chat.has('baseReady') &&
      !chat.has('online') &&
      !chat.has('agentReady') &&
      chat.text('prepare') != 'CHOOSE_AGENT') {
    _prepareTool(context, chat, 'terminal');
    return;
  }
  _pushHub(
    context,
    TerminalPage(sessionId: 'device', local: true, onSession: (_) {}),
  );
}

void _openTool(BuildContext context, ChatModel chat, String tool) {
  void select(String id) {
    chat.navigator.currentState?.popUntil((r) => r.isFirst);
    chat.action('select', {'target': id});
  }

  if (tool == 'terminal' && _computerSession(chat)) {
    if (!_hasComputerDshTerminal(chat) || chat.has('cli') || chat.id.isEmpty)
      return;
    final origin = _pickerOrigin(chat);
    final session = chat.id;
    _pushHub(
      context,
      ListenableBuilder(
        listenable: chat,
        builder: (context, _) {
          if (origin != _pickerOrigin(chat) || !_hasComputerDshTerminal(chat)) {
            return _accountDisconnected();
          }
          return TerminalPage(sessionId: session, onSession: select);
        },
      ),
    );
    return;
  }

  _pushHub(context, switch (tool) {
    'terminal' => TerminalPage(sessionId: chat.id, onSession: select),
    'team' => TeamPage(sessionId: chat.id, onSession: select),
    _ => CallPage(chat: chat),
  });
}
