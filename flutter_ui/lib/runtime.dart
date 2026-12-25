part of 'main.dart';

/// 只在运行环境页可见时取样。切换、修复和停止由宿主在环境锁内复核。
class _RuntimePanel extends StatefulWidget {
  const _RuntimePanel(this.chat, {required this.busy});
  final ChatModel chat;
  final bool busy;
  @override
  State<_RuntimePanel> createState() => _RuntimePanelState();
}

class _RuntimePanelState extends State<_RuntimePanel> {
  Wire state = {};
  String action = '';
  String? issue;
  bool blocked = false;
  String? blocker;
  Timer? timer;
  bool sampling = false;
  int epoch = 0;
  bool advanced = false;
  bool get busy => action.isNotEmpty || widget.busy;
  ChatModel get chat => widget.chat;
  bool get needsChoice =>
      state['requested'] != null && state['requested'] != state['active'];

  @override
  void initState() {
    super.initState();
    unawaited(run('read'));
    timer = Timer.periodic(const Duration(seconds: 3), (_) {
      if (!mounted ||
          busy ||
          sampling ||
          state.isEmpty ||
          ModalRoute.of(context)?.isCurrent != true ||
          WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed)
        return;
      unawaited(sample());
    });
  }

  @override
  void didUpdateWidget(_RuntimePanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.busy && !widget.busy && action.isEmpty)
      unawaited(run('read'));
  }

  @override
  void dispose() {
    epoch++;
    timer?.cancel();
    super.dispose();
  }

  Future<Wire> query(String command, [Wire args = const {}]) async {
    final answer = await chat.query('hubRuntime', {'action': command, ...args});
    return Wire.from(answer as Map);
  }

  Future<void> sample() async {
    final version = epoch;
    sampling = true;
    try {
      final result = await query('sample');
      if (mounted && epoch == version && result['error'] == null) {
        if ((result.containsKey('rootStatus') &&
                result['rootStatus'] != state['rootStatus']) ||
            (result.containsKey('active') &&
                result['active'] != state['active'])) {
          await run('read');
          return;
        }
        setState(() {
          state.addAll(result);
          if (blocked && result['occupied'] == false) {
            blocked = false;
            issue = null;
            blocker = null;
          } else if (blocked && result['blockerText'] is String) {
            issue = result['blockerText'] as String;
            blocker = result['blocker'] as String?;
          }
        });
      }
    } catch (_) {
      // 页面离开、连接变化或采样失败时不打断其他操作。
    } finally {
      sampling = false;
    }
  }

  Future<void> run(String command, [Wire args = const {}]) async {
    if (!mounted || action.isNotEmpty) return;
    final version = ++epoch;
    setState(() {
      action = command;
      issue = null;
      blocked = false;
      blocker = null;
    });
    try {
      final result = await query(command, args);
      if (!mounted || epoch != version) return;
      final error = result['error'] as String?;
      setState(() {
        if (error == null) {
          state = result;
        } else {
          issue = error;
          blocked = result['occupied'] == true;
          blocker = blocked ? result['blocker'] as String? : null;
        }
      });
    } catch (_) {
      if (mounted && epoch == version)
        setState(() => issue = '暂时无法读取本机环境，请重试。');
    } finally {
      if (mounted && epoch == version) setState(() => action = '');
    }
  }

  Widget blockerRow() {
    final here =
        !chat.has('remote') && !chat.has('sshOnly') && !chat.has('relayOnly');
    if (here && blocker == 'DSH' && chat.has('online')) {
      return _HubRow(
        Icons.stop_circle_outlined,
        '停止 DSH',
        busy
            ? null
            : () {
                if (chat.has('online') && !chat.has('remote'))
                  chat.action('hubStop');
              },
        detail: issue,
      );
    }
    if (here && blocker == 'TERMINAL') {
      return _HubRow(
        Icons.terminal_rounded,
        '查看终端',
        busy ? null : () => _localTerminal(context, chat),
        detail: issue,
      );
    }
    if (here && blocker == 'CLIENTS' && _openAgents(chat).isNotEmpty) {
      return _HubRow(
        Icons.hub_outlined,
        '查看运行中的助手',
        busy
            ? null
            : () => showModalBottomSheet<void>(
                context: context,
                showDragHandle: true,
                isScrollControlled: true,
                sheetAnimationStyle: panelMotion(context),
                constraints: BoxConstraints(
                  maxHeight: MediaQuery.sizeOf(context).height * .80,
                ),
                builder: (context) => SafeArea(
                  child: SingleChildScrollView(
                    padding: const EdgeInsets.symmetric(horizontal: 16),
                    child: ListenableBuilder(
                      listenable: chat,
                      builder: (context, _) =>
                          chat.has('remote') ||
                              chat.has('sshOnly') ||
                              chat.has('relayOnly') ||
                              _openAgents(chat).isEmpty
                          ? const Padding(
                              padding: EdgeInsets.all(16),
                              child: Text('没有正在运行的本机助手'),
                            )
                          : _RunningAgents(chat),
                    ),
                  ),
                ),
              ),
        detail: issue,
      );
    }
    return _HubRow(
      Icons.info_outline,
      issue!,
      busy ? null : () => run('read'),
      end: const Icon(Icons.refresh_rounded),
    );
  }

  String bytes(String name) {
    final value = state[name] as int?;
    return value == null ? '—' : _transferSize(value);
  }

  Future<void> confirmRepair() async {
    if (busy) return;
    final agreed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('修复基础环境？'),
        content: const Text('检查 Ubuntu、Node.js 和开发工具，按需下载缺少的组件。保留项目和对话。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认修复'),
          ),
        ],
      ),
    );
    if (agreed == true && mounted && !busy) await run('repair');
  }

  Future<void> changeRoot() async {
    if (busy) return;
    final enable = state['rootEnabled'] != true;
    if (enable) {
      final agreed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('检测 Root 环境？'),
          content: const Text(
            '豆芽会请求 Root 管理挂载和进程。助手仍以普通用户运行。自动模式会优先选择通过检查的容器。\n\n本次授权仅在应用进程内使用，可随时停用。只运行你信任的程序。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('继续检测'),
            ),
          ],
        ),
      );
      if (agreed != true || !mounted || busy) return;
    }
    await run('root', {'enabled': enable});
  }

  Future<void> changeEngine() async {
    if (busy) return;
    final engines = records(state['engines']);
    final choice = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(12, 0, 12, 14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                child: Text(
                  '选择运行方式',
                  style: Theme.of(ctx).textTheme.titleLarge,
                ),
              ),
              for (final engine in engines)
                _HubRow(
                  Icons.layers_outlined,
                  [
                    engine['label'],
                    if (engine['id'] == state['recommended'])
                      state['recommendationVerified'] == false ? '初步推荐' : '推荐',
                  ].join(' · '),
                  engine['available'] == true
                      ? () => Navigator.pop(ctx, engine['id'])
                      : null,
                  detail: engine['available'] != true
                      ? engine['detail'] as String?
                      : [
                          switch (engine['id']) {
                            'TAWCROOT' => '直接装载 Linux 程序',
                            'DIRECT' => '直接运行 Node.js，终端使用 PRoot',
                            'PROOT' => '兼容运行，不隔离恶意程序',
                            'DROIDSPACES' => '内置容器，独立进程和挂载空间',
                            'CHROOT' =>
                              state['rootPrivateProc'] == true
                                  ? '独立挂载和进程目录，仅运行可信程序'
                                  : '独立挂载，进程目录受限，仅运行可信程序',
                            _ => engine['detail'] ?? '',
                          },
                          if (engine['ms'] != null) '自检 ${engine['ms']} ms',
                        ].join(' · '),
                  end: engine['id'] == state['active'] && !needsChoice
                      ? Icon(
                          Icons.check_circle_rounded,
                          color: Theme.of(ctx).colorScheme.primary,
                        )
                      : const SizedBox.shrink(),
                ),
              if (state['canAskRoot'] == true && state['rootEnabled'] != true)
                _HubRow(
                  Icons.admin_panel_settings_outlined,
                  '检测 Root 环境',
                  () => Navigator.pop(ctx, 'root'),
                  detail: 'DroidSpaces · chroot',
                ),
              _HubRow(
                Icons.speed_rounded,
                '重新检测',
                () => Navigator.pop(ctx, 'inspect'),
                detail: state['ready'] == true
                    ? '验证 Node.js、文件读写和子进程'
                    : '安装后可实测运行时间',
              ),
            ],
          ),
        ),
      ),
    );
    if (!mounted || busy || choice == null) return;
    // 手选方式失效后，点按当前可用的免 Root 方式也算一次明确确认。
    if (choice == state['active'] && !needsChoice) return;
    if (choice == 'root') {
      await changeRoot();
    } else if (choice == 'inspect') {
      await run('inspect');
    } else {
      await run('select', {'value': choice});
    }
  }

  Future<void> chooseProject() async {
    if (busy) return;
    List<String> projects;
    try {
      final result = await query('projects');
      projects = List<String>.from(result['projects'] as List);
    } catch (_) {
      if (mounted) setState(() => issue = '无法读取项目目录。');
      return;
    }
    if (!mounted || busy) return;
    final project = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => SafeArea(
        child: ListView.builder(
          shrinkWrap: true,
          itemCount: projects.length + 2,
          padding: const EdgeInsets.fromLTRB(12, 0, 12, 14),
          itemBuilder: (context, i) {
            if (i == 0)
              return Padding(
                padding: const EdgeInsets.symmetric(horizontal: 16),
                child: Text(
                  '映射到 /mnt/project',
                  style: Theme.of(ctx).textTheme.titleLarge,
                ),
              );
            final name = i == 1 ? null : projects[i - 2];
            return _HubRow(
              name == null ? Icons.link_off : Icons.folder_outlined,
              name ?? '不映射',
              () => Navigator.pop(ctx, name ?? ''),
              detail: name == null && projects.isEmpty ? '可在文件管理器中新建项目' : null,
              end: name == state['mapped']
                  ? Icon(
                      Icons.check_rounded,
                      color: Theme.of(ctx).colorScheme.primary,
                    )
                  : const SizedBox.shrink(),
            );
          },
        ),
      ),
    );
    if (!mounted || busy || project == null) return;
    await run('mount', {'value': project.isEmpty ? null : project});
  }

  Widget toggle(IconData icon, String label, String field, {String? detail}) {
    final value = state[field] == true;
    void change(bool v) => run(field, {'enabled': v});
    return _HubRow(
      icon,
      label,
      busy ? null : () => change(!value),
      detail: detail,
      end: Switch.adaptive(value: value, onChanged: busy ? null : change),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (state.isEmpty) {
      if (issue != null)
        return _HubGroup('', [
          _HubRow(Icons.refresh_rounded, issue!, () => run('read')),
        ]);
      return const Padding(
        padding: EdgeInsets.all(16),
        child: LinearProgressIndicator(),
      );
    }
    final ready = state['ready'] == true;
    final repairable = state['repairable'] == true;
    final repair = _HubRow(
      Icons.build_circle_outlined,
      '检查并修复环境',
      busy ? null : confirmRepair,
    );
    final stopped = state['stopped'] == true;
    final unavailable = state.containsKey('active') && state['active'] == null;
    final active = ready && !stopped && !unavailable;
    final engines = records(state['engines']);
    final recommended = engines
        .where((e) => e['id'] == state['recommended'])
        .firstOrNull?['label'];
    final requested = engines
        .where((e) => e['id'] == state['requested'])
        .firstOrNull?['label'];
    final usage = state['cpu'] as num?;
    final status =
        !ready && widget.busy && widget.chat.has('preparingComponents')
        ? '准备中'
        : !ready && repairable
        ? '待修复'
        : !ready
        ? '未安装'
        : unavailable
        ? '需重新检测'
        : stopped
        ? '已停止'
        : needsChoice
        ? '待确认'
        : (state['count'] as int? ?? 0) > 0
        ? '运行中'
        : '已就绪';
    final color = Theme.of(context).colorScheme.primary;
    final network = switch (state['online']) {
      true => '在线',
      false => '未连接互联网',
      _ => '未知',
    };
    final name = state['mapped'] as String?;
    final bootResult = state['bootResult'] as String?;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _HubGroup('', [
          _HubRow(
            Icons.layers_outlined,
            '${state['title']} · $status',
            busy ? null : changeEngine,
            detail: [
              '运行方式',
              if (needsChoice)
                requested == null ? '手动选择暂不可用' : '手选 $requested 暂不可用',
              if (needsChoice && !unavailable) '点按重新选择',
              if (recommended != null)
                state['recommendationVerified'] == false
                    ? '初步推荐 $recommended'
                    : '推荐 $recommended',
            ].join(' · '),
            end: action.isEmpty
                ? null
                : const SizedBox.square(
                    dimension: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
          ),
          if (active)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 14, 12, 14),
              child: Row(
                children: [
                  _UsageCell(
                    'CPU',
                    usage == null ? '—' : '${usage.toStringAsFixed(1)}%',
                  ),
                  _UsageCell('内存', bytes('rss')),
                  _UsageCell('可用空间', bytes('free')),
                ],
              ),
            ),
          if (!ready && repairable && !widget.busy) repair,
          if (ready && unavailable)
            _HubRow(
              Icons.speed_rounded,
              '重新检测',
              busy ? null : () => run('inspect'),
            )
          else if (ready)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
              child: Wrap(
                alignment: WrapAlignment.spaceEvenly,
                children: [
                  if (active)
                    TextButton.icon(
                      onPressed: busy
                          ? null
                          : () => _localTerminal(context, chat),
                      icon: const Icon(Icons.terminal_rounded),
                      label: const Text('终端'),
                    ),
                  if (active)
                    TextButton.icon(
                      onPressed: busy ? null : () => run('restart'),
                      icon: const Icon(Icons.restart_alt_rounded),
                      label: const Text('重启'),
                    ),
                  TextButton.icon(
                    onPressed: busy
                        ? null
                        : () => run(active ? 'stop' : 'start'),
                    icon: Icon(
                      active
                          ? Icons.stop_circle_outlined
                          : Icons.play_circle_outline_rounded,
                    ),
                    label: Text(active ? '停止' : '启动环境'),
                  ),
                ],
              ),
            ),
          if (issue != null) blockerRow(),
        ]),
        _HubGroup('', [
          if (ready)
            _HubRow(
              Icons.folder_open_outlined,
              '项目映射',
              busy ? null : chooseProject,
              detail: name == null
                  ? '项目目录 · /workspaces'
                  : state['mappedExists'] == true
                  ? '$name → /mnt/project'
                  : '$name · 已失效',
            ),
          if (state['canAskRoot'] == true || state['rootEnabled'] == true)
            _HubRow(
              Icons.admin_panel_settings_outlined,
              action == 'root'
                  ? '正在检测 Root 环境…'
                  : state['rootEnabled'] == true
                  ? '停用 Root 环境'
                  : '检测 Root 环境',
              busy ? null : changeRoot,
              detail: state['rootEnabled'] == true
                  ? (state['rootContainer'] == true
                        ? '本次已授权 · DroidSpaces 和 chroot'
                        : '内核支持 chroot，缺少完整容器能力')
                  : state['rootStatus'] == 'UNASKED'
                  ? '可选 · DroidSpaces 或 chroot'
                  : state['root'] as String?,
            ),
          _HubRow(
            Icons.tune_rounded,
            '高级与诊断',
            () => setState(() => advanced = !advanced),
            end: Icon(
              advanced ? Icons.expand_less : Icons.expand_more,
              color: color,
            ),
          ),
          if (advanced) ...[
            if (ready) ...[
              _HubRow(
                Icons.restore_page_outlined,
                '恢复项目文件',
                busy ? null : () => _pushHub(context, _RecoveryPage(chat)),
                detail: '检查写入中断时保留的副本',
              ),
              toggle(
                Icons.notifications_none_rounded,
                '后台运行',
                'background',
                detail: '有本机终端或工具运行时显示通知',
              ),
              toggle(
                Icons.power_settings_new_rounded,
                '开机检查环境',
                'boot',
                detail: state['boot'] == true && bootResult != null
                    ? '上次检查 · $bootResult'
                    : '仅检查免 Root 基础环境，不启动 Agent',
              ),
            ],
            _HubRow(
              Icons.fact_check_outlined,
              '检测兼容性',
              busy ? null : () => run('inspect'),
              detail: state['hasChecks'] == true || state['verified'] == true
                  ? engines
                        .map(
                          (e) =>
                              "${e['label']} ${e['ms'] == null ? (e['available'] == true ? '未检测' : '未通过') : "${e['ms']} ms"}",
                        )
                        .join(' · ')
                  : ready
                  ? '点按检测各运行方式'
                  : '安装后可以实测',
            ),
            _HubRow(
              Icons.storage_rounded,
              '环境占用',
              busy ? null : () => run('usage'),
              detail: state['storage'] == null
                  ? '点按统计系统与工具文件'
                  : bytes('storage'),
            ),
            _HubRow(
              Icons.wifi_rounded,
              network,
              null,
              detail: '系统可用内存 ${bytes('memory')}',
            ),
            _HubRow(
              Icons.terminal_rounded,
              '终端 ${state['pty']}',
              null,
              detail: '基础组件维护 ${state['tools']}',
            ),
            _HubRow(
              Icons.smartphone_outlined,
              state['android'] as String,
              null,
              detail: "${state['abi']} · ${state['kernel']}",
            ),
            _HubRow(
              Icons.shield_outlined,
              'Root · ${state['root']}',
              null,
              detail:
                  "SELinux ${state['selinux']} · cgroups ${state['cgroups']}",
            ),
            _HubRow(
              Icons.account_tree_outlined,
              state['rootNamespaces'] == null ? '可见命名空间' : '已验证的命名空间',
              null,
              detail: ((state['rootNamespaces'] ?? state['ns']) as List).join(
                ' · ',
              ),
            ),
            if (state['rootEnabled'] == true &&
                state['rootPrivateProc'] is bool &&
                state['active'] == 'CHROOT')
              _HubRow(
                Icons.folder_special_outlined,
                '进程目录',
                null,
                detail: state['rootPrivateProc'] == true
                    ? '已验证独立 PID 和私有 /proc'
                    : '进程目录受限，部分 CLI 可能无法打开项目',
              ),
            if (state['overlay'] != null)
              _HubRow(
                Icons.layers_outlined,
                'OverlayFS',
                null,
                detail: state['overlay'] == true ? '可见' : '未检测到',
              ),
            if (ready && repairable) repair,
          ],
        ]),
      ],
    );
  }
}

class _UsageCell extends StatelessWidget {
  const _UsageCell(this.label, this.value);
  final String label, value;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Expanded(
      child: Column(
        children: [
          FittedBox(
            fit: BoxFit.scaleDown,
            child: Text(
              value,
              style: theme.textTheme.titleMedium?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
          const SizedBox(height: 3),
          Text(
            label,
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }
}
