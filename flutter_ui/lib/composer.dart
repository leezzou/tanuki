part of 'main.dart';

String _accountLabel(ChatModel chat) => chat.has('relayOnly')
    ? '我的电脑'
    : _computerSession(chat)
    ? '当前电脑'
    : '登录 / API Key';

/// 登录与切换模型是两个独立操作。已选会话显示实际模型，首次配置保留操作名。
class _ModelActions extends StatelessWidget {
  const _ModelActions({
    required this.chat,
    this.height = 44,
    this.guide = false,
    this.onNavigate,
  });
  final ChatModel chat;
  final double height;
  final bool guide;
  final VoidCallback? onNavigate;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final agent = _chooseComputerAgent(chat);
    final origin = _accountHost(chat);
    final model = guide || agent ? '' : chat.text('currentModel').trim();
    final label = agent || (_computerSession(chat) && chat.has('cli'))
        ? '电脑助手'
        : '切换模型';
    final issue = guide ? '' : chat.text('modelIssue').trim();
    final style = theme.textTheme.labelLarge?.copyWith(
      fontSize: 14,
      fontWeight: FontWeight.w600,
    );
    void account() {
      if (!context.mounted || _accountHost(chat) != origin) return;
      onNavigate?.call();
      FocusManager.instance.primaryFocus?.unfocus();
      if (chat.has('relayOnly')) {
        chat.action('hosts');
        return;
      }
      showAccounts(context, chat);
    }

    void choose() {
      if (!context.mounted || _accountHost(chat) != origin) return;
      onNavigate?.call();
      FocusManager.instance.primaryFocus?.unfocus();
      showModelPicker(context, chat);
    }

