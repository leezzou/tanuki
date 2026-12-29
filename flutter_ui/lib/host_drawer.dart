part of 'main.dart';

// 仅跟随当前 Flutter 绑定存活，重建工作台时不重放已打开过的选择器。
final _consumedHostCompose = Expando<Set<String>>();

// 使用页面票据区分同名设备和重连。键的调试文本不包含票据或会话标识。
class _DrawerKey extends LocalKey {
  const _DrawerKey(this.identity);
  final Object identity;
  @override
  bool operator ==(Object other) =>
      other is _DrawerKey && identity == other.identity;
  @override
  int get hashCode => identity.hashCode;
}

typedef _HostGroup = ({String id, String name, List<Wire> sessions});

bool _drawerMatch(String term, List<Object?> values) =>
    term.isEmpty ||
    values.whereType<String>().any(
      (value) => value.toLowerCase().contains(term),
    );

class _DrawerHost {
  _DrawerHost(this.data);
  final Wire data;
  String get id => data['id'] as String? ?? '';
  String get token => data['token'] as String? ?? '';
  String get kind => data['kind'] as String? ?? '';
  String get name {
    final value = (data['name'] as String? ?? '').trim();
    return value.isEmpty ? (phone ? '这台手机' : '电脑') : value;
  }

  bool get phone => kind == 'phone';
  bool get current => data['current'] == true;
  bool get online => data['online'] == true;
  bool get busy => data['busy'] == true;
  int get running => data['running'] as int? ?? 0;
  int get attention => data['attention'] as int? ?? 0;
  bool get available => !busy && id.isNotEmpty && token.trim().isNotEmpty;
  bool get disconnectable => online && !phone;
  // 任务完成会换掉操作票据。连接不变时，保留搜索、滚动和展开状态。
  String get anchor => data['anchor'] as String? ?? id;
  Record get identity => (id, anchor, token, kind, online, current);
  IconData get icon => switch (kind) {
    'phone' => Icons.phone_android_rounded,
    'ssh' => Icons.terminal_rounded,
    'dsh' => Icons.dns_outlined,
    _ => Icons.computer_rounded,
  };

  String get activity => [
    if (busy)
      '处理中'
    else if (!online)
      kind == 'desktop' &&
              const ['paused', 'blocked', 'connecting'].contains(data['phase'])
          ? _networkLabel(data['phase'] as String)
          : '离线'
    else ...[
      if (attention > 0) '$attention 待确认',
      if (running > 0) '$running 运行中',
      if (running + attention == 0) '在线',
      if (kind == 'desktop' && running + attention == 0)
        ?_desktopVerification(data),
      if ((data['unread'] as int? ?? 0) > 0) '${data['unread']} 未读',
    ],
  ].join(' · ');

  // 当前机器继续使用原有会话表。离线记录即使携带旧详情也不能显示或用于搜索。
  Iterable<_HostGroup> groups(String term, _SessionFilter status) sync* {
    if (current || !online) return;
    final shown = <(String, String)>{};
    for (final agent in records(data['agents'])) {
      final id = agent['id'] as String? ?? '';
      final name = agent['name'] as String? ?? '';
      final all = _drawerMatch(term, [name]);
      final sessions = records(agent['sessions'])
          .where(
            (row) =>
                row['id'] is String &&
                (row['id'] as String).trim().isNotEmpty &&
                status.accepts(row) &&
                (all ||
                    _drawerMatch(term, [
                      row['title'],
                      row['cwd'],
                      row['model'],
                    ])) &&
                shown.add((id, row['id'] as String)),
          )
          .toList();
      if (sessions.isNotEmpty) yield (id: id, name: name, sessions: sessions);
    }
  }
}

class _DrawerHosts {
  _DrawerHosts(ChatModel chat)
    : origin = (chat.id, chat.text('agentScope'), _accountHost(chat)),
      rows = chat.has('relayOnly')
          ? const []
          : chat.rows('hosts').map(_DrawerHost.new).toList();

  final Record origin;
  final List<_DrawerHost> rows;
  late final current = rows.where((row) => row.current).singleOrNull;
  bool get inTransition =>
      rows.isNotEmpty && (current == null || current!.busy);
  // 仅在设备重名时显示系统和同一列表中的序号。它们只用于辨认，操作仍核对配对和票据。
  String label(_DrawerHost host) {
    if (host.kind != 'desktop') return host.name;
    final matches = rows.where(
      (row) => row.kind == host.kind && row.name == host.name,
    );
    if (matches.length < 2) return host.name;
    final platform = host.data['platform'];
    final system = _networkLabel(platform as String?);
    final peers = matches
        .where((row) => row.data['platform'] == platform)
        .toList();
    final index = peers.length > 1 ? ' ${peers.indexOf(host) + 1}' : '';
    return '${system.isEmpty ? '电脑' : system}$index · ${host.name}';
  }

