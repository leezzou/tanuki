part of 'main.dart';

MaterialPageRoute<void> _hubRoute(Widget page) => MaterialPageRoute<void>(
  settings: page is _HubPage || page is _RuntimePage || page is _AppearancePage
      ? const RouteSettings(name: localHubRoute)
      : null,
  builder: (_) => page,
);

Future<void> _pushHub(BuildContext context, Widget page) =>
    Navigator.of(context).push(_hubRoute(page));

Future<void> showDouyaSettings(BuildContext context, ChatModel chat) =>
    _pushHub(context, _HubPage(chat: chat, settings: true));

Future<void> showDouyaWorkspace(BuildContext context, ChatModel chat) =>
    _pushHub(context, _HubPage(chat: chat, settings: false));

class _HubGroup extends StatelessWidget {
  const _HubGroup(this.label, this.children);
  final String label;
  final List<Widget> children;
  @override
  Widget build(BuildContext context) {
    if (children.isEmpty) return const SizedBox.shrink();
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (label.isNotEmpty)
            Padding(
              padding: const EdgeInsets.fromLTRB(6, 0, 0, 8),
              child: Text(
                label,
                style: theme.textTheme.bodySmall?.copyWith(
                  fontWeight: FontWeight.w600,
                ),
              ),
            ),
          Material(
            color: theme.colorScheme.surface,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(20),
            ),
            clipBehavior: Clip.antiAlias,
            child: Column(
              children: [
                for (var i = 0; i < children.length; i++) ...[
                  if (i > 0) const Divider(height: 1, indent: 63),
                  children[i],
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _HubRow extends StatelessWidget {
  const _HubRow(
    this.icon,
    this.label,
    this.onTap, {
    super.key,
    this.detail,
    this.end,
    this.actions,
    this.singleLine = false,
    this.updateDot = false,
  });
  final bool singleLine;
  final bool updateDot;
  final IconData icon;
  final String label;
  final VoidCallback? onTap;
  final String? detail;
  final Widget? end;
  final Widget? actions;
  @override
  Widget build(BuildContext context) {
    // 带渠道操作的行尾还要放开关和菜单，小屏或大字时优先留出名称空间。
    final compact =
        actions != null &&
        MediaQuery.sizeOf(context).width <
            232 + MediaQuery.textScalerOf(context).scale(120);
    final tile = Pressable(
      enabled: onTap != null,
      child: ListTile(
        minTileHeight: 56,
        contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 2),
        leading: compact ? null : _UpdateMark(_HubIcon(icon), updateDot),
        title: Text(
          label,
          maxLines: singleLine ? 1 : null,
          overflow: singleLine ? TextOverflow.ellipsis : null,
        ),
        subtitle: (detail ?? '').isEmpty
            ? null
            : Text(detail!, maxLines: 3, overflow: TextOverflow.ellipsis),
        trailing:
            end ??
            (onTap == null
                ? null
                : const Icon(Icons.chevron_right_rounded, size: 20)),
        onTap: onTap,
      ),
    );
    if (actions == null) return tile;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [tile, actions!],
    );
  }
}

class _HubPage extends StatefulWidget {
  const _HubPage({required this.chat, required this.settings});
  final ChatModel chat;
  final bool settings;
  @override
  State<_HubPage> createState() => _HubPageState();
}

class _HubPageState extends State<_HubPage> {
  String search = '';
  ChatModel get chat => widget.chat;
  void _tool(String tool) {
    if (tool == 'terminal' && chat.has('sshOnly')) {
      _computerTerminal(context, chat);
      return;
    }
    if (tool == 'terminal' && _useLocalTerminal(chat)) {
      _localTerminal(context, chat);
      return;
    }
    if (tool == 'peers') {
      _pushHub(context, PeerPage(chat: chat));
      return;
    }
    if (chat.has('serviceStopping') ||
        chat.id.isEmpty ||
        (tool != 'voice' && (!chat.has('online') || chat.has('cli')))) {
      _prepareTool(context, chat, tool);
      return;
    }
    _openTool(context, chat, tool);
  }

  final query = TextEditingController();
  @override
  void dispose() {
    query.dispose();
    super.dispose();
  }

  // 匹配固定入口和标题，不将搜索内容作为宿主动作或执行参数。
  String _normalize(String value) =>
      String.fromCharCodes(
            value.runes.map(
              (rune) => rune >= 0xff01 && rune <= 0xff5e ? rune - 0xfee0 : rune,
            ),
          )
          .toLowerCase()
          .replaceAll('登陆', '登录')
          .replaceAll(RegExp(r'[\s\u3000\-_/]+'), ' ')
          .replaceAll(RegExp(r'\b(?:log *in|sign *in)\b'), '登录')
          .replaceAll(RegExp(r'\binstall\b'), '安装')
          .replaceAll(RegExp(r'\bmodels?\b'), '模型')
          .trim();

  void _accounts() {
    final tab = ['登录', '授权', '设备码', '账号'].any(search.contains)
        ? _AccountView.signIn
        : ['按 agent', '逐个', '分配', '共享'].any(search.contains)
        ? _AccountView.agents
        : null;
    _pushHub(context, _accountPage(chat, initial: tab));
  }

  String _terms(String label) => switch (label) {
    '账号与模型' =>
      '登录 授权 设备码 dsh api key apikey 填key 填写密钥 供应商 模型渠道 共享 按 agent 逐个 分配 选模 切换模型 chatgpt '
          '${_channelNames.values.join(' ')} ${_agentPrograms.map((p) => p.$2).join(' ')}',
    'Agent 管理' =>
      '安装 切换 install update close 更新 关闭 停止 已打开 检查更新 ${_agentPrograms.map((p) => p.$2).join(' ')}',
    'Agent 工具权限' => '浏览器 浏览网页 手机协助 共享文件 读屏 控制 访问授权 版本查询 Node.js Python Git',
    'MCP 与技能' => 'skills 插件 扩展 连接器',
    '手机控制' => '无障碍 shizuku adb 手机操控 权限',
    '运行环境' =>
      '本机引擎 自动启动 DSH 开机自启 ubuntu node.js proot tawcroot direct root droidspaces chroot 容器 授权 安装 启动 备份 更新 终端 CPU 内存 映射 存储 诊断',
    '远程主机' || '连接电脑' => 'ssh DSH Remote DSH Go 扫码 连接电脑 远程主机 中继 服务器',
    '交互式终端' => 'terminal shell 命令行',
    '外观与字号' =>
      '主题 颜色 配色 强调色 浅色 深色 暗色 夜间 跟随系统 字号 字体 大小 文字 dark light theme font',
    '存储与空间' => '清理 清除 缓存 备份 恢复 重置 空间占用',
    '减少动效' => '关闭动画 减少动画 无障碍',
    '语音通话' => '实时语音 全双工 语音识别 朗读 通话',
    '文件管理器' => '工作区 浏览文件 上传 下载 导出 导入',
    '并行协作' => '多 agent',
    '应用更新' => '检查更新 更新豆芽 升级豆芽 新版本 检查版本 APK 下载更新 安装更新 app update',
    '开源许可' => 'license 许可证',
    _ => '',
  };

  Widget _grid(List<_HubRow> tools) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return LayoutBuilder(
      builder: (context, bounds) {
        final columns =
            MediaQuery.textScalerOf(context).scale(14) > 19 ||
                bounds.maxWidth < 276
            ? 1
            : bounds.maxWidth >= 520
            ? 3
            : 2;
        final width = (bounds.maxWidth - 10 * (columns - 1)) / columns;
        return Wrap(
          spacing: 10,
          runSpacing: 10,
          children: [
            for (final item in tools)
              SizedBox(
                width: width,
                child: Pressable(
                  child: Material(
                    color: colors.surface.withValues(alpha: .89),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(20),
                    ),
                    clipBehavior: Clip.antiAlias,
                    child: InkWell(
                      onTap: item.onTap,
                      child: Padding(
                        padding: const EdgeInsets.all(14),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            _HubIcon(item.icon, size: 36),
                            const SizedBox(height: 10),
                            Text(
                              item.label,
                              style: theme.textTheme.titleMedium,
                            ),
                            if (item.detail != null) ...[
                              const SizedBox(height: 2),
                              Text(
                                item.detail!,
                                style: theme.textTheme.bodySmall,
                              ),
                            ],
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              ),
          ],
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final settings = widget.settings;
      final simple = chat.flag('simple');
      final reduce = chat.flag('reduceMotion');
      final remote = chat.has('remote') || chat.has('sshOnly');
      final colors = Theme.of(context).colorScheme;
      final version = chat.text('dsh');
      final status = chat.has('runtimeStopped') && chat.has('baseReady')
          ? '已停止'
          : chat.has('serviceStopping')
          ? '正在停止'
          : chat.has('busy')
          ? '准备中'
          : !remote && chat.has('ubuntuIncomplete')
          ? 'Ubuntu 待修复'
          : !remote && chat.has('npmMissing')
          ? 'npm 待修复'
          : !remote && chat.has('online')
          ? '运行中'
          : chat.has('agentReady') || chat.has('installed')
          ? '已安装'
          : [
              'ubuntu',
              'node',
            ].any((key) => RegExp(r'^\d').hasMatch(chat.text(key)))
          ? '待补齐'
          : '未安装';
      void option(String key, bool value) =>
          chat.action('hubOption', {'key': key, 'enabled': value});
      final localHost = _HubRow(
        Icons.memory_outlined,
        '运行环境',
        () => _pushHub(context, _RuntimePage(chat)),
        detail: remote
            ? null
            : [
                status,
                if (version.isNotEmpty &&
                    version != '未安装' &&
                    version != status &&
                    version != '未知')
                  'DSH $version',
                if (chat.has('updateAvailable')) '可更新',
              ].join(' · '),
      );
      final remoteHost = _HubRow(
        Icons.dns_outlined,
        remote ? '远程主机' : '连接电脑',
        () => chat.action('hosts'),
        detail: remote
            ? [
                if (chat.text('host').isNotEmpty) chat.text('host'),
                if (chat.has('sshOnly'))
                  '仅 SSH'
                else if (chat.has('online'))
                  '已连接'
                else
                  '未连接',
              ].join(' · ')
            : '扫码、附近电脑或 SSH 地址',
      );
      final tools = <_HubRow>[
        _HubRow(
          Icons.folder_open_rounded,
          '文件管理器',
          () => chat.action('files'),
          detail: remote ? '手机上的文件' : '浏览与传输',
        ),
        _HubRow(
          Icons.language_rounded,
          '浏览器',
          () => chat.action('openBrowser'),
          detail: remote ? '手机上的网页' : '网页与标签',
        ),
        _HubRow(
          Icons.terminal_rounded,
          '交互式终端',
          () => _tool('terminal'),
          detail: _hasSshTerminal(chat) ? '电脑 SSH 终端' : '工作区命令行',
        ),
        _HubRow(
          Icons.graphic_eq_rounded,
          '语音通话',
          () => _tool('voice'),
          detail: '语音与实时对话',
        ),
        _HubRow(
          Icons.groups_outlined,
          '并行协作',
          () => _tool('peers'),
          detail: '多个助手分别回答',
        ),
        _HubRow(
          Icons.hub_outlined,
          'DSH 团队',
          () => _tool('team'),
          detail: '查看子任务',
        ),
      ];
      final model = chat.text('currentModel');
      final latest = _appUpdate(chat);
      final installed = chat.text('appVersion');
      final appUpdate = _HubRow(
        Icons.system_update_rounded,
        '应用更新',
        () => chat.action('appUpdate'),
        updateDot: latest.isNotEmpty,
        detail: latest.isNotEmpty
            ? '发现新版本 $latest'
            : installed.isNotEmpty
            ? '当前版本 $installed'
            : null,
      );
      final groups = <String, List<_HubRow>>{
        '账号与助手': [
          _HubRow(
            Icons.manage_accounts_outlined,
            '账号与模型',
            _accounts,
            detail: remote
                ? '电脑助手与手机渠道'
                : model.isEmpty
                ? '登录、API Key 和模型渠道'
                : '登录 / API Key · ${_modelLabel(model)}',
          ),
          _HubRow(
            Icons.smart_toy_outlined,
            'Agent 管理',
            () => chooseAgent(context, chat),
            detail: _openAgents(chat).isEmpty
                ? '安装、切换和更新'
                : '已打开 ${_openAgents(chat).length} 个 · 更新与关闭',
          ),
          if (!remote && !chat.has('relayOnly'))
            _HubRow(
              Icons.admin_panel_settings_outlined,
              'Agent 工具权限',
              () => showAgentTools(context, chat),
              detail: '浏览器、项目文件和手机协助',
            ),
          _HubRow(
            Icons.extension_outlined,
            'MCP 与技能',
            () => showExtensions(context, chat),
          ),
        ],
        '主机与运行环境': [localHost, remoteHost],
        '外观与交互': [
          _HubRow(
            Icons.palette_outlined,
            '外观与字号',
            () => showDouyaAppearance(context, chat),
            detail: _appearanceDescription(chat),
          ),
          _HubRow(
            Icons.tune_rounded,
            '精简模式',
            () => option('simple', !simple),
            end: Switch.adaptive(
              value: simple,
              onChanged: (v) => option('simple', v),
            ),
          ),
          _HubRow(
            Icons.motion_photos_off_outlined,
            '减少动效',
            () => option('reduceMotion', !reduce),
            end: Switch.adaptive(
              value: reduce,
              onChanged: (v) => option('reduceMotion', v),
            ),
          ),
        ],
        '系统': [
          _HubRow(
            Icons.phone_android_outlined,
            '手机控制',
            () => chat.action('phone'),
          ),
          _HubRow(
            Icons.notifications_none_rounded,
            '通知与后台',
            () => chat.action('notifications'),
          ),
          _HubRow(
            Icons.language_rounded,
            '浏览器设置',
            () => chat.action('browserPrefs'),
          ),
          _HubRow(
            Icons.storage_outlined,
            '存储与空间',
            () => chat.action('storage'),
          ),
        ],
        '关于豆芽': [
          _HubRow(Icons.auto_awesome_outlined, '重新查看引导', () {
            Navigator.popUntil(context, (route) => route.isFirst);
            chat.action('hubGuide');
          }),
          // 常规设置页由标题栏承载更新。搜索时只在所属分组返回一次。
          if (search.isNotEmpty && !chat.has('relayOnly')) appUpdate,
          _HubRow(
            Icons.info_outline_rounded,
            '关于与诊断',
            () => chat.action('diagnostics'),
          ),
          _HubRow(
            Icons.copyright_rounded,
            '开源许可',
            () => showLicensePage(
              context: context,
              applicationName: '豆芽',
              applicationIcon: const _Sprout(size: 48),
            ),
          ),
        ],
      };
      final hosts = <String, List<_HubRow>>{'会话工具': tools};
      final items = <Widget>[];
      if (search.isNotEmpty) {
        final all = settings ? {...groups, ...hosts} : {...hosts, ...groups};
        for (final group in all.entries) {
          final words = search.split(' ');
          final rows = group.value.where((row) {
            final candidates = _normalize(
              [
                row.label,
                row.detail,
                group.key,
                _terms(row.label),
              ].whereType<String>().join(' '),
            );
            return words.every(candidates.contains);
          }).toList();
          if (rows.isNotEmpty) items.add(_HubGroup(group.key, rows));
        }
      } else if (settings) {
        for (final group in groups.entries)
          items.add(_HubGroup(group.key, group.value));
      } else {
        items.add(_HubGroup('当前主机', [if (remote) remoteHost else localHost]));
        items.add(_grid(tools));
        items.add(const SizedBox(height: 16));
        items.add(
          _HubGroup(remote ? '本机' : '切换主机', [
            if (remote) localHost else remoteHost,
          ]),
        );
      }
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          body: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 620),
              child: CustomScrollView(
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                slivers: [
                  _HubBar(
                    settings ? '设置' : '工作台',
                    update: settings && search.isEmpty && !chat.has('relayOnly')
                        ? appUpdate
                        : null,
                    settings: settings
                        ? null
                        : () => showDouyaSettings(context, chat),
                  ),
                  SliverPadding(
                    padding: const EdgeInsets.fromLTRB(16, 6, 16, 28),
                    sliver: SliverList.list(
                      children: [
                        TextField(
                          controller: query,
                          onChanged: (v) =>
                              setState(() => search = _normalize(v)),
                          textInputAction: TextInputAction.search,
                          decoration: InputDecoration(
                            prefixIcon: const Icon(
                              Icons.search_rounded,
                              size: 21,
                            ),
                            hintText: settings ? '搜索设置' : '搜索工具',
                            suffixIcon: search.isEmpty
                                ? null
                                : IconButton(
                                    tooltip: '清空搜索',
                                    icon: const Icon(
                                      Icons.close_rounded,
                                      size: 19,
                                    ),
                                    onPressed: () {
                                      query.clear();
                                      setState(() => search = '');
                                    },
                                  ),
                            filled: true,
                            fillColor: colors.onSurface.withValues(alpha: .055),
                            isDense: true,
                            border: OutlineInputBorder(
                              borderRadius: BorderRadius.circular(32),
                              borderSide: BorderSide.none,
                            ),
                          ),
                        ),
                        const SizedBox(height: 18),
                        if (items.isEmpty) const Center(child: Text('没有找到匹配项')),
                        ...items,
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      );
    },
  );
}

class _RuntimePage extends StatelessWidget {
  const _RuntimePage(this.chat);
  final ChatModel chat;
  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final busy = chat.has('busy');
      final batch = chat.number('cancelBatch');
      final hasDsh = _dshInstalled(chat);
      final next = hasDsh && chat.has('updateAvailable');
      final checking = chat.has('dshChecking');
      final local =
          !chat.has('remote') && !chat.has('sshOnly') && !chat.has('relayOnly');
      final open = local && _openAgents(chat).isNotEmpty;
      final online = chat.has('online') && local;
      final canStart = _localRuntimeIssue(chat) == null;
      final waitingFor = switch ((open, online)) {
        (true, true) => '关闭 Agent 并停止 DSH 后更新',
        (true, false) => '关闭 Agent 后更新',
        (false, true) => '停止服务后自动更新',
        (false, false) => '空闲时自动更新',
      };
      final updateInfo = checking
          ? '正在检查官方版本'
          : next
          ? '${chat.text('candidate')} · $waitingFor'
          : switch (chat.text('dshUpdate')) {
              'CURRENT' => '已是最新版本',
              'CHECK_FAILED' => '未能检查更新，请重试',
              'SUCCESS' => '已更新',
              _ => '自动跟随官方 latest',
            };
      final autoStart = chat.flag('autoStart');
      void toggleStart(bool value) =>
          chat.action('hubOption', {'key': 'autoStart', 'enabled': value});
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          appBar: AppBar(
            title: const Text('运行环境'),
            centerTitle: true,
            backgroundColor: Colors.transparent,
            surfaceTintColor: Colors.transparent,
          ),
          body: ListView(
            padding: const EdgeInsets.all(16),
            children: [
              if (local && chat.has('runtimeControls'))
                _RuntimePanel(chat, busy: busy),
              if (local) _RunningAgents(chat),
              _HubGroup('基础组件', [
                if (hasDsh && local)
                  _HubRow(
                    Icons.power_settings_new_rounded,
                    '打开豆芽时启动 DSH',
                    () => toggleStart(!autoStart),
                    end: Switch.adaptive(
                      value: autoStart,
                      onChanged: toggleStart,
                    ),
                  ),
                if (chat.has('serviceFailed') && !busy && !online && canStart)
                  _HubRow(
                    Icons.info_outline_rounded,
                    chat.text('failure').isEmpty
                        ? '启动未完成'
                        : chat.text('failure'),
                    () => chat.action('hubPrepare'),
                    detail: '点此重试',
                  ),
                if (!busy ||
                    !chat.has('preparingComponents') ||
                    chat.has('baseReady')) ...[
                  _HubRow(
                    Icons.computer_outlined,
                    'Ubuntu ARM64',
                    null,
                    detail: chat.text('ubuntu'),
                  ),
                  _HubRow(
                    Icons.code_rounded,
                    'Node.js',
                    null,
                    detail: chat.text('node'),
                  ),
                ],
                if (hasDsh)
                  _HubRow(
                    Icons.bolt_rounded,
                    'DSH · ${chat.text('dsh')}',
                    null,
                    detail: updateInfo,
                    end: !local
                        ? const SizedBox.shrink()
                        : checking
                        ? const SizedBox.square(
                            dimension: 18,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : TextButton(
                            onPressed: busy
                                ? null
                                : () => chat.action('hubCheck'),
                            child: const Text('检查更新'),
                          ),
                  ),
                if (busy && chat.has('preparingComponents')) ...[
                  _PreparationStatus(chat),
                  if (batch > 0)
                    _HubRow(
                      Icons.cancel_outlined,
                      '取消准备',
                      () => chat.action('hubCancel', {'batch': batch}),
                      key: ValueKey(batch),
                    ),
                ] else if (busy && !chat.has('remote'))
                  _HubRow(
                    Icons.timelapse_rounded,
                    chat.text('stage').trim().isEmpty
                        ? '准备中'
                        : chat.text('stage'),
                    null,
                    singleLine: true,
                    end: const SizedBox.square(
                      dimension: 18,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    ),
                  )
                else if (local &&
                    canStart &&
                    !chat.has('runtimeStopped') &&
                    !hasDsh &&
                    chat.has('agentReady'))
                  _HubRow(
                    Icons.add_circle_outline_rounded,
                    '选择 Agent',
                    () => chooseAgent(context, chat),
                  )
                else if (local &&
                    (online ||
                        canStart &&
                            (!chat.has('runtimeStopped') ||
                                !chat.has('baseReady'))))
                  _HubRow(
                    online
                        ? Icons.stop_circle_outlined
                        : Icons.play_circle_outline_rounded,
                    online
                        ? (next && !open ? '停止并更新 DSH' : '停止本机服务')
                        : _prepareLabel(chat),
                    () => chat.action(online ? 'hubStop' : 'hubPrepare'),
                  ),
              ]),
              _HubGroup('高级', [
                _HubRow(
                  Icons.build_outlined,
                  '组件维护与诊断',
                  () => chat.action('maintenance'),
                ),
                _HubRow(
                  Icons.inventory_2_outlined,
                  '项目与备份',
                  () => chat.action('backups'),
                ),
                if (const {
                  'RECOVERY_REQUIRED',
                  'RESTORED_PENDING_CHECK',
                  'RESTORING',
                }.contains(chat.text('dshUpdate')))
                  _HubRow(
                    Icons.monitor_heart_outlined,
                    '运行状态与恢复',
                    () => chat.action('workspace'),
                  ),
              ]),
            ],
          ),
        ),
      );
    },
  );
}