    final modelLabel = Row(
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        if (issue.isNotEmpty) ...[
          Tooltip(
            message: issue,
            child: Icon(
              Icons.info_outline_rounded,
              color: colors.error,
              size: 16,
            ),
          ),
          const SizedBox(width: 4),
        ],
        Flexible(
          child: model.isEmpty
              ? FittedBox(fit: BoxFit.scaleDown, child: Text(label))
              : Text(
                  _modelLabel(model),
                  semanticsLabel: model,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
        ),
        const SizedBox(width: 3),
        const Icon(Icons.expand_more_rounded, size: 18),
      ],
    );
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        SizedBox(
          height: height,
          child: LayoutBuilder(
            builder: (context, bounds) {
              final compact = bounds.maxWidth < 270;
              return Row(
                children: [
                  SizedBox(
                    width: math.min(142.0, bounds.maxWidth * .47),
                    height: height,
                    child: TextButton(
                      onPressed: account,
                      style: TextButton.styleFrom(
                        shape: const StadiumBorder(),
                        backgroundColor: colors.surface.withValues(alpha: .72),
                        padding: const EdgeInsets.symmetric(horizontal: 6),
                        textStyle: style,
                      ),
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            if (!compact) ...[
                              Icon(
                                _computerSession(chat)
                                    ? Icons.computer_rounded
                                    : Icons.key_rounded,
                                size: 18,
                              ),
                              const SizedBox(width: 6),
                            ],
                            Text(_accountLabel(chat)),
                          ],
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Flexible(
                    child: Tooltip(
                      message: label,
                      child: SizedBox(
                        height: height,
                        width: 310,
                        child: OutlinedButton(
                          onPressed: choose,
                          style: OutlinedButton.styleFrom(
                            padding: const EdgeInsets.symmetric(horizontal: 6),
                            shape: const StadiumBorder(),
                            side: BorderSide.none,
                            backgroundColor: colors.surface.withValues(
                              alpha: .83,
                            ),
                            foregroundColor: colors.onSurface,
                            textStyle: style,
                          ),
                          child: modelLabel,
                        ),
                      ),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ],
    );
  }
}

// 快捷入口只展示名称。渠道地址、连接票据和账号凭据不作为显示内容。
final _privateCaption = RegExp(
  r'://|[\r\n]|(?:^|\W)(?:Bearer\s|sk-[A-Za-z0-9_-]{12})',
  caseSensitive: false,
);
String _controlLabel(String value) {
  final text = value.trim();
  return _privateCaption.hasMatch(text) ? '' : text;
}

bool _controlBlocked(ChatModel chat) =>
    chat.has(chat.has('cli') ? 'agentChannelBlocked' : 'modelBlocked');

String _controlAgent(ChatModel chat) {
  if (_idleModelSelection(chat) || _chooseComputerAgent(chat)) return '';
  final name = _controlLabel(chat.text('agent'));
  if (name.isNotEmpty) return name;
  if (chat.has('cli')) return _controlLabel(_sourceName(chat.text('program')));
  return chat.has('online') ? 'DSH' : '';
}

String _controlModel(ChatModel chat) =>
    _controlBlocked(chat) ||
        _idleModelSelection(chat) ||
        _chooseComputerAgent(chat)
    ? ''
    : _controlLabel(chat.text('currentModel'));

// 同名模型可来自多个不同的付费账号。只在用户展开时读取本机缓存，
// 用当前渠道和当前模型的可见范围核对，不查询远端账号，也不回退到新会话默认值。
Future<String> _controlChannel(ChatModel chat) async {
  final model = _controlModel(chat);
  final cli = chat.has('cli');
  final id = chat.text(cli ? 'currentChannelId' : 'currentProvider');
  if (model.isEmpty || id.isEmpty || _computerSession(chat)) return '';
  final program = cli ? chat.text('program') : 'DSH';
  if (program.isEmpty) return '';
  try {
    final data = Wire.from(await chat.query('hubProfiles') as Map);
    final item = records(
      data['profiles'],
    ).where((row) => (cli ? row['id'] : _channelRoute(row)) == id).singleOrNull;
    if (item == null ||
        item['signedIn'] == false ||
        (program != 'CUSTOM' &&
            item['account'] != true &&
            item['hasKey'] != true &&
            item['noAuth'] != true) ||
        !_scopeModels(item, program).contains(model))
      return '';
    if (cli) {
      if (!_agentOptions(data, program).any((p) => p['id'] == id)) return '';
    } else if (!_canChoose(item, program)) {
      return '';
    }
    return _controlLabel(item['name'] as String? ?? '');
  } catch (_) {
    return '';
  }
}

Record _controlOrigin(ChatModel chat) => (
  _pickerOrigin(chat),
  chat.modelTicket,
  chat.number('channelRevision'),
  chat.text('currentModel'),
  chat.text(chat.has('cli') ? 'currentChannelId' : 'currentProvider'),
  _controlBlocked(chat),
  chat.text('cwd'),
  chat.desktop.isNotEmpty,
  chat.has('localExtensions') && chat.has('agentToolsAvailable'),
);

final _absoluteWorkspace = RegExp(r'^(?:/|[a-zA-Z]:[\\/]|\\\\)');

// 当前进程不支持任意改工作目录。只提供同一台设备、同一助手已有的其他项目会话。
List<Wire> _projectSessions(ChatModel chat) {
  final cli = chat.has('cli');
  if (chat.id.isEmpty || !cli && !chat.has('online')) return const [];
  final seen = <String>{};
  final repeated = <String>{
    for (final row in chat.sessions)
      if (row['id'] case final String id when !seen.add(id)) id,
  };
  return chat.sessions.where((row) {
    final cwd = _controlLabel(row['cwd'] as String? ?? '');
    if (row['id'] is! String ||
        row['id'] == '' ||
        row['id'] == chat.id ||
        repeated.contains(row['id']) ||
        row['archived'] == true ||
        row['loading'] == true ||
        cwd == chat.text('cwd') ||
        !_absoluteWorkspace.hasMatch(cwd))
      return false;
    if (!cli) return row['external'] != true;
    return row['external'] == true &&
        row['live'] == true &&
        row['connection'] is String &&
        row['connection'] != '' &&
        row['program'] == chat.text('program');
  }).toList();
}

Future<void> _showChatControls(
  BuildContext context,
  ChatModel chat,
  ValueChanged<String> open,
) async {
  final origin = _controlOrigin(chat);
  final hosts = _DrawerHosts(chat);
  bool current() =>
      context.mounted && origin == _controlOrigin(chat) && hosts.active(chat);
  if (!current()) return;
  FocusManager.instance.primaryFocus?.unfocus();
  final channel = _controlChannel(chat);
  final destination = await showModalBottomSheet<Object>(
    context: context,
    sheetAnimationStyle: panelMotion(context),
    isScrollControlled: true,
    useSafeArea: true,
    builder: (ctx) => ConstrainedBox(
      constraints: BoxConstraints(maxHeight: _modelPanelHeight(ctx)),
      child: ListenableBuilder(
        listenable: chat,
        builder: (ctx, _) => !current()
            ? SafeArea(
                top: false,
                child: ListTile(
                  title: const Text('会话已变化，请重新打开'),
                  trailing: const Icon(Icons.close_rounded),
                  onTap: () => Navigator.pop(ctx),
                ),
              )
            : _ChatControls(chat, channel),
      ),
    ),
  );
  if (destination == null || !current()) return;
  if (destination is _DrawerHost) {
    if (destination.online && hosts.accepts(chat, destination)) {
      await chat.tryAction('hostPick', {'token': destination.token});
    } else {
      chat.message('设备状态已变化，请重新选择');
    }
  } else if (destination is Wire) {
    if (hosts.active(chat, destination) &&
        _projectSessions(chat).any(
          (row) =>
              row['id'] == destination['id'] &&
              row['cwd'] == destination['cwd'] &&
              row['title'] == destination['title'] &&
              row['model'] == destination['model'],
        )) {
      await chat.action('select', {'target': destination['id']});
    } else {
      chat.message('项目会话已变化，请重新选择');
    }
  } else if (destination == 'effort') {
    await _EffortButton.choose(context, chat);
  } else if (destination is String) {
    open(destination);
  }
}

class _ChatControls extends StatelessWidget {
  const _ChatControls(this.chat, this.channel);
  final ChatModel chat;
  final Future<String> channel;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final remote = _computerSession(chat);
    final relay = chat.has('relayOnly');
    final cli = chat.has('cli');
    final model = _controlModel(chat);
    final agent = _controlAgent(chat);
    final host = _controlLabel(chat.text('host'));
    final device = remote ? (host.isEmpty ? '当前电脑' : host) : '这台手机';
    final devices = _DrawerHosts(chat);
    final others = devices.rows
        .where(
          (host) =>
              !host.current &&
              host.online &&
              host.available &&
              devices.current?.available == true,
        )
        .toList();
    final cwd = _controlLabel(chat.text('cwd'));
    final projects = _projectSessions(chat);
    void select(Object route) {
      if (ModalRoute.of(context)?.isCurrent == true)
        Navigator.pop(context, route);
    }

    Widget row(
      IconData icon,
      String title,
      String detail,
      Object? target, {
      List<Widget> options = const [],
    }) {
      final key = Text(title, style: theme.textTheme.titleSmall);
      final inline =
          MediaQuery.sizeOf(context).width >= 345 &&
          MediaQuery.textScalerOf(context).scale(14) <= 17 &&
          title.length <= 6;
      final value = Text(
        detail,
        textAlign: inline ? TextAlign.end : TextAlign.start,
        style: theme.textTheme.bodyMedium?.copyWith(
          color: theme.colorScheme.onSurfaceVariant,
          height: 1.35,
        ),
      );
      final heading = inline && detail.isNotEmpty
          ? Row(
              children: [
                key,
                const SizedBox(width: 12),
                Expanded(child: value),
              ],
            )
          : key;
      final subtitle = inline || detail.isEmpty ? null : value;
      final symbol = Icon(icon, size: 20);
      if (options.isNotEmpty) {
        return ExpansionTile(
          leading: symbol,
          title: heading,
          subtitle: subtitle,
          shape: const Border(),
          collapsedShape: const Border(),
          children: options,
        );
      }
      return ListTile(
        leading: symbol,
        title: heading,
        subtitle: subtitle,
        trailing: target == null
            ? null
            : const Icon(Icons.chevron_right_rounded),
        onTap: target == null ? null : () => select(target),
      );
    }

    final noModel = _controlBlocked(chat)
        ? '选择可用模型'
        : _idleModelSelection(chat)
        ? '分配新对话的模型'
        : remote && cli
        ? '由电脑上的助手管理'
        : cli && chat.text('currentChannelId').isEmpty
        ? '使用 CLI 自带设置'
        : '选择模型';
    return SafeArea(
      top: false,
      child: ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.fromLTRB(6, 8, 6, 16),
        children: [
          Padding(
            padding: const EdgeInsets.only(left: 16, right: 6),
            child: Row(
              children: [
                Expanded(
                  child: Text('对话设置', style: theme.textTheme.titleLarge),
                ),
                IconButton(
                  tooltip: '关闭',
                  icon: const Icon(Icons.close_rounded),
                  onPressed: () => Navigator.pop(context),
                ),
              ],
            ),
          ),
          row(
            remote ? Icons.computer_rounded : Icons.phone_android_rounded,
            '执行设备',
            device,
            relay ? null : 'hosts',
            options: [
              for (final host in others)
                row(
                  host.icon,
                  _controlLabel(host.name).isEmpty ? '已连接设备' : host.name,
                  host.activity,
                  host,
                ),
              if (others.isNotEmpty)
                row(Icons.devices_rounded, '管理设备', '', 'hosts'),
            ],
          ),
          row(
            _agentGlyph(cli ? chat.text('program') : 'DSH'),
            '助手',
            agent.isEmpty ? '选择或安装助手' : agent,
            relay ? null : 'agents',
          ),
          FutureBuilder<String>(
            future: channel,
            builder: (context, snapshot) {
              final source = snapshot.data ?? '';
              return row(
                Icons.tune_rounded,
                '渠道与模型',
                model.isEmpty
                    ? noModel
                    : [if (source.isNotEmpty) source, model].join('\n'),
                'model',
              );
            },
          ),
          if (chat.effortAvailable)
            row(
              Icons.psychology_outlined,
              '本轮思考强度',
              chat.effortMarker.isEmpty
                  ? '本轮结束后可选'
                  : _EffortButton._labels[chat.requestedEffort ?? 'default']!,
              chat.effortMarker.isEmpty ? null : 'effort',
            ),
          if (cwd.isNotEmpty || projects.isNotEmpty)
            row(
              Icons.folder_open_rounded,
              '工作目录',
              cwd,
              null,
              options: [
                if (projects.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 4, 16, 4),
                    child: Align(
                      alignment: Alignment.centerLeft,
                      child: Text(
                        '切换到其他目录的已有对话',
                        style: theme.textTheme.labelLarge,
                      ),
                    ),
                  ),
                for (final item in projects)
                  row(
                    Icons.chat_bubble_outline_rounded,
                    item['cwd'] as String,
                    _controlLabel(item['title'] as String? ?? ''),
                    item,
                  ),
              ],
            ),
          if (!relay) ...[
            const Divider(indent: 16, endIndent: 16),
            row(
              remote ? Icons.computer_rounded : Icons.key_rounded,
              remote ? '电脑上的账号' : '账号与模型',
              remote ? device : '登录、密钥与授权',
              'accounts',
            ),
            if (!remote &&
                cli &&
                chat.has('agentToolsAvailable') &&
                chat.has('localExtensions'))
              row(
                Icons.folder_shared_outlined,
                '项目访问权限',
                '选择可访问的项目',
                'agentTools',
              ),
          ],
        ],
      ),
    );
  }
}

class _ComposerModels extends StatelessWidget {
  const _ComposerModels(this.chat, this.open);
  final ChatModel chat;
  final ValueChanged<String> open;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final model = _controlModel(chat);
    final blocked = chat.has('cli') && chat.needsModel;
    final remote = _computerSession(chat);
    final relay = chat.has('relayOnly');
    final entry = remote && chat.has('cli') ? '电脑助手' : '切换模型';
    final origin = _controlOrigin(chat);
    final account = _accountLabel(chat);
    final device = remote
        ? Icons.computer_rounded
        : Icons.phone_android_rounded;
    final agent = _controlAgent(chat);
    final activeHost = remote ? _controlLabel(chat.text('host')) : '';
    final deviceText = activeHost.isEmpty ? agent : activeHost;
    final compactAccount =
        !remote &&
        chat.has('cli') &&
        model.isNotEmpty &&
        chat.text('currentChannelId').isNotEmpty;
    final scale = MediaQuery.textScalerOf(context).scale(13);
    void navigate(String route) {
      if (!context.mounted || _controlOrigin(chat) != origin) return;
      if (route == 'controls') {
        _showChatControls(context, chat, open);
      } else {
        open(route);
      }
    }

    return LayoutBuilder(
      builder: (context, box) {
        final width = box.maxWidth;
        // 极窄分屏保留登录与模型双入口，设备设置亦可通过附件菜单进入。
        final tiny = width < 158 && !chat.has('cli') && !chat.has('running');
        final only = width < 96;
        final showDevice = only || !tiny && !relay;
        // 尚未绑定手机渠道时给登录入口留出完整空间。
        final login = !compactAccount && !remote;
        final deviceWidth = !showDevice
            ? 0.0
            : only
            ? width
            : (width - (login ? 188 : 156)).clamp(48.0, 116.0);
        final available = width - deviceWidth;
        final showAccount = !only && (available >= 108 || relay);
        final accountWidth = !showAccount
            ? 0.0
            : compactAccount
            ? (scale > 16 ? 48.0 : 60.0)
            : login
            ? (available - 66).clamp(48.0, 96.0)
            : (available * .45).clamp(48.0, 106.0);
        final modelWidth = available - accountWidth;
        final named = scale <= 16 || accountWidth >= 96;
        final status = _controlLabel(chat.text('modelStatus'));
        final modelLabel = blocked
            ? status.isEmpty
                  ? '选择模型'
                  : status
            : model.isEmpty
            ? entry
            : modelWidth < 135 && model.toLowerCase().startsWith('deepseek-')
            ? shortModelName(model)
            : _modelLabel(model);
        Widget button(
          String hint,
          String route,
          String description,
          Widget child, {
          bool pill = false,
        }) => Semantics(
          button: true,
          label: description,
          excludeSemantics: true,
          onTap: () => navigate(route),
          child: Tooltip(
            message: hint,
            excludeFromSemantics: true,
            child: InkWell(
              onTap: () => navigate(route),
              borderRadius: BorderRadius.circular(24),
              child: Center(
                child: Container(
                  padding: const EdgeInsets.symmetric(horizontal: 4),
                  constraints: const BoxConstraints(minHeight: 34),
                  decoration: pill
                      ? ShapeDecoration(
                          color: colors.surfaceContainerHigh.withValues(
                            alpha: .76,
                          ),
                          shape: const StadiumBorder(),
                        )
                      : null,
                  child: Center(widthFactor: 1, heightFactor: 1, child: child),
                ),
              ),
            ),
          ),
        );
        return DefaultTextStyle(
          style: theme.textTheme.labelLarge!.copyWith(
            fontSize: 13,
            color: colors.onSurfaceVariant,
          ),
          child: SizedBox(
            height: 48,
            child: Row(
              children: [
                if (showDevice)
                  SizedBox(
                    width: deviceWidth,
                    child: button(
                      '设备与助手',
                      'controls',
                      [
                        '设备与助手',
                        remote
                            ? (activeHost.isEmpty ? '当前电脑' : activeHost)
                            : '这台手机',
                        if (agent.isNotEmpty) agent,
                      ].join('，'),
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(
                            device,
                            size: 18,
                            color: colors.onSurfaceVariant,
                          ),
                          if (deviceWidth >= 77 && deviceText.isNotEmpty) ...[
                            const SizedBox(width: 4),
                            Flexible(
                              child: Text(
                                deviceText,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                          ],
                          if (deviceWidth >= 100 ||
                              deviceWidth >= 36 &&
                                  (deviceWidth < 77 || deviceText.isEmpty))
                            const Icon(
                              Icons.keyboard_arrow_down_rounded,
                              size: 14,
                            ),
                        ],
                      ),
                    ),
                  ),
                if (showAccount)
                  SizedBox(
                    width: accountWidth,
                    child: button(
                      account,
                      relay ? 'controls' : 'accounts',
                      remote && !relay ? '当前电脑的账号与模型' : account,
                      named
                          ? compactAccount
                                ? const Text('账号')
                                : FittedBox(
                                    fit: BoxFit.scaleDown,
                                    child:
                                        remote && !relay && accountWidth >= 86
                                        ? Row(
                                            mainAxisSize: MainAxisSize.min,
                                            children: [
                                              const Icon(
                                                Icons.key_rounded,
                                                size: 16,
                                              ),
                                              const SizedBox(width: 4),
                                              Text(account),
                                            ],
                                          )
                                        : Text(account),
                                  )
                          : Icon(
                              relay
                                  ? Icons.computer_rounded
                                  : Icons.key_rounded,
                              size: 20,
                              color: colors.onSurfaceVariant,
                            ),
                    ),
                  ),
                if (!only)
                  Expanded(
                    child: button(
                      entry,
                      'model',
                      model.isEmpty ? modelLabel : '$entry，$model',
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Flexible(
                            child: Text(
                              modelLabel,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                color: blocked
                                    ? colors.error
                                    : colors.onSurface,
                              ),
                            ),
                          ),
                          if (!blocked && modelWidth >= 82)
                            const Icon(
                              Icons.keyboard_arrow_down_rounded,
                              size: 16,
                            ),
                        ],
                      ),
                      pill: true,
                    ),
                  ),
              ],
            ),
          ),
        );
      },
    );
  }
}