  bool get multiple => current != null && rows.any((row) => !row.phone);
  int get attention =>
      rows.fold<int>(0, (sum, row) => sum + (row.online ? row.attention : 0));
  int get running =>
      rows.fold<int>(0, (sum, row) => sum + (row.online ? row.running : 0));
  bool samePage(_DrawerHosts latest) =>
      origin == latest.origin && current?.identity == latest.current?.identity;

  bool active(ChatModel chat, [Wire? item]) {
    final latest = _DrawerHosts(chat);
    return samePage(latest) &&
        !latest.inTransition &&
        (item == null ||
            chat.sessions.any(
              (row) =>
                  row['id'] == item['id'] &&
                  row['connection'] == item['connection'] &&
                  row['archived'] == item['archived'],
            ));
  }

  bool accepts(
    ChatModel chat,
    _DrawerHost target, {
    String? agent,
    Wire? session,
    bool disconnect = false,
  }) {
    final latest = _DrawerHosts(chat);
    if (!samePage(latest) || latest.current?.available != true) return false;
    final host = latest.rows.where((item) => item.id == target.id).singleOrNull;
    if (host == null || !host.available || host.identity != target.identity)
      return false;
    if (disconnect) {
      return host.disconnectable &&
          host.name == target.name &&
          host.running == target.running &&
          host.attention == target.attention;
    }
    if (host.current) return false;
    if (session == null) return true;
    return host
        .groups('', _SessionFilter.all)
        .any(
          (group) =>
              group.id == agent &&
              group.sessions.any(
                (row) =>
                    row['id'] == session['id'] &&
                    row['archived'] == session['archived'],
              ),
        );
  }
}

