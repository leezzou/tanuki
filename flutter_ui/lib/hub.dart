part of 'main.dart';

Future<void> _pushHub(BuildContext context, Widget page) =>
    Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => page));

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
              borderRadius: BorderRadius.circular(12),
              side: BorderSide(color: theme.colorScheme.outlineVariant),
            ),
            clipBehavior: Clip.antiAlias,
            child: Column(
              children: [
                for (var i = 0; i < children.length; i++) ...[
                  if (i > 0) const Divider(height: 1, indent: 54),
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
  const _HubRow(this.icon, this.label, this.onTap, {this.detail, this.end});
  final IconData icon;
  final String label;
  final VoidCallback? onTap;
  final String? detail;
  final Widget? end;
  @override
  Widget build(BuildContext context) => ListTile(
    minTileHeight: 56,
    contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 2),
    leading: Icon(icon, size: 22, color: Theme.of(context).colorScheme.primary),
    title: Text(label),
    subtitle: (detail ?? '').isEmpty
        ? null
        : Text(detail!, maxLines: 3, overflow: TextOverflow.ellipsis),
    trailing:
        end ??
        (onTap == null
            ? null
            : const Icon(Icons.chevron_right_rounded, size: 20)),
    onTap: onTap,
  );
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
    if (tool == 'peers') {
      _pushHub(context, PeerPage(chat: chat));
      return;
    }
    if (chat.id.isEmpty ||
        (tool != 'voice' && (!chat.has('online') || chat.has('cli')))) {
      chat.message(tool == 'voice' ? '请先打开对话' : '请先打开一个 DSH 对话');
      return;
    }
    void select(String id) {
      chat.navigator.currentState?.popUntil((r) => r.isFirst);
      chat.action('select', {'target': id});
    }

    _pushHub(context, switch (tool) {
      'terminal' => TerminalPage(sessionId: chat.id, onSession: select),
      'team' => TeamPage(sessionId: chat.id, onSession: select),
      _ => CallPage(chat: chat),
    });
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final settings = widget.settings;
      final simple = chat.flag('simple');
      final reduce = chat.flag('reduceMotion');
      final remote = chat.has('remote');
      void option(String key, bool value) =>
          chat.action('hubOption', {'key': key, 'enabled': value});
      final groups = <String, List<_HubRow>>{
        if (!settings)
          '常用工具': [
            _HubRow(
              Icons.folder_open_rounded,
              '文件管理器',
              () => chat.action('files'),
            ),
            _HubRow(
              Icons.language_rounded,
              '浏览器',
              () => chat.action('openBrowser'),
            ),
            _HubRow(Icons.terminal_rounded, '交互式终端', () => _tool('terminal')),
            _HubRow(Icons.graphic_eq_rounded, '语音通话', () => _tool('voice')),
          ],
        if (!settings)
          '协作': [
            _HubRow(
              Icons.groups_outlined,
              '并行协作',
              () => _tool('peers'),
              detail: '同一条消息发给多个 Agent',
            ),
            _HubRow(Icons.hub_outlined, 'DSH 团队', () => _tool('team')),
            _HubRow(
              Icons.phone_android_outlined,
              '手机控制',
              () => chat.action('phone'),
              detail: '无障碍、Shizuku 和 ADB',
            ),
          ],
        '工作环境': [
          _HubRow(
            Icons.manage_accounts_outlined,
            '账号与模型',
            () => showAccounts(context, chat),
            detail: settings ? '登录、API Key 和共享渠道' : null,
          ),
          _HubRow(
            Icons.smart_toy_outlined,
            '安装与切换 Agent',
            () => chooseAgent(context, chat),
          ),
          _HubRow(
            Icons.extension_outlined,
            'MCP 与技能',
            () => showExtensions(context, chat),
          ),
          _HubRow(
            Icons.dns_outlined,
            '远程主机',
            () => chat.action('hosts'),
            detail: remote ? _hostLabel(chat) : null,
          ),
          _HubRow(
            Icons.memory_outlined,
            '本机引擎',
            () => _pushHub(context, _RuntimePage(chat)),
            detail: chat.has('updateAvailable')
                ? 'DSH ${chat.text('candidate')} 可更新'
                : null,
          ),
        ],
        if (settings)
          '界面与偏好': [
            _HubRow(
              Icons.tune_rounded,
              '精简模式',
              () => option('simple', !simple),
              end: Switch(value: simple, onChanged: (v) => option('simple', v)),
            ),
            _HubRow(
              Icons.motion_photos_off_outlined,
              '减少动效',
              () => option('reduceMotion', !reduce),
              end: Switch(
                value: reduce,
                onChanged: (v) => option('reduceMotion', v),
              ),
            ),
            _HubRow(
              Icons.palette_outlined,
              '外观与语言',
              () => chat.action('appearance'),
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
        if (settings)
          '豆芽': [
            _HubRow(Icons.auto_awesome_outlined, '重新查看引导', () {
              Navigator.popUntil(context, (route) => route.isFirst);
              chat.action('hubGuide');
            }),
            _HubRow(
              Icons.system_update_rounded,
              '应用更新',
              () => chat.action('appUpdate'),
            ),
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
      final items = <Widget>[];
      for (final group in groups.entries) {
        final rows = group.value
            .where(
              (row) => '${row.label} ${row.detail ?? ''} ${group.key}'
                  .toLowerCase()
                  .contains(search),
            )
            .toList();
        if (rows.isNotEmpty) items.add(_HubGroup(group.key, rows));
      }
      return Scaffold(
        appBar: AppBar(
          title: Text(settings ? '设置' : '工作台'),
          actions: [
            if (!settings)
              IconButton(
                tooltip: '设置',
                onPressed: () => showDouyaSettings(context, chat),
                icon: const Icon(Icons.settings_outlined),
              ),
          ],
        ),
        body: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: ListView(
              padding: const EdgeInsets.fromLTRB(16, 16, 16, 32),
              keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
              children: [
                TextField(
                  onChanged: (v) =>
                      setState(() => search = v.trim().toLowerCase()),
                  decoration: InputDecoration(
                    prefixIcon: const Icon(Icons.search_rounded),
                    hintText: settings ? '搜索设置' : '搜索工具',
                    filled: true,
                    fillColor: Theme.of(context).colorScheme.surface,
                    border: OutlineInputBorder(
                      borderRadius: BorderRadius.circular(16),
                      borderSide: BorderSide.none,
                    ),
                  ),
                ),
                const SizedBox(height: 20),
                if (items.isEmpty) const Center(child: Text('没有找到匹配项')),
                ...items,
              ],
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
      final next = chat.has('updateAvailable');
      final online = chat.has('online') && !chat.has('remote');
      return Scaffold(
        appBar: AppBar(title: const Text('本机引擎')),
        body: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            _HubGroup('运行环境', [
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
              _HubRow(
                Icons.bolt_rounded,
                'DSH · ${chat.text('dsh')}',
                null,
                detail: next
                    ? '${chat.text('candidate')} · 停止服务后自动更新'
                    : '自动跟随官方 latest',
                end: IconButton(
                  tooltip: '检查更新',
                  icon: const Icon(Icons.refresh_rounded),
                  onPressed: busy ? null : () => chat.action('hubCheck'),
                ),
              ),
              if (busy) _PreparationStatus(chat),
              if (!busy && !chat.has('remote'))
                _HubRow(
                  online
                      ? Icons.stop_circle_outlined
                      : Icons.play_circle_outline_rounded,
                  online ? '停止本机服务' : _prepareLabel(chat),
                  () => chat.action(online ? 'hubStop' : 'hubPrepare'),
                ),
            ]),
            _HubGroup('下次启动方式', [
              for (final e in chat.rows('engines'))
                _HubRow(
                  Icons.layers_outlined,
                  e['label'] as String,
                  e['restriction'] != null
                      ? null
                      : () => chat.action('hubEngine', {'value': e['name']}),
                  detail:
                      e['restriction'] as String? ??
                      switch (e['name']) {
                        'TAWCROOT' => '默认，启动失败时回退到 PRoot',
                        'DIRECT' => '直接运行 Node.js',
                        _ => '兼容模式',
                      },
                  end: chat.text('engine') == e['name']
                      ? Icon(
                          Icons.check_circle_rounded,
                          color: Theme.of(context).colorScheme.primary,
                        )
                      : const SizedBox.shrink(),
                ),
            ]),
            _HubGroup('高级', [
              _HubRow(
                Icons.build_outlined,
                '组件维护与诊断',
                () => chat.action('maintenance'),
              ),
              _HubRow(
                Icons.monitor_heart_outlined,
                '运行状态与备份',
                () => chat.action('workspace'),
              ),
            ]),
          ],
        ),
      );
    },
  );
}