class _EffortButton extends StatelessWidget {
  const _EffortButton(this.chat);
  final ChatModel chat;
  static const _labels = {
    'default': '默认',
    'none': '关闭',
    'low': '低',
    'high': '高',
    'max': '最高',
  };
  static const _icons = {
    'default': Icons.psychology_outlined,
    'none': Icons.bolt_outlined,
    'low': Icons.signal_cellular_alt_1_bar_rounded,
    'high': Icons.signal_cellular_alt_2_bar_rounded,
    'max': Icons.signal_cellular_alt_rounded,
  };

  static Future<void> choose(BuildContext context, ChatModel chat) async {
    final marker = chat.effortMarker;
    if (marker.isEmpty) return;
    final selected = chat.requestedEffort ?? 'default';
    final origin = _controlOrigin(chat);
    FocusManager.instance.primaryFocus?.unfocus();
    final choice = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .86,
      ),
      builder: (ctx) => SafeArea(
        top: false,
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.only(bottom: 12),
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(22, 0, 22, 10),
              child: Text('本轮思考强度', style: Theme.of(ctx).textTheme.titleMedium),
            ),
            for (final entry in _labels.entries)
              ListTile(
                selected: selected == entry.key,
                leading: Icon(_icons[entry.key]),
                title: Text(entry.value),
                trailing: entry.key == selected
                    ? const Icon(Icons.check_rounded)
                    : null,
                onTap: () => Navigator.of(ctx).pop(entry.key),
              ),
          ],
        ),
      ),
    );
    if (!context.mounted || choice == null || origin != _controlOrigin(chat))
      return;
    chat.chooseEffort(marker, choice);
  }

  @override
  Widget build(BuildContext context) {
    final marker = chat.effortMarker;
    final value = chat.requestedEffort ?? 'default';
    final color = Theme.of(context).colorScheme;
    final wide =
        MediaQuery.sizeOf(context).width >= 364 &&
        MediaQuery.textScalerOf(context).scale(12) < 18;
    return SizedBox(
      width: wide ? 70 : 48,
      height: 48,
      child: Tooltip(
        message: '本轮思考强度',
        child: TextButton(
          style: TextButton.styleFrom(
            padding: EdgeInsets.zero,
            minimumSize: const Size(36, 36),
            foregroundColor: value == 'default'
                ? color.onSurfaceVariant
                : color.primary,
            backgroundColor: value == 'default'
                ? null
                : color.primaryContainer.withValues(alpha: .5),
          ),
          onPressed: marker.isEmpty
              ? null
              : () {
                  if (marker == chat.effortMarker) choose(context, chat);
                },
          child: Semantics(
            label: '本轮思考强度，${_labels[value]}',
            excludeSemantics: true,
            child: Row(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                if (wide || MediaQuery.textScalerOf(context).scale(12) >= 18)
                  Icon(_icons[value], size: 20),
                if (MediaQuery.textScalerOf(context).scale(12) < 18) ...[
                  if (wide) const SizedBox(width: 4),
                  Flexible(
                    child: Text(
                      value == 'default' ? '思考' : _labels[value]!,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 12),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class Composer extends StatelessWidget {
  const Composer({super.key, required this.chat, required this.open});
  final ChatModel chat;
  final ValueChanged<String> open;

  Future<void> _add(BuildContext context) async {
    final source = _controlOrigin(chat);
    final picked = await showModalBottomSheet<String>(
      context: context,
      sheetAnimationStyle: panelMotion(context),
      showDragHandle: true,
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .88,
      ),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.only(bottom: 12),
        children: [
          for (final (value, icon, label) in [
            if (MediaQuery.sizeOf(context).width < 300)
              ('controls', Icons.devices_rounded, '设备与助手'),
            ('image', Icons.image_outlined, '选择图片'),
            ('file', Icons.attach_file_rounded, '上传文件'),
            ('clipboard', Icons.content_paste_outlined, '粘贴剪贴板图片'),
            ('@', Icons.alternate_email_rounded, '引用文件或对话'),
            ('/', Icons.bolt_outlined, '快捷命令'),
            if (chat.has('relayOnly'))
              ('model', Icons.tune, '切换模型')
            else
              ('manage', Icons.tune, '模型与会话'),
          ])
            ListTile(
              leading: Icon(icon),
              title: Text(label),
              onTap: () => Navigator.pop(ctx, value),
            ),
        ],
      ),
    );
    if (!context.mounted || picked == null || _controlOrigin(chat) != source)
      return;
    if (picked == 'controls') return _showChatControls(context, chat, open);
    if (picked == '@' || picked == '/') {
      chat.insert(picked);
    } else {
      open(picked);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final attachments = chat.rows('attachments');
    final hasText = chat.input.text.trim().isNotEmpty || attachments.isNotEmpty;
    final busy = chat.has('running');
    final change = chat.modelSwitch;
    final issue = change?['issue'] as String? ?? '';
    final target = change?['model'] as String? ?? '';
    final channel = change?['channel'] as String? ?? '';
    final destination = [
      if (channel.isNotEmpty) channel,
      target.isEmpty ? 'CLI 自带设置' : _modelLabel(target),
    ].join(' · ');
    final waiting = chat.waitingToSend;
    final locked =
        waiting ||
        chat.tooLong ||
        chat.has('sending') ||
        chat.has('uploading') ||
        (chat.has('cli') && !chat.has('live'));
    final sending = chat.has('sending');
    final chooseModel = hasText && !locked && chat.needsModel;
    final cli = chat.has('cli');
    final approval = chat.text('approval');
    final hints = chat.rows('hints');
    final todo = chat.text('todo');
    // 工具与输入框同行，不在开始输入或收起键盘时改变消息视口的高度。
    final actionWidth = (MediaQuery.sizeOf(context).width * .15).clamp(
      36.0,
      43.0,
    );
    final fieldHeight = math.max(
      44.0,
      MediaQuery.sizeOf(context).height * .56 - 72,
    );
    void send([bool steer = false]) {
      if (hasText && !locked && !(cli && busy)) {
        if (chooseModel) {
          open('model');
          return;
        }
        if (!steer && !busy) FocusManager.instance.primaryFocus?.unfocus();
        chat.action('send', {'text': chat.input.text, 'steer': steer});
      }
    }

    final field = CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.enter, control: true): send,
        const SingleActivator(LogicalKeyboardKey.enter, meta: true): send,
      },
      child: TextField(
        key: chat.composerField,
        controller: chat.input,
        minLines: 1,
        maxLines: 5,
        onChanged: chat.edit,
        textCapitalization: TextCapitalization.sentences,
        textInputAction: TextInputAction.newline,
        decoration: InputDecoration(
          constraints: chat.tooLong
              ? null
              : BoxConstraints(maxHeight: fieldHeight),
          border: InputBorder.none,
          isDense: true,
          contentPadding: const EdgeInsets.fromLTRB(12, 12, 12, 4),
          hintStyle: TextStyle(color: colors.onSurfaceVariant, fontSize: 16),
          errorText: chat.tooLong ? '最多 64000 字，请分段。超长草稿仅在当前页面保留。' : null,
          hintMaxLines: 1,
          hintText: waiting
              ? '先写下问题…'
              : busy && !cli
              ? '补充要求…'
              : '发送消息…',
        ),
      ),
    );
    return SingleChildScrollView(
      reverse: true,
      padding: const EdgeInsets.fromLTRB(12, 4, 12, 8),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (change != null)
            _Notice(
              message: issue.isNotEmpty
                  ? issue
                  : '${!busy
                        ? '正在核对'
                        : change['keep'] == true
                        ? '下一轮'
                        : '本轮结束后新建'} · $destination',
              label: issue.isEmpty ? '取消切换' : '保留原模型',
              onTap: () => chat.action('hubCancelCliModel', {
                'scope': chat.text('agentScope'),
                'ticket': change['ticket'],
              }),
            ),
          if (!cli &&
              chat.text('currentPermission') == 'danger-full-access' &&
              (chat.history.isNotEmpty ||
                  busy ||
                  chat.text('stream').isNotEmpty))
            Align(
              alignment: Alignment.centerLeft,
              child: _PermissionButton(chat),
            ),
          if (!cli && approval.isNotEmpty)
            _Notice(
              message: approval,
              label: '查看',
              onTap: () => open('approval'),
            ),
          if (!cli &&
              chat.rows('questions').isNotEmpty &&
              _inlineRequest(chat) == null)
            _QuestionsBar(key: ValueKey(('questions', chat.id)), chat: chat),
          if (todo.isNotEmpty)
            TextButton.icon(
              onPressed: () => open('progress'),
              icon: const Icon(Icons.checklist_rounded, size: 18),
              label: Row(
                children: [
                  Expanded(
                    child: Text(
                      todo,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 13,
                        color: colors.onSurfaceVariant,
                      ),
                    ),
                  ),
                  const Icon(Icons.chevron_right_rounded, size: 18),
                ],
              ),
            ),
          if (hints.isNotEmpty)
            SizedBox(
              height: math.min(hints.length * 54.0, 132),
              child: ListView(
                children: [
                  for (final hint in hints)
                    ListTile(
                      dense: true,
                      title: Text(
                        hint['name'],
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: hint['detail'] != null
                          ? Text(
                              hint['detail'],
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            )
                          : null,
                      onTap: () =>
                          chat.insert(hint['value'], hint['from'], hint['to']),
                    ),
                ],
              ),
            ),
          Container(
            decoration: BoxDecoration(
              color: colors.surface,
              borderRadius: BorderRadius.circular(26),
              border: Border.all(color: colors.surface),
              boxShadow: [
                BoxShadow(
                  color: colors.shadow.withValues(alpha: .085),
                  blurRadius: 15,
                  offset: const Offset(0, 3),
                ),
              ],
            ),
            padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 2),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (attachments.isNotEmpty)
                  SizedBox(
                    height: 54,
                    child: ListView(
                      scrollDirection: Axis.horizontal,
                      children: [
                        for (final item in attachments)
                          Padding(
                            padding: const EdgeInsets.only(right: 5, left: 6),
                            child: InputChip(
                              avatar: Icon(
                                item['failed'] == true
                                    ? Icons.refresh
                                    : Icons.attach_file,
                                size: 19,
                              ),
                              label: ConstrainedBox(
                                constraints: const BoxConstraints(
                                  maxWidth: 160,
                                ),
                                child: Text(
                                  item['name'],
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              onPressed: item['failed'] == true
                                  ? () => chat.action('retryFile', {
                                      'file': item['id'],
                                    })
                                  : null,
                              onDeleted: () =>
                                  chat.action('remove', {'file': item['id']}),
                            ),
                          ),
                      ],
                    ),
                  ),
                if (chat.has('uploading'))
                  const LinearProgressIndicator(minHeight: 2),
                if (_usingPlan(chat)) _PlanUsage(chat),
                field,
                Row(
                  crossAxisAlignment: CrossAxisAlignment.center,
                  children: [
                    if (!cli)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
                        child: IconButton(
                          tooltip: '附件与工具',
                          padding: EdgeInsets.zero,
                          style: IconButton.styleFrom(
                            backgroundColor: colors.surfaceContainerHigh,
                            minimumSize: const Size.square(36),
                          ),
                          icon: const Icon(Icons.add_rounded),
                          onPressed: waiting ? null : () => _add(context),
                        ),
                      ),
                    Expanded(child: _ComposerModels(chat, open)),
                    if (chat.effortAvailable) _EffortButton(chat),
                    if (busy && !cli && hasText && !chooseModel)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
                        child: IconButton(
                          tooltip: '立即插话',
                          onPressed: locked ? null : () => send(true),
                          padding: EdgeInsets.zero,
                          icon: const Icon(
                            Icons.subdirectory_arrow_left_rounded,
                          ),
                        ),
                      ),
                    if (busy)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
                        child: IconButton(
                          tooltip: '停止回复',
                          padding: EdgeInsets.zero,
                          onPressed: chat.has('stopping')
                              ? null
                              : () => open('stop'),
                          icon: const Icon(
                            Icons.stop_circle_outlined,
                            size: 26,
                          ),
                        ),
                      ),
                    if (hasText || sending || !busy)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
                        child: IconButton.filled(
                          style: IconButton.styleFrom(
                            minimumSize: const Size.square(36),
                            backgroundColor: !hasText && !sending
                                ? colors.surfaceContainerHigh
                                : null,
                            foregroundColor: !hasText && !sending
                                ? colors.onSurface
                                : null,
                          ),
                          tooltip: waiting
                              ? '等待连接'
                              : chooseModel
                              ? '选择可用模型'
                              : hasText || sending
                              ? (busy && !cli ? '排队发送' : '发送')
                              : '语音通话',
                          padding: EdgeInsets.zero,
                          onPressed: waiting
                              ? null
                              : hasText || sending
                              ? (locked || (cli && busy) ? null : send)
                              : () => open('voice'),
                          icon: sending
                              ? const SizedBox.square(
                                  dimension: 17,
                                  child: CircularProgressIndicator(
                                    strokeWidth: 2,
                                  ),
                                )
                              : AnimatedSwitcher(
                                  duration:
                                      MediaQuery.disableAnimationsOf(context)
                                      ? Duration.zero
                                      : const Duration(milliseconds: 140),
                                  child: Icon(
                                    chooseModel
                                        ? Icons.swap_horiz_rounded
                                        : !hasText
                                        ? Icons.mic_none_rounded
                                        : busy && !cli
                                        ? Icons.playlist_add_rounded
                                        : Icons.arrow_upward_rounded,
                                    key: ValueKey((hasText, busy, chooseModel)),
                                  ),
                                ),
                        ),
                      ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _Notice extends StatelessWidget {
  final String message;
  final String label;
  final VoidCallback onTap;
  const _Notice({
    required this.message,
    required this.label,
    required this.onTap,
  });
  @override
  Widget build(BuildContext context) => Row(
    children: [
      Expanded(
        child: Text(
          message,
          maxLines: 3,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodyMedium,
        ),
      ),
      TextButton(onPressed: onTap, child: Text(label)),
    ],
  );
}