class _DeviceHeader extends StatelessWidget {
  const _DeviceHeader(this.hosts, this.expanded, this.onTap);
  final _DrawerHosts hosts;
  final bool expanded;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final current = hosts.current!;
    final detail = [
      '${hosts.rows.length} 台设备',
      if (current.busy)
        '处理中'
      else if (current.kind == 'desktop' && !current.online)
        current.activity
      else if (hosts.attention > 0)
        '${hosts.attention} 待确认'
      else if (hosts.running > 0)
        '${hosts.running} 运行中'
      else
        '${hosts.rows.where((row) => row.online).length} 在线',
    ].join(' · ');
    return Semantics(
      button: true,
      expanded: expanded,
      child: Tooltip(
        message: expanded ? '收起设备' : '展开设备',
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(12),
          child: ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 52),
            child: Row(
              children: [
                Icon(current.icon, color: colors.primary, size: 22),
                const SizedBox(width: 8),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        hosts.label(current),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.titleMedium,
                      ),
                      Text(
                        detail,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: hosts.attention > 0
                              ? colors.error
                              : colors.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ),
                Icon(
                  expanded ? Icons.expand_less : Icons.expand_more,
                  size: 20,
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

mixin _DeviceBrowser on State<_Sessions> {
  bool _devicesOpen = false;
  bool _hostPending = false;
  bool? _beforeFilter;
  final _expandedDevices = <String>{};
  final _hiddenResults = <String>{};
  final _foldedAgents = <(String, String)>{};

  void _refineDevices(bool filtering) {
    if (filtering) {
      _beforeFilter ??= _devicesOpen;
      _devicesOpen = true;
    } else {
      _devicesOpen = _beforeFilter ?? _devicesOpen;
      _beforeFilter = null;
    }
    _hiddenResults.clear();
    _foldedAgents.clear();
  }

  Future<void> _hostAction(
    _DrawerHosts frame,
    _DrawerHost host, {
    String? agent,
    Wire? session,
    bool newChat = false,
    bool disconnect = false,
  }) async {
    if (!mounted ||
        _hostPending ||
        !_devicesOpen ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    final chat = widget.chat;
    bool valid() =>
        mounted &&
        identical(widget.chat, chat) &&
        frame.accepts(
          chat,
          host,
          agent: agent,
          session: session,
          disconnect: disconnect,
        );
    if (!valid()) return;
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() => _hostPending = true);
    try {
      if (disconnect) {
        // 列表恢复相同数量也不能替之前的任务确认，必须重新打开本次提示。
        bool expired = false;
        void observe() {
          if (!valid()) expired = true;
        }

        chat.addListener(observe);
        final bool? approved;
        try {
          approved = await showDialog<bool>(
            context: context,
            animationStyle: panelMotion(context),
            builder: (ctx) => ListenableBuilder(
              listenable: chat,
              builder: (ctx, _) {
                final allowed = !expired && valid();
                return AlertDialog(
                  scrollable: true,
                  title: Text('断开与${frame.label(host)}的连接？'),
                  content: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      if (host.kind == 'dsh')
                        const Text('断开也会影响这台电脑上的 DSH 对话。')
                      else
                        Text('运行中 ${host.running} · 待确认 ${host.attention}'),
                      const SizedBox(height: 8),
                      Text(
                        !allowed
                            ? '设备或任务已变化，请重新确认。'
                            : host.kind == 'desktop'
                            ? '手机将暂停接收进度。电脑上的任务会继续，重新连接后可补读。'
                            : host.running + host.attention > 0
                            ? '断开可能会中止这台电脑上的任务。只想查看其他设备时，直接切换即可。'
                            : '断开后，需要重新连接才能打开这台电脑上的对话。',
                      ),
                    ],
                  ),
                  actions: [
                    TextButton(
                      onPressed: () => Navigator.pop(ctx),
                      child: const Text('取消'),
                    ),
                    FilledButton(
                      style: FilledButton.styleFrom(
                        backgroundColor: Theme.of(ctx).colorScheme.error,
                        foregroundColor: Theme.of(ctx).colorScheme.onError,
                      ),
                      onPressed: allowed
                          ? () {
                              if (ctx.mounted &&
                                  !expired &&
                                  valid() &&
                                  ModalRoute.of(ctx)?.isCurrent == true)
                                Navigator.pop(ctx, true);
                            }
                          : null,
                      child: const Text('断开连接'),
                    ),
                  ],
                );
              },
            ),
          );
        } finally {
          chat.removeListener(observe);
        }
        if (approved != true || expired || !valid()) return;
      } else if (!widget.wide) {
        chat.home.currentState?.closeDrawer();
      }
      // 当前设备、选中会话及连接状态只认宿主的下一帧。
      await chat.tryAction(disconnect ? 'hostDisconnect' : 'hostPick', {
        'token': host.token,
        if (session != null) 'session': session['id'],
        if (newChat) 'newChat': true,
      });
    } finally {
      if (mounted) setState(() => _hostPending = false);
    }
  }

  List<Widget> _deviceSlivers(
    String filter,
    _SessionFilter status,
    bool hasCurrentResults,
    VoidCallback manage,
  ) {
    final hosts = widget.hosts;
    if (!_devicesOpen || !hosts.multiple) return const [];
    final current = hosts.current!;
    final searching = filter.isNotEmpty || status != _SessionFilter.all;
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final enabled = !_hostPending && current.available;
    final toggled = searching ? _hiddenResults : _expandedDevices;
    final slivers = <Widget>[];
    void row(Widget child) => slivers.add(SliverToBoxAdapter(child: child));

    Widget disconnect(_DrawerHost host) => Tooltip(
      message: '断开${hosts.label(host)}的连接',
      child: TextButton.icon(
        style: TextButton.styleFrom(minimumSize: const Size(48, 48)),
        label: const Text('断开'),
        onPressed: enabled && host.available
            ? () => _hostAction(hosts, host, disconnect: true)
            : null,
        icon: const Icon(Icons.link_off_rounded, size: 18),
      ),
    );

    if (!searching) {
      row(
        ListTile(
          leading: Icon(Icons.add_link_rounded, color: colors.primary),
          minLeadingWidth: 22,
          minTileHeight: 48,
          title: const Text('连接或管理电脑'),
          onTap: manage,
        ),
      );
    }
    for (final host in hosts.rows) {
      if (host.current) continue;
      final name = hosts.label(host);
      final matched = _drawerMatch(filter, [name, host.kind]);
      final open = host.online && (searching != toggled.contains(host.anchor));
      final groups = open || searching
          ? host.groups(matched ? '' : filter, status).toList()
          : const <_HostGroup>[];
      if (searching &&
          groups.isEmpty &&
          (!matched || status != _SessionFilter.all))
        continue;
      final active = enabled && host.available;
      row(
        KeyedSubtree(
          key: _DrawerKey((hosts.origin, host.identity)),
          child: Row(
            children: [
              Expanded(
                child: Semantics(
                  hint: host.online ? '切换到$name' : '连接$name',
                  child: ListTile(
                    minTileHeight: 56,
                    minLeadingWidth: 22,
                    horizontalTitleGap: 10,
                    contentPadding: const EdgeInsets.only(left: 16, right: 6),
                    leading: Icon(
                      host.icon,
                      size: 21,
                      color: host.online ? colors.primary : colors.outline,
                    ),
                    title: Text(
                      name,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: theme.textTheme.titleMedium,
                    ),
                    subtitle: Text(
                      host.activity,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                    ),
                    onTap: active ? () => _hostAction(hosts, host) : null,
                    enabled: active,
                  ),
                ),
              ),
              if (host.online)
                Semantics(
                  expanded: open,
                  child: IconButton(
                    style: IconButton.styleFrom(
                      minimumSize: const Size.square(48),
                    ),
                    tooltip: '${open ? '收起' : '展开'}${name}的对话',
                    icon: Icon(open ? Icons.expand_less : Icons.expand_more),
                    onPressed: active
                        ? () => setState(() {
                            if (!toggled.remove(host.anchor))
                              toggled.add(host.anchor);
                          })
                        : null,
                  ),
                )
              else if (!host.busy)
                TextButton(
                  style: TextButton.styleFrom(minimumSize: const Size(48, 48)),
                  onPressed: active ? () => _hostAction(hosts, host) : null,
                  child: const Text('连接'),
                ),
            ],
          ),
        ),
      );
      if (!open) continue;
      row(
        KeyedSubtree(
          key: _DrawerKey((hosts.origin, host.identity)),
          child: Padding(
            padding: const EdgeInsets.only(left: 32, right: 6),
            child: Wrap(
              alignment: WrapAlignment.spaceBetween,
              children: [
                Tooltip(
                  message: '在${name}新建对话',
                  child: TextButton.icon(
                    style: TextButton.styleFrom(
                      minimumSize: const Size(48, 48),
                    ),
                    icon: const Icon(Icons.add_rounded, size: 18),
                    label: const Text('新对话'),
                    onPressed: active
                        ? () => _hostAction(hosts, host, newChat: true)
                        : null,
                  ),
                ),
                if (host.disconnectable) disconnect(host),
              ],
            ),
          ),
        ),
      );
      if (groups.isEmpty && !searching) {
        row(
          Padding(
            padding: const EdgeInsets.fromLTRB(44, 0, 12, 12),
            child: Text(
              host.kind == 'dsh' ? '切回这台电脑查看 DSH 对话' : '暂无对话',
              style: theme.textTheme.bodySmall,
            ),
          ),
        );
      }
      for (final group in groups) {
        final agentKey = (host.anchor, group.id);
        final folded = _foldedAgents.contains(agentKey);
        row(
          Semantics(
            key: _DrawerKey(agentKey),
            expanded: !folded,
            button: true,
            child: InkWell(
              onTap: active
                  ? () => setState(() {
                      if (!_foldedAgents.remove(agentKey))
                        _foldedAgents.add(agentKey);
                    })
                  : null,
              child: Container(
                constraints: const BoxConstraints(minHeight: 48),
                padding: const EdgeInsets.only(left: 30, right: 14),
                child: Row(
                  children: [
                    Icon(
                      folded ? Icons.chevron_right : Icons.expand_more,
                      size: 18,
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        group.name,
                        style: theme.textTheme.labelLarge,
                        overflow: TextOverflow.ellipsis,
                        maxLines: 1,
                      ),
                    ),
                    Text(
                      '${group.sessions.length}',
                      style: theme.textTheme.bodySmall,
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
        if (folded) continue;
        slivers.add(
          SliverList.builder(
            itemCount: group.sessions.length,
            itemBuilder: (context, index) {
              final item = group.sessions[index];
              final title = (item['title'] as String? ?? '').trim();
              final detail = [
                if (item['attention'] == true) '待确认',
                if (item['running'] == true) '运行中',
                if (item['closed'] == true)
                  '已结束'
                else if (item['archived'] == true)
                  '已归档',
                if (item['cwd'] case final String cwd when cwd.isNotEmpty) cwd,
                if (item['model'] case final String model when model.isNotEmpty)
                  _modelLabel(model),
              ].join(' · ');
              return ListTile(
                key: _DrawerKey((
                  hosts.origin,
                  host.identity,
                  group.id,
                  item['id'],
                  item['archived'],
                )),
                minTileHeight: 48,
                enabled: active,
                contentPadding: const EdgeInsets.only(left: 44, right: 12),
                title: Text(
                  title.isEmpty ? '未命名对话' : title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
                subtitle: detail.isEmpty
                    ? null
                    : Text(
                        detail,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                onTap: active
                    ? () => _hostAction(
                        hosts,
                        host,
                        agent: group.id,
                        session: item,
                      )
                    : null,
              );
            },
          ),
        );
      }
    }
    if ((!searching || hasCurrentResults) && slivers.isNotEmpty) {
      row(const Divider());
      row(
        ListTile(
          key: _DrawerKey((hosts.origin, current.identity)),
          minTileHeight: 48,
          title: Text(
            '当前 · ${hosts.label(current)}',
            style: theme.textTheme.labelLarge,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          subtitle: current.running + current.attention == 0
              ? null
              : Text(current.activity),
          trailing: current.disconnectable ? disconnect(current) : null,
        ),
      );
    }
    return slivers;
  }
}
